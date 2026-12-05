package cn.srv0.sshinjector.domain.vpn

/**
 * SSH 池失败后的重连决策 (纯逻辑, 可 JVM 单测)。
 *
 * 背景: 服务器持续不可达时, `connectionState` 会一直停在 `Failed`, 若每次失败都立刻重连,
 * 就会变成无限重连风暴 (CPU/流量/服务端 sshd `MaxStartups` 三重压力)。真实实现里这段判定
 * 曾和 Android 回调、`System.currentTimeMillis()`、协程调度搅在一起, 无法单测 ——
 * 抽成纯函数后可以逐条钉住边界 (首次失败 / 窗口内 / 恰好到点 / 时钟回拨)。
 */
sealed interface PoolFailReconnectDecision {
    /** 池健康, 或当前不允许重连 (未连接 / 重连在途 / 无当前服务器): 什么都不做。 */
    data object NotApplicable : PoolFailReconnectDecision

    /** 退避窗口已过: 立刻重连, 并记录本次重连时刻。 */
    data object ReconnectNow : PoolFailReconnectDecision

    /** 仍在退避窗口内: 排一次 [delayMs] 后的补跑 (StateFlow 不会重发 Failed, 不补跑就永久丢)。 */
    data class RetryIn(
        val delayMs: Long,
    ) : PoolFailReconnectDecision
}

/** 池失败重连的最小间隔; 与旧 `SshVpnService.POOL_FAIL_RECONNECT_BACKOFF_MS` 同值。 */
const val POOL_FAIL_RECONNECT_BACKOFF_MS = 10_000L

/**
 * @param poolFailed `connectionState == Failed`
 * @param canReconnect `isVpnRunning() && !isReconnecting && currentServer != null`
 * @param nowMs 当前时刻 (`System.currentTimeMillis()`)
 * @param lastReconnectAtMs 上一次池失败重连的时刻; `0` = 本次会话还没重连过
 * @param backoffMs 退避窗口; `<= 0` 视为"不设窗口"(防御性, 生产恒为 10s)
 */
fun decidePoolFailReconnect(
    poolFailed: Boolean,
    canReconnect: Boolean,
    nowMs: Long,
    lastReconnectAtMs: Long,
    backoffMs: Long = POOL_FAIL_RECONNECT_BACKOFF_MS,
): PoolFailReconnectDecision {
    if (!poolFailed || !canReconnect) return PoolFailReconnectDecision.NotApplicable
    if (backoffMs <= 0L) return PoolFailReconnectDecision.ReconnectNow
    // 时钟回拨 (NTP/手动改时间) 时 elapsed 可能为负: 按 0 处理, 宁可再等一个完整窗口,
    // 也不要因为倒退把"窗口结束"推迟到很久以后 (更不要当成已到点造成风暴)。
    val elapsedMs = (nowMs - lastReconnectAtMs).coerceAtLeast(0L)
    return if (elapsedMs >= backoffMs) {
        PoolFailReconnectDecision.ReconnectNow
    } else {
        PoolFailReconnectDecision.RetryIn(backoffMs - elapsedMs)
    }
}
