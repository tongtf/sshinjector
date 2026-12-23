package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.TunnelChannel
import com.jcraft.jsch.ChannelDirectTCPIP
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "JschSshClient"

/** 通道接收窗口: 8MB (见 AGENTS「JSch channels」—— 反射设置 setLocalWindowSizeMax/setLocalWindowSize)。 */
private const val CHANNEL_WINDOW_SIZE = 8 * 1024 * 1024

/**
 * JSch 每条 Session 只有**一个读线程** (`Session.run`), 它把 CHANNEL_DATA
 * 直接写进通道 `getInputStream()` 的 `PipedInputStream`, 而该管道默认只有
 * 32KB 且**不可增长** (`resizable = 32KB < max_input_buffer_size`, 默认值同为 32KB)。
 * 管道一满 `PipedOutputStream.write` 就把读线程阻塞住 —— 这条会话的
 * WINDOW_ADJUST、其它通道的数据、OPEN_CONFIRMATION **全部停摆**,
 * 而写方向完全正常 (走的是 session 的 socket, 与该管道无关)。
 * 现场形态: 多个通道同时「已写 517B / 读回 0B」、新通道 `connect` 慢 1~2.5s、
 * 浏览正常但下载卡"等待中"。放大到 1MB 让管道可增长, 单个慢消费者
 * (TUN 写被阻塞的 `TunSink.writeBlocking` 卡住) 不再 32KB 就冻住整条会话。
 */
private const val CHANNEL_SEND_MAX_PACKET_SIZE = 64 * 1024

/**
 * `direct-tcpip` 通道的打开与配置 (JSch 的窗口/包大小 setter 为包内可见, 只能反射调用),
 * 外加通道健康统计 (排障唯一可见面: 区分「目标层拒绝」与「会话层失效」)。
 *
 * 候选循环 (预算/迟滞/秒拒归类) 仍留在 `JschSshClient.createDirectChannel`, 这里只做
 * "在一个会话上开一条通道" 这件事 —— 失败原样抛出, 由调用方决定换候选还是判会话死亡。
 */
internal object JschChannelFactory {
    /**
     * JSch Channel 的窗口/包大小 setter 为包内可见, 只能反射调用。
     * 每个 setter 只解析一次并缓存, 避免每连接遍历 declaredMethods。
     */
    private val CHANNEL_METHODS: List<java.lang.reflect.Method> by lazy {
        com.jcraft.jsch.Channel::class.java.declaredMethods
            .filter {
                it.name == "setLocalWindowSizeMax" ||
                    it.name == "setLocalWindowSize" ||
                    it.name == "setLocalPacketSize"
            }.map {
                it.isAccessible = true
                it
            }
    }

    // 通道健康统计 (排障唯一可见面): 区分「目标层拒绝」与「会话层失效」是雪崩 bug 的关键,
    // 只看单条错误日志无法判断是远端连不上目标还是 SSH 会话坏了。
    private val statChannelOk = AtomicLong()
    private val statChannelTargetFail = AtomicLong()
    private val statChannelSessionFail = AtomicLong()
    private val statReconnectOk = AtomicLong()
    private val statReconnectFail = AtomicLong()
    private val statLastSnapshotAt = AtomicLong()
    private const val STAT_SNAPSHOT_INTERVAL_MS = 300_000L

