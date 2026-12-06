package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.routing.RouteTarget
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshotSource
import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ClosedChannelException
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private val IS_DEBUG = Log.isLoggable("PacketProcessor", Log.DEBUG)

/** SOCKS5 握手/认证诊断日志开关 (独立 tag, 便于一次性开两端排查). */
private val IS_DEBUG_SOCKS = Log.isLoggable("Socks5Proxy", Log.DEBUG)

/**
 * TCP 状态机：解析 TCP 头、维护连接状态、通过隧道/SOCKS5 转发。
 */
@Suppress("LargeClass", "TooManyFunctions") // 组包+转发+背压+流控全在一处; 待拆 TcpPacketBuilder / TcpRelay
class TcpStateMachine(
    private val tunnelManager: TunnelManager,
    private val tunWriterProvider: () -> TunSink?,
    private val stats: PacketStats,
    private val sshIoDispatcher: SshIoDispatcher,
    // 域名访问统计 (T-02)。**带默认值**: 既有 6 个测试类按 4 参构造, 不传即用独立实例;
    // 生产由 PacketProcessor 显式传入它的单例, 所以默认值只服务测试。
    private val domainStats: DomainStatsStore = DomainStatsStore(),
    // 「连接 → uid」反查 (④ 按应用归属 + 多出口按应用分流)。默认 NONE = 不查询 (测试/无平台能力),
    // 生产由 PacketProcessor 显式传入单例。
    private val appUidResolver: AppUidResolver = AppUidResolver.NONE,
    // 多出口路由快照 (P2)。默认 null = 不存在这个维度: 决策路径与改造前逐字节一致。
    private val routingSnapshotSource: RoutingSnapshotSource? = null,
    // uid → 包名 (规则按包名写, uid 只是设备事实)。默认 null = 应用规则不参与匹配。
    private val appIdentity: AppIdentity? = null,
    // 资源档位协作者 (P0-P3): 档位上限 / 分类仲裁 / 用量统计 / 分类器 / 端口→uid。
    // 默认 null = 未接线的测试环境, 行为与改造前逐字节一致 (所有上限回退到原常量)。
    private val resource: ResourceContext? = null,
) {
    /** 多出口按应用分流的可观测计数 (只增不减; `reset()` 归零)。 */
    private val appRuleWaits = AtomicLong(0)

    private val appRuleUids = AtomicLong(0)

    /** 因出口软上限而回退主出口的次数 (进快照; >0 = 该出口已被打满)。 */
    private val exitSoftCapTotal = AtomicLong(0)
    private val exitFailoverTotal = AtomicLong(0)
    private val uidTimeoutTotal = AtomicLong(0)
    private val uidMissTotal = AtomicLong(0)

    /** 建连前快速失败重试次数 (进快照)。 */
    private val exitRetryTotal = AtomicLong(0)

    companion object {
        private const val TAG = "PacketProcessor"
        private const val DEFAULT_MTU = 1500
        private const val RELAY_BUFFER_SIZE = 65535
        private const val RELAY_IDLE_SLEEP_MIN_MS = 1L // 回程空闲退避起点 (非阻塞 read 返回 0 时)

        // 回程空闲退避上限。8ms 时一条空闲连接每秒唤醒 ~125 次, 而中继线程固定占着
        // SshIoDispatcher 的一条线程 (上限 128): 空闲连接 × 125 次/秒是纯 CPU 浪费。
        // 50ms 仍有 20 次/秒的响应粒度, 且**有数据即复位到 MIN** —— 活跃路径零额外延迟。
        private const val RELAY_IDLE_SLEEP_MAX_MS = 50L

        /**
         * 回程批量交接的段数上限 (默认 64×1460 ≈ 93KB)。逐段交接 (每次一个 CountDownLatch)
         * 在 2.5G 带宽下会成为单核瓶颈; 批量把交接次数除以 64, 同时把跨连接排队控制在
         * 百 KB 量级 —— 不想让一条慢连接在写队列里攥着几 MB。
         */
        internal const val RETURN_BATCH_PACKETS = 64
        private const val UINT32_MASK = 0xFFFFFFFFL
        private const val TUN_CONNECT_TIMEOUT_MS = 5000

        /**
         * 非 default 出口的活跃连接软上限 (设计 §10 I-19)。
         *
         * 一个出口打满下载后再往里导新连接, 只会把 `SshIoDispatcher` (128 线程) 和该出口的
         * SSH 通道一起拖死; 超限的新连接改走主出口 (连接仍然可用, 且不拒绝)。
         * **default 自己不受此限** (与改造前语义一致, 由既有的 `isSaturated()` 路径处理)。
         */
        private const val EXIT_CONN_SOFT_CAP = 128

        /**
         * 建连前重试的最大耗时 (设计 §9.5 条件 5)。
         *
         * 慢失败不重试: 客户端 SYN 预算有限, 而且慢失败更像**目标侧**问题 —— 换个出口也一样慢,
         * 只会把 SYN_SENT 拖得更久。
         */
        private const val RETRY_MAX_ELAPSED_MS = 3000

        /**
         * loopback 连接 + SOCKS 协商的预算。纯本地操作, 正常是µs 级 —— 2s 只用来兜死。
         *
         * 三个阶段必须**各自独立**预算: 曾用同一个 5s deadline 覆盖全程, 结果日志里
         * 成功建连耗时 4186ms/2839ms (大头是 SSH direct-tcpip 建通道) 会把预算耗尽,
         * 后面读 CONNECT 应答时立刻判超时 → 把"慢"变成"硬失败" (现场:
         * `本地代理无响应 · SOCKS CONNECT 读取失败` + `存活 5s`)。
         */
        private const val SOCKS_LOCAL_TIMEOUT_MS = 2000

        /** 零回程归因阈值: 存活短于此值算"客户端等不到即放弃", 长于此值算本栈中途丢。 */
        private const val BLACK_HOLE_IMMEDIATE_MS = 1000L
        private const val BLACK_HOLE_LOG_THROTTLE_MS = 10_000L

        /**
         * 会话掉线的关闭原因文案。**同一份字符串**同时用于连接关闭日志与零回程归因排除
         * ([reportTunnelBlackHole]) —— 两边各写一份, 改文案时必然漏一处。
         */
        internal const val SESSION_LOST_REASON = "SSH 会话断开(通道 EOF)"

        /**
         * CONNECT 请求→应答的预算。这一步的耗时**就是** SSH 通道建立时间
         * (`Socks5ProxyServer.connectToTarget` 同步等 SSH), 天然比协商慢一个量级,
         * 远端 SSH 握手慢时能到数秒。给足余量, 否则误杀正常慢连接。
         */
        private const val SOCKS_CONNECT_REPLY_TIMEOUT_MS = 15000

        /**
         * 非阻塞握手轮询间隔 (T-22)。用 `delay` 而不是 `Thread.sleep`: 本路径跑在协程里,
         * 轮询期间应当**释放线程** (SSH IO 池上限 128, 被自旋钉住 = 新连接全拒)。
         * 2ms 与改造前一致 (loopback 上一般首轮就成功, 循环极少进入第二次)。
         */
        private const val SOCKS_POLL_MS = 2L

        /** 旁路直连的 finishConnect 轮询间隔, 与改造前的 `Thread.sleep(10)` 一致。 */
        private const val BYPASS_CONNECT_POLL_MS = 10L
        private const val MAX_INFLIGHT_SANITY = 1L shl 31 // 在途超过该值视为 ack/seq 状态异常 (放开闸门)
        private const val FLOW_WAIT_TIMEOUT_MS = 1000L // 窗口等待重查间隔 (漏通知兜底, 不可移除)
        private const val MAX_WINDOW_SCALE = 14 // RFC 7323 上限, 防畸形 SYN 溢出

        /**
         * 本端在 SYN-ACK 中通告的窗口缩放因子 (客户端据此放大我们回的 window 字段)。
         *
         * shift=0 时上行发送窗口被 65535 封顶 —— 单流吞吐 ≈ 64KB / ACK 往返,
         * 本机进程内 ACK 往返约 0.5~2ms, 即 0.3~1.0Gbps, 2.5G 局域网下是硬瓶颈。
         * 3 → 65535<<3 ≈ 512KB, 2ms 往返仍可跑 2Gbps, 且不需要我们真的缓存半 MB
         * (上行写不进 loopback 就不 ACK, 由客户端重传, 见 forwardToSocks)。
         * 客户端 SYN 未带 WS 选项时无法缩放, 仍是 64KB —— 这是协议限制。
         */
        private const val ADVERTISED_WSCALE_SHIFT = 3
        private const val ADVERTISED_WINDOW = 65535

        /**
         * loopback (本栈 ↔ 本地 SOCKS5) 的 socket 收发缓冲, 与 [ADVERTISED_WSCALE_SHIFT]
         * 配套: 通告窗口 512KB 时, 上游一次性灌进来的数据要有地方待着, 否则
         * `forwardToSocks` 的 write()==0 会造成成片的丢段+重传 (本栈无乱序缓存)。
         */
        private const val LOOPBACK_SOCKET_BUFFER_BYTES = 512 * 1024
        private const val TCP_FLAGS_RST_ACK = 0x5014
        private const val TCP_FLAGS_FIN_ACK = 0x5011
        private const val SOCKS_FAIL_LOG_THROTTLE_MS = 10_000L // CONNECT 拒绝的应用内日志节流窗口
        private const val SLOW_HANDSHAKE_WARN_MS = 1500L // 建连耗时告警阈值 (SYN-ACK 延迟发送的代价)
        private const val SLOW_HANDSHAKE_SAMPLE_EVERY = 20 // 每 N 次建连评估一次慢握手占比
        private const val SLOW_HANDSHAKE_RATE_PCT = 30 // 慢握手占比阈值 (%)
        private const val MAX_PENDING_RETURN_BYTES = 512 * 1024 // 回程排队上限 (SYN-ACK 前/flush 期间)
        private const val MAX_PENDING_UPSTREAM_BYTES = 512 * 1024L // 通道就绪前可缓存的上行数据上限 (≥ 通告窗口)
        private const val UPSTREAM_WAIT_LOG_THROTTLE_MS = 3_000L // "上行等待通道" 告警节流 (需比 10s 更密才可见)
        private const val NANOS_PER_MILLI = 1_000_000L // System.nanoTime → ms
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

    private fun maxTcpSegment(isIPv6: Boolean): Int {
        val overhead = if (isIPv6) 60 else 40 // IPv6 头40+TCP头20 / IPv4头20+TCP头20
        return (sessionMtu - overhead).coerceAtLeast(if (isIPv6) 516 else 536)
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val tcpConnections = ConcurrentHashMap<Long, TcpConnection>()
    private val connectionIdCounter = AtomicLong(0)

    // 背压丢段累计字节 (SSH 上行队列满 → 丢段靠客户端重传)。非 0 且持续增长 =
    // 下行卡住导致服务器不读上行, 隧道正在走向死锁; 计入周期快照以便发现。
    private val droppedByBackpressure = AtomicLong(0)

    // 回程窗口闸门累计阻塞时长 (客户端 ACK 停止回补的证据)
    private val flowBlockedMillis = AtomicLong(0)

    // 上行缓存累计字节 (进入缓存而非丢弃的数据量; 与 TUN 计数对比可知隧道是否在空转)。
    // **这是累计量, 不是 backlog** —— 快照里必须带「累计」二字: 光看 `上行缓存 24B` 会被读成
    // "此刻卡着 24B"(本会话已入队 24B 而已)。真正的瞬时 backlog 是 `conn.pendingUpstreamBytes`,
    // 只在 `上行等待通道 · <域名> — (state=…, 队列 NB) 已缓存` 那行的「队列」里出现。
    private val upstreamBufferedBytes = AtomicLong(0)

    // 无连接(孤儿)上行包: 连接已关闭/被清理后客户端仍在发包的数量与字节。
    // 持续增长 = 我们发的 RST 没让客户端停下, 或连接被过早清理。
    private val droppedOrphanPackets = AtomicLong(0)

    /** 回程丢弃累计字节 (窗口耗尽/连接已关/组包失败 → 客户端收不到)。 */
    private val droppedDownstreamBytes = AtomicLong(0)

    /** 畸形 TCP 段丢弃数 (F5: dataOffset 越界或小于 20)。正常内核不会造, 仅自证加固生效。 */
    private val droppedMalformedTcp = AtomicLong(0)

    /** 假 IP → 活动连接数; 只在归零时才释放 DNS 映射 (见 releaseUnusedFakeIps)。 */
    private val fakeIpActiveConns = ConcurrentHashMap<String, Int>()

    /**
     * 此刻正卡在回程闸门 ([awaitFlowCapacity]) 上的回程线程数。
     * 持续 > 0 = 客户端 ACK 不再回补 (与"闸门阻塞秒数"互为佐证); 与"回程窗口耗尽"日志同时出现
     * 即隧道死锁现场。仅计数, 不改变等待语义。
     */
    private val flowWaiters = AtomicInteger(0)

    // 建连耗时统计 (慢握手占比 = SYN-ACK 延迟发送的总代价, 见 reportSlowHandshakeRate)
    private val handshakeCount = AtomicLong(0)
    private val slowHandshakeCount = AtomicLong(0)

    /**
     * 隧道零回程连接数 (上行有数据但下行 0 字节)。拆成"秒断"与"稍后断"两段归因,
     * 见 [reportTunnelBlackHole]。持续增长 = 客户端在系统性地放弃这些连接。
     */
    private val tunnelBlackHoleConns = AtomicLong(0)
    private val tunnelBlackHoleImmediate = AtomicLong(0)
    private val tunnelBlackHoleDelayed = AtomicLong(0)

    /**
     * SSH **会话掉线**导致关闭的连接数 (单独归类: 这类关闭在旧实现里被折叠成
     * `远端正常关闭(clean EOF)` 并发 FIN, 截断的下载被浏览器当正常结束)。
     * 一次会话掉线会同时 +N (N = 该会话上的通道数), 与 `SSH 会话 … 未连接` 日志配对判读。
     */
    private val sessionLostCloses = AtomicLong(0)

    /**
     * 回程排队溢出累计字节 (pendingReturn 满 → 中继读到的数据无处安放)。
     * 独立计数: 这条路径曾完全没有计数器, 表现为"各丢弃计数全 0 但数据真的丢了"。
     */
    private val droppedReturnQueueBytes = AtomicLong(0)
    private val droppedOrphanBytes = AtomicLong(0)

    /**
     * 孤儿包按 TCP 标志位分列。不分列时这个数没法用: FIN 收尾的尾包 (客户端对我方 FIN 的
     * ACK、或它自己那半个 FIN) 是**必然发生**的, 会把"真·过期/错投包"淹没掉 —— 现场只看到
     * "孤儿包 41~59(0B)" 却分不清是收尾噪声还是真有包被丢。0B = 无载荷控制段。
     */
    private val orphanFinPackets = AtomicLong(0)
    private val orphanRstPackets = AtomicLong(0)
    private val orphanAckPackets = AtomicLong(0)
    private val orphanDataPackets = AtomicLong(0)

    // F1: 用户态直连策略 (VpnController 注入) —— null = 不启用, 全部走隧道
    @Volatile private var bypassPredicate: ((InetAddress, Int) -> Boolean)? = null

    @Volatile private var protectSocketFn: ((java.net.Socket) -> Boolean)? = null

    fun setBypass(
        shouldBypass: (InetAddress, Int) -> Boolean,
        protect: (java.net.Socket) -> Boolean,
    ) {
        bypassPredicate = shouldBypass
        protectSocketFn = protect
    }

    private var dnsInterceptor: DnsInterceptor? = null

    fun setDnsInterceptor(interceptor: DnsInterceptor) {
        dnsInterceptor = interceptor
    }

    /** 连接日志的目标标识: 优先域名 (假 IP 反查), 回退 IP:port。 */
    private fun target(conn: TcpConnection): String {
        val ip = conn.dstIp.hostAddress ?: "-"
        val domain = dnsInterceptor?.lookupDomain(ip)
        return if (domain != null) "$domain(${conn.dstPort})" else "$ip:${conn.dstPort}"
    }

    data class TcpConnection(
        val id: Long,
        val srcIp: InetAddress,
        val dstIp: InetAddress,
        val srcPort: Int,
        val dstPort: Int,
        var socksChannel: SocketChannel? = null,
        @Volatile var state: TcpState = TcpState.SynSent,
        @Volatile var lastActivity: Long = System.currentTimeMillis(),
        @Volatile var browserSeq: Long = 0,
        @Volatile var serverSeq: Long = 0,
        /**
         * 已成功转发给隧道的**最高连续序号偏移** (相对 browserSeq+1), 是 ACK 号的基准。
         * 必须只按连续前缀推进: 若按"累计写入字节"推进, 乱序段会让中间缺口被跳过,
         * 缺口段重传时 seq < 该值 → 被 dup 分支误判为已转发 → 数据永久丢失、
         * 客户端无限重传 (实测 5.6MB 上行只送达 166KB)。
         */
        @Volatile var forwardedBytes: Long = 0,
        var socksLocalPort: Int = 0,
    ) {
        /**
         * T-21: 建连时缓存地址字节。`InetAddress.address` 每次调用都会克隆一个 ByteArray,
         * 回程每段组包各取一次 = 每包 2 次分配。缓存在连接上, 组包直接复用。
         * 放在类体内 (而非构造参数) 以免影响 data class 的 equals/hashCode/copy 语义。
         */
        val srcIpBytes: ByteArray = srcIp.address
        val dstIpBytes: ByteArray = dstIp.address

        /**
         * 五元组连接标识。建连时算一次并缓存: 关闭 / 黑洞 / 重传 / 陈旧清理等 6 处都要用它,
         * 每处重算都会克隆两个 `InetAddress.address`。同样放在类体内以免影响 data class 语义。
         */
        val key: Long = IpPacketParser.connectionKey(srcIp, dstIp, srcPort, dstPort)

        /**
         * 本连接是否已对假 IP 计数表 acquire 过 (只在 Established 且映射存在时置位)。
         *
         * 必须有这个标志: `closeTcpConnection` 会在**大量**从未走到 Established 的路径上被调
         * (SOCKS 各失败分支、SYN 期关闭、陈旧清理), 若无条件递减, 一条握手失败的同域名连接
         * 就会把活跃连接的计数扣掉 → 归零 → 误删仍在使用的 DNS 映射 → 后续 CONNECT 拿
         * SOCKS 0x03 (HTTP/2 多路复用下载卡"连接中")。
         */
        @Volatile var fakeIpAcquired: Boolean = false

        /**
         * ④ 这条连接归属的应用 uid (**建立时就反查**, [AppUidResolver.NO_UID] = 未拿到)。
         *
         * 为什么必须建立时查: `getConnectionOwnerUid` 查的是**内核里这条 socket 的归属**, 而连接
         * 关闭那一刻应用常已把 socket 销毁 —— 真机实测"关闭时才查"的命中率只有 `7/105`, 大量
         * `存活 0s` 的短连接 (HTTP/2 预热、探测请求) 一个都查不到。SYN 到达时这条 socket 必然存在。
         *
         * 放在类体内 (而非构造参数) 以免影响 data class 的 equals/hashCode/copy 语义 (池化/`indexOf`
         * 定位靠 equals, 可变构造参数会让定位返回 -1 —— 同类历史坑见 `PooledSession.lastOpenStallAtMs`)。
         */
        @Volatile var appUid: Int = AppUidResolver.NO_UID

        /** 分类配额 (P1): 建立时按 uid 分类并占用一个分类名额; [categoryHeld] = 是否真的占到了。 */
        @Volatile var appCategory: AppCategory? = null

        @Volatile var categoryHeld: Boolean = false

        /**
         * SYN 到达时发起的归属反查句柄 (设计 §8.5.1)。
         *
         * 路由与应用统计**共用同一个**句柄: 路由等 [UidRequest.await] (50ms 有界), 统计用
         * [UidRequest.onComplete] 回写。放类体内 (非构造参数) 以免影响 equals/hashCode。
         */
        @Volatile var uidRequest: UidRequest? = null

        /**
         * 本连接选定的出口 (`default` = 主出口)。只在 SYN 决策一次, 之后不再重算 (设计 §6.1)。
         *
         * 仅用于日志/快照归因; 真正的插件实例在 [tunnelPlugin] (回程回调按它摘除)。
         */
        @Volatile var exitId: String = ExitId.DEFAULT

        /**
         * 是否已经做过"建连前快速失败重试" (设计 §9.5: **只重试一次**)。
         * 放类体内以免影响 data class 的 equals/hashCode。
         */
        @Volatile var exitRetried: Boolean = false

        /**
         * 本连接回程回调注册到**哪个插件** (多出口后不能再用机器级字段, C-2)。
         *
         * 旧实现是 `TcpStateMachine` 上的一个 `tunCallbackPlugin`, 每次建连都覆盖 ——
         * 一旦第二条连接走另一个出口, 第一条连接关闭时会去**新出口**上摘回调:
         * 旧出口的回调永久泄漏 (该端口的下一次复用会把回程写进已死的连接),
         * 新出口的回调被误删 (那条连接的回程全丢, 表现为"零回程"直到超时)。
         * 放类体内 (非构造参数) 以免影响 data class 的 equals/hashCode/copy 语义。
         */
        @Volatile var tunnelPlugin: TunnelPlugin? = null

        /**
         * 已发出的 SYN-ACK 序列号 (ISN)。-1 = 尚未发出。
         * SYN-ACK 重传必须复用同一个 ISN (RFC 793): 客户端因丢包重传 SYN 时, 收到不同 seq 的
         * SYN-ACK 会当作冲突包丢弃 → 双方僵持到超时, 表现为"连接挂着但永远无数据"。
         */
        @Volatile var synAckSeq: Long = -1L

        /**
         * SYN-ACK 是否**已真正写入 TUN**。与 [synAckSeq] 分开: 后者在组包时就发布
         * (SYN 重传分支靠 `synAckSeq >= 0` 判断"已建过, 必须复用原 ISN", 提前发布才不会
         * 出现两次组包用两个 ISN); 而回程闸门 (writeTcpPayloadToTun) 要的是"客户端已经能
         * 收到数据" —— 组包到写 TUN 之间有窗口, 期间直写的数据会落在 SYN-ACK 之前,
         * 客户端在 SYN_SENT 丢弃, 而 serverSeq 已推进 → 本栈不重传 → 永久洞。
         * 见 flushPendingReturn KDoc "必须在 buildSynAckPacket 写 TUN 之后调用"。
         */
        @Volatile var synAckWritten: Boolean = false

        /** 建连时间戳 (生命周期日志用)。 */
        @Volatile var createdAt: Long = System.currentTimeMillis()

        /** 已写入 TUN 的下行字节 (生命周期日志用: "上行有 N 字节但下行 0" = 请求没等到响应)。 */
        @Volatile var downstreamBytes: Long = 0

        /** 已写入 TUN 但被丢弃(零窗口/已关闭/组包失败)的下行字节。 */
        @Volatile var droppedDownstreamBytes: Long = 0

        /**
         * 通道未就绪(SOCKS 握手/SSH 通道建立中)时到达的上行数据。
         * 与回程 [pendingReturn] 对称: 丢弃会让客户端无限重传 (实测 TUN 收到 5MB 而隧道只送出 147KB),
         * 缓存后通道就绪时统一 flush 并补 ACK, 数据不丢、ACK 记账一致。
         */
        val pendingUpstreamLock = Any()
        val pendingUpstream = ArrayDeque<ByteArray>()
        var pendingUpstreamBytes: Long = 0

        /**
         * 上行写出口互斥 (P1-8)。[TcpStateMachine.flushPendingUpstream] (建连协程排空缓存)
         * 与 [TcpStateMachine.forwardToSocks] (packetLoop 直写) 是两条线程, 都会对
         * `socksChannel` 做非阻塞写 —— 不串行化就会把两段字节**交错**写进隧道, 而本栈没有
         * 重排也没有隧道级重传, 一次交错 = 这条连接永久错位。
         *
         * 只包住 `write` 本身: 队列操作走 [pendingUpstreamLock], TUN 写严禁进这把锁
         * (回程/ACK 走单写者队列, 队列满时会阻塞)。
         */
        val uplinkWriteLock = Any()

        /**
         * 回程序列锁: `serverSeq` 分配与 TUN 写必须原子, 否则关闭包 (FIN/RST) 可能抢在
         * 已分配更早序号的数据段前面写出去 —— 客户端先看到 FIN 再收到数据。
         * 只允许 "downlinkLock → (无其它连接锁)" 的顺序, 不要反向嵌套。
         */
        val downlinkLock = Any()

        /**
         * 是否有路径正在排空 [pendingUpstream] (只在 [pendingUpstreamLock] 内读写)。
         *
         * 光看 [pendingUpstreamBytes] 不够: 队首是在**取出的同一临界区**里减计数的, 从"取出"
         * 到"写完"之间计数已经是 0 —— 这条缝隙里新数据若被放行, 就会抢在正在写的那块之前
         * 进入隧道 (字节序错乱)。所以排空期间必须整体置位, 新数据一律让路 (等待重传)。
         */
        var uplinkFlushing: Boolean = false

        /**
         * SYN-ACK 尚未发出时到达的回程数据 (服务端 banner 最典型): 排队等通道就绪后按序下发。
         *
         * [pendingReturn] 非线程安全, 一律只在 [pendingReturnLock] 内访问。
         * [pendingReturnFlushing] 标记 flush 正在排空队列: 中继线程据此把新到的数据**入队**
         * 而不是直接写 TUN —— 否则 flusher 手里那块更旧的数据会被后到的新数据抢在前面发出
         * (乱序)。本假 TCP 栈没有乱序缓存也没有重传, 一个洞 = 该连接永久卡死。
         * 只能在锁内置 false (队列空的那一次), 保证"发完最后一块"先于"允许直接写"发生。
         */
        val pendingReturnLock = Any()
        val pendingReturn = ArrayDeque<ByteArray>()
        var pendingReturnBytes: Long = 0
        var pendingReturnFlushing: Boolean = false

        /** 回程流控: 客户端确认位 (u32), 由 packetLoop 在每个 ACK 段更新。 */
        @Volatile var clientAck: Long = 0

        /**
         * 客户端已发 FIN (该序号已被 FIN 占用)。此后本端**每一个** ACK / 关闭包的 ack 号
         * 都必须再 +1 才能覆盖它 —— 否则客户端收不到对 FIN 的确认, 停在 FIN_WAIT_1 按
         * RTO 指数退避反复重传 FIN, 而重传段到达时条目早已被删 → 每帧都进孤儿桶且恒 0B。
         */
        @Volatile var clientFinSeen: Boolean = false

        /** 回程流控: 客户端通告窗口原值 (u16, 未缩放), 每包更新。默认放开 (解析失败时不劣于旧行为)。 */
        @Volatile var clientWindowRaw: Int = 65535

        /** 客户端 SYN 声明的 Window Scale shift (已 clamp 0..14); null = 未提供 (未协商缩放)。 */
        @Volatile var clientWscaleOffered: Int? = null

        /**
         * 窗口闸门的等待/唤醒监视器; 谓词与 wait 必须同持此锁, TUN 写入严禁在锁内 (见 awaitFlowCapacity)。
         * 必须保留 `java.lang.Object`: wait/notifyAll 是 monitor 方法, `kotlin.Any` 没有。
         */
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        val flowLock = java.lang.Object()

        enum class TcpState {
            SynSent,
            Established,
            Closed,
        }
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
                conn = createTcpConnection(connKey, parsed, srcPort, dstPort)
                // 必须先于 forwardSynToTunnel 赋值: 协程可能立刻读取这些字段构建 SYN-ACK
                conn.clientWindowRaw = windowSize
                conn.clientWscaleOffered = wscaleOffered
                conn.browserSeq = (seqNum.toLong()) and UINT32_MASK
                conn.state = TcpConnection.TcpState.SynSent

                // 通过隧道插件建立连接 (内部取 active/fallback 插件; 失败由 forwardSynToTunnel 自身 try/catch 处理)
                forwardSynToTunnel(conn)
            } else if (conn.browserSeq != ((seqNum.toLong()) and UINT32_MASK)) {
                // 同五元组但**不是 SYN 重传**(客户端用相同源端口新建连接, 旧连接尚未从 map 清理):
                // 旧状态必须整体作废 —— 沿用旧 forwardedBytes/serverSeq 会让 ACK 号变成
                // "新 browserSeq + 旧 forwardedBytes", 客户端不认我们的 ACK, 只能无限重传
                // (实测上行 3.5MB 重传而服务器侧只收到 0.2MB)。
                closeTcpConnection(connKey, conn, notifyBrowser = false)
                val fresh = createTcpConnection(connKey, parsed, srcPort, dstPort)
                fresh.clientWindowRaw = windowSize
                fresh.clientWscaleOffered = wscaleOffered
                fresh.browserSeq = (seqNum.toLong()) and UINT32_MASK
                forwardSynToTunnel(fresh)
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
                        val written =
                            synchronized(conn.uplinkWriteLock) {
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

    /**
     * 异步排空缓存的回程 (F3: SYN-ACK 补发成功后才调用)。
     *
     * 两条"不能用"的原因必须一起看:
     * - **不能同步**: [flushPendingReturn] 会等客户端窗口并阻塞在 TUN 写队列上, 而调用点
     *   ([processTcpPacket]) 是 packetLoop 单线程 —— 一次就能把全部连接拖死;
     * - **不能走 `SshIoDispatcher`**: 它的拒绝策略是 `CallerRunsPolicy`, 队列满时会把这段
     *   阻塞代码**原地跑在 packetLoop 上**, 正好是上一条要避免的情况。
     *
     * 按 key 在执行时重新取连接: 期间同五元组可能已被关闭/重建, 取到的新连接 flush 自己的
     * 队列是无害的, 而拿着旧对象既可能已 Closed 也可能已不在 map 里。
     */
    private fun flushPendingReturnAsync(connKey: Long) {
        scope.launch {
            val conn = tcpConnections[connKey] ?: return@launch
            if (conn.state == TcpConnection.TcpState.Closed) return@launch
            flushPendingReturn(conn)
        }
    }

    /**
     * 写 SYN-ACK 并按写入结果发布 [TcpConnection.synAckWritten] (F3)。
     *
     * 旧实现无条件置位: `TunSink.write` 是**非阻塞**的 (队列满即丢), 写失败时客户端仍在
     * SYN_SENT, 而回程闸门以为它已收到 —— 随后的回程数据直写 TUN 被客户端丢弃, `serverSeq`
     * 却已推进, 本栈没有重传 → 该段永久丢失, 连接卡到 300s 陈旧清理。
     *
     * 写失败时不置位: 回程继续留在 `pendingReturn`, 由客户端 SYN 重传触发的补发放行。
     *
     * @return true = 已写入 TUN
     */
    private fun writeSynAck(
        conn: TcpConnection,
        packet: ByteArray,
    ): Boolean {
        val ok = tunWriterProvider()?.write(packet) ?: false
        if (ok) conn.synAckWritten = true
        return ok
    }

    /**
     * 解析 SYN 选项区中的 Window Scale (kind=3, RFC 7323), 返回 shift count (clamp 0..14)。
     * 未提供或畸形返回 null。
     *
     * 严格限界: option len < 2 或越界立即终止 —— 解析跑在 packetLoop 单线程上,
     * 死循环 = 整个 VPN 断流, 任何畸形输入都必须有界退出。
     */
    private fun parseSynWindowScale(
        buffer: ByteBuffer,
        start: Int,
        end: Int,
    ): Int? {
        var p = start
        var scale: Int? = null
        while (p < end) {
            val kind = buffer.get(p).toInt() and 0xFF
            if (kind == 0) return null // EOL
            if (kind == 1) {
                p += 1 // NOP 单字节
            } else {
                if (p + 1 >= end) return null
                val len = buffer.get(p + 1).toInt() and 0xFF
                if (len < 2 || p + len > end) return null // 畸形: 越界/零长
                if (kind == 3 && len == 3) {
                    scale = (buffer.get(p + 2).toInt() and 0xFF).coerceIn(0, MAX_WINDOW_SCALE)
                    return scale
                }
                p += len
            }
        }
        return scale
    }

    /**
     * 将 TCP SYN 转发到隧道插件建立连接
     * SOCKS5 优先：先回 SYN-ACK 再异步建 SSH 隧道，避免客户端超时
     *
     * **T-22 (已结案)**: 这条路径曾用 `Thread.sleep` 轮询 (SOCKS 握手 / finishConnect), 每个建连
     * 自旋期间钉住一条线程 —— 因为它是"半阻塞"的, 所以当初的搬迁计划是"挪去 `SshIoDispatcher`",
     * 但那只会把自旋从共享 IO 池搬到**专用**池, 反而挤掉回程读线程 (128 上限)。
     * 真正的修法是让轮询**真挂起**: 三个轮询点 (`readSocksFully`/`writeSocksFully`/
     * `awaitLoopbackConnect`) 与旁路 `finishConnect` 全部改成 `delay`。现在这条路径在等待期间
     * **不持线程**, 尺寸唯一的阻塞点只剩握手完成后的回程中继 (那是刻意占用专用池的)。
     * 因此它**继续留在 `Dispatchers.IO`**: 普通协程池足够, `SshIoDispatcher` 只服务
     * "阻塞且不可挂起"的 JSch 读写 —— 别把本函数搬过去 (会把可挂起的代码塞进专用池).
     */
    private fun forwardSynToTunnel(conn: TcpConnection) {
        scope.launch {
            // 重试预算从这里起算 (含出口选择/uid 等待): 慢失败本来就不该换出口重试
            val attemptStartedAt = System.currentTimeMillis()
            try {
                // F1: 排除路由/域名分流未命中 → 用户态直连 (包已进 TUN, 回注是黑洞, 只能本地直连)
                // 分流决策每连接一条 (非每包): 0% 下载失败排查时用于确认下载主机是否绕过隧道
                val bypass = bypassPredicate?.invoke(conn.dstIp, conn.dstPort) == true
                if (IS_DEBUG) {
                    Log.d(TAG, "SYN conn=${conn.id} dst=${conn.dstIp.hostAddress}:${conn.dstPort} bypass=$bypass")
                }
                if (bypass) {
                    forwardThroughBypass(conn)
                    return@launch
                }

                // 多出口: 先按路由快照选出口 (关闭/未命中 → 主出口, 与改造前完全一致)。
                // **必须在 bypass 之后**: 直连连接不该为 uid 等 50ms。
                val choice = selectExit(conn)
                if (choice == ExitChoice.Reject) {
                    // failover 关闭 + 命中的出口不可用: 按用户设置直接断开 (客户端自行重试)
                    VpnController.appLogThrottled(
                        "出口不可用 · 已按设置直接断开 (failover 关闭) ${conn.dstIp.hostAddress}:${conn.dstPort}",
                        level = LogLevel.WARNING,
                        throttleKey = "出口不可用",
                    )
                    closeTcpConnection(conn.key, conn, graceful = false)
                    return@launch
                }
                val plugin =
                    if (choice is ExitChoice.Selected) {
                        choice.plugin
                    } else {
                        tunnelManager.getActiveOrFallback()
                    }
                if (plugin == null) {
                    // 插件由工厂按出口创建, 不再有"未连接实例"兜底; 正常只在隧道未就绪时出现
                    Log.e(TAG, "No active tunnel plugin for conn ${conn.id} (tunnel not ready?)")
                    VpnController.appLogThrottled(
                        "隧道插件异常 · 无活动插件 (隧道未就绪?)",
                        level = LogLevel.ERROR,
                        throttleKey = "隧道插件异常",
                    )
                    closeTcpConnection(conn.key, conn)
                    return@launch
                }
                val socksPort = plugin.localSocksPort
                if (socksPort > 0) {
                    val outcome = forwardThroughLocalSocks(conn, plugin, socksPort)
                    if (outcome != ForwardOutcome.ESTABLISHED) {
                        // 出口侧在握手阶段就死了: SYN-ACK 还没发, 客户端仍在 SYN_SENT —— 天然的
                        // 重试安全区, 换 default 再试一次 (只一次, 且仅限 EXIT_UNAVAILABLE)。
                        val retried =
                            outcome == ForwardOutcome.EXIT_UNAVAILABLE &&
                                retryOnPrimaryIfAllowed(conn, attemptStartedAt)
                        if (!retried) closeTcpConnection(conn.key, conn)
                        return@launch
                    }
                } else {
                    // 唯一插件 socks5 连接成功后 boundPort>0 恒成立; 走到这里 = 隧道未就绪/已拆除
                    Log.e(TAG, "Plugin ${plugin.id} has no local SOCKS port (tunnel not ready?)")
                    VpnController.appLogThrottled(
                        "隧道插件异常 · ${plugin.id} 无本地 SOCKS 端口 (隧道未就绪?)",
                        level = LogLevel.ERROR,
                        throttleKey = "隧道插件异常",
                    )
                    val connKey = conn.key
                    // F6: 收敛到 closeTcpConnection (内部发 RST + 移除条目, 允许同五元组重建)
                    closeTcpConnection(connKey, conn)
                }
            } catch (e: Exception) {
                // 常开: 该异常 = 连接被 RST 秒断, 是"0% 下载失败"排查的关键现场
                Log.e(TAG, "forwardSynToTunnel failed conn=${conn.id} dst=${conn.dstIp.hostAddress}:${conn.dstPort}", e)
                VpnController.appLogThrottled(
                    "隧道转发失败 · ${conn.dstIp.hostAddress}:${conn.dstPort} — ${e.message}",
                    level = LogLevel.ERROR,
                    throttleKey = "隧道转发失败",
                )
                stats.addError()
                closeTcpConnection(
                    conn.key,
                    conn,
                )
            }
        }
    }

    /**
     * F1: 用户态直连 —— 受 VpnService.protect 保护的 SocketChannel 直接 connect 目标,
     * 复用现有上行 forwardToSocks (conn.socksChannel) 与下行 startRelayFromSocks 路径。
     * 与 forwardThroughDirectChannel 同构, 只是本地 socket 直连、不经 Socks5ProxyServer/SSH。
     */
    private suspend fun forwardThroughBypass(conn: TcpConnection) {
        val connKey = conn.key
        val protect = protectSocketFn
        val sc = SocketChannel.open()
        try {
            // protect 必须在 connect 之前: 未保护的套接字会路由进 VPN, 直连流量再次进 TUN 自环
            if (protect == null || !protect(sc.socket())) {
                Log.e(TAG, "bypass: protect function missing or VpnService.protect() failed for conn ${conn.id}")
                VpnController.appLogThrottled(
                    "分流直连失败 · protect 未设置或 VpnService.protect() 失败 " +
                        "(${conn.dstIp.hostAddress}:${conn.dstPort})",
                    level = LogLevel.WARNING,
                    throttleKey = "分流直连失败",
                )
                sc.close()
                // F6: 收敛到 closeTcpConnection (发 RST + 移除条目)
                closeTcpConnection(connKey, conn)
                return
            }
            // 非阻塞 connect + finishConnect 轮询 (SocketChannel 无带超时的阻塞 connect)
            // 非阻塞 connect + finishConnect 轮询 (SocketChannel 无带超时的阻塞 connect)。
            // T-22: 轮询用 `delay` 而不是 `Thread.sleep` —— 本函数跑在协程里, delay 会**真挂起**
            // (不占线程), Thread.sleep 则把 Dispatchers.IO 的一条线程钉在自旋上 (128 条时新连接全拒)。
            sc.configureBlocking(false)
            val addr = InetSocketAddress(conn.dstIp, conn.dstPort)
            if (!sc.connect(addr)) {
                val deadline = System.currentTimeMillis() + TUN_CONNECT_TIMEOUT_MS
                while (!sc.finishConnect()) {
                    if (System.currentTimeMillis() > deadline) {
                        throw java.net.SocketTimeoutException("bypass connect timeout")
                    }
                    delay(BYPASS_CONNECT_POLL_MS)
                }
            }
            // 上行 forwardToSocks 依赖非阻塞 write 的 write()==0 背压语义, 保持非阻塞。
            // 置 Established 走唯一入口 (内含与 closeTcpConnection 同锁的 Closed 复查):
            // 握手期间客户端 RST 时这里直接返回, 不会出现"已移除的连接继续跑 relay"或假 IP 计数泄漏。
            if (!markEstablished(conn, sc)) {
                // false = 已关闭 (含分类拒绝): 幂等关闭保证条目/配额都被回收
                closeTcpConnection(connKey, conn)
                return
            }
            val synAckPacket = buildSynAckPacket(conn)
            if (synAckPacket != null) writeSynAck(conn, synAckPacket)
            startRelayFromSocks(conn, connKey)
            if (IS_DEBUG) {
                Log.d(TAG, "TCP bypass direct to ${conn.dstIp}:${conn.dstPort} for conn ${conn.id}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "bypass connect failed for conn ${conn.id}: ${e.message}")
            VpnController.appLogThrottled(
                "分流直连失败 · ${conn.dstIp.hostAddress}:${conn.dstPort} — ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "分流直连失败",
            )
            try {
                sc.close()
            } catch (_: IOException) {
            }
            closeTcpConnection(connKey, conn)
        }
    }

    /**
     * 读满 `dst`;返回 false = EOF/错误/超时。
     *
     * ed713d3 回归修复: 原实现单次 `sock.read()` 后连续 `.get()`, 服务端把 `05 02`/
     * `01 00`/CONNECT 响应这类小报文按 TCP 分段送达时首读只拿到部分字节, 后续 `.get()`
     * 触发 BufferUnderflow → 连接被静默关闭 → VPN 建了但无法联网。
     *
     * 握手期 socket 为**非阻塞**: read()==0 时按 [deadline] 轮询。原先这里是纯阻塞读且
     * 完全没有超时 —— SSH 通道迟迟不回就永久占住一个 SshIoDispatcher 线程 (池上限 128,
     * 耗尽后新连接全被拒), 同时客户端在 SYN_SENT 干等到自己超时。日志里见过 6577ms 的
     * 建连耗时 (已超过 TUN_CONNECT_TIMEOUT_MS=5000), 说明走的正是这条无保护路径。
     */
    private suspend fun readSocksFully(
        sock: SocketChannel,
        dst: ByteBuffer,
        deadline: Long,
    ): Boolean {
        while (dst.hasRemaining()) {
            val n = sock.read(dst)
            if (n < 0) return false
            if (n == 0) {
                if (System.currentTimeMillis() > deadline) return false
                // T-22: 真挂起而非占线程自旋 (见 forwardThroughBypass 的同一说明)
                delay(SOCKS_POLL_MS)
            }
        }
        return true
    }

    /**
     * 非阻塞 socket 的完整写: write()==0 时短暂让出, 超过 [deadline] 判失败。
     * 握手请求虽只有几字节, 但非阻塞模式下单次 write 不保证写完 (loopback 一般够,
     * 仍不能假设) —— 部分写会让 SOCKS5 解析器读到半截报文。
     */
    private suspend fun writeSocksFully(
        sock: SocketChannel,
        src: ByteArray,
        deadline: Long,
    ): Boolean {
        val buf = ByteBuffer.wrap(src)
        while (buf.hasRemaining()) {
            val n = sock.write(buf)
            if (n < 0) return false
            if (n == 0) {
                if (System.currentTimeMillis() > deadline) return false
                delay(SOCKS_POLL_MS)
            }
        }
        return true
    }

    /**
     * SOCKS5 方法协商 (RFC 1928 0x02) + 用户名/密码认证 (RFC 1929)。
     * 任一步失败/超时都只记日志并返回 false, 由调用方统一关连接。
     */
    @Suppress("ReturnCount") // 每步 fail-fast 早退并各自记日志, 合并出口会丢掉归因
    private suspend fun socksNegotiate(
        sock: SocketChannel,
        creds: Pair<String, String>,
        conn: TcpConnection,
        deadline: Long,
    ): Boolean {
        val readFully: suspend (ByteBuffer) -> Boolean = { dst -> readSocksFully(sock, dst, deadline) }
        val writeFully: suspend (ByteArray) -> Boolean = { src -> writeSocksFully(sock, src, deadline) }

        if (IS_DEBUG_SOCKS) {
            Log.d("Socks5Proxy", "[socks] conn=${conn.id} writing handshake 05 01 02 to ${conn.dstIp}:${conn.dstPort}")
        }
        if (!writeFully(byteArrayOf(0x05, 0x01, 0x02))) {
            Log.e(TAG, "SOCKS5 handshake write failed for conn=${conn.id}")
            // 写失败与读失败同等致命, 同键同文案族 —— 只打 logcat 时现场零信号
            VpnController.appLogThrottled(
                "本地代理无响应 · SOCKS 握手写入失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理无响应",
            )
            return false
        }
        val handshakeResp = ByteBuffer.allocate(2)
        if (!readFully(handshakeResp)) {
            Log.e(TAG, "SOCKS5 handshake read failed (partial/EOF)")
            VpnController.appLogThrottled(
                "本地代理无响应 · SOCKS 握手读取失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理无响应",
            )
            return false
        }
        handshakeResp.flip()
        val respVer = handshakeResp.get().toInt() and 0xFF
        val respMethod = handshakeResp.get().toInt() and 0xFF
        if (IS_DEBUG_SOCKS) {
            Log.d("Socks5Proxy", "[socks] conn=${conn.id} handshake reply ver=$respVer method=$respMethod")
        }
        if (respVer != 0x05 || respMethod != 0x02) {
            Log.e(TAG, "SOCKS5 handshake failed: ver=$respVer method=$respMethod")
            VpnController.appLogThrottled(
                "本地代理握手被拒 · ver=$respVer method=$respMethod (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理握手被拒",
            )
            return false
        }

        // RFC 1929: VER(1)=0x01 ULEN(1) USER PLEN(1) PASS — 报文长 = 3 + userLen + passLen
        val userBytes = creds.first.toByteArray(Charsets.UTF_8)
        val passBytes = creds.second.toByteArray(Charsets.UTF_8)
        val authReq =
            ByteBuffer
                .allocate(3 + userBytes.size + passBytes.size)
                .apply {
                    put(0x01)
                    put(userBytes.size.toByte())
                    put(userBytes)
                    put(passBytes.size.toByte())
                    put(passBytes)
                }.array()
        if (!writeFully(authReq)) {
            Log.e(TAG, "SOCKS5 auth write failed for conn=${conn.id}")
            VpnController.appLogThrottled(
                "本地代理无响应 · SOCKS 认证写入失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理无响应",
            )
            return false
        }
        val authResp = ByteBuffer.allocate(2)
        if (!readFully(authResp)) {
            Log.e(TAG, "SOCKS5 auth read failed (partial/EOF)")
            VpnController.appLogThrottled(
                "本地代理无响应 · SOCKS 认证读取失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理无响应",
            )
            return false
        }
        authResp.flip()
        val authVer = authResp.get().toInt() and 0xFF
        val authStatus = authResp.get().toInt() and 0xFF
        if (IS_DEBUG_SOCKS) Log.d("Socks5Proxy", "[socks] conn=${conn.id} auth reply ver=$authVer status=$authStatus")
        if (authVer != 0x01 || authStatus != 0x00) {
            Log.e(TAG, "SOCKS5 auth rejected: ver=$authVer status=$authStatus")
            VpnController.appLogThrottled(
                "本地代理认证被拒 · status=$authStatus (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理认证被拒",
            )
            return false
        }
        return true
    }

    /** 非阻塞 connect 到本地 SOCKS 端口并轮询 finishConnect; 超时返回 false (调用方负责清理)。 */
    private suspend fun awaitLoopbackConnect(
        sock: SocketChannel,
        socksPort: Int,
        deadline: Long,
    ): Boolean {
        if (sock.connect(InetSocketAddress("127.0.0.1", socksPort))) return true
        while (!sock.finishConnect()) {
            if (System.currentTimeMillis() > deadline) return false
            delay(SOCKS_POLL_MS)
        }
        return true
    }

    /**
     * 按当前路由快照选定出口插件 (设计 §6.1 / §9.1)。
     *
     * @return 附加出口的插件; **null = 走主出口** (功能关闭 / 未命中 / 出口不存在 / 出口未就绪)
     *
     * 纪律:
     * - 功能关闭 (`enabled=false`) 时**立刻返回 null**, 不读 uid、不查域名 —— 关闭态零行为变化;
     * - uid 有界等待 50ms; 超时/无归属只是"应用规则不参与匹配", 继续匹配域名/IP, 绝不回退直连;
     * - 出口未就绪 (`Starting`/`Degraded`/`Failed`) 视为不可用 → 回主出口 (P2 的故障回退基线;
     *   `failoverEnabled=false` 时的 RST 语义留待 P2-3 重试/健康接线一并实现)。
     */
    private suspend fun selectExit(conn: TcpConnection): ExitChoice {
        val routing = routingSnapshotSource?.current()
        if (routing == null || !routing.enabled || routing.table.isEmpty) return ExitChoice.Primary

        // 没有生效的 app 规则就不等 uid: 50ms 只该付给"能命中应用规则"的连接
        val uid =
            if (routing.table.hasAppRule) {
                appRuleWaits.incrementAndGet()
                val waitStartedAt = System.currentTimeMillis()
                val resolved = conn.uidRequest?.await(UidRequest.UID_WAIT_TIMEOUT_MS) ?: AppUidResolver.NO_UID
                if (resolved >= 0) {
                    appRuleUids.incrementAndGet()
                } else if (System.currentTimeMillis() - waitStartedAt >= UidRequest.UID_WAIT_TIMEOUT_MS - 1) {
                    uidTimeoutTotal.incrementAndGet()
                } else {
                    uidMissTotal.incrementAndGet()
                }
                resolved
            } else {
                AppUidResolver.NO_UID
            }
        if (uid >= 0) conn.appUid = uid
        val pkg = if (uid >= 0) appIdentity?.packageOf(uid) else null
        val ip = conn.dstIp
        val target =
            RouteTarget(
                uid = uid,
                pkg = pkg,
                domain = dnsInterceptor?.lookupDomain(ip.hostAddress ?: ""),
                ip = ip,
                port = conn.dstPort,
            )
        val exitId = routing.table.select(target) ?: return ExitChoice.Primary
        if (exitId == ExitId.DEFAULT) return ExitChoice.Primary

        val active = tunnelManager.exit(exitId)
        val atCap = active != null && active.plugin.activeConnections >= EXIT_CONN_SOFT_CAP
        val unusable = active == null || active.health != ExitHealth.Ready || !active.plugin.isHealthy
        if (atCap || unusable) {
            // 软上限**不是失败** (永远回主出口, 与 failover 开关无关);
            // 真不可用才看设置: 开 → 回主出口, 关 → 直接断开让客户端重试 (设计 §9.5)。
            if (atCap) {
                exitSoftCapTotal.incrementAndGet()
            } else {
                exitFailoverTotal.incrementAndGet()
            }
            return if (atCap || routing.failoverEnabled) ExitChoice.Primary else ExitChoice.Reject
        }
        conn.exitId = exitId
        tunnelManager.noteConnection(exitId)
        return ExitChoice.Selected(active.plugin)
    }

    /**
     * 建连前快速失败重试 (设计 §9.5), 八个条件缺一不可。
     *
     * 只在这种情况下重试: 选中的**非 default** 出口在"本地代理不可达 / SOCKS 协商 / 认证"阶段
     * 就失败, 且 SYN-ACK 未写出、没有任何上行被转出、3s 内、尚未重试过、default 可用。
     *
     * @return true = 已经重试并把后续收尾做完 (调用方不要再 close)
     */
    private suspend fun retryOnPrimaryIfAllowed(
        conn: TcpConnection,
        attemptStartedAt: Long,
    ): Boolean {
        if (!canRetryOnPrimary(conn, attemptStartedAt)) return false
        val elapsed = System.currentTimeMillis() - attemptStartedAt
        val primary = tunnelManager.exit(ExitId.DEFAULT)
        val primaryPlugin = primary?.plugin ?: tunnelManager.getActiveOrFallback() ?: return false
        if (primary?.health == ExitHealth.Failed || !primaryPlugin.isHealthy) return false

        // 先摘掉失败出口上已注册的回程回调: 端口会被下一次连接复用, 留着就是把回程写进死连接
        releaseHandshakeResources(conn)
        val failedExit = conn.exitId
        tunnelManager.noteHandshakeFailure(failedExit, "握手 ${elapsed}ms 即失败 (回退 default)")
        conn.exitRetried = true
        conn.exitId = ExitId.DEFAULT
        exitRetryTotal.incrementAndGet()
        VpnController.appLogThrottled(
            "出口快速失败重试 · ${target(conn)} — $failedExit → default (${elapsed}ms 即失败)",
            level = LogLevel.INFO,
            throttleKey = "出口快速失败重试",
        )
        val retryOutcome = forwardThroughLocalSocks(conn, primaryPlugin, primaryPlugin.localSocksPort)
        if (retryOutcome != ForwardOutcome.ESTABLISHED) closeTcpConnection(conn.key, conn)
        return true
    }

    /**
     * §9.5 的"能不能重试"判据 (纯条件, 不含动作)。
     *
     * 八个条件里最容易漏的两条:
     * - `failoverEnabled=false` → **不重试** (用户明确要求不自动换出口);
     * - `exitId == DEFAULT` → 没有"下一个"可退。
     */
    private fun canRetryOnPrimary(
        conn: TcpConnection,
        attemptStartedAt: Long,
    ): Boolean {
        if (conn.exitRetried || conn.exitId == ExitId.DEFAULT) return false
        val routing = routingSnapshotSource?.current()
        if (routing == null || !routing.enabled || !routing.failoverEnabled) return false
        if (conn.synAckWritten || conn.state == TcpConnection.TcpState.Closed) return false
        if (conn.forwardedBytes > 0) return false
        return System.currentTimeMillis() - attemptStartedAt <= RETRY_MAX_ELAPSED_MS
    }

    /** 释放握手期在某个出口上注册的回调/端口 (重试前必须做, 否则旧回调写进同一个 conn)。 */
    private fun releaseHandshakeResources(conn: TcpConnection) {
        val port = conn.socksLocalPort
        val plugin = conn.tunnelPlugin
        if (plugin != null && port > 0) {
            runCatching { plugin.removeTunCallback(port) }
            runCatching { plugin.removeTargetEofCallback(port) }
        }
        conn.tunnelPlugin = null
        conn.socksLocalPort = 0
    }

    /** 出口选择结果 (三态: 明确出口 / 回主出口 / 按设置拒绝)。 */
    private sealed interface ExitChoice {
        data class Selected(
            val plugin: TunnelPlugin,
        ) : ExitChoice

        /** 回主出口 (功能关闭 / 未命中 / 出口不可用且允许 failover)。 */
        data object Primary : ExitChoice

        /** `failoverEnabled=false` 且命中的出口不可用 → 直接断开。 */
        data object Reject : ExitChoice
    }

    /**
     * 通过本地 SOCKS5 代理转发 (保持原有 SOCKS5 握手流程)
     */
    @Suppress("ReturnCount", "LongMethod") // 每条错误路径 fail-fast 早退; 握手→认证→CONNECT 单链路, 拆分需传递全部局部上下文
    private suspend fun forwardThroughLocalSocks(
        conn: TcpConnection,
        plugin: TunnelPlugin,
        socksPort: Int,
    ): ForwardOutcome {
        // 分阶段健康: 进入隧道转发路径计数 (成功 = 本地 SOCKS 握手/认证通过, 见下方)。
        // 刻意**不**用 CONNECT 应答判定: 那一步等的是远端目标, 被墙/NXDOMAIN 会把
        // "目标不可达"误报成"数据转发故障" (真机连北京节点访问 Google 即触发)。
        StageCounters.onForwardAttempt()
        val connKey = conn.key
        val sock = SocketChannel.open()
        // 与 ADVERTISED_WSCALE_SHIFT 配套: 512KB 窗口灌进来时, 不能因为 loopback
        // 发送缓冲太小就在 write()==0 处成片丢段 (丢段 = 客户端重传, 本栈无乱序缓存)。
        // TCP_NODELAY 顺手关掉 Nagle: loopback 上小段 (SOCKS 握手 / 短 ACK) 不再凑包。
        // 设置失败不影响功能 (回退内核默认值)。
        runCatching {
            sock.socket().sendBufferSize = LOOPBACK_SOCKET_BUFFER_BYTES
            sock.socket().tcpNoDelay = true
        }
        // 握手期非阻塞: readFully/writeFully 靠各阶段自己的 deadline 兜底 (见其 KDoc)。
        // 握手完成后 forwardToSocks/回程中继同样依赖非阻塞 write 的 write()==0 背压语义。
        sock.configureBlocking(false)
        // 连接被拒 (端口已关/监听未起) 会抛 ConnectException 而不是返回 false —— 必须在这里
        // 收敛成"出口不可用", 否则它会冒到 forwardSynToTunnel 的通用 catch, 既打错日志
        // (`隧道转发失败`) 也让 §9.5 的快速重试失去判据。
        val connected =
            try {
                awaitLoopbackConnect(sock, socksPort, System.currentTimeMillis() + SOCKS_LOCAL_TIMEOUT_MS)
            } catch (e: IOException) {
                Log.w(TAG, "loopback connect failed for socks port $socksPort: ${e.message}")
                false
            }
        if (!connected) {
            VpnController.appLogThrottled(
                "本地代理无响应 · 连接本地 SOCKS 端口超时 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理无响应",
            )
            sock.close()
            return ForwardOutcome.EXIT_UNAVAILABLE
        }

        // SYN-ACK **必须等到通道就绪后再发** (1.0.6 的行为, 后被 early-SYN-ACK 改错):
        // 提前发会让客户端立刻发首批数据, 而此时 socksChannel 还没建立,
        // forwardToSocks 的"通道未就绪"检查会把它们全部丢弃 + 不 ACK, 客户端重传到超时放弃 ——
        // 表现为"Play 点安装无反应"且隧道日志一切正常。通道就绪前客户端只会重传 SYN, 不发应用数据。
        // 服务端 banner 不受影响: tunCallback 已提前注册, 且 Socks5ProxyServer 会把 CONNECT 前预读到的
        // banner 存入 pendingConnectData, 握手成功后随首批数据一起下发。
        val handshakeStartedAt = System.currentTimeMillis()

        // 回向直通: 远端数据经插件回调直接写 TUN, 跳过本地 SOCKS socket 往返。
        // 注册必须在 CONNECT 请求前完成——Socks5ProxyServer 收到 CONNECT 后才启动
        // relay 协程, 因此此时注册可保证协程查询 callback 时必然命中。
        val localPort = (sock.socket().localSocketAddress as? InetSocketAddress)?.port ?: 0
        conn.socksLocalPort = localPort
        var directRelay = false
        if (localPort > 0) {
            try {
                plugin.registerTunCallback(localPort) { data, offset, length ->
                    writeTcpPayloadToTun(conn, data, offset, length)
                }
                // 远端结束 → 按归因决定关闭包: 只有"远端 clean EOF"发 FIN+ACK;
                // 会话掉线 / 本栈主动关闭都发 RST (会话掉线还会单独计数, 不再伪装成远端收尾)。
                // 两条都必须接到: 主路径 directRelay=true 时不跑 startRelayFromSocks,
                // 少了这根线远端 EOF 无处上报, 对端正常收尾却收到 RST、或挂到 300s 陈旧清理。
                plugin.registerTargetEofCallback(localPort) { eof ->
                    when (eof) {
                        TargetEof.REMOTE_CLEAN -> closeTcpConnection(connKey, conn, graceful = true)
                        TargetEof.SESSION_LOST -> {
                            sessionLostCloses.incrementAndGet()
                            closeTcpConnection(
                                connKey,
                                conn,
                                graceful = false,
                                reason = SESSION_LOST_REASON,
                            )
                        }
                        TargetEof.LOCAL_ABORT -> closeTcpConnection(connKey, conn, graceful = false)
                    }
                }
                conn.tunnelPlugin = plugin
                directRelay = true
            } catch (e: Exception) {
                Log.w(TAG, "registerTunCallback failed for conn ${conn.id}, falling back to socket relay")
                VpnController.appLogThrottled(
                    "回程回调注册失败 · 降级为 socket 中继 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                    level = LogLevel.WARNING,
                    throttleKey = "回程回调注册失败",
                )
            }
        }

        // SOCKS5 握手: 仅提供用户名/密码认证 (RFC 1929, 0x02); 服务端 fail-closed, 无凭据必失败
        val creds = plugin.socksAuth
        if (creds == null) {
            Log.e(TAG, "SOCKS5 auth credentials missing, refusing connection to ${conn.dstIp}:${conn.dstPort}")
            VpnController.appLogThrottled(
                "本地代理配置错误 · SOCKS 认证凭据缺失 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理配置错误",
            )
            sock.close()
            return ForwardOutcome.FAILED
        }
        // 握手 + 认证合成一步: 方法协商 (RFC 1928) 与用户名/密码 (RFC 1929) 失败都是
        // "本地代理不可用", 拆出去让 forwardThroughLocalSocks 回到可读的长度。
        if (!socksNegotiate(sock, creds, conn, deadline = System.currentTimeMillis() + SOCKS_LOCAL_TIMEOUT_MS)) {
            sock.close()
            return ForwardOutcome.EXIT_UNAVAILABLE
        }
        // 本地转发腿可用 (代理应答 + 认证通过) 即计成功。CONNECT 之后的结果取决于远端
        // 目标 (sshd 解析/被墙/拒绝), 由端到端探测归因, 不能算作 FORWARD 段故障。
        StageCounters.onForwardEstablished()

        // SOCKS5 CONNECT 请求
        val dstHost = conn.dstIp.hostAddress
        val domain = dstHost?.let { dnsInterceptor?.lookupDomain(it) }
        if (domain == null && dstHost != null && VpnController.isFakeIp(conn.dstIp)) {
            // fake IP 无映射: 本地 SOCKS 会秒拒 (Socks5ProxyServer 诊断日志同步可见), 客户端重查 DNS 后恢复
            Log.w(
                TAG,
                "fake IP has no domain mapping, CONNECT falls back to raw IP " +
                    "conn=${conn.id} dst=$dstHost:${conn.dstPort}",
            )
        }
        val connectReq = buildSocks5ConnectRequest(conn.dstIp, conn.dstPort, domain)
        if (!writeSocksFully(sock, connectReq, System.currentTimeMillis() + SOCKS_LOCAL_TIMEOUT_MS)) {
            Log.e(TAG, "SOCKS5 CONNECT write failed for conn=${conn.id}")
            VpnController.appLogThrottled(
                "本地代理无响应 · SOCKS CONNECT 写入失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理无响应",
            )
            sock.close()
            return ForwardOutcome.FAILED
        }

        // 服务端 CONNECT 响应为定长 (VER REP RSV ATYP BND.ADDR BND.PORT)，IPv4/错误均为 10 字节；
        // 只处理前 10 字节，跳过按 atyp 计算的剩余段(仅移动 position，不再 .get())。用 allocate(10)
        // 配合 readFully 既避免分片 BufferUnderflow，又不会像原 allocate(32) 那样死等不满。
        val connectResp = ByteBuffer.allocate(10)
        // 这一步等的是 **SSH direct-tcpip 通道建立** (Socks5ProxyServer.connectToTarget 同步等),
        // 耗时天然以秒计, 用独立的 15s 预算而不是复用协商阶段的 2s/5s。
        val connectSentAt = System.currentTimeMillis()
        if (!readSocksFully(sock, connectResp, connectSentAt + SOCKS_CONNECT_REPLY_TIMEOUT_MS)) {
            val waitedMs = System.currentTimeMillis() - connectSentAt
            Log.e(TAG, "SOCKS5 CONNECT read failed (partial/EOF) after ${waitedMs}ms")
            VpnController.appLogThrottled(
                "SSH 通道建立超时 · ${target(conn)} — 等 CONNECT 应答 ${waitedMs}ms 无响应 " +
                    "(预算 ${SOCKS_CONNECT_REPLY_TIMEOUT_MS}ms; SSH 池饱和/远端握手慢)",
                level = LogLevel.WARNING,
                throttleKey = "SSH 通道建立超时",
            )
            sock.close()
            return ForwardOutcome.FAILED
        }
        connectResp.flip()
        val repVer2 = connectResp.get().toInt() and 0xFF
        val rep = connectResp.get().toInt() and 0xFF
        connectResp.get() // RSV
        val atyp = connectResp.get().toInt() and 0xFF
        if (repVer2 != 0x05 || rep != 0x00) {
            Log.e(TAG, "SOCKS5 CONNECT failed: rep=$rep")
            // 应用内可见: rep=3 是"假 IP 映射失效"的经典现场 (下载卡 0%), 节流防 Play 重试刷屏
            val detail =
                when (rep) {
                    0x03 -> "目标映射失效(0x03), DNS 映射可能已被 LRU 回收"
                    0x05 -> "rep=5 (远端拒绝该目标 — 域名在远端可能不存在, 或目标不可达)"
                    else -> "rep=$rep"
                }
            VpnController.appLogThrottled(
                "SOCKS 连接被拒 · ${target(conn)} — $detail",
                SOCKS_FAIL_LOG_THROTTLE_MS,
                level = LogLevel.WARNING,
                throttleKey = "SOCKS 连接被拒",
            )
            sock.close()
            return ForwardOutcome.FAILED
        }

        // 跳过 BND.ADDR + BND.PORT
        when (atyp) {
            0x01 -> connectResp.position(connectResp.position() + 4 + 2)
            0x04 -> connectResp.position(connectResp.position() + 16 + 2)
            0x03 -> {
                val domainLen = connectResp.get().toInt() and 0xFF
                connectResp.position(connectResp.position() + domainLen + 2)
            }
        }

        // 置 Established + acquire 假 IP 走唯一入口 [markEstablished] (内含与 closeTcpConnection
        // 同锁的 Closed 复查 + 就地关通道): 握手期间客户端 RST 时这里直接返回, 不会出现
        // "已移除的连接继续跑 relay"或"计数只增不减 → 假 IP 池打满 → 后续 CONNECT 全 0x03"。
        if (!markEstablished(conn, sock)) return ForwardOutcome.FAILED
        // 握手耗时告警: SYN-ACK 是等到这里才发的, 客户端全程在 SYN_SENT 里干等。
        // 分页一次开 6-10 条连接时, 建连耗时直接叠加成"点安装无反应"。
        val handshakeMs = System.currentTimeMillis() - handshakeStartedAt
        handshakeCount.incrementAndGet()
        if (handshakeMs >= SLOW_HANDSHAKE_WARN_MS) {
            slowHandshakeCount.incrementAndGet()
            reportSlowHandshakeRate(conn)
            VpnController.appLogThrottled(
                "SOCKS 建连偏慢 · ${target(conn)} — ${handshakeMs}ms " +
                    "(SYN-ACK 延迟发送, 客户端在 SYN_SENT 等待; SSH 池饱和/远端握手慢)",
                level = LogLevel.WARNING,
                throttleKey = "SOCKS 建连偏慢",
            )
        }
        // 通道就绪 = 现在才能安全发 SYN-ACK (客户端此前只重传 SYN, 不会发应用数据)
        val synAckPacket = buildSynAckPacket(conn)
        // F3: 写失败 (TUN 队列满) 时 synAckWritten 保持 false —— 缓存的回程继续排队,
        // 由 SYN 重传补发并排空 (见 packetLoop 的 SYN 重传分支)。写失败绝不能 flush。
        if (synAckPacket != null && writeSynAck(conn, synAckPacket)) {
            // 握手期间缓存的回程数据 (banner/早到响应) 现在按序下发
            flushPendingReturn(conn)
        }
        // 握手期间缓存的上行数据 (客户端提前发来的请求) 现在送出并补 ACK
        flushPendingUpstream(conn)
        VpnController.appLogThrottled(
            "隧道通道就绪 · ${target(conn)} — " +
                "SSH+SOCKS 建连耗时 ${System.currentTimeMillis() - handshakeStartedAt}ms",
            level = LogLevel.INFO,
        )
        try {
            // 握手完成后切非阻塞: 转发失败时丢弃段 + 不回 ACK, 由浏览器 TCP 重传兜底,
            // 避免慢连接阻塞 packetLoop 全局数据通路
            sock.configureBlocking(false)
        } catch (e: ClosedChannelException) {
            // 这一支是**常态竞态**: 握手刚完成、客户端就 RST/FIN 了, socket 已被关闭 →
            // `SocketChannel.configureBlocking` 的 `ensureOpen()` 抛 `ClosedChannelException`
            // (它的 message 是 **null**, 曾经直接打成 "SOCKS 非阻塞切换失败 · host — null")。
            // 不是故障: 曾在"故障归因"里和真故障并列占地 (真机会话 1 里 4 类故障之一就是它)。
            // socket 已关闭时留在阻塞模式无害 —— 后续读写立刻抛 ClosedChannelException。
            Log.d(TAG, "configureBlocking(false) skipped for conn ${conn.id}: socket already closed")
            VpnController.appLogThrottled(
                "SOCKS 非阻塞切换跳过 · ${target(conn)} — socket 已关闭 (客户端提前断开)",
                level = LogLevel.DEBUG,
                throttleKey = "SOCKS 非阻塞切换失败",
            )
        } catch (e: IOException) {
            // 其它成因要保留 WARNING: 失败的 socket 会**留在阻塞模式**, 转发写会阻塞 packetLoop。
            Log.w(TAG, "configureBlocking(false) failed for conn ${conn.id}", e)
            VpnController.appLogThrottled(
                "SOCKS 非阻塞切换失败 · ${target(conn)} — ${e.message ?: e::class.simpleName}",
                level = LogLevel.WARNING,
                throttleKey = "SOCKS 非阻塞切换失败",
            )
        }

        if (!directRelay) {
            startRelayFromSocks(conn, connKey)
        }
        if (IS_DEBUG) Log.d(TAG, "TCP established via SOCKS5 to ${conn.dstIp}:${conn.dstPort}")
        return ForwardOutcome.ESTABLISHED
    }

    /** SOCKS 建连结果: 区分"出口不可用 (可重试)" 与"目标/其它失败 (不重试)" (设计 §9.5)。 */
    private enum class ForwardOutcome {
        ESTABLISHED,

        /** 本地 SOCKS 不可用 / 协商 / 认证失败 —— 出口侧问题, SYN-ACK 未发时可换 default 重试一次。 */
        EXIT_UNAVAILABLE,

        /** CONNECT 阶段失败或其它错误 —— **不重试** (用 rep 判"出口坏了"会让 NXDOMAIN 也换出口)。 */
        FAILED,
    }

    /**
     * 构建 SOCKS5 CONNECT 请求
     */
    private fun buildSocks5ConnectRequest(
        dstIp: java.net.InetAddress,
        dstPort: Int,
        domain: String?,
    ): ByteArray {
        val buf: ByteArray
        if (domain != null) {
            val domainBytes = domain.toByteArray(Charsets.US_ASCII)
            buf =
                ByteBuffer
                    .allocate(4 + 1 + domainBytes.size + 2)
                    .apply {
                        put(0x05) // VER
                        put(0x01) // CMD: CONNECT
                        put(0x00) // RSV
                        put(0x03) // ATYP: Domain
                        put(domainBytes.size.toByte())
                        put(domainBytes)
                        putShort(dstPort.toShort())
                    }.array()
        } else {
            val ipBytes = dstIp.address
            val atyp = if (ipBytes.size == 4) 0x01 else 0x04
            buf =
                ByteBuffer
                    .allocate(4 + ipBytes.size + 2)
                    .apply {
                        put(0x05) // VER
                        put(0x01) // CMD: CONNECT
                        put(0x00) // RSV
                        put(atyp.toByte())
                        put(ipBytes)
                        putShort(dstPort.toShort())
                    }.array()
        }
        return buf
    }

    /**
     * 将隧道/代理读到的数据按 MTU 安全切片后逐个构造 TCP 段写回 TUN。
     * 支持 (payload, offset, length) 零拷贝视图: 切片不复制, 由 buildTcpResponsePacket
     * 直接 put(payload, offset, length), 每段仅 1 次拷贝进包 buffer。
     *
     * 每段发送前经 [awaitFlowCapacity] 按客户端通告窗口限流 (RFC 793 流控):
     * 窗口耗尽则阻塞本回程线程 (SSH 背压随之传导到远端发送方), 防止超窗注入被
     * 本机内核丢弃后无法重造 —— 本假 TCP 栈没有重传, 丢一包 = 连接永久卡死。
     * 每段上限 = 会话 MTU - IP/TCP 头 (默认 IPv4 1460 / IPv6 1440), 避免超 MTU 注入。
     */
    private fun writeTcpPayloadToTun(
        conn: TcpConnection,
        payload: ByteArray,
        offset: Int,
        length: Int,
        fromFlush: Boolean = false,
    ) {
        val sink = tunWriterProvider() ?: return
        val end = offset + length
        // 入队判定必须在 pendingReturnLock 内一次性完成 (SYN-ACK 未真正写进 TUN / 队列非空 /
        // flushing 中, 任一成立都要入队)。旧实现在锁外读 pendingReturn.isNotEmpty():
        // flusher 弹出最后一块后中继会看到"空"而直接写 TUN, 抢在 flusher 手里那块更旧的数据
        // 前面 → 回程乱序。fromFlush = flushPendingReturn 自己取出的块: 必须直写,
        // 否则会被自己重新入队 → 死循环。
        // 判据是 synAckWritten 而非 synAckSeq: 后者在组包时就置位 (重传要复用 ISN),
        // 组包→写 TUN 之间仍有一段窗口, 期间直写会抢到 SYN-ACK 前面。
        val queued =
            if (fromFlush) {
                false
            } else {
                synchronized(conn.pendingReturnLock) {
                    if (!conn.synAckWritten || conn.pendingReturnBytes > 0 || conn.pendingReturnFlushing) {
                        if (conn.pendingReturnBytes < maxPendingReturnBytes()) {
                            conn.pendingReturn.addLast(payload.copyOfRange(offset, end))
                            conn.pendingReturnBytes += length.toLong()
                        } else {
                            // 队列满: 静默丢会让客户端无限重传且各计数器全为 0 —— 必须显式上报
                            droppedReturnQueueBytes.addAndGet(length.toLong())
                            reportReturnQueueOverflow(conn, length)
                        }
                        true
                    } else {
                        false
                    }
                }
            }
        // SYN-ACK 还没真正写进 TUN 时客户端仍在 SYN_SENT, 任何回程数据都会被它静默丢弃,
        // 且 serverSeq 若已推进则该段永久丢失 (TcpCloseBannerTest 的 F8 场景: 服务端 banner
        // 早于 CONNECT 应答)。SOCKS 路径下 relay 在 CONNECT 前就启动了, 所以这里必须缓存。
        if (queued) return
        var pos = offset
        val maxSegment = maxTcpSegment(conn.dstIpBytes.size == 16)
        val batch = ArrayList<ByteArray>(RETURN_BATCH_PACKETS)
        while (pos < end) {
            // 先写掉手里的包再进窗口等待: 这些段的 serverSeq 已推进、客户端却还没收到,
            // 留到等待里就成了"等一个永远不会到来的 ACK"(每秒空转一次重查, 吞吐塌掉)。
            // 这里在 downlinkLock **之外**, 失败可直接关连接 (F4)。
            if (!flushReturnBatch(sink, conn, batch)) {
                closeAfterFailedBatch(conn)
                return
            }
            val capacity = awaitFlowCapacity(conn)
            if (capacity <= 0) {
                // 静默丢弃是重大盲点: 曾导致"代理从 SSH 读到 3.4MB、TUN 只收到 0.4MB"
                // 而日志无任何异常 (客户端零窗口/连接关闭时回程数据整段消失)。
                droppedDownstreamBytes.addAndGet((end - pos).toLong())
                reportDownstreamDrop(conn, end - pos)
                return
            }
            // 用本次拿到的窗口额度连续组包, 把 N 次"入队 + park/unpark"合成一次批量交接
            // (逐段交接实测只有 ~325k pps, 组包本身 4.2M pps —— 交接是单核瓶颈)。
            var budget = capacity
            // seq 分配 + TUN 写与关闭包共用 downlinkLock: 否则 FIN/RST 可能抢在
            // 已分配更早序号的数据段前面写出 (客户端先看到 FIN 再收到数据)。
            val batchOk =
                synchronized(conn.downlinkLock) {
                    while (budget > 0 && batch.size < RETURN_BATCH_PACKETS) {
                        if (pos >= end || conn.state == TcpConnection.TcpState.Closed) break
                        val chunkLen = minOf(maxSegment, end - pos, budget)
                        val segmentStart = pos
                        val responsePacket = buildTcpResponsePacket(conn, payload, segmentStart, chunkLen)
                        pos += chunkLen
                        budget -= chunkLen
                        if (responsePacket != null) {
                            // 组包时 serverSeq 已推进; 写失败时由 flushReturnBatch 回退记账
                            batch.add(responsePacket)
                            conn.downstreamBytes += chunkLen.toLong()
                        } else {
                            droppedDownstreamBytes.addAndGet(chunkLen.toLong())
                            reportDownstreamDrop(conn, chunkLen)
                        }
                    }
                    // 必须在锁内交接: 关闭包不能插在"已分配序号"和"写 TUN"之间
                    flushReturnBatch(sink, conn, batch)
                }
            // 锁外关连接 (R6): closeTcpConnection 自己会取 downlinkLock 写关闭包,
            // 持锁调用会把"等 TUN 写队列"的阻塞时间也算进锁内。
            if (!batchOk) {
                closeAfterFailedBatch(conn)
                return
            }
        }
        val tailOk = synchronized(conn.downlinkLock) { flushReturnBatch(sink, conn, batch) }
        if (!tailOk) closeAfterFailedBatch(conn)
    }

    /**
     * 回程批量写失败后的收尾 (F4)。必须在**不持有** [TcpConnection.downlinkLock] 时调用。
     *
     * 为什么必须关连接而不是只回退计数: 组包时 `serverSeq` 已经推进, 而本栈没有重传 ——
     * 失败这段及其后的段在客户端看来都是"乱序/重复", 下行永久停在 0, 只能挂到 300s 陈旧清理。
     * 关连接 (RST) 让客户端立刻重连, 比静默等 5 分钟好得多。
     */
    private fun closeAfterFailedBatch(conn: TcpConnection) {
        closeTcpConnection(conn.key, conn, notifyBrowser = true)
    }

    /**
     * 批量交接回程包。连接已关闭时直接丢弃 —— 关闭包可能已由 [closeTcpConnection] 先入队,
     * 再补写数据会变成"FIN/RST 之后还有数据段"(客户端按非法序号丢弃)。
     *
     * @return true = 已写出 (或批次为空); false = 写失败/连接已关 —— 调用方必须关连接 (F4)
     */
    private fun flushReturnBatch(
        sink: TunSink,
        conn: TcpConnection,
        batch: MutableList<ByteArray>,
    ): Boolean {
        if (batch.isEmpty()) return true
        val bytes = batch.sumOf { it.size }
        val ok = conn.state != TcpConnection.TcpState.Closed && sink.writeBlockingBatch(batch)
        if (!ok && bytes > 0) {
            // 组包时已计 downstreamBytes; 失败/关闭必须回退, 否则"下行字节"虚高,
            // 还会把真实的零回程上报抑制掉 (reportTunnelBlackHole 只看 downstreamBytes > 0)。
            synchronized(conn) { conn.downstreamBytes -= bytes.toLong() }
            droppedDownstreamBytes.addAndGet(bytes.toLong())
            reportDownstreamDrop(conn, bytes)
        }
        batch.clear()
        return ok
    }

    /** 回程排队溢出上报: pendingReturn 满 → 该段既没进队列也没写 TUN, 客户端会一直重传。 */
    private fun reportReturnQueueOverflow(
        conn: TcpConnection,
        dropped: Int,
    ) {
        conn.droppedDownstreamBytes += dropped.toLong()
        Log.w(TAG, "pendingReturn overflow conn=${conn.id} dropped=${dropped}B")
        VpnController.appLogThrottled(
            "回程缓存溢出丢弃 · ${target(conn)} — ${dropped}B " +
                "(pendingReturn 已满 ${maxPendingReturnBytes()}B, 累计丢弃 " +
                "${droppedReturnQueueBytes.get()}B; 客户端会重传该段, 隧道吞吐受损)",
            level = LogLevel.WARNING,
            throttleKey = "回程缓存溢出丢弃",
        )
    }

    /** 回程丢弃上报: 零窗口/连接关闭/组包失败导致的数据未能送达客户端。 */
    private fun reportDownstreamDrop(
        conn: TcpConnection,
        dropped: Int,
    ) {
        conn.droppedDownstreamBytes += dropped.toLong()
        VpnController.appLogThrottled(
            "回程数据丢弃 · ${target(conn)} — ${dropped}B " +
                "(state=${conn.state}, 累计连接级 ${conn.droppedDownstreamBytes}B, " +
                "全局 ${droppedDownstreamBytes.get()}B)",
            level = LogLevel.WARNING,
            throttleKey = "回程数据丢弃",
        )
    }

    /** 上行缓存入队; 返回 false = 队列满, 调用方需按丢弃处理 (靠客户端重传兜底)。 */
    private fun bufferPendingUpstream(
        conn: TcpConnection,
        buffer: ByteBuffer,
        payloadStart: Int,
        payloadLength: Int,
    ): Boolean =
        synchronized(conn.pendingUpstreamLock) {
            if (conn.pendingUpstreamBytes >= maxPendingUpstreamBytes()) return false
            conn.pendingUpstream.addLast(buffer.array().copyOfRange(payloadStart, payloadStart + payloadLength))
            conn.pendingUpstreamBytes += payloadLength.toLong()
            true
        }

    /**
     * 通道就绪后按序下发缓存的上行数据并补 ACK (P1-8: 队列优先 + **单轮不重试**)。
     *
     * 旧实现在写 0 / IOException 之后把数据放回队首**继续 `while(true)`**: loopback 缓冲满时
     * 写 0 会持续一整轮背压, 同一条连接把 packetLoop/建连协程钉死; 通道坏掉时更是
     * "放回队首 → 再写 → 再抛"的无限循环。现在两条路径都**结束本轮**:
     * - 写不动 → 未写部分留在队首, 由客户端 RTO 重传 (重传包会再走
     *   `forwardToSocks` 的队列优先闸门) 或下一条新数据触发;
     * - 通道坏 → 关连接 (数据已无法交付, 让客户端重连, 而不是留在队列里自旋)。
     *
     * 队列顺序与记账 (forwardedBytes) 都在 [UplinkDrain] 里, 本函数只补 ACK / 日志 / 关闭。
     *
     * @return true = 队列已排空 (此后新数据可以直接写, 不会越过旧数据);
     *   false = 写不动 (未写部分已放回队首) / 另一条路径正在排空 / 通道坏掉 (连接已关闭)。
     */
    internal fun flushPendingUpstream(conn: TcpConnection): Boolean {
        val channel = conn.socksChannel ?: return false
        val result = UplinkDrain.drain(conn) { buf -> channel.write(buf) }
        if (result.written > 0) {
            // 只按**真实写入**的字节补 ACK: 未写部分没有推进 forwardedBytes, 客户端会重传
            sendAckToBrowser(conn)
            val partialNote = if (result.drained) "" else " (部分)"
            VpnController.appLogThrottled(
                "上行缓存已补发 · ${target(conn)} — ${result.written}B$partialNote",
                level = LogLevel.INFO,
                throttleKey = "上行缓存已补发",
            )
        }
        return when {
            result.failed -> {
                val detail = result.error?.let { "${it::class.simpleName}:${it.message}" } ?: "通道已坏"
                Log.w(TAG, "flushPendingUpstream write failed for conn ${conn.id}: $detail")
                VpnController.appLogThrottled(
                    "上行转发失败 · ${target(conn)} — $detail (关闭连接等客户端重连)",
                    level = LogLevel.WARNING,
                    throttleKey = "上行转发失败",
                )
                closeTcpConnection(conn.key, conn)
                false
            }
            // 另一条路径正在排空: 本轮不写、不 ACK。并发排空会打乱字节序 (见 uplinkFlushing)
            result.busy -> false
            result.drained -> true
            else -> {
                // 滞留必须可见: 队列里有数据但通道写不动时, packetLoop 会一直返回 0 (不 ACK),
                // 现场只剩"客户端反复重传 + 下行 0B", 与"远端不回话"完全同形。
                logUpstreamStall(conn)
                false
            }
        }
    }

    /** 上行缓存写不动 (背压) 的可见化: 与「上行背压丢段」同一类现场, 但数据还在队列里。 */
    private fun logUpstreamStall(conn: TcpConnection) {
        VpnController.appLogThrottled(
            "上行缓存滞留 · ${target(conn)} — 队列 ${conn.pendingUpstreamBytes}B 写不动, " +
                "不 ACK, 等客户端重传 (通道背压)",
            level = LogLevel.WARNING,
            throttleKey = "上行缓存滞留",
        )
    }

    /**
     * SYN-ACK 发出后按序下发缓存的回程数据。
     * 必须在 buildSynAckPacket 写 TUN **之后**调用, 保证 "SYN-ACK 先于所有回程数据"。
     */
    private fun flushPendingReturn(conn: TcpConnection) {
        // 单 flusher 约束: 两个并发 flusher 各自从队首取块时, 后取的块可能先写出
        // (本栈无乱序缓存 → 永久错位)。F3 之后 SYN 重传也会触发 flush, 所以入口必须
        // 用 pendingReturnFlushing 抢一次; 抢不到 = 另一个 flusher 正在跑, 它会一直排到队列空。
        synchronized(conn.pendingReturnLock) {
            if (conn.pendingReturnFlushing) return
            if (conn.pendingReturn.isEmpty()) return
            conn.pendingReturnFlushing = true
        }
        while (true) {
            val chunk: ByteArray
            synchronized(conn.pendingReturnLock) {
                val head = conn.pendingReturn.removeFirstOrNull()
                if (head == null) {
                    // 队列空 = 已无更旧的数据待发。此刻才允许中继线程直接写 TUN;
                    // 在锁内清标志, 保证"发完最后一块"严格先于"允许直写"。
                    conn.pendingReturnFlushing = false
                    return
                }
                chunk = head
                conn.pendingReturnBytes -= chunk.size.toLong()
            }
            writeTcpPayloadToTun(conn, chunk, 0, chunk.size, fromFlush = true)
            if (IS_DEBUG) {
                Log.d(TAG, "flushed buffered return data ${chunk.size}B for conn ${conn.id}")
            }
        }
    }

    /**
     * 等待客户端通告窗口内的可用容量, 返回可发送字节数 (>0), 连接关闭返回 0。
     *
     * 锁纪律 (改动前先读, 违反会死锁):
     * - 谓词计算与 wait 必须同持 [TcpConnection.flowLock], 否则 notify 与等待竞态漏唤醒;
     * - 1s 超时重查是漏通知兜底, 不可移除;
     * - TUN 写入 ([writeTcpPayloadToTun] 的 sink 调用) 严禁在锁内: 回程数据走
     *   `TunSink.writeBlocking` (单写者队列满时会阻塞), 而 packetLoop 发窗口更新 ACK 前要抢
     *   flowLock —— 持 flowLock 写 TUN 会与 packetLoop 形成锁序死锁 (TUN 满 → packetLoop 卡 → 更满)。
     */
    @Suppress("ReturnCount") // closed/interrupted 各自早退, 合并单出口反而绕
    private fun awaitFlowCapacity(conn: TcpConnection): Int {
        synchronized(conn.flowLock) {
            if (conn.state == TcpConnection.TcpState.Closed) return 0
            var available = flowAvailable(conn)
            var logged = false
            while (available <= 0 && conn.state != TcpConnection.TcpState.Closed) {
                if (!logged) {
                    logged = true
                    // 常开: 窗口耗尽是大流量故障的第一现场, 0% 下载问题靠这条定位
                    Log.w(
                        TAG,
                        "flow window exhausted conn=${conn.id} " +
                            "win=${conn.clientWindowRaw}<<${conn.clientWscaleOffered ?: 0} " +
                            "inflight=${conn.serverSeq - conn.clientAck} " +
                            "ack=${conn.clientAck} seq=${conn.serverSeq}",
                    )
                    VpnController.appLogThrottled(
                        "回程窗口耗尽 · ${conn.dstIp.hostAddress}:${conn.dstPort} — " +
                            "对端窗口 ${conn.clientWindowRaw}<<${conn.clientWscaleOffered ?: 0}," +
                            " 在途 ${conn.serverSeq - conn.clientAck}B (大流量下载停滞现场)",
                        level = LogLevel.WARNING,
                        throttleKey = "回程窗口耗尽",
                    )
                }
                val waitStartNs = System.nanoTime()
                flowWaiters.incrementAndGet()
                try {
                    conn.flowLock.wait(FLOW_WAIT_TIMEOUT_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return 0
                } finally {
                    flowWaiters.decrementAndGet()
                }
                // 闸门阻塞时长累计: 持续增长 = 客户端 ACK 停止回补, 回程整体停摆
                // (与"上行背压丢段"互为因果, 两者一起出现在快照即隧道死锁)。
                // 记**真实**等待时长: 每个到达的 ACK 都会 notifyAll 提前唤醒, 无条件加
                // FLOW_WAIT_TIMEOUT_MS 会把几十毫秒记成 1s, 快照里的这个指标会虚高 ~20×。
                flowBlockedMillis.addAndGet((System.nanoTime() - waitStartNs) / NANOS_PER_MILLI)
                available = flowAvailable(conn)
            }
            // 窗口更新与 closeTcpConnection 几乎同时发生时, 上面的循环会以
            // "state==Closed 但 available>0" 退出 —— 对已关连接返回正容量会让调用方
            // 继续组包写 TUN 并推进 serverSeq (KDoc 承诺连接关闭返回 0)。
            return if (conn.state == TcpConnection.TcpState.Closed) 0 else available
        }
    }

    /**
     * 数据面诊断快照 (周期日志用): 活跃连接数、背压丢段累计、回程闸门累计阻塞时长。
     * 三者共同回答"隧道此刻是否在空转/死锁"。
     */
    fun diagnostics(): String =
        "TCP 连接 ${tcpConnections.size} · 背压丢段 ${droppedByBackpressure.get()}B · " +
            "上行缓存累计 ${upstreamBufferedBytes.get()}B · 回程闸门阻塞 ${flowBlockedMillis.get() / 1000}s · " +
            "闸门等待 ${flowWaiters.get()} · 假 IP 引用 ${fakeIpActiveConns.size} · " +
            "孤儿包 ${droppedOrphanPackets.get()}(${droppedOrphanBytes.get()}B · " +
            "fin ${orphanFinPackets.get()}/rst ${orphanRstPackets.get()}" +
            "/ack ${orphanAckPackets.get()}/data ${orphanDataPackets.get()}) · " +
            "回程丢弃 ${droppedDownstreamBytes.get()}B · 回程缓存溢出 ${droppedReturnQueueBytes.get()}B · " +
            "畸形 TCP ${droppedMalformedTcp.get()} · " +
            "零回程 ${tunnelBlackHoleConns.get()}" +
            "(秒断 ${tunnelBlackHoleImmediate.get()}/迟断 ${tunnelBlackHoleDelayed.get()}) · " +
            "会话断开关闭 ${sessionLostCloses.get()} · " +
            "地址惰性失效 ${IpPacketParser.staleAddressReads()}"

    /**
     * 闸门可用容量 = 客户端通告窗口 (含 scale) - 在途字节 (serverSeq - clientAck, u32 回绕安全)。
     * 尚无 ACK 段 (clientAck=0, 握手未完成/banner 注入窗口) → 不限流, 与旧行为一致 (宁开勿卡)。
     * 在途 > 2^31 视为 ack/seq 状态异常 → 按已全确认处理 (闸门只防丢不防错)。
     * 结果 ≤ 65535<<14 ≈ 1.07GB, Int 安全。
     */
    private fun flowAvailable(conn: TcpConnection): Int {
        if (conn.clientAck == 0L) return Int.MAX_VALUE
        val inFlight = (conn.serverSeq - conn.clientAck) and UINT32_MASK
        val sane = if (inFlight >= MAX_INFLIGHT_SANITY) 0L else inFlight
        val window = conn.clientWindowRaw.toLong() shl (conn.clientWscaleOffered ?: 0)
        return (window - sane).coerceAtLeast(0).toInt()
    }

    /**
     * 从 SOCKS5 代理读取数据并写回 TUN
     */
    private fun startRelayFromSocks(
        conn: TcpConnection,
        connKey: Long,
    ) {
        val socksChannel = conn.socksChannel ?: return

        scope.launch(sshIoDispatcher.dispatcher) {
            val buffer = ByteBuffer.allocateDirect(relayBufferSize())
            var cleanEof = false
            // socksChannel 是非阻塞的: read 返回 0 = 暂无数据, 必须退避。否则空闲连接忙轮询
            // 烧满一核并占死一条 ssh-io 线程 (池饱和后新连接全被 0x05 拒)。
            // 1ms 起步、翻倍至 8ms 上限, 有数据即复位 —— 有流量时零额外延迟, 空闲时 CPU 近 0。
            var idleSleepMs = RELAY_IDLE_SLEEP_MIN_MS
            try {
                @Suppress("LoopWithTooManyJumpStatements") // EOF break + 中断 break 各自语义明确
                while (socksChannel.isOpen && conn.state == TcpConnection.TcpState.Established) {
                    buffer.clear()
                    val read = socksChannel.read(buffer)
                    if (read == -1) {
                        cleanEof = true
                        break
                    }
                    if (read > 0) {
                        idleSleepMs = RELAY_IDLE_SLEEP_MIN_MS
                        buffer.flip()
                        val payload = ByteArray(read)
                        buffer.get(payload)
                        writeTcpPayloadToTun(conn, payload, 0, payload.size)
                    } else {
                        try {
                            Thread.sleep(idleSleepMs)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                        idleSleepMs = (idleSleepMs * 2).coerceAtMost(RELAY_IDLE_SLEEP_MAX_MS)
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "SOCKS5 relay read ended: ${e.message}")
                VpnController.appLogThrottled(
                    "回程中继异常终止 · 本地代理 → 浏览器 (${conn.dstIp.hostAddress}:${conn.dstPort}) — ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "回程中继异常终止",
                )
            } finally {
                closeTcpConnection(connKey, conn, graceful = cleanEof, reason = "远端 EOF")
            }
        }
    }

    /**
     * 本端回包的 ack 号 = 客户端下一个**未被确认**的序号。
     * = ISN +1(占用 SYN) + forwardedBytes(已转发载荷) + clientFinSeen(客户端 FIN 占用的那一个)。
     *
     * 三个组包函数 (数据 / 纯 ACK / 关闭) 必须共用它, 否则会出现"数据包 ack 覆盖了 FIN、
     * 关闭包又退回去"的矛盾确认, 客户端据此重传。见 [TcpConnection.clientFinSeen]。
     */
    private fun browserAckNumber(conn: TcpConnection): Long =
        (conn.browserSeq + 1 + conn.forwardedBytes + if (conn.clientFinSeen) 1L else 0L) and UINT32_MASK

    /**
     * 构建反向 IP/TCP 响应包: src ↔ dst 互换 (支持 IPv4/IPv6)。
     * 每段 1 分配 (ByteBuffer) + 1 拷贝 (payload), 返回的数组即 buffer 本身, 无二次拷贝。
     */
    private fun buildTcpResponsePacket(
        conn: TcpConnection,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLength: Int,
    ): ByteArray? {
        try {
            val srcPort = conn.dstPort
            val dstPort = conn.srcPort
            val srcIp = conn.dstIpBytes
            val dstIp = conn.srcIpBytes
            val isIPv6 = srcIp.size == 16

            val seqNum = conn.serverSeq
            val ackNum = browserAckNumber(conn)

            conn.serverSeq = (seqNum + payloadLength) and UINT32_MASK

            val tcpHeaderLen = 20
            val ipHeaderLen = if (isIPv6) 40 else 20
            val totalLen = ipHeaderLen + tcpHeaderLen + payloadLength

            val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

            PacketWriter.writeIpHeader(
                packet,
                srcIp,
                dstIp,
                totalLen,
                l4Len = tcpHeaderLen + payloadLength,
                protocol = 6,
                ipv4Flags = 0,
            )
            PacketWriter.writeTcpHeader(
                packet,
                srcPort,
                dstPort,
                seqNum,
                ackNum,
                flagsWord = 0x5018,
                window = ADVERTISED_WINDOW,
            )

            packet.put(payload, payloadOffset, payloadLength)

            if (!isIPv6) {
                PacketWriter.writeIpv4HeaderChecksum(packet, ipHeaderLen)
            }
            PacketWriter.writeTcpChecksum(packet, ipHeaderLen, payloadLength + tcpHeaderLen, srcIp, dstIp)

            if (!isIPv6) {
                if (IS_DEBUG) Log.d(TAG, "TCP resp (${totalLen}B) conn=${conn.id}")
            }

            return packet.array()
        } catch (e: Exception) {
            Log.e(
                TAG,
                "buildTcpResponsePacket failed: ${e::class.simpleName}: conn.srcIp.size=${conn.srcIp.address.size} " +
                    "payload.size=$payloadLength",
                e,
            )
            VpnController.appLogThrottled(
                "组包失败 · TCP 回程响应 — ${e::class.simpleName}: ${e.message} (数据被丢弃)",
                level = LogLevel.ERROR,
                throttleKey = "组包失败",
            )
            return null
        }
    }

    /**
     * 构建 SYN-ACK 包 (支持 IPv4/IPv6)
     */
    private fun buildSynAckPacket(conn: TcpConnection): ByteArray? {
        try {
            val srcPort = conn.dstPort
            val dstPort = conn.srcPort
            val srcIp = conn.dstIpBytes
            val dstIp = conn.srcIpBytes
            val isIPv6 = srcIp.size == 16

            val seqNum = conn.serverSeq
            val ackNum = conn.browserSeq + 1

            if (conn.synAckSeq >= 0) {
                // 重传: 复用原 ISN, 绝不再次推进 serverSeq (客户端会丢弃 seq 变化的 SYN-ACK)
                return buildSynAckWithSeq(conn, conn.synAckSeq, ackNum)
            }
            conn.synAckSeq = seqNum
            conn.serverSeq = (seqNum + 1) and UINT32_MASK

            return buildSynAckWithSeq(conn, seqNum, ackNum)
        } catch (e: Exception) {
            Log.e(TAG, "buildSynAckPacket failed: ${e::class.simpleName}: ${e.message}", e)
            VpnController.appLogThrottled(
                "组包失败 · SYN-ACK — ${e::class.simpleName}: ${e.message}",
                level = LogLevel.ERROR,
                throttleKey = "组包失败",
            )
            return null
        }
    }

    /**
     * 组装 SYN-ACK 包 (seq/ack 由调用方给定, 重传时复用原 ISN, 见 [buildSynAckPacket])。
     * TCP 选项: MSS 恒有; Window Scale 仅当客户端 SYN 提供时回显 (RFC 7323 协商)。
     *
     * 回显的 shift 是**本端**的通告窗口缩放 (客户端据此放大我们发给它的 window 字段):
     * 用 [ADVERTISED_WSCALE_SHIFT] 而不是 0 —— 0 时上行发送窗口被 65535 封顶,
     * 单流吞吐 = 64KB / ACK 往返 (本机进程间 ~0.5ms → 约 1Gbps), 是 2.5G 场景的硬瓶颈。
     * 放大后本端并不额外缓存数据: 段仍逐段转给 loopback, 写不进去就不 ACK 让客户端重传
     * (见 forwardToSocks), loopback 缓冲与 [ADVERTISED_WINDOW] 是配套的 —— 见
     * [LOOPBACK_SOCKET_BUFFER_BYTES]。SACK 不回显 (从不发送 SACK 块)。
     */
    private fun buildSynAckWithSeq(
        conn: TcpConnection,
        seqNum: Long,
        ackNum: Long,
    ): ByteArray? {
        try {
            val srcPort = conn.dstPort
            val dstPort = conn.srcPort
            val srcIp = conn.dstIpBytes
            val dstIp = conn.srcIpBytes
            val isIPv6 = srcIp.size == 16
            val wscale = conn.clientWscaleOffered
            val tcpHeaderLen = if (wscale != null) 28 else 24
            val ipHeaderLen = if (isIPv6) 40 else 20
            val totalLen = ipHeaderLen + tcpHeaderLen

            val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

            PacketWriter.writeIpHeader(
                packet,
                srcIp,
                dstIp,
                totalLen,
                l4Len = tcpHeaderLen,
                protocol = 6,
                ipv4Flags = 0,
            )
            // TCP Header: SYN+ACK (dataOffset = tcpHeaderLen/4)
            PacketWriter.writeTcpHeader(
                packet,
                srcPort,
                dstPort,
                seqNum,
                ackNum,
                flagsWord = ((tcpHeaderLen / 4) shl 12) or 0x12,
                window = ADVERTISED_WINDOW,
            )
            // 选项: [MSS] (+ [NOP WScale shift=ADVERTISED_WSCALE_SHIFT] 当客户端提供 WS)
            val mss = maxTcpSegment(isIPv6)
            packet.put(0x02)
            packet.put(0x04)
            packet.putShort(mss.toShort())
            if (wscale != null) {
                packet.put(0x01) // NOP (对齐惯例)
                packet.put(0x03)
                packet.put(0x03)
                packet.put(windowShift().toByte()) // 本端通告窗口的缩放因子 (上行 64KB 封顶的解法)
            }

            if (!isIPv6) {
                PacketWriter.writeIpv4HeaderChecksum(packet, ipHeaderLen)
            }
            PacketWriter.writeTcpChecksum(packet, ipHeaderLen, tcpHeaderLen, srcIp, dstIp)

            if (!isIPv6) {
                if (IS_DEBUG) {
                    val hex = packet.array().copyOfRange(0, totalLen).joinToString("") { "%02x".format(it) }
                    Log.d(TAG, "SYN-ACK packet (${totalLen}B): $hex")
                }
            }

            return packet.array()
        } catch (e: Exception) {
            Log.e(TAG, "buildSynAckWithSeq failed: ${e::class.simpleName}: ${e.message}", e)
            VpnController.appLogThrottled(
                "组包失败 · SYN-ACK — ${e::class.simpleName}: ${e.message}",
                level = LogLevel.ERROR,
                throttleKey = "组包失败",
            )
            return null
        }
    }

    /**
     * 构建纯 ACK 包 (无 payload), 确认浏览器已发送的数据
     */
    private fun buildAckPacket(conn: TcpConnection): ByteArray? {
        try {
            val srcPort = conn.dstPort
            val dstPort = conn.srcPort
            val srcIp = conn.dstIpBytes
            val dstIp = conn.srcIpBytes
            val isIPv6 = srcIp.size == 16

            val seqNum = conn.serverSeq
            val ackNum = browserAckNumber(conn)
            val tcpHeaderLen = 20
            val ipHeaderLen = if (isIPv6) 40 else 20
            val totalLen = ipHeaderLen + tcpHeaderLen

            val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

            PacketWriter.writeIpHeader(
                packet,
                srcIp,
                dstIp,
                totalLen,
                l4Len = tcpHeaderLen,
                protocol = 6,
                ipv4Flags = 0,
            )
            // TCP Header: ACK (无 payload, 不消耗 seq)
            PacketWriter.writeTcpHeader(
                packet,
                srcPort,
                dstPort,
                seqNum,
                ackNum,
                flagsWord = 0x5010,
                window = ADVERTISED_WINDOW,
            )

            if (!isIPv6) {
                PacketWriter.writeIpv4HeaderChecksum(packet, ipHeaderLen)
            }
            PacketWriter.writeTcpChecksum(packet, ipHeaderLen, tcpHeaderLen, srcIp, dstIp)

            if (IS_DEBUG) Log.d(TAG, "ACK packet (${totalLen}B) conn=${conn.id} ack=$ackNum")
            return packet.array()
        } catch (e: Exception) {
            Log.e(TAG, "buildAckPacket failed: ${e::class.simpleName}: ${e.message}", e)
            VpnController.appLogThrottled(
                "组包失败 · ACK — ${e::class.simpleName}: ${e.message}",
                level = LogLevel.ERROR,
                throttleKey = "组包失败",
            )
            return null
        }
    }

    /**
     * 关闭控制包 (RST+ACK / FIN+ACK): seq = 本端未用序号, ack = 浏览器已发全部数据+1,
     * 两者语义与 TCP 一致; 区别仅在标志位 — RST 让对端立刻 abort, FIN 是正常收尾。
     */
    private fun buildClosePacket(
        conn: TcpConnection,
        flagsWord: Int,
    ): ByteArray? {
        try {
            val srcPort = conn.dstPort
            val dstPort = conn.srcPort
            val srcIp = conn.dstIpBytes
            val dstIp = conn.srcIpBytes
            val isIPv6 = srcIp.size == 16

            val seqNum = conn.serverSeq
            val ackNum = browserAckNumber(conn)
            val tcpHeaderLen = 20
            val ipHeaderLen = if (isIPv6) 40 else 20
            val totalLen = ipHeaderLen + tcpHeaderLen

            val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

            PacketWriter.writeIpHeader(
                packet,
                srcIp,
                dstIp,
                totalLen,
                l4Len = tcpHeaderLen,
                protocol = 6,
                ipv4Flags = 0,
            )
            // 关闭包窗口通告 0 (与原实现一致): 对端不会再发数据, 无需开放窗口
            PacketWriter.writeTcpHeader(packet, srcPort, dstPort, seqNum, ackNum, flagsWord, window = 0)

            if (!isIPv6) {
                PacketWriter.writeIpv4HeaderChecksum(packet, ipHeaderLen)
            }
            PacketWriter.writeTcpChecksum(packet, ipHeaderLen, tcpHeaderLen, srcIp, dstIp)

            if (IS_DEBUG) {
                Log.d(
                    TAG,
                    "close packet flags=0x${flagsWord.toString(16)} ${totalLen}B " +
                        "for conn ${conn.id} ${conn.srcIp.hostAddress}:${conn.srcPort}",
                )
            }
            return packet.array()
        } catch (e: Exception) {
            Log.e(TAG, "buildClosePacket failed: ${e::class.simpleName}: ${e.message}", e)
            VpnController.appLogThrottled(
                "组包失败 · 关闭包 — ${e::class.simpleName}: ${e.message}",
                level = LogLevel.ERROR,
                throttleKey = "组包失败",
            )
            return null
        }
    }

    /**
     * 将 TCP 数据转发到 SOCKS5/隧道通道。
     * @return 实际写入字节数 (0 = 未写入, 调用方不推进 forwardedBytes/不 ACK, 浏览器整段重传;
     *   0 < return < payloadLength = 部分写, 只推进已写处)。
     */
    @Suppress("ReturnCount") // 背压/降级路径各自早退, 调用方按返回值分派
    internal fun forwardToSocks(
        conn: TcpConnection,
        buffer: ByteBuffer,
        payloadStart: Int,
        payloadLength: Int,
        payloadSeq: Long,
    ): Int {
        // F7: 没有通道时拒绝
        if (conn.state != TcpConnection.TcpState.Established || conn.socksChannel == null) {
            Log.w(
                TAG,
                "forwardToSocks: conn ${conn.id} not established or no channel (state=${conn.state}), " +
                    "dropping ${payloadLength}B",
            )
            // 缓存而不是丢弃: 丢弃 + 不 ACK 会让客户端按 RTO 无限重传 (实测 1 分钟 5MB 上行 /
            // 147KB 实际送出, 表现为 Play 点下载完全无反应)。队列满才真丢。
            val buffered = bufferPendingUpstream(conn, buffer, payloadStart, payloadLength)
            upstreamBufferedBytes.addAndGet(if (buffered) payloadLength.toLong() else 0L)
            VpnController.appLogThrottled(
                "上行等待通道 · ${target(conn)} — " +
                    "(state=${conn.state}, 队列 ${conn.pendingUpstreamBytes}B) ${payloadLength}B" +
                    if (buffered) " 已缓存" else " 队列满·丢弃等重传",
                windowMs = UPSTREAM_WAIT_LOG_THROTTLE_MS,
                level = LogLevel.INFO,
                throttleKey = "上行等待通道",
            )
            return 0
        }

        val socksChannel = conn.socksChannel ?: return 0
        // **队列优先闸门 (P1-8)**: 建连期间缓存的上行数据必须先送出。`markEstablished` 早于
        // flush 置 Established, packetLoop 的新数据一旦走下面这段直写, 旧队列就被**越过** ——
        // 隧道侧字节序错乱 (本栈没有重排, 也没有隧道级重传), 这条连接从此永久坏掉。
        //
        // 排空失败 (写不动 / 另一条路径正在排空) 时本轮**不写、不 ACK、不推进 forwardedBytes**:
        // 客户端按 RTO 重传这一段, 重传包就是天然的重试触发点, 不需要额外定时器/协程。
        val queuedOrFlushing =
            synchronized(conn.pendingUpstreamLock) {
                conn.pendingUpstreamBytes > 0 || conn.uplinkFlushing
            }
        if (queuedOrFlushing && !flushPendingUpstream(conn)) return 0

        synchronized(conn.uplinkWriteLock) {
            // 排空可能刚刚推进了 forwardedBytes (本轮自己, 或建连协程的并发 flush): 此时手里的包
            // 就是被排空并 ACK 覆盖的那段重传, 再写一遍会在隧道侧产生重复字节。丢给 ACK/重传即可。
            val expectedNow = (conn.browserSeq + 1 + conn.forwardedBytes) and UINT32_MASK
            if (payloadSeq and UINT32_MASK != expectedNow) return 0
            if (conn.state == TcpConnection.TcpState.Closed) return 0

            try {
                buffer.position(payloadStart)
                buffer.limit(payloadStart + payloadLength)
                // 非阻塞写: loopback 缓冲满 (SSH 背压) 时返回已写字节数,
                // 调用方只 ACK 到已写处, 浏览器重传剩余部分 —— packetLoop 不被单连接拖死。
                while (buffer.hasRemaining()) {
                    val written = socksChannel.write(buffer)
                    if (written == 0) {
                        // 关键监控点: 丢段只靠客户端重传, 是"上行暴涨/下载卡死"的唯一早期信号。
                        val dropped = buffer.remaining()
                        val total = droppedByBackpressure.addAndGet(dropped.toLong())
                        VpnController.appLogThrottled(
                            "上行背压丢段 · ${conn.dstIp.hostAddress}:${conn.dstPort} — 本次 ${dropped}B " +
                                "等待客户端重传 (累计 ${total}B)",
                            level = LogLevel.WARNING,
                            throttleKey = "上行背压丢段",
                        )
                        if (IS_DEBUG) {
                            Log.d(
                                TAG,
                                "forwardToSocks: backpressure, wrote ${payloadLength - buffer.remaining()}" +
                                    "/${payloadLength}B for conn ${conn.id}",
                            )
                        }
                        break
                    }
                }
                return payloadLength - buffer.remaining()
            } catch (e: IOException) {
                Log.e(TAG, "forwardToSocks failed", e)
                VpnController.appLogThrottled(
                    "上行转发失败 · ${conn.dstIp.hostAddress}:${conn.dstPort} — ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "上行转发失败",
                )
                stats.addError()
                closeTcpConnection(conn.key, conn)
                return 0
            }
        }
    }

    private fun sendAckToBrowser(conn: TcpConnection) {
        val sink = tunWriterProvider() ?: return
        val ackPacket = buildAckPacket(conn) ?: return
        try {
            // 纯 ACK 走**非阻塞**写入: 队列满时丢弃即可 (客户端会重传, 我们也会再补 ACK),
            // 绝不能为此阻塞 packetLoop —— 那正是旧实现跨连接 head-of-line 的来源。
            sink.write(ackPacket)
        } catch (e: Exception) {
            Log.e(TAG, "sendAckToBrowser failed: ${e::class.simpleName}: ${e.message}", e)
            VpnController.appLogThrottled(
                "回程 ACK 写入 TUN 失败 — ${e::class.simpleName}: ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "回程 ACK 写入 TUN 失败",
            )
        }
    }

    private fun createTcpConnection(
        key: Long,
        parsed: IpPacketParser.ParsedPacket,
        srcPort: Int,
        dstPort: Int,
    ): TcpConnection {
        val id = connectionIdCounter.incrementAndGet()
        // T-A05: 地址在这里**唯一一次**物化 (每连接 2 个 InetAddress, 而不是每包), 因为它要跨帧
        // 长期持有 (bypass 判定 / 假 IP 查表 / 日志)。TcpConnection 内部把字节拷成自有副本。
        val conn = TcpConnection(id, parsed.srcIp, parsed.dstIp, srcPort, dstPort)
        tcpConnections[key] = conn
        // ④ 归属反查的**唯一发起处**: 客户端 socket 此刻必然存在 (SYN 就是它发的) —— 关闭时才查会
        // 因为应用已销毁 socket 而大面积落空 (见 TcpConnection.appUid)。入队即返回, 不阻塞本线程。
        enqueueAppUidLookup(conn)
        return conn
    }

    /**
     * ④ 发起一次归属反查 (每个客户端 socket 一次, 结果缓存在 [TcpConnection.appUid])。
     *
     * 结果通常会早于关闭到达; 但 `存活 0s` 的短连接上关闭可能**先**发生 —— 统计条目在关闭时才创建,
     * 那时读 `conn.appUid` 必然是 [AppUidResolver.NO_UID], 所以在回调里补一次回写 (按同一口径的
     * 统计键)。域名此时仍可反查: 假 IP 归零有 60s 摘除宽限 (`DnsInterceptor.releaseFakeIp`)。
     */
    private fun enqueueAppUidLookup(conn: TcpConnection) {
        val request = appUidResolver.request(conn.srcIpBytes, conn.srcPort, conn.dstIpBytes, conn.dstPort)
        conn.uidRequest = request
        request.onComplete { uid ->
            // 句柄一定会完成 (未命中给 NO_UID): 这里必须挡掉 -1, 绝不能写进统计条目
            if (uid < 0) return@onComplete
            conn.appUid = uid
            // 分类在反查线程上做 (PackageManager 是 binder IPC), 建连路径只读缓存
            conn.appCategory = resource?.classifier?.classify(uid)
            if (conn.state == TcpConnection.TcpState.Closed) {
                domainStats.attachAppUid(statsKey(conn), uid)
            }
        }
    }

    /**
     * 多出口按应用分流的诊断 (快照 `出口 …` 段追加)。
     *
     * `等待` 与 `拿到 uid` 分开计: 两者差距大 = uid 反查跟不上 (50ms 预算不够 / 平台拒绝),
     * 于是"应用规则配了却不生效"; 等待为 0 = 规则里压根没有 `app:` 行。这是该现象唯一的可见判据。
     */
    fun routingDiagnostics(): String =
        "应用分流 等待 ${appRuleWaits.get()} · 拿到 uid ${appRuleUids.get()} · " +
            "${appIdentity?.diagnostics() ?: "应用映射 —"} · " +
            "软上限回退 ${exitSoftCapTotal.get()} · 出口回退 ${exitFailoverTotal.get()} · " +
            "uid 超时 ${uidTimeoutTotal.get()} / 无归属 ${uidMissTotal.get()} · " +
            "快速重试 ${exitRetryTotal.get()}"

    /** 统计键 = 域名 (无映射时 `ip:port` 字面量); 与 [closeTcpConnection] 里那次反查同口径。 */
    private fun statsKey(conn: TcpConnection): String {
        val ip = conn.dstIp.hostAddress ?: "-"
        return dnsInterceptor?.lookupDomain(ip) ?: "$ip:${conn.dstPort}"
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
        // 应用用量统计 (P2): 只做内存累加, 60s 批量落盘 (见 AppUsageStore.flush)。
        resource?.usage?.recordClose(
            uid = uid,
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
                synchronized(conn.downlinkLock) {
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

    // —— 资源档位读点 (P0): 全部在**连接建立时**读一次, 新参数只对新连接生效 --------

    private fun maxPendingReturnBytes(): Int = resource?.limits?.limits?.pendingReturnBytes ?: MAX_PENDING_RETURN_BYTES

    private fun maxPendingUpstreamBytes(): Long =
        (resource?.limits?.limits?.pendingUpstreamBytes ?: MAX_PENDING_UPSTREAM_BYTES.toInt()).toLong()

    private fun windowShift(): Int = resource?.limits?.limits?.windowScale ?: ADVERTISED_WSCALE_SHIFT

    private fun relayBufferSize(): Int = resource?.limits?.limits?.relayBufferBytes ?: RELAY_BUFFER_SIZE

    /**
     * 分类配额 (P1) 的**唯一占用入口**。
     *
     * 时机: 在 `markEstablished` 的 `synchronized(conn)` **内部**调用 (与 Closed 复查同一临界区;
     * 此时 uid 反查通常已完成, 通道已建但 SYN-ACK 未发)。拒绝时由调用方走 closeTcpConnection。
     * uid 未知 ([AppUidResolver.NO_UID]) 时**直接放行** —— 反查失败成片时若按 OTHER 5% 配额去拒,
     * 会把整个隧道打成"什么都连不上"; 未知连接只受全局预算 (ConnectionBudget) 约束。
     *
     * 返回 false = 分类已满, 调用方必须关闭通道并按失败路径走 (closeTcpConnection 会发 RST)。
     */
    private fun acquireCategoryPermitLocked(conn: TcpConnection): Boolean {
        val ctx = resource ?: return true
        val uid = conn.appUid
        if (uid < 0) return true
        // 用户手动指定的分类优先; 自动分类结果在 uid 回调线程**预先算好** (conn.appCategory),
        // 这里只读内存 —— 不能在 conn 监视器里做 PackageManager IPC (packetLoop 会撞同一把锁)。
        val category = ctx.limits.appCategories[uid] ?: conn.appCategory
        if (category == null) return true // 分类尚未完成: 只受全局预算约束, 不赌 OTHER 5%
        conn.appCategory = category
        if (!ctx.arbiter.tryAcquire(category, uid)) {
            VpnController.appLogThrottled(
                "分类配额已满 · ${target(conn)} — ${category.name.lowercase()} (${ctx.arbiter.diagnostics()})",
                level = LogLevel.WARNING,
                throttleKey = "分类配额已满",
            )
            return false
        }
        conn.categoryHeld = true
        ctx.usage.recordActive(uid, ctx.arbiter.activeOfUid(uid))
        return true
    }

    /**
     * 假 IP 生命周期: 连接建立时 [acquireFakeIp] 记一次活动连接, 关闭时归还,
     * **归零才真正释放 DNS 映射**。
     *
     * 不能在单条连接关闭时就删映射: 同一域名常有并发 TCP (HTTP/2 多路复用),
     * 先关的那条会删掉仍在用的映射 → 后续 CONNECT 拿到 SOCKS 0x03 被拒,
     * 表现为"下载卡在连接中"。也不能不删: 映射只增不减会耗尽假 IP 池
     * (16384 条上限, 长会话必然打满)。
     */
    private fun acquireFakeIp(ip: String) {
        fakeIpActiveConns.merge(ip, 1) { a, b -> a + b }
        // 宽限期内复用同一张假 IP (客户端有 DNS 缓存, 期间不会有新查询) → 撤销待摘除。
        // 没有这一步, 60s 到点扫描会把仍在用的映射删掉 → 该域名的新 CONNECT 拿 SOCKS 0x03,
        // 关闭日志也只剩裸 IP (现场指纹见 DnsInterceptor.cancelFakeIpRelease)。
        dnsInterceptor?.cancelFakeIpRelease(ip)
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
     * **隧道黑洞检测**: 通道建立成功, 客户端也把数据交进了隧道 (上行 > 0), 但一个字节的
     * 响应都没回来 (下行 == 0) 就关闭。
     *
     * 这是最难排的一类: `隧道通道就绪` 正常打印、所有丢弃计数为 0、SSH 侧看不出异常,
     * 现场就是 `TCP 连接结束 · <域名> · 客户端关闭(RST/FIN) · 上行 517B / 下行 0B · 存活 0s`
     * —— 517B 恰是 TLS ClientHello。客户端等不到 ServerHello 就放弃 (Play 的连接预热/
     * 探测请求大量如此), 表现为"推荐页只能加载一页"。
     *
     * 归因需区分两种: 客户端秒断 (存活 <1s, 主动放弃) 与我们中途丢 (存活更久)。
     * 前者通常是远端/客户端侧行为, 后者才指向本栈丢包 —— 计数与快照分开上报。
     */
    private fun reportTunnelBlackHole(
        conn: TcpConnection,
        why: String,
    ) {
        if (conn.forwardedBytes <= 0 || conn.downstreamBytes > 0) return
        // SSH 会话掉线是**已归因**的关闭原因, 不能再算"零回程黑洞": 一次掉线会让整条会话上的
        // 通道一起关, 全部计入黑洞会把真正的"远端不应答"淹没 (与 `SSH 会话 … 未连接` 日志重复)。
        if (why.contains(SESSION_LOST_REASON)) return
        val lifetimeMs = System.currentTimeMillis() - conn.createdAt
        tunnelBlackHoleConns.incrementAndGet()
        val immediate = lifetimeMs < BLACK_HOLE_IMMEDIATE_MS
        if (immediate) tunnelBlackHoleImmediate.incrementAndGet() else tunnelBlackHoleDelayed.incrementAndGet()
        // 关闭原因必须参与归因: clean EOF = 远端在收到请求后主动关, 与"客户端等不到"是相反方向
        val remoteClosed = why.contains("远端正常关闭")
        val hint =
            when {
                remoteClosed -> "远端在收到请求后关闭 (目标/CDN 侧, 与本栈回程无关)"
                immediate -> "客户端等不到响应即放弃"
                else -> "本栈中途丢, 非客户端主动断开"
            }
        VpnController.appLogThrottled(
            "隧道零回程 · ${target(conn)} — 收了 ${conn.forwardedBytes}B 上行, 下行 0B, " +
                "存活 ${lifetimeMs}ms, 关闭原因 $why ($hint)",
            BLACK_HOLE_LOG_THROTTLE_MS,
            level = LogLevel.WARNING,
            throttleKey = "隧道零回程",
        )
    }

    /**
     * 超过该阈值的慢握手占比过高时上报一次 (分页一次开 6-10 条连接, 全部变慢即整体卡顿)。
     * 只统计不阻断: 慢本身不一定错 (远端 SSH 握手开销), 但它是"点安装无反应"的上游成因。
     */
    private fun reportSlowHandshakeRate(conn: TcpConnection) {
        val total = handshakeCount.get()
        if (total % SLOW_HANDSHAKE_SAMPLE_EVERY != 0L) return
        val rate = slowHandshakeCount.get() * 100 / total.coerceAtLeast(1)
        if (rate < SLOW_HANDSHAKE_RATE_PCT) return
        VpnController.appLogThrottled(
            "建连偏慢占比偏高 · ${slowHandshakeCount.get()}/$total ($rate%) " +
                "· 最近 ${target(conn)} — SYN-ACK 延迟到通道就绪, 客户端在 SYN_SENT 等待",
            level = LogLevel.WARNING,
            throttleKey = "建连偏慢占比偏高",
        )
    }

    private fun releaseUnusedFakeIps(conn: TcpConnection) {
        // 只有真正 acquire 过才递减 (见 TcpConnection.fakeIpAcquired): SYN 期/SOCKS 各失败分支
        // 也会走 closeTcpConnection, 无条件递减会把同域名活跃连接的计数扣成 0 → 误删映射。
        if (!conn.fakeIpAcquired) return
        conn.fakeIpAcquired = false
        val ip = VpnController.fakeIpOrNull(conn.dstIp) ?: return
        // compute 保留 0 值条目 (返回 null 会让 CHM 直接删条目, 后面的 remove(ip,0) 恒 false
        // → releaseFakeIp 成死代码, 映射永不释放, 只剩 30s LRU trim 兜底)。
        fakeIpActiveConns.compute(ip) { _, cur -> if (cur == null || cur <= 1) 0 else cur - 1 }
        // 原子判定"是否由本次归零": 条目已是 0 才移除成功; 并发 acquire 会把它改回 ≥1 → 失败,
        // 于是不删仍在使用的映射。
        if (fakeIpActiveConns.remove(ip, 0)) {
            dnsInterceptor?.releaseFakeIp(ip)
            // 登记与并发 acquire 的交错复查: 若在 releaseFakeIp 写登记之前已有新连接复用
            // 同一张假 IP, 它的 cancel 可能早于登记 → 以计数为准再撤一次, 否则宽限期满删的
            // 是一条活连接的映射。
            if ((fakeIpActiveConns[ip] ?: 0) > 0) dnsInterceptor?.cancelFakeIpRelease(ip)
        }
    }

    /**
     * 会话断开时释放全部连接 (F6-4): 只清 map 是不够的 — 回程线程可能正停在窗口闸门的
     * `flowLock.wait(1000)` 上, state 永不置 Closed 就永不 notifyAll, 线程被永久搁浅
     * (SshIoDispatcher 上限 128, 反复断连会耗尽导致新连接全被拒)。逐个走 closeTcpConnection
     * (关通道 + Closed + notifyAll); TUN 正在拆卸, 不再向浏览器发包。
     */
    fun reset() {
        tcpConnections.entries.toList().forEach { (key, conn) ->
            closeTcpConnection(key, conn, notifyBrowser = false)
        }
        tcpConnections.clear()
        fakeIpActiveConns.clear()
        resetSessionCounters()
    }

    /**
     * 会话计数器清零 (调用方: [reset] —— 只在断开 / forceReset 两个会话边界)。
     *
     * 为什么必须清零: 这些计数是**进程级** AtomicLong (PacketProcessor 是单例, 对象跨会话存活),
     * 不清的话新会话的快照里会带着上一个会话的累计值 —— 无 adb 现场只能靠导出的日志判读,
     * 一个刚连上就显示"背压丢段 5MB / 零回程 12"的快照会把排障直接带偏 (实际是本会话全绿)。
     * 会话边界清零后, 快照里每个数字都只属于当前会话, 与 [cn.srv0.sshinjector.domain.obs.AppMetrics]
     * 的"本会话"口径一致。
     *
     * 清零的都是**展示/统计量**, 没有一个是决策输入 (闸门只看 clientWindowRaw/clientAck/serverSeq,
     * 慢握手阈值只看本次样本), 所以这里不影响任何协议行为。
     */
    private fun resetSessionCounters() {
        droppedByBackpressure.set(0)
        flowBlockedMillis.set(0)
        upstreamBufferedBytes.set(0)
        droppedOrphanPackets.set(0)
        droppedOrphanBytes.set(0)
        droppedDownstreamBytes.set(0)
        droppedReturnQueueBytes.set(0)
        droppedMalformedTcp.set(0)
        orphanFinPackets.set(0)
        orphanRstPackets.set(0)
        orphanAckPackets.set(0)
        orphanDataPackets.set(0)
        tunnelBlackHoleConns.set(0)
        tunnelBlackHoleImmediate.set(0)
        tunnelBlackHoleDelayed.set(0)
        sessionLostCloses.set(0)
        handshakeCount.set(0)
        slowHandshakeCount.set(0)
        appRuleWaits.set(0)
        appRuleUids.set(0)
        exitSoftCapTotal.set(0)
        exitFailoverTotal.set(0)
        uidTimeoutTotal.set(0)
        uidMissTotal.set(0)
        exitRetryTotal.set(0)
        // 两个 gauge: 所有连接已被关闭, 此刻在途应为 0 (清掉是为了不把上一会话的残值当现状)
        flowWaiters.set(0)
    }

    /**
     * 判断 `seq` 是否比 `expected` 更旧 (u32 序列号空间, RFC 1982 序列号算术)。
     *
     * 不能用 `<` 直接比较: 两个值都已掩码到 [0, 2^32), 一旦回绕
     * (expected=100, seq=4294967200) 用 `<` 会判成"更新的乱序段"而丢掉真正的重传段,
     * 客户端窗口不再被 ACK 推进 → 卡到超时。
     */
    private fun seqIsOlder(
        seq: Long,
        expected: Long,
    ): Boolean {
        val diff = (seq - expected) and UINT32_MASK
        // 落在窗口后半段 = 更旧 (含 diff == 0, 精确匹配已在调用方先处理)
        return diff >= (1L shl 31)
    }

    /** 供单测使用: 当前仍在活动的某假 IP 连接数 (归零即映射已释放)。 */
    internal fun fakeIpActiveConnCount(ip: String): Int = fakeIpActiveConns[ip] ?: 0

    /** 供单测使用: 按客户端源端口关闭连接 (避免测试构造 RST 报文)。 */
    internal fun closeForTest(connSrcPort: Int) {
        tcpConnections.entries.firstOrNull { it.value.srcPort == connSrcPort }?.let { (k, c) ->
            closeTcpConnection(k, c, notifyBrowser = false)
        }
    }

    fun cleanupStaleConnections(timeoutMs: Long) {
        val now = System.currentTimeMillis()
        tcpConnections.values.removeIf { conn ->
            if (now - conn.lastActivity > timeoutMs) {
                closeTcpConnection(
                    conn.key,
                    conn,
                )
                true
            } else {
                false
            }
        }
    }
}

/** [UplinkDrain.drain] 的单轮结果。 */
internal data class UplinkDrainResult(
    /** 队列是否已排空 (true = 之后的新数据可以直接写, 不会越过旧数据)。 */
    val drained: Boolean,
    /** 本轮真正写进通道的字节数 (调用方据此补一次累积 ACK)。 */
    val written: Int,
    /** 另一条路径正在排空: 本轮什么都没写, 调用方**不得**越过队列。 */
    val busy: Boolean = false,
    /** 写通道抛了 IOException: 调用方必须关闭连接 (数据已无法交付)。 */
    val failed: Boolean = false,
    val error: IOException? = null,
)

/**
 * 上行排队数据的**单轮**下发策略 (P1-8)。
 *
 * 为什么单独抽出来: "写 0 之后怎么走"和"通道坏掉怎么走"这两条路径在旧实现里都是
 * `while (true)` 自旋 —— 写 0 把数据放回队首后**立刻**再写同一段 (loopback 缓冲满时写 0
 * 会持续一整轮背压, packetLoop 被一条连接钉住); 通道坏掉时则是"放回队首 → 再写 → 再抛"
 * 的无限循环。两者都只能靠真机复现, 所以策略与 SocketChannel 解耦: 这里只做
 * "取队首 → 非阻塞写 → 记账", 生产由 [TcpStateMachine.flushPendingUpstream] 补 ACK / 日志 /
 * 关闭, 单测直接注入脚本化的 write (返回 0 / 抛 ClosedChannelException)。
 *
 * 三条不变量 (违反任何一条 = 不可恢复的字节序错乱或无限自旋):
 * 1. 所有写都在 [TcpStateMachine.TcpConnection.uplinkWriteLock] 内 —— 建连协程与 packetLoop
 *    两条线程都写同一个通道, 不串行化就会交错;
 * 2. 排空期间 [TcpStateMachine.TcpConnection.uplinkFlushing] 置位, 另一条路径**让路**
 *    (返回 [UplinkDrainResult.busy], 不写) —— 队首取出后计数已归零, 只靠计数判空会漏掉
 *    "正在写的那一块";
 * 3. 任何失败都**结束本轮**: 未写部分放回队首 / 由调用方关连接, 绝不在原地重试。
 */
internal object UplinkDrain {
    @Suppress("ReturnCount") // 排空 / 让路 / 写不动 / 通道坏各有明确出口, 合并反而绕
    fun drain(
        conn: TcpStateMachine.TcpConnection,
        write: (ByteBuffer) -> Int,
    ): UplinkDrainResult {
        synchronized(conn.pendingUpstreamLock) {
            if (conn.uplinkFlushing) return UplinkDrainResult(drained = false, written = 0, busy = true)
            if (conn.pendingUpstreamBytes <= 0) return UplinkDrainResult(drained = true, written = 0)
            conn.uplinkFlushing = true
        }
        var total = 0
        try {
            while (true) {
                val data: ByteArray
                synchronized(conn.pendingUpstreamLock) {
                    data = conn.pendingUpstream.removeFirstOrNull()
                        ?: return UplinkDrainResult(drained = true, written = total)
                    conn.pendingUpstreamBytes -= data.size.toLong()
                }
                var chunkWritten = 0
                var failure: IOException? = null
                // 写 + 记账同锁: 与 forwardToSocks 的 seq 复核互斥, 避免"检查后被并发排空插队"
                synchronized(conn.uplinkWriteLock) {
                    try {
                        val buf = ByteBuffer.wrap(data)
                        while (buf.hasRemaining()) {
                            val n = write(buf)
                            if (n <= 0) break
                            chunkWritten += n
                        }
                    } catch (e: IOException) {
                        failure = e
                    }
                    if (chunkWritten > 0) {
                        synchronized(conn) { conn.forwardedBytes += chunkWritten.toLong() }
                    }
                }
                total += chunkWritten
                if (failure != null) {
                    // 通道已坏: 未写部分放回队首 (语义上仍属未交付), 由调用方关闭连接。
                    restore(conn, data, chunkWritten)
                    return UplinkDrainResult(
                        drained = false,
                        written = total,
                        failed = true,
                        error = failure,
                    )
                }
                if (chunkWritten < data.size) {
                    // 写 0 / 部分写: 未写部分放回队首并**结束本轮**。下一轮由客户端 RTO 重传
                    // (重传包会再走 forwardToSocks 的队列优先闸门) 拉起, 不需要自旋。
                    restore(conn, data, chunkWritten)
                    return UplinkDrainResult(drained = false, written = total)
                }
            }
        } finally {
            synchronized(conn.pendingUpstreamLock) { conn.uplinkFlushing = false }
        }
    }

    /** 未写部分放回队首 (整块未写时不复制 —— 背压路径每轮一条, 不值得多一次分配)。 */
    private fun restore(
        conn: TcpStateMachine.TcpConnection,
        data: ByteArray,
        alreadyWritten: Int,
    ) {
        if (alreadyWritten >= data.size) return
        val rest = if (alreadyWritten == 0) data else data.copyOfRange(alreadyWritten, data.size)
        synchronized(conn.pendingUpstreamLock) {
            conn.pendingUpstream.addFirst(rest)
            conn.pendingUpstreamBytes += rest.size.toLong()
        }
    }
}
