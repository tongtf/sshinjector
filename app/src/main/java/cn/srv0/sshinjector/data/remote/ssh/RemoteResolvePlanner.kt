package cn.srv0.sshinjector.data.remote.ssh

import cn.srv0.sshinjector.domain.vpn.RemoteResolveOutcome

/**
 * 远端解析的**候选遍历与预算决策** (纯逻辑, 可 JVM 单测)。
 *
 * 生产实现里真正的 I/O 是"池内会话 × 公共 DNS"的 `direct-tcpip` 查询; 这里只保留三条最贵的语义:
 *
 * 1. **两层预算**: 总预算 [totalTimeoutMs] 与单候选份额 [attemptTimeoutMs] 必须同时存在。
 *    只留总预算 → 首个候选能把它吃光; 只留份额 → 首个候选失败就放弃 (见 `createDirectChannel`
 *    同类教训, 真机曾出现"池里三个健康会话一次都没试过")。
 * 2. **按 会话 → DNS 的顺序轮换**: `Unavailable` (通道打不开 / 53 出网被禁 / 无记录) 必须换下一个
 *    候选继续; 只有最后一次仍失败才把最后一条人话 detail 交给调用方。
 * 3. **黑洞立刻收工**: `Failed` (通道开着却一个字节不回) 不拿别的候选陪跑; 单候选 await 超时
 *    (`null`) 同样直接归 `Failed` —— 对端连不连得通已经由本次超时说明, 继续试只是把 5s 预算烧完。
 *
 * `probe` 返回 `null` 表示"这次尝试没有在预算内回来"; 生产侧由 `awaitOrCancel` 实现, 单测里可以
 * 直接返回 null / 预置结果, 不需要真 SSH / 真 DNS / 真等待。
 */
internal object RemoteResolvePlanner {
    // 6 个参数 = 候选数 + DNS 列表 + 两层预算 + 时钟 + 探针; 抽 holder 只是把参数堆到别处,
    // 纯函数保持扁平更好读 (与 SessionTeardown 的构造参数取舍一致)。
    @Suppress("LongParameterList")
    suspend fun resolve(
        candidateCount: Int,
        dnsServers: List<String>,
        totalTimeoutMs: Long,
        attemptTimeoutMs: Long,
        nowMs: () -> Long = System::currentTimeMillis,
        probe: suspend (candidateIndex: Int, server: String, attemptMs: Long) -> RemoteResolveOutcome?,
    ): RemoteResolveOutcome {
        val deadlineAt = nowMs() + totalTimeoutMs
        var lastDetail = "无可用候选"
        for (index in 0 until candidateCount) {
            for (server in dnsServers) {
                val left = deadlineAt - nowMs()
                if (left <= 0) {
                    return RemoteResolveOutcome.Failed("总预算 ${totalTimeoutMs}ms 用尽 ($lastDetail)")
                }
                val attemptMs = minOf(left, attemptTimeoutMs)
                when (val outcome = probe(index, server, attemptMs)) {
                    null -> return RemoteResolveOutcome.Failed("查询无响应 ($server 撑满 ${attemptMs}ms)")
                    is RemoteResolveOutcome.Ok -> return outcome
                    is RemoteResolveOutcome.Unavailable -> lastDetail = outcome.detail
                    is RemoteResolveOutcome.Failed -> return outcome
                }
            }
        }
        return RemoteResolveOutcome.Unavailable(lastDetail)
    }
}
