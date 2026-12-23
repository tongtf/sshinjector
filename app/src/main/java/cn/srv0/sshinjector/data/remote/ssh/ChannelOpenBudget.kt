package cn.srv0.sshinjector.data.remote.ssh

/**
 * `createDirectChannel` 候选循环的预算算术与「坏会话后置」判据 (纯逻辑, 单测锁死)。
 *
 * 为什么要单独抽出来: 曾经把「总预算 / 候选数」**当成总预算**用
 * (`budgetLeft = connectStartedAt + share - now`), 于是首个候选吃满 3s 后预算就耗尽 →
 * `break` → 后面两个健康会话**一次都没试过**, 客户端只等到 `rep=5`。
 * 真机日志里就是 `SSH 通道打开失败 · www.google.com:443 — channel is not opened.` +
 * 3s 后 `SOCKS 连接被拒`, 而同一时刻其它连接的建连只要 60~100ms (会话是好的)。
 */
internal object ChannelOpenBudget {
    /** 「开通道迟滞」后的**后置**时长: 期内该会话排在候选最后 (仍会试, 只是不再优先)。 */
    const val STALL_DEMOTE_MS = 30_000L

    /**
     * 单候选 `channel.connect` 的超时 (毫秒) = `min(候选份额, 剩余总预算, 硬上限)`。
     * 返回 `<= 0` 表示总预算已耗尽, 调用方**必须停止**尝试后续候选。
     */
    fun attemptTimeoutMs(
        deadlineAtMs: Long,
        nowMs: Long,
        shareMs: Long,
        maxMs: Long,
    ): Long = minOf(maxMs, shareMs, deadlineAtMs - nowMs)

    /** 最近 [STALL_DEMOTE_MS] 内发生过开通道超时 → 排序后置 (`lastStallAtMs == 0` = 从未)。 */
    fun isRecentlyStalled(
        lastStallAtMs: Long,
        nowMs: Long,
    ): Boolean = lastStallAtMs > 0L && nowMs - lastStallAtMs < STALL_DEMOTE_MS

    /**
     * 「所有候选都被秒拒」判据: 试满了全部候选, 且**没有一次**拖到迟滞阈值。
     *
     * 与「等不到 OPEN_CONFIRMATION 的超时」必须分开 —— JSch 对两种情况抛的是**同一条**
     * `channel is not opened.`, 只能按耗时归类:
     * - 秒拒 = 服务器立刻回 `CHANNEL_OPEN_FAILURE`, 绝大多数是**目标域名在服务器上解析不出来**
     *   (假 IP 模式把任何 A 查询都回成 198.18.x.x, 客户端照常建连, 而真实 DNS 本该回 NXDOMAIN)
     *   → 「目标不存在」, 不是本栈故障, 按 INFO 记录 (真机: `update.kiwibrowser.com.unused` 3/3 全 124ms);
     * - 拖到迟滞阈值 = 会话读线程被堵/服务器没把目标连上 → 才是需要 ERROR 的通道故障。
     *
     * `attempted < candidateCount` (总预算耗尽提前 `break`) 不算秒拒 —— 那说明至少有一次拖住了。
     */
    fun isFastRejectOnAllCandidates(
        attempted: Int,
        candidateCount: Int,
        stalledAny: Boolean,
    ): Boolean = candidateCount > 0 && attempted == candidateCount && !stalledAny
}
