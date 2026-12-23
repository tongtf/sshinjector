package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.routing.RouteTarget
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import java.util.concurrent.atomic.AtomicLong

/*
 * 诊断面: 数据面快照拼装 (diagnostics/routingDiagnostics)、零回程黑洞归因、
 * 慢握手占比上报、uid 归属反查的发起与统计键, 以及会话计数清零。
 *
 * 全部是 TcpStateMachine 的同包扩展。
 */

/** 零回程归因阈值: 存活短于此值算"客户端等不到即放弃", 长于此值算本栈中途丢。 */
private const val BLACK_HOLE_IMMEDIATE_MS = 1000L
private const val BLACK_HOLE_LOG_THROTTLE_MS = 10_000L
private const val SLOW_HANDSHAKE_SAMPLE_EVERY = 20 // 每 N 次建连评估一次慢握手占比
private const val SLOW_HANDSHAKE_RATE_PCT = 30 // 慢握手占比阈值 (%)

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
 * 会话掉线的关闭原因文案。**同一份字符串**同时用于连接关闭日志与零回程归因排除
 * ([reportTunnelBlackHole]) —— 两边各写一份, 改文案时必然漏一处。
 */
internal const val SESSION_LOST_REASON = "SSH 会话断开(通道 EOF)"

/**
 * 锁等待的噪声下限: 未竞争时一次 monitor 获取只有几十 ns, 低于此值不累计。
 *
 * 只省下两条原子指令, 不丢真实竞争 (真被别的线程挡住必然远超 1µs); 阈值内的测量本来也
 * 无法与 nanoTime 自身抖动区分。
 */
internal const val MIN_CONTENDED_WAIT_NS = 1_000L

private const val NANOS_PER_MICRO = 1_000L
private const val NANOS_PER_MILLI = 1_000_000L
private const val NANOS_PER_SECOND = 1_000_000_000L

/**
 * 锁等待 / TUN 队列的可观测计数 (只计数, 不参与任何决策, 不改变等待语义)。
 *
 * 为什么收进一个类而不是铺成十个 AtomicLong 字段: `TcpStateMachine.kt` 贴着 600 行结构门禁上限,
 * 计数逻辑集中在这里 (TcpDiagnostics.kt) 后主文件只多一行持有字段。
 *
 * 口径:
 * - 等待 = `synchronized` **之前**取 [System.nanoTime], 进入临界区后**立刻**再取一次
 *   (只含获取锁的时间, 不含临界区内的写/TUN 操作);
 * - 低于 [MIN_CONTENDED_WAIT_NS] 的测量视为未竞争噪声, 不累计也不刷峰值;
 * - 峰值用 CAS 更新 (best-effort 但不会回退), 全部字段是 AtomicLong, 热路径零分配。
 */
internal class LockWaits {
    private val uplinkTotalNs = AtomicLong(0)
    private val uplinkMaxNs = AtomicLong(0)
    private val downlinkTotalNs = AtomicLong(0)
    private val downlinkMaxNs = AtomicLong(0)
    private val pendingReturnTotalNs = AtomicLong(0)
    private val pendingReturnMaxNs = AtomicLong(0)
    private val tunBatchTotalNs = AtomicLong(0)
    private val tunBatchMaxNs = AtomicLong(0)
    private val maxBatchPackets = AtomicLong(0)
    private val maxPendingReturnBytes = AtomicLong(0)

    /** [TcpConnection.uplinkWriteLock] 的获取等待。 */
    fun recordUplink(startNs: Long) = record(uplinkTotalNs, uplinkMaxNs, startNs)

    /** [TcpConnection.downlinkLock] 的获取等待。 */
    fun recordDownlink(startNs: Long) = record(downlinkTotalNs, downlinkMaxNs, startNs)

    /**
     * [TcpConnection.pendingReturnLock] 的获取等待 (TCP 侧的背压锁口径)。
     *
     * SOCKS 连接层真正的 `backpressureLock` 在 `Socks5Connection` 里, 不在本组文件的
     * 所有权内; 回程排队锁是 Tcp 数据面上与之对应的那把。
     */
    fun recordPendingReturn(startNs: Long) = record(pendingReturnTotalNs, pendingReturnMaxNs, startNs)

    /** TUN 批量写 ([TunSink.writeBlockingBatch]) 的阻塞时长 (队列等待 + 实际写, 两者无法从外部拆开)。 */
    fun recordTunBatch(startNs: Long) = record(tunBatchTotalNs, tunBatchMaxNs, startNs)

    /** 回程批量峰值段数。 */
    fun noteBatchSize(size: Int) {
        bumpMax(maxBatchPackets, size.toLong())
    }

