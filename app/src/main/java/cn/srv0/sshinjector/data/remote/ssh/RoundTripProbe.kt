package cn.srv0.sshinjector.data.remote.ssh

/**
 * 往返探活失败后 "黑洞 vs 服务器禁用 exec" 的判定 (纯逻辑, 可 JVM 单测)。
 *
 * 关键不变量: **秒级 exec 被拒 ≠ 黑洞**。加固过的服务器 (`ChrootDirectory` + `nologin`,
 * 或 `ForceCommand /bin/false`) 会用 `CHANNEL_OPEN_FAILURE` 秒拒 exec, 但会话本身完全健康;
 * 若把它算成 `FAILED` 就会置 `PooledSession.suspect`, 而任意一次正常的"目标层连不上"都能
 * 凑成 `sessionDead` → 整池重建雪崩 (真机曾出现"下载全挂 + 反复重建")。
 *
 * 只有「撑满慢失败阈值」或「异常里明确带 timeout」才是黑洞; 其余秒级失败归
 * `ROUND_TRIP_UNAVAILABLE` (服务器禁用 exec, 丢一个探活手段而已)。
 *
 * 生产里 2.5s 阈值需要真的等, 无法在单测快速复现 —— 所以把判据单独抽出来, 用显式
 * `elapsedMs` 钉住边界。
 */
internal object RoundTripProbe {
    fun isBlackHole(
        elapsedMs: Long,
        message: String?,
        slowFailMs: Long,
    ): Boolean = elapsedMs >= slowFailMs || message?.contains("timeout", ignoreCase = true) == true
}
