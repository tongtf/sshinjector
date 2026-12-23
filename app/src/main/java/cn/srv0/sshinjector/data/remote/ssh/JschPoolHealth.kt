package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import cn.srv0.sshinjector.domain.usecase.VpnController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "JschSshClient"

/** 往返心跳 exec 通道的 connect 超时 (毫秒)。 */
private const val HEARTBEAT_EXEC_TIMEOUT_MS = 5000

/**
 * 探活耗时低于此值仍失败 → 判为「服务器拒绝 exec 通道」而非黑洞。
 * 取 2.5s (1/2 的 exec 超时): 正常 RTT + 通道开销远小于此, 黑洞则会撑满超时。
 * 宁可保守 —— 误判成 UNAVAILABLE 只是丢一个探活手段, 误判成 FAILED 会引爆整池重建。
 *
 * `internal` 而非 file-private: `RemoteCommandRunner` 的远端 DNS 查询用同一阈值区分
 * 「服务器没回应 (黑洞)」与「目标/端口不可达 (秒级拒绝)」。
 */
internal const val ROUND_TRIP_SLOW_FAIL_MS = 2500L

/**
 * 池健康与往返探活 (从 `JschSshClient` 搬出):
 * - [check] 池失败判定 + 出口身份分流的日志;
 * - [verifyRoundTrip] exec 往返心跳三态;
 * - [awaitOrCancel] 有界等待 + 必取消;
 * - [isSessionWritable] 单向写心跳 (黑洞下不可靠, 只作旁证)。
 *
 * 全部经 `JschSshClient` 的门面成员调用 (单测入口不变: `checkPoolHealth` /
 * `verifySessionRoundTrip` / `awaitProbeOrCancel`)。
 */
internal object JschPoolHealth {
    /**
     * 池失败判定: 池空, 或**所有**会话既 unhealthy 又已断开 (条件是严格的 ——
     * 池里还有活口时绝不误触发重建)。
     *
     * 本函数会在**不排空池**的情况下把 `isConnectedFlag` 置 false 并落 Failed 状态,
     * 所以 `disconnect()` 不能以该 flag 早退 (LEAK-1)。
     */
    fun check(client: JschSshClient) {
        val pool = client.pool
        if (pool.isEmpty() || pool.all { !it.healthy && !it.session.isConnected }) {
            Log.e(TAG, "All sessions unhealthy, triggering disconnect")
            val log = poolFailureLog(client.exitLabel)
            if (client.exitLabel.isEmpty()) {
                // 主出口保持原调用 (非节流) —— 关闭多出口时必须与今天逐字、逐行为一致
                VpnController.appLog(log.message, level = log.level)
            } else {
                VpnController.appLogThrottled(log.message, level = log.level, throttleKey = log.throttleKey)
            }
            client.isConnectedFlag.set(false)
            client.connectionState.value = JschSshClient.ConnectionState.Failed
        }
    }