    /** pendingReturn 深度峰值 (字节); 调用方必须已持有 [TcpConnection.pendingReturnLock]。 */
    fun notePendingReturnDepth(bytes: Long) {
        bumpMax(maxPendingReturnBytes, bytes)
    }

    /** 会话边界清零 (调用方: [TcpStateMachine.resetSessionCounters])。 */
    fun reset() {
        uplinkTotalNs.set(0)
        uplinkMaxNs.set(0)
        downlinkTotalNs.set(0)
        downlinkMaxNs.set(0)
        pendingReturnTotalNs.set(0)
        pendingReturnMaxNs.set(0)
        tunBatchTotalNs.set(0)
        tunBatchMaxNs.set(0)
        maxBatchPackets.set(0)
        maxPendingReturnBytes.set(0)
    }

    /** 数据面快照 `锁等待` 节的正文 (总/峰, 单位自适应)。 */
    fun text(): String =
        "上行写 ${waitText(uplinkTotalNs, uplinkMaxNs)}" +
            " · 回程写 ${waitText(downlinkTotalNs, downlinkMaxNs)}" +
            " · 回程排队 ${waitText(pendingReturnTotalNs, pendingReturnMaxNs)}" +
            " · TUN 批量写 ${waitText(tunBatchTotalNs, tunBatchMaxNs)}" +
            " · 批量峰值 ${maxBatchPackets.get()} 段" +
            " · 回程排队峰值 ${maxPendingReturnBytes.get()}B"

    private fun record(
        totalNs: AtomicLong,
        maxNs: AtomicLong,
        startNs: Long,
    ) {
        val waited = System.nanoTime() - startNs
        if (waited < MIN_CONTENDED_WAIT_NS) return
        totalNs.addAndGet(waited)
        bumpMax(maxNs, waited)
    }

    private fun bumpMax(
        target: AtomicLong,
        value: Long,
    ) {
        var current = target.get()
        while (value > current) {
            if (target.compareAndSet(current, value)) return
            current = target.get()
        }
    }

    private fun waitText(
        totalNs: AtomicLong,
        maxNs: AtomicLong,
    ): String = "${nanosText(totalNs.get())}/${nanosText(maxNs.get())}"

    /** 纳秒 → 紧凑可读 (仅诊断串, 非热路径; 单位按量级切换)。 */
    private fun nanosText(ns: Long): String =
        when {
            ns < NANOS_PER_MILLI -> "${ns / NANOS_PER_MICRO}µs"
            ns < NANOS_PER_SECOND -> "${ns / NANOS_PER_MILLI}ms"
            else -> "${ns / NANOS_PER_SECOND}.${(ns % NANOS_PER_SECOND) / (NANOS_PER_SECOND / 10)}s"
        }
}

/**
 * ④ 发起一次归属反查 (每个客户端 socket 一次, 结果缓存在 [TcpConnection.appUid])。
 *
 * 结果通常会早于关闭到达; 但 `存活 0s` 的短连接上关闭可能**先**发生 —— 统计条目在关闭时才创建,
 * 那时读 `conn.appUid` 必然是 [AppUidResolver.NO_UID], 所以在回调里补一次回写 (按同一口径的
 * 统计键)。域名此时仍可反查: 假 IP 归零有 60s 摘除宽限 (`DnsInterceptor.releaseFakeIp`)。
 */
