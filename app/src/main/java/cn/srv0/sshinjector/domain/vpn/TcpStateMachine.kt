package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshotSource
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.CoroutineScope
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private val IS_DEBUG = Log.isLoggable("PacketProcessor", Log.DEBUG)

/**
 * TCP 状态机：解析 TCP 头、维护连接状态、通过隧道/SOCKS5 转发。
 */
class TcpStateMachine(
    internal val tunnelManager: TunnelManager,
    internal val tunWriterProvider: () -> TunSink?,
    internal val stats: PacketStats,
    internal val sshIoDispatcher: SshIoDispatcher,
    // 域名访问统计 (T-02)。**带默认值**: 既有 6 个测试类按 4 参构造, 不传即用独立实例;
    // 生产由 PacketProcessor 显式传入它的单例, 所以默认值只服务测试。
    internal val domainStats: DomainStatsStore = DomainStatsStore(),
    // 「连接 → uid」反查 (④ 按应用归属 + 多出口按应用分流)。默认 NONE = 不查询 (测试/无平台能力),
    // 生产由 PacketProcessor 显式传入单例。
    internal val appUidResolver: AppUidResolver = AppUidResolver.NONE,
    // 多出口路由快照 (P2)。默认 null = 不存在这个维度: 决策路径与改造前逐字节一致。
    internal val routingSnapshotSource: RoutingSnapshotSource? = null,
    // uid → 包名 (规则按包名写, uid 只是设备事实)。默认 null = 应用规则不参与匹配。
    internal val appIdentity: AppIdentity? = null,
    // 资源档位协作者 (P0-P3): 档位上限 / 分类仲裁 / 用量统计 / 分类器 / 端口→uid。
    // 默认 null = 未接线的测试环境, 行为与改造前逐字节一致 (所有上限回退到原常量)。
    internal val resource: ResourceContext? = null,
) {
    /** 多出口按应用分流的可观测计数 (只增不减; `reset()` 归零)。 */
    internal val appRuleWaits = AtomicLong(0)

    internal val appRuleUids = AtomicLong(0)

    /** 因出口软上限而回退主出口的次数 (进快照; >0 = 该出口已被打满)。 */
    internal val exitSoftCapTotal = AtomicLong(0)
    internal val exitFailoverTotal = AtomicLong(0)
    internal val uidTimeoutTotal = AtomicLong(0)
    internal val uidMissTotal = AtomicLong(0)

    /** 建连前快速失败重试次数 (进快照)。 */
    internal val exitRetryTotal = AtomicLong(0)

    companion object {
        internal const val TAG = "PacketProcessor"
        private const val DEFAULT_MTU = 1500

        /**
         * 回程批量交接的段数上限 (默认 64×1460 ≈ 93KB)。逐段交接 (每次一个 CountDownLatch)
         * 在 2.5G 带宽下会成为单核瓶颈; 批量把交接次数除以 64, 同时把跨连接排队控制在
         * 百 KB 量级 —— 不想让一条慢连接在写队列里攥着几 MB。
         */
        internal const val RETURN_BATCH_PACKETS = 64
        internal const val UINT32_MASK = 0xFFFFFFFFL
        private const val TCP_FLAGS_RST_ACK = 0x5014
        private const val TCP_FLAGS_FIN_ACK = 0x5011
    }

    /**
     * 会话 MTU (来自合并后的 ServerConfig.mtu)。此前只有 VpnService.Builder.setMtu 用了该值,
     * 而本状态机的分段/MSS 写死 1500 → 改小 MTU 后我们仍按 1460/1440 注入 TUN, 与接口 MTU
     * 不一致。这里让它成为分段与 SYN-ACK MSS 的唯一来源, 默认 1500 保持既有行为。
     */
    @Volatile private var sessionMtu: Int = DEFAULT_MTU

    fun setMtu(mtu: Int) {
        sessionMtu = mtu.coerceIn(576, 1500)
    }

    internal fun maxTcpSegment(isIPv6: Boolean): Int {
        val overhead = if (isIPv6) 60 else 40 // IPv6 头40+TCP头20 / IPv4头20+TCP头20
        return (sessionMtu - overhead).coerceAtLeast(if (isIPv6) 516 else 536)
    }

    /** 会话代际 (并发评审 3.1): 协议与不变量见 [TcpSessionScope]。 */
    internal val session = TcpSessionScope()
    internal val scope: CoroutineScope get() = session.scope
    internal val tcpConnections = ConcurrentHashMap<Long, TcpConnection>()
    internal val connectionIdCounter = AtomicLong(0)

    // 背压丢段累计字节 (SSH 上行队列满 → 丢段靠客户端重传)。非 0 且持续增长 =
    // 下行卡住导致服务器不读上行, 隧道正在走向死锁; 计入周期快照以便发现。
    internal val droppedByBackpressure = AtomicLong(0)

    // 回程窗口闸门累计阻塞时长 (客户端 ACK 停止回补的证据)
    internal val flowBlockedMillis = AtomicLong(0)

    // 上行缓存累计字节 (进入缓存而非丢弃的数据量; 与 TUN 计数对比可知隧道是否在空转)。
    // **这是累计量, 不是 backlog** —— 快照里必须带「累计」二字: 光看 `上行缓存 24B` 会被读成
    // "此刻卡着 24B"(本会话已入队 24B 而已)。真正的瞬时 backlog 是 `conn.pendingUpstreamBytes`,
    // 只在 `上行等待通道 · <域名> — (state=…, 队列 NB) 已缓存` 那行的「队列」里出现。
    internal val upstreamBufferedBytes = AtomicLong(0)

    // 无连接(孤儿)上行包: 连接已关闭/被清理后客户端仍在发包的数量与字节。
    // 持续增长 = 我们发的 RST 没让客户端停下, 或连接被过早清理。
    internal val droppedOrphanPackets = AtomicLong(0)

    /** 回程丢弃累计字节 (窗口耗尽/连接已关/组包失败 → 客户端收不到)。 */
    internal val droppedDownstreamBytes = AtomicLong(0)

    /** 畸形 TCP 段丢弃数 (F5: dataOffset 越界或小于 20)。正常内核不会造, 仅自证加固生效。 */
    internal val droppedMalformedTcp = AtomicLong(0)

    /** 假 IP → 活动连接数; 只在归零时才释放 DNS 映射 (见 releaseUnusedFakeIps)。 */
    internal val fakeIpActiveConns = ConcurrentHashMap<String, Int>()

    /**
     * 此刻正卡在回程闸门 ([awaitFlowCapacity]) 上的回程线程数。
     * 持续 > 0 = 客户端 ACK 不再回补 (与"闸门阻塞秒数"互为佐证); 与"回程窗口耗尽"日志同时出现
     * 即隧道死锁现场。仅计数, 不改变等待语义。
     */
    internal val flowWaiters = AtomicInteger(0)

    /** 锁等待 / TUN 队列的会话计数 (见 [LockWaits]): 只计数, 不改变任何等待语义。 */
    internal val lockWaits = LockWaits()

    // 建连耗时统计 (慢握手占比 = SYN-ACK 延迟发送的总代价, 见 reportSlowHandshakeRate)
    internal val handshakeCount = AtomicLong(0)
    internal val slowHandshakeCount = AtomicLong(0)

    /**
     * 隧道零回程连接数 (上行有数据但下行 0 字节)。拆成"秒断"与"稍后断"两段归因,
     * 见 [reportTunnelBlackHole]。持续增长 = 客户端在系统性地放弃这些连接。
     */
    internal val tunnelBlackHoleConns = AtomicLong(0)
    internal val tunnelBlackHoleImmediate = AtomicLong(0)
    internal val tunnelBlackHoleDelayed = AtomicLong(0)

    /**
     * SSH **会话掉线**导致关闭的连接数 (单独归类: 这类关闭在旧实现里被折叠成
     * `远端正常关闭(clean EOF)` 并发 FIN, 截断的下载被浏览器当正常结束)。
     * 一次会话掉线会同时 +N (N = 该会话上的通道数), 与 `SSH 会话 … 未连接` 日志配对判读。
     */
    internal val sessionLostCloses = AtomicLong(0)

    /**
     * 回程排队溢出累计字节 (pendingReturn 满 → 中继读到的数据无处安放)。
     * 独立计数: 这条路径曾完全没有计数器, 表现为"各丢弃计数全 0 但数据真的丢了"。
     */
    internal val droppedReturnQueueBytes = AtomicLong(0)
    internal val droppedOrphanBytes = AtomicLong(0)

    /**
     * 孤儿包按 TCP 标志位分列。不分列时这个数没法用: FIN 收尾的尾包 (客户端对我方 FIN 的
     * ACK、或它自己那半个 FIN) 是**必然发生**的, 会把"真·过期/错投包"淹没掉 —— 现场只看到
     * "孤儿包 41~59(0B)" 却分不清是收尾噪声还是真有包被丢。0B = 无载荷控制段。
     */
    internal val orphanFinPackets = AtomicLong(0)
    internal val orphanRstPackets = AtomicLong(0)
    internal val orphanAckPackets = AtomicLong(0)
    internal val orphanDataPackets = AtomicLong(0)

    // F1: 用户态直连策略 (VpnController 注入) —— null = 不启用, 全部走隧道
    @Volatile internal var bypassPredicate: ((InetAddress, Int) -> Boolean)? = null

    @Volatile internal var protectSocketFn: ((java.net.Socket) -> Boolean)? = null

    fun setBypass(
        shouldBypass: (InetAddress, Int) -> Boolean,
        protect: (java.net.Socket) -> Boolean,
    ) {
        bypassPredicate = shouldBypass
        protectSocketFn = protect
    }

    internal var dnsInterceptor: DnsInterceptor? = null

    fun setDnsInterceptor(interceptor: DnsInterceptor) {
        dnsInterceptor = interceptor
    }

    /**
     * 处理 TCP 数据包。
     *
     * 头部信息统一从 [IpPacketParser.ParsedPacket] 取, 而不是散开的 5 个参数: 除了参数表更短,
     * 关键是 `parsed.srcLow` / `parsed.dstLow` 已由解析器**零分配**算好 —— 连接 key 不再需要
     * 每包克隆两个 `InetAddress.address` (上行热路径, 见 IpPacketParser.addressLow32)。
     */
    fun processTcpPacket(
        buffer: ByteBuffer,
        parsed: IpPacketParser.ParsedPacket,
    ): Boolean {
        // T-A05: 地址**不再在这里物化** —— `parsed.srcIp/dstIp` 是惰性的, 只有真正要建连接
        // (SYN) 或打 DEBUG 孤儿日志时才取, 数据包热路径因此 0 次 InetAddress 分配。
        val payloadStart = parsed.payloadStart
        val payloadLength = parsed.payloadLength
        if (payloadLength < 20) return false // 最小 TCP 头部

        buffer.position(payloadStart)
        val srcPort = buffer.getShort().toInt() and 0xFFFF
        val dstPort = buffer.getShort().toInt() and 0xFFFF
        val seqNum = buffer.getInt()
        val ackNum = buffer.getInt()
        val dataOffsetFlags = buffer.getShort().toInt() and 0xFFFF
        val dataOffset = (dataOffsetFlags shr 12) * 4
        val flags = dataOffsetFlags and 0x0FFF

        // F5: TCP 头长校验, **必须在读选项 / 计算载荷之前**。
        // dataOffset < 20 = 把 TCP 头当载荷转发; dataOffset > payloadLength 会让下面的
        // position(payloadStart + dataOffset) / 选项解析越界抛异常 —— 本函数跑在 packetLoop
        // 单线程上, 一次异常就是整条数据面停摆。畸形的包只有 raw socket 造得出来, 直接丢弃并计数。
        if (dataOffset !in 20..60 || dataOffset > payloadLength) {
            droppedMalformedTcp.incrementAndGet()
            if (IS_DEBUG) Log.d(TAG, "malformed TCP segment: dataOffset=$dataOffset payloadLength=$payloadLength")
            return false
        }

        // TCP 标志位 (提前到选项解析前, SYN 选项解析依赖 syn/ack)
        val fin = (flags and 0x01) != 0
        val syn = (flags and 0x02) != 0
        val rst = (flags and 0x04) != 0
        val ack = (flags and 0x10) != 0

        // 通告窗口原值 (回程流控), 之后跳过 checksum + urgentPtr → payloadStart+20
        val windowSize = buffer.getShort().toInt() and 0xFFFF
        buffer.position(buffer.position() + 4)

        // 跳过选项; SYN 段解析客户端 Window Scale (RFC 7323, 仅记提供与否, 由本端回显后才生效)
        var wscaleOffered: Int? = null
        if (dataOffset > 20) {
            if (syn && !ack) {
                wscaleOffered = parseSynWindowScale(buffer, payloadStart + 20, payloadStart + dataOffset)
            }
            buffer.position(payloadStart + dataOffset)
        }

        val payloadLen = payloadLength - dataOffset
        val hasPayload = payloadLen > 0

        // 连接标识符 (五元组哈希): 用解析器零分配算好的低 32 位, 不再克隆 InetAddress.address
        val connKey = IpPacketParser.connectionKey(parsed.srcLow, parsed.dstLow, srcPort, dstPort)
        var conn = tcpConnections[connKey]

        if (syn && !ack) {
            if (conn == null) {
                // 句柄先于入表捕获 (并发评审 3.1): reset 看不到并发插入的连接, 启动时再核对代际。
                val sessionGeneration = session.capture()
                conn = createTcpConnection(connKey, parsed, srcPort, dstPort)
                // markSynSent 与 close 同锁 (Closed 是终态): 竞态 SYN 不写回 SynSent、不启动握手; 字段先赋值供协程读取。
                conn.clientWindowRaw = windowSize
                conn.clientWscaleOffered = wscaleOffered
                conn.browserSeq = (seqNum.toLong()) and UINT32_MASK
                if (!markSynSent(conn)) return true

                // 通过隧道插件建立连接 (内部取 active/fallback 插件; 失败由 forwardSynToTunnel 自身 try/catch 处理)
                forwardSynToTunnel(conn, sessionGeneration)
            } else if (conn.browserSeq != ((seqNum.toLong()) and UINT32_MASK)) {
                // 同五元组但**不是 SYN 重传**(客户端用相同源端口新建连接, 旧连接尚未从 map 清理):
                // 旧状态必须整体作废 —— 沿用旧 forwardedBytes/serverSeq 会让 ACK 号变成
                // "新 browserSeq + 旧 forwardedBytes", 客户端不认我们的 ACK, 只能无限重传
                // (实测上行 3.5MB 重传而服务器侧只收到 0.2MB)。
                closeTcpConnection(connKey, conn, notifyBrowser = false)
                val sessionGeneration = session.capture()
                val fresh = createTcpConnection(connKey, parsed, srcPort, dstPort)
                fresh.clientWindowRaw = windowSize
                fresh.clientWscaleOffered = wscaleOffered
                fresh.browserSeq = (seqNum.toLong()) and UINT32_MASK
                if (markSynSent(fresh)) forwardSynToTunnel(fresh, sessionGeneration)
            } else {
                conn.lastActivity = System.currentTimeMillis()
                conn.clientWindowRaw = windowSize
                conn.clientWscaleOffered = wscaleOffered
                // "发布窗口字段即唤醒"约定的另一半: 重复 SYN 打中已 Established 的连接时,
                // 回程线程正卡在闸门上, 不唤醒就得干等满 FLOW_WAIT_TIMEOUT_MS 才重查谓词。
                synchronized(conn.flowLock) { conn.flowLock.notifyAll() }
                // 客户端重传 SYN = 它没收到我们的 SYN-ACK, 必须补发 (复用原 ISN)。
                // 不补发则双方僵持到客户端超时放弃 —— 此后它不再重传, 连接永久挂起。
                if (conn.state != TcpConnection.TcpState.Closed && conn.synAckSeq >= 0) {
                    val again = buildSynAckPacket(conn)
                    if (again != null) {
                        // F3: 只有**真正写进 TUN** 才置 synAckWritten。队列满时 write 返回 false,
                        // 客户端仍在 SYN_SENT —— 回程数据必须继续留在 pendingReturn 里等下一次补发,
                        // 而不是被放行到 SYN-ACK 前面 (客户端会丢弃, 而 serverSeq 已推进 = 永久洞)。
                        val firstWrite = !conn.synAckWritten
                        if (writeSynAck(conn, again) && firstWrite) {
                            // 上一次 SYN-ACK 写失败时, 缓存的回程一直没被放行 —— 补发成功后必须排空。
                            // **不能**在 packetLoop 里同步 flush (它会等客户端窗口 / 阻塞在 TUN 写队列,
                            // 一次就能把全部连接拖死), 见 flushPendingReturnAsync。
                            flushPendingReturnAsync(connKey)
                        }
                    }
                    VpnController.appLogThrottled(
                        "SYN 重传 · 补发 SYN-ACK ${target(conn)} (握手较慢或包丢失)",
                        level = LogLevel.INFO,
                        throttleKey = "SYN 重传",
                    )
                }
            }
        } else if (conn != null) {
            conn.lastActivity = System.currentTimeMillis()

            if (rst) {
                // 对端已复位, 无需回包。先关后更新流控: RST 的 window 字段无意义 (RFC 793),
                // 在关闭前发布它会 notify 闸门, 与 close 的 notify 形成竞态窗口,
                // 让回程线程在连接已死时写出刚被拒绝的数据
                closeTcpConnection(connKey, conn, notifyBrowser = false)
            } else if (ack) {
                conn.clientWindowRaw = windowSize
                conn.clientAck = ackNum.toLong() and UINT32_MASK
                // 必须在本包任何回包之前置位: FIN 占用一个序号, 本包起所有 ACK 号都要覆盖它
                if (fin) conn.clientFinSeen = true
                // 唤醒窗口闸门 (谓词在 flowLock 内重查; 无等待者时开销为一次无竞争锁)
                synchronized(conn.flowLock) { conn.flowLock.notifyAll() }

                if (hasPayload) {
                    val expectedBrowserSeq = (conn.browserSeq + 1 + conn.forwardedBytes) and UINT32_MASK
                    val receivedSeq = seqNum.toLong() and UINT32_MASK
                    if (receivedSeq == expectedBrowserSeq) {
                        buffer.position(payloadStart + dataOffset)
                        // 写 + 记账必须在同一把 uplinkWriteLock 内: 否则并发排空可能在
                        // "检查 seq → 直写 → 记账" 之间插队, 同一段被写两次。
                        val uplinkLockStartNs = System.nanoTime()
                        val written =
                            synchronized(conn.uplinkWriteLock) {
                                lockWaits.recordUplink(uplinkLockStartNs)
                                val w = forwardToSocks(conn, buffer, payloadStart + dataOffset, payloadLen, receivedSeq)
                                if (w > 0) conn.forwardedBytes += w.toLong()
                                w
                            }
                        if (written > 0) {
                            // 立即回纯 ACK，避免浏览器因等待确认而超时重传
                            sendAckToBrowser(conn)
                        }
                        // written == 0 (SSH 背压/写失败): 不推进不 ACK,
                        // 浏览器超时重传该段, 数据不丢失; 背压停留在本连接, 不阻塞 packetLoop
                    } else if (seqIsOlder(receivedSeq, expectedBrowserSeq)) {
                        // 重传段 (seq 更旧): 数据已转发过, 丢弃重复, 回 ACK 推进浏览器窗口
                        if (IS_DEBUG) {
                            Log.d(
                                TAG,
                                "Retransmit (dup) for conn ${conn.id}: seq=$receivedSeq expected=$expectedBrowserSeq " +
                                    "fwd=${conn.forwardedBytes}, acking",
                            )
                        }
                        sendAckToBrowser(conn)
                    } else {
                        // 乱序段 (seq > expected): 尚未能按序转发, 丢弃并回 ACK, 触发浏览器快重传缺失段
                        if (IS_DEBUG) {
                            Log.d(
                                TAG,
                                "Out-of-order for conn ${conn.id}: seq=$receivedSeq expected=$expectedBrowserSeq " +
                                    "fwd=${conn.forwardedBytes}, acking",
                            )
                        }
                        sendAckToBrowser(conn)
                    }
                } else {
                    // pure ACK (three-way handshake completion) — no payload
                }
                if (fin) {
                    // 浏览器主动 FIN: 先回 ACK 覆盖 FIN 占用的序号, 否则客户端停在 FIN_WAIT_1
                    // 按 RTO 退避(1/2/4/8s…)无限重传 FIN —— 每次重传都是无载荷段, 到达时
                    // 条目已删 → 全部落进孤儿桶且恒 0B, 这正是快照"孤儿包 N(0B)"的主源。
                    // 确认后再静默收尾, 不回 RST (F6: 对端是正常关闭的应用, 会看到 ECONNRESET)。
                    sendAckToBrowser(conn)
                    closeTcpConnection(connKey, conn, notifyBrowser = false)
                }
            }
        } else {
            // conn == null: 客户端仍在为已关闭 / 已被 stale 清理 / 已被 RST 的连接发包
            // (RST 尚未送达, 或重传队列里残留的包)。此前完全静默 —— 一次会话里 950+ 包 / 395KB
            // 消失得无声无息, 表现为"TUN 上行远大于隧道上行"的长期谜团。
            droppedOrphanPackets.incrementAndGet()
            when {
                fin -> orphanFinPackets.incrementAndGet()
                rst -> orphanRstPackets.incrementAndGet()
                hasPayload -> orphanDataPackets.incrementAndGet()
                else -> orphanAckPackets.incrementAndGet()
            }
            if (hasPayload) {
                droppedOrphanBytes.addAndGet(payloadLen.toLong())
            }
            if (IS_DEBUG) {
                Log.d(
                    TAG,
                    "orphan packet (no connection) ${parsed.srcIp.hostAddress}:$srcPort → " +
                        "${parsed.dstIp.hostAddress}:$dstPort payload=${payloadLen}B",
                )
            }
        }

        return true
    }

    internal fun closeTcpConnection(
        key: Long,
        conn: TcpConnection,
        notifyBrowser: Boolean = true,
        graceful: Boolean = false,
        reason: String = "",
    ) {
        // 幂等占位: 判重与置 Closed 必须在**同一临界区**完成 —— 旧实现读完锁内判断、
        // 却到 36 行后才写 Closed, check-then-act 让两条并发关闭路径 (远端 clean EOF 回调 /
        // 回程 relay finally / 上行写失败 / 陈旧清理) 都能通过守卫: 重复计黑洞 + 重复发关闭包。
        // 置 Closed 提前后, establish 各路径持 conn 锁见 Closed 即跳过 acquire, 与本函数
        // 尾部 release 同锁配对 (假 IP 纪律不破); map 删除是 identity remove, 并发路径早退
        // 不会误删同五元组重建的新连接。
        synchronized(conn) {
            if (conn.state == TcpConnection.TcpState.Closed) return
            conn.state = TcpConnection.TcpState.Closed
        }
        // 生命周期日志: 连接为什么消失是排障必需信息 (曾只看到"同五元组反复重建"却不知原因)。
        // 上行字节取 forwardedBytes (已被隧道接收并转发的), 下行无逐连接计数故只报存活时长。
        val why =
            when {
                reason.isNotEmpty() -> reason
                graceful -> "远端正常关闭(clean EOF)"
                !notifyBrowser -> "客户端关闭(RST/FIN)"
                else -> "内部失败/超时"
            }
        // 与 why 同口径的关闭归因 (只用于 failedConnCount): 只有"内部失败/超时"计失败连接。
        val kind =
            when {
                reason.isNotEmpty() -> CloseKind.INTERNAL_FAILURE
                graceful -> CloseKind.REMOTE_EOF
                !notifyBrowser -> CloseKind.CLIENT_CLOSED
                else -> CloseKind.INTERNAL_FAILURE
            }
        // 域名**只查一次**: target(conn) 有 14 个调用点 (改动会波及其它日志), 这里保留它不动,
        // 本函数的结果同时喂下面的日志与域名统计, 不必重复反查 LRU 映射。
        // ipLiteral 抽出来一次, 日志分支与统计兜底共用 (也压住这一行的宽度)。
        val ip = conn.dstIp.hostAddress ?: "-" // hostAddress 是平台类型, 与 target(conn) 同口径
        val ipLiteral = "$ip:${conn.dstPort}"
        val srcDomain = dnsInterceptor?.lookupDomain(ip)
        // 统计键与日志标签同源: 有域名映射用域名, 否则用 IP:port 字面量 (④ 的 uid 回写也用这个键)
        val domainKey = srcDomain ?: ipLiteral
        val label = if (srcDomain != null) "$srcDomain(${conn.dstPort})" else ipLiteral
        VpnController.appLogThrottled(
            "TCP 连接结束 · $label — $why · " +
                "上行 ${conn.forwardedBytes}B / 下行 ${conn.downstreamBytes}B · " +
                "存活 ${(System.currentTimeMillis() - conn.createdAt) / 1000}s",
            level = LogLevel.INFO,
        )
        reportTunnelBlackHole(conn, why)
        // 域名访问统计 (T-02): 每连接一次。**必须在任何 synchronized(conn) 之外** —— recordClose
        // 内部自取条目锁, 在 conn 锁内调会与 relay/establish 路径形成锁序反转 (审计 §2.5-③)。
        domainStats.recordClose(
            domain = domainKey,
            isIpLiteral = srcDomain == null,
            dstPort = conn.dstPort,
            upBytes = conn.forwardedBytes,
            downBytes = conn.downstreamBytes,
            startedAtMs = conn.createdAt,
            kind = kind,
            nowMs = System.currentTimeMillis(),
        )
        // ④ 按应用归属: 反查**在连接建立时就已发起** (见 createTcpConnection → enqueueAppUidLookup),
        // 这里只回写缓存值 —— 关闭时才发起会大面积落空 (真机 7/105), 而 uid 只影响统计展示,
        // 拿不到就当没有, 不影响任何隧道行为。晚到的回调由 enqueueAppUidLookup 里的补写路径兜住。
        val uid = conn.appUid
        if (uid >= 0) domainStats.attachAppUid(domainKey, uid)
        // 应用用量统计 (P2): 只做内存累加, 60s 批量落盘; pkg 只用于展示, 解析不到就是 null。
        resource?.usage?.recordClose(
            uid = uid,
            pkg = appIdentity?.packageOf(uid),
            upBytes = conn.forwardedBytes,
            downBytes = conn.downstreamBytes,
            lifetimeMs = System.currentTimeMillis() - conn.createdAt,
        )
        // F6: 通知浏览器使其立即 abort 而非挂死; 移除条目后同五元组新 SYN 自动重建。
        // graceful=true (远端正常 EOF) 发 FIN+ACK 而非 RST: 对端是正常收尾的应用,
        // RST 会让它看到 connection reset; 出错/拒绝/陈旧/断线清理仍走 RST 立即 abort。
        // 不再复查 state != Closed: 占位已保证本函数是唯一执行者。
        if (notifyBrowser) {
            try {
                val flags = if (graceful) TCP_FLAGS_FIN_ACK else TCP_FLAGS_RST_ACK
                // 与回程数据段共用 downlinkLock: 等正在写的数据段完成后, 再用当时的 serverSeq 组关闭包
                val downlinkLockStartNs = System.nanoTime()
                synchronized(conn.downlinkLock) {
                    lockWaits.recordDownlink(downlinkLockStartNs)
                    val closePacket = buildClosePacket(conn, flags)
                    // 关闭包用**阻塞**写入: 这是"让客户端立刻 abort/收尾"的唯一信号 (F6),
                    // 每个连接只发一次且很小, 丢掉就会让对端挂到自己的超时。
                    if (closePacket != null) tunWriterProvider()?.writeBlocking(closePacket)
                }
            } catch (e: Exception) {
                Log.e(TAG, "send close packet on close failed: ${e::class.simpleName}: ${e.message}")
                VpnController.appLogThrottled(
                    "关闭包发送失败 · conn=${conn.id} — ${e.message} (对端可能悬挂)",
                    level = LogLevel.WARNING,
                    throttleKey = "关闭包发送失败",
                )
            }
        }
        // 与 forwardThroughLocalSocks 的 (check → establish → acquire) 串在同一把 conn 锁内,
        // 否则"close 先跑 release、establish 再 acquire"会让计数永久泄漏 (见 acquire 处注释)。
        synchronized(conn) {
            releaseUnusedFakeIps(conn)
            if (conn.categoryHeld) {
                conn.categoryHeld = false
                resource?.arbiter?.release(conn.appCategory ?: AppCategory.OTHER, conn.appUid)
            }
        }
        // 唤醒窗口闸门上的回程线程 (先置 volatile state 再 notify; 锁纪律见 awaitFlowCapacity)
        synchronized(conn.flowLock) { conn.flowLock.notifyAll() }
        // identity 删除: 同五元组可能已被 (close 旧 → create fresh) 换成新对象,
        // 1 参 remove(key) 会误删新建的那条 (见 forwardThroughLocalSocks 的重建分支)。
        tcpConnections.remove(key, conn)
        if (conn.socksLocalPort > 0) {
            // 必须用**本连接**的插件摘回调 (多出口: 机器级字段会被别的连接覆盖, C-2)
            val owner = conn.tunnelPlugin
            owner?.removeTunCallback(conn.socksLocalPort)
            owner?.removeTargetEofCallback(conn.socksLocalPort)
            conn.tunnelPlugin = null
            conn.socksLocalPort = 0
        }
        try {
            conn.socksChannel?.close()
        } catch (_: Exception) {
        }
    }

    /**
     * **置 Established 的唯一入口** (SOCKS 主路径 / 旁路直连两条路径共用)。
     *
     * 为什么必须是"一个函数"而不是每处各写一遍 `synchronized(conn) { if (Closed) … }`:
     * 客户端 RST 可以在握手期间到达, 那时 [closeTcpConnection] 已经跑完 (state=Closed → 释放假 IP
     * → 按 identity 从 map 移除)。建立路径若不持**同一把 conn 锁**重新检查, 会同时踩两个坑:
     *
     * 1. 从 map 移除的连接照样跑 relay → 后续包全成孤儿、连接永久卡死;
     * 2. close 先归零、这里再 acquire → 该连接永远不会走到 release → 假 IP 计数只增不减
     *    → 16384 条池打满 → 后续 CONNECT 全 0x03 卡"连接中"。
     *
     * 两条都是"少写一行守卫"才会出现、且事后无法从日志区分的故障; 结构上只留一个入口后,
     * 将来新增第三条建立路径不可能再漏 (它只能调本函数)。
     *
     * 假 IP acquire 也放在这里 (而非只在 SOCKS 路径): 旁路目标通常不是假 IP,
     * [VpnController.fakeIpOrNull] 直接返回 null, 所以统一后旁路行为不变; 而`fakeIpAcquired`
     * 与 acquire 同处置位这一纪律也只剩一个执行点。
     *
     * @return true = 已置 Established 且通道已登记, 调用方继续建连流程;
     *   false = 连接握手期间已被关闭 (刚建立的通道已就地关闭), **调用方必须立即 return**。
     */
    internal fun markEstablished(
        conn: TcpConnection,
        channel: SocketChannel,
    ): Boolean {
        synchronized(conn) {
            if (conn.state == TcpConnection.TcpState.Closed) {
                // 关闭流程已经跑完: 这条通道没有任何人会再管它, 就地关掉 (否则会话级 fd 泄漏)
                try {
                    channel.close()
                } catch (_: Exception) {
                }
                return false
            }
            // 分类配额必须在**同一临界区**内占用: 先 acquire、再进锁复查 Closed 的写法,
            // 在"close 先跑完、acquire 后到"时会让 permit 永久泄漏 (与假 IP 计数同一个坑)。
            if (!acquireCategoryPermitLocked(conn)) {
                try {
                    channel.close()
                } catch (_: Exception) {
                }
                return false
            }
            conn.socksChannel = channel
            conn.state = TcpConnection.TcpState.Established
            // 记一次活动连接: closeTcpConnection 归零时才释放假 IP 映射 (见 acquireFakeIp)。
            // fakeIpAcquired 必须在 acquire 的同一处置位, 否则未 acquire 的连接也会递减。
            VpnController.fakeIpOrNull(conn.dstIp)?.let {
                acquireFakeIp(it)
                conn.fakeIpAcquired = true
            }
            return true
        }
    }

    /**
     * 会话断开时释放全部连接 (F6-4): 只清 map 是不够的 — 回程线程可能正停在窗口闸门的
     * `flowLock.wait(1000)` 上, state 永不置 Closed 就永不 notifyAll, 线程被永久搁浅
     * (SshIoDispatcher 上限 128, 反复断连会耗尽导致新连接全被拒)。逐个走 closeTcpConnection
     * (关通道 + Closed + notifyAll); TUN 正在拆卸, 不再向浏览器发包。
     *
     * 关完连接再 [TcpSessionScope.rotate] (推进代际 + 换新会话 Job + 取消旧 Job, 同一临界区):
     * 旧会话的子协程 (SYN 转发 / 回程中继 / 异步排空) 随之取消, 不会带着连接对象跨会话滞留。
     * 根 Job **不取消** (见 [TcpSessionScope]) —— reset 之后仍必须能 `launch`。只 cancel 不 join:
     * 子协程可能卡在阻塞 IO 上, join 会拖住断开路径, 更不等 packetLoop; 取消标记足以让它退出。
     * **不要从会话自己的子协程里调用本函数** (调用者会被一并取消) —— 生产是 VpnController 的会话清理。
     */
    fun reset() {
        tcpConnections.entries.toList().forEach { (key, conn) ->
            closeTcpConnection(key, conn, notifyBrowser = false)
        }
        tcpConnections.clear()
        fakeIpActiveConns.clear()
        session.rotate()
        resetSessionCounters()
    }
}