    /**
     * 往返心跳: 开一个 exec 通道跑 `true` (POSIX shell 内置, 不 fork 进程, 服务器开销可忽略),
     * 等 exit-status 回来, 验证会话真的能双向收发。
     * 单向 sendKeepAliveMsg 在静默黑洞下本地写恒成功, 只有真正往返才能发现黑洞。
     * 失败/超时都只标记 [PooledSession.suspect], 不直接重建 —— 服务器禁用 exec 或命令卡住时
     * 不能误杀健康会话; 真正的重建由「通道失败 + suspect」判定触发 (见 createDirectChannel)。
     *
     * @return [JschSshClient.ROUND_TRIP_OK] 成功; [JschSshClient.ROUND_TRIP_FAILED] 超时/黑洞 (→ 标 suspect);
     *   [JschSshClient.ROUND_TRIP_UNAVAILABLE] 服务器禁用 exec, **秒内**被 channel-open-failure 拒绝。
     *   UNAVAILABLE 绝不能算失败: exec 受限的服务器上若照常标 suspect, suspect 会常驻为 true,
     *   于是任意一次正常的「远端连不上目标」都凑成 `sessionDead` → 整池重建雪崩。
     */
    suspend fun verifyRoundTrip(pooled: PooledSession): Int {
        val session = pooled.session
        val probe =
            pooled.scope.async<Int>(Dispatchers.IO) {
                var ch: com.jcraft.jsch.ChannelExec? = null
                val startedAt = System.currentTimeMillis()
                try {
                    ch = session.openChannel("exec") as com.jcraft.jsch.ChannelExec
                    ch.setCommand("true")
                    ch.setInputStream(null)
                    ch.setOutputStream(java.io.ByteArrayOutputStream())
                    ch.setErrStream(java.io.ByteArrayOutputStream())
                    ch.connect(HEARTBEAT_EXEC_TIMEOUT_MS)
                    // connect 能等到通道建立并收到收发 = 真正的往返证据 (exit-status 不必等,
                    // 'true' 在部分受限 shell 上拿不到, 但通道能开就足以证明会话活着)
                    JschSshClient.ROUND_TRIP_OK
                } catch (e: CancellationException) {
                    // 探针被取消 (会话重建/上层超时): 不能把它折算成一次"探活失败"
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "round-trip heartbeat failed: ${e.message}")
                    // 撑到慢失败阈值 = 服务器没回应 (黑洞); 秒级被拒 = 服务器不支持 exec。
                    // 判据见 RoundTripProbe (纯逻辑 + 单测): 秒级拒绝绝不能标 suspect。
                    val elapsedMs = System.currentTimeMillis() - startedAt
                    if (RoundTripProbe.isBlackHole(elapsedMs, e.message, ROUND_TRIP_SLOW_FAIL_MS)) {
                        JschSshClient.ROUND_TRIP_FAILED
                    } else {
                        JschSshClient.ROUND_TRIP_UNAVAILABLE
                    }
                } finally {
                    // 成功/异常两条路径都必须释放 exec 通道, 否则通道残留在会话上 (JSch 静态 pool 泄漏)
                    runCatching { ch?.disconnect() }
                }
            }
        return awaitOrCancel(probe, HEARTBEAT_EXEC_TIMEOUT_MS * 2L) ?: JschSshClient.ROUND_TRIP_FAILED
    }

    /**
     * 等一个阻塞探活/查询的结果: 超时返回 **null**, 且无论成功/超时都取消未完成的协程。
     *
     * exec/查询阻塞在 socket 上, `withTimeout` 中断不了阻塞调用, 但必须取消 `probe` (Job 取消可打断
     * 挂起中的等待) 避免协程句柄长期留存; 阻塞的 IO 线程在 socket 超时后自会结束。
     * 抽为独立函数便于单测用短超时锁死"超时必取消"语义 (无需等真实 10s 超时)。
     */
    suspend fun <T> awaitOrCancel(
        probe: Deferred<T>,
        timeoutMs: Long,
    ): T? =
        try {
            withTimeoutOrNull(timeoutMs) { probe.await() }
        } finally {
            if (!probe.isCompleted) probe.cancel()
        }

    /**
     * 一次心跳确认会话写路径是否可用。
     * 注意: 静默黑洞 (中间设备静默丢包) 下本地 socket 写恒成功, 这里仍返回 true ——
     * 那类死亡由**往返探活** ([verifyRoundTrip], exec 通道 channel-open 必须收到服务端
     * 确认才能返回) 发现。**不要**改用 JSch 原生 `setServerAliveInterval`: 它做的是
     * 单向 keepalive 消息, 黑洞下同样永远"成功", 且历史上被误设成 30ms 间隔,
     * 高频小包 20s 后被中间设备 RST。
     */
    fun isSessionWritable(pooled: PooledSession): Boolean =
        try {
            pooled.session.sendKeepAliveMsg()
            true
        } catch (e: Exception) {
            Log.w(TAG, "session heartbeat probe failed: ${e.message}")
            false
        }
}