private fun TcpStateMachine.enqueueAppUidLookup(conn: TcpConnection) {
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

/** 统计键 = 域名 (无映射时 `ip:port` 字面量); 与 [closeTcpConnection] 里那次反查同口径。 */
private fun TcpStateMachine.statsKey(conn: TcpConnection): String {
    val ip = conn.dstIp.hostAddress ?: "-"
    return dnsInterceptor?.lookupDomain(ip) ?: "$ip:${conn.dstPort}"
}

internal fun TcpStateMachine.createTcpConnection(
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
 * 多出口按应用分流的诊断 (快照 `出口 …` 段追加)。
 *
 * `等待` 与 `拿到 uid` 分开计: 两者差距大 = uid 反查跟不上 (50ms 预算不够 / 平台拒绝),
 * 于是"应用规则配了却不生效"; 等待为 0 = 规则里压根没有 `app:` 行。这是该现象唯一的可见判据。
 */
fun TcpStateMachine.routingDiagnostics(): String =
    "应用分流 等待 ${appRuleWaits.get()} · 拿到 uid ${appRuleUids.get()} · " +
        "${appIdentity?.diagnostics() ?: "应用映射 —"} · " +
        "软上限回退 ${exitSoftCapTotal.get()} · 出口回退 ${exitFailoverTotal.get()} · " +
        "uid 超时 ${uidTimeoutTotal.get()} / 无归属 ${uidMissTotal.get()} · " +
        "快速重试 ${exitRetryTotal.get()}"

/**
 * `回程闸门阻塞` 的渲染 (毫秒级真值不再被整秒截断):
 *
 * - `<= 0` → `0ms` (含负数: 累计值本不应为负, 异常负值也只按 0 显示, 不扩散成 `-1ms`);
 * - `< 1000` → `Nms`;
 * - `>= 1000` → `X.Ys`, 十分位**截断** (1999 → `1.9s`, 不是四舍五入的 `2.0s`)。
 *
 * 全程整数运算, 不用 `String.format`: 后者的小数点跟着默认 locale 走 (`,` 的地区会输出
 * `1,9s`), 而这条诊断串要能在任何地区设置下按同一套规则判读。
 */
internal fun blockedMillisText(millis: Long): String =
    when {
        millis <= 0L -> "0ms"
        millis < 1000L -> "${millis}ms"
        else -> "${millis / 1000}.${(millis % 1000) / 100}s"
    }

/**
 * 数据面诊断快照 (周期日志用): 活跃连接数、背压丢段累计、回程闸门累计阻塞时长。
 * 三者共同回答"隧道此刻是否在空转/死锁"。
 */
fun TcpStateMachine.diagnostics(): String =
    "TCP 连接 ${tcpConnections.size} · 背压丢段 ${droppedByBackpressure.get()}B · " +
        "上行缓存累计 ${upstreamBufferedBytes.get()}B · 回程闸门阻塞 ${blockedMillisText(flowBlockedMillis.get())} · " +
        "闸门等待 ${flowWaiters.get()} · 假 IP 引用 ${fakeIpActiveConns.size} · " +
        "孤儿包 ${droppedOrphanPackets.get()}(${droppedOrphanBytes.get()}B · " +
        "fin ${orphanFinPackets.get()}/rst ${orphanRstPackets.get()}" +
        "/ack ${orphanAckPackets.get()}/data ${orphanDataPackets.get()}) · " +
        "回程丢弃 ${droppedDownstreamBytes.get()}B · 回程缓存溢出 ${droppedReturnQueueBytes.get()}B · " +
        "畸形 TCP ${droppedMalformedTcp.get()} · " +
        "零回程 ${tunnelBlackHoleConns.get()}" +
        "(秒断 ${tunnelBlackHoleImmediate.get()}/迟断 ${tunnelBlackHoleDelayed.get()}) · " +
        "会话断开关闭 ${sessionLostCloses.get()} · " +
        "地址惰性失效 ${IpPacketParser.staleAddressReads()} · " +
        // 锁等待 / TUN 队列 (流 9): 追加在末尾, 既有字段与顺序保持不变
        "锁等待 ${lockWaits.text()}"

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
internal fun TcpStateMachine.reportTunnelBlackHole(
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
internal fun TcpStateMachine.reportSlowHandshakeRate(conn: TcpConnection) {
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
internal fun TcpStateMachine.resetSessionCounters() {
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
    // 锁等待 / TUN 队列峰值 (流 9): 与其它展示计数同一会话口径
    lockWaits.reset()
    // 两个 gauge: 所有连接已被关闭, 此刻在途应为 0 (清掉是为了不把上一会话的残值当现状)
    flowWaiters.set(0)
}

/** 连接日志的目标标识: 优先域名 (假 IP 反查), 回退 IP:port。 */
internal fun TcpStateMachine.target(conn: TcpConnection): String {
    val ip = conn.dstIp.hostAddress ?: "-"
    val domain = dnsInterceptor?.lookupDomain(ip)
    return if (domain != null) "$domain(${conn.dstPort})" else "$ip:${conn.dstPort}"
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
internal suspend fun TcpStateMachine.selectExit(conn: TcpConnection): ExitChoice {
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
internal suspend fun TcpStateMachine.retryOnPrimaryIfAllowed(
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
private fun TcpStateMachine.canRetryOnPrimary(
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
private fun TcpStateMachine.releaseHandshakeResources(conn: TcpConnection) {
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
internal sealed interface ExitChoice {
    data class Selected(
        val plugin: TunnelPlugin,
    ) : ExitChoice

    /** 回主出口 (功能关闭 / 未命中 / 出口不可用且允许 failover)。 */
    data object Primary : ExitChoice

    /** `failoverEnabled=false` 且命中的出口不可用 → 直接断开。 */
    data object Reject : ExitChoice
}

/** 供单测使用: 按客户端源端口关闭连接 (避免测试构造 RST 报文)。 */
internal fun TcpStateMachine.closeForTest(connSrcPort: Int) {
    tcpConnections.entries.firstOrNull { it.value.srcPort == connSrcPort }?.let { (k, c) ->
        closeTcpConnection(k, c, notifyBrowser = false)
    }
}

fun TcpStateMachine.cleanupStaleConnections(timeoutMs: Long) {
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