    /**
     * 反射设置通道窗口大小与发送包上限 (JSch 对应方法为包内可见)。
     * Method 引用只解析一次并缓存, 避免每连接遍历 declaredMethods。
     */
    fun setChannelWindowSize(
        channel: com.jcraft.jsch.Channel,
        windowSize: Int,
    ) {
        try {
            CHANNEL_METHODS.forEach { m ->
                if (m.name == "setLocalPacketSize") {
                    m.invoke(channel, CHANNEL_SEND_MAX_PACKET_SIZE)
                } else {
                    m.invoke(channel, windowSize)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "setChannelWindowSize failed: ${e.message}")
            VpnController.appLogThrottled(
                "SSH 通道窗口设置失败 — ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "SSH 通道窗口设置失败",
            )
        }
    }

    /**
     * 在 [pooled] 上开一条 `direct-tcpip` 通道到 `host:port`。
     *
     * 成功时登记在途通道 (由 [JschTunnelChannel] 的关闭回调递减) 并清掉该会话的
     * suspect / stall 标记 —— 通道能开就是一次真实往返证据。失败原样抛出: 调用方
     * 按耗时区分「目标不可达」与「会话层失效」。
     */
    fun openDirectChannel(
        pooled: PooledSession,
        host: String,
        port: Int,
        attemptMs: Long,
        poolSize: Int,
    ): TunnelChannel {
        val channel = pooled.session.openChannel("direct-tcpip") as ChannelDirectTCPIP
        channel.setHost(host)
        channel.setPort(port)
        channel.setInputStream(null)
        channel.setOutputStream(null)
        setChannelWindowSize(channel, CHANNEL_WINDOW_SIZE)
        val input = channel.getInputStream()
        val output = channel.getOutputStream()
        pooled.activeChannels.incrementAndGet()
        try {
            channel.connect(attemptMs.toInt())
        } catch (e: Exception) {
            // 失败的通道同样必须 disconnect: 残留会挂在 JSch 静态 Channel.pool,
            // 持续灌入输入管道并冻结这条会话的读线程 (见 runDnsLookup 的 finally)
            runCatching { channel.disconnect() }
            pooled.activeChannels.decrementAndGet()
            throw e
        }
        statChannelOk.incrementAndGet()
        // 通道成功 = 往返证据: 清除往返心跳的 suspect 标记 + 撤销 stall 后置
        pooled.suspect = false
        pooled.lastOpenStallAtMs = 0L
        maybeLogChannelStats(host, poolSize)
        // 会话标识: 「已写未读」排障时用来区分会话级冻结 vs 单主机不应答
        val sessionTag = "S" + Integer.toHexString(System.identityHashCode(pooled.session))
        return JschTunnelChannel(channel, input, output, sessionTag) {
            pooled.activeChannels.decrementAndGet()
        }
    }

    /** 会话层失效 (会话死了, 不是目标不可达)。 */
    fun recordSessionFailure() {
        statChannelSessionFail.incrementAndGet()
    }

    /** 目标层失败 (会话健康, 只是这次连不上目标)。 */
    fun recordTargetFailure() {
        statChannelTargetFail.incrementAndGet()
    }

    fun recordReconnectOk() {
        statReconnectOk.incrementAndGet()
    }

    fun recordReconnectFailure() {
        statReconnectFail.incrementAndGet()
    }

    /**
     * 每 5 分钟打一条通道/重连统计快照 (应用内日志是唯一可见面)。
     * 目标层拒绝 vs 会话层失效的比例能一眼区分"远端连不上目标"与"SSH 隧道整体失效"。
     */
    private fun maybeLogChannelStats(
        lastHost: String,
        poolSize: Int,
    ) {
        val now = System.currentTimeMillis()
        val last = statLastSnapshotAt.get()
        if (now - last < STAT_SNAPSHOT_INTERVAL_MS || !statLastSnapshotAt.compareAndSet(last, now)) return
        VpnController.appLog(
            "SSH 通道统计 · 成功 ${statChannelOk.get()} / 目标层失败 ${statChannelTargetFail.get()} " +
                "/ 会话层失败 ${statChannelSessionFail.get()} · 重连成功 ${statReconnectOk.get()} " +
                "/ 重连失败 ${statReconnectFail.get()} · 池 $poolSize 会话 (最近目标 $lastHost)",
            level = LogLevel.INFO,
        )
    }
}

/**
 * C-5: 池失败日志按**出口身份**分流。
 *
 * 主出口 (`exitLabel == ""`) 保持原文案 + ERROR —— 池就是整条链路的池, "连接即将断开"成立。
 * 附加出口只能降 WARNING 且必须说清"新连接改走 default": 它的池死了不影响其它出口,
 * 打全局 ERROR 会让 `故障归因` 凭空多一类假故障, 并把后续排障判读全部带偏 (E-3 / S21)。
 *
 * 抽成纯函数是为了让这条判据能被单测确定性锁住 (不需要真 SSH 会话)。
 */
internal data class PoolFailureLog(
    val message: String,
    val level: LogLevel,
    val throttleKey: String,
)

internal fun poolFailureLog(exitLabel: String): PoolFailureLog =
    if (exitLabel.isEmpty()) {
        PoolFailureLog(
            message = "SSH 会话全部丢失 · 连接即将断开并触发重连",
            level = LogLevel.ERROR,
            throttleKey = "SSH 会话全部丢失",
        )
    } else {
        PoolFailureLog(
            message = "出口 SSH 会话全部丢失 · $exitLabel — 新连接改走 default",
            level = LogLevel.WARNING,
            throttleKey = "出口降级",
        )
    }

internal fun noSessionLog(
    exitLabel: String,
    host: String,
    port: Int,
    poolState: String,
): PoolFailureLog =
    if (exitLabel.isEmpty()) {
        PoolFailureLog(
            message = "SSH 通道打开失败 · 无可用会话 ($host:$port) (pool: $poolState)",
            level = LogLevel.ERROR,
            throttleKey = "SSH 通道打开失败",
        )
    } else {
        PoolFailureLog(
            message = "出口无可用会话 · $exitLabel — 新连接改走 default ($host:$port)",
            level = LogLevel.WARNING,
            throttleKey = "出口降级",
        )
    }
