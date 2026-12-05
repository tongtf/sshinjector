package cn.srv0.sshinjector.data.remote.ssh

/**
 * `createDirectChannel` / `resolveIps` 共用的**候选过滤与排序** (纯逻辑, 可 JVM 单测)。
 *
 * 为什么要单独抽出来: 这段语义原本在两条路径各写一遍 (`createDirectChannel` 的轮询列表与
 * `resolveIps` 的池快照), 必须**逐字一致**才安全:
 * 1. 只留 `session.isConnected && healthy` —— 池里可能还留着断开瞬间的条目;
 * 2. 最近 [ChannelOpenBudget.STALL_DEMOTE_MS] 内开通道**超时**的会话排最后 —— 它失败后
 *    `activeChannels` 反而更低, 只按活跃数排序等于"越坏越优先", 同一个坏会话会把整个
 *    通道预算反复烧光 (真机 25s 内 3 次 3s 超时落在同一批候选);
 * 3. 其余按 `activeChannels` 升序, 让负载轻的会话先试;
 * 4. `sortedWith` 是**稳定排序**: 同等条件下保持调用方给的顺序
 *    (`createDirectChannel` 依赖这一点保留轮询起点的公平性)。
 *
 * `resolveIps` 少吃一次 `activeChannels` 的亏没关系, 但"超时会话后置"必须和开通道一致 ——
 * 远端解析跑在同一个会话读线程上, 塞给坏会话同样是烧预算。
 */
internal object ChannelCandidateOrdering {
    fun filterAndOrder(
        sessions: List<PooledSession>,
        nowMs: Long,
    ): List<PooledSession> =
        sessions
            .filter { it.session.isConnected && it.healthy }
            .sortedWith(comparator(nowMs))

    fun comparator(nowMs: Long): Comparator<PooledSession> =
        compareBy(
            { ChannelOpenBudget.isRecentlyStalled(it.lastOpenStallAtMs, nowMs) },
            { it.activeChannels.get() },
        )
}
