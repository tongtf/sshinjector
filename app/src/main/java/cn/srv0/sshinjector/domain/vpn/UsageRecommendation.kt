package cn.srv0.sshinjector.domain.vpn

/**
 * 推荐结果的成因 —— 文本留给 UI 做 i18n, 这里只给出可判读的枚举。
 */
enum class RecommendationKind {
    /** 该应用还没有单独上限: 按历史峰值+余量给出初始值。 */
    INITIAL,

    /** 已有上限但历史峰值已经顶到它: 只**上调**, 绝不因为"受限后的峰值"而往下砍。 */
    RAISE,
}

data class AppRecommendation(
    val uid: Int,
    val pkg: String?,
    val currentMaxConns: Int,
    val suggestedMaxConns: Int,
    val peakConns: Int,
    val days: Int,
    val conns: Int,
    val kind: RecommendationKind,
)

/**
 * 单应用连接上限推荐 (P3) —— 纯函数, 可 JVM 单测。
 *
 * 三条纪律 (设计复核后定案):
 * 1. **只升不降**: 推荐值基于"观测峰值 + 余量"。如果上限正在生效, 峰值天然被封顶, 再按峰值往下推
 *    会逐轮收紧把应用夹死 (ratchet)。所以只在 `suggested > current` 时出建议, 下调永远由用户手动做;
 * 2. **样本门槛**: 至少 [MIN_DAYS] 天、[MIN_CONNS] 次连接、[MIN_BYTES] 流量, 否则"数据不足"不推荐;
 * 3. **有下限**: 单应用上限不低于 [FLOOR] 条 (浏览器类并发天生高, 4 条是能用的最低值)。
 */
object UsageRecommendation {
    const val MIN_DAYS: Int = 3
    const val MIN_CONNS: Int = 20
    const val MIN_BYTES: Long = 10L * 1024 * 1024

    /**
     * 单应用上限的绝对下限。
     *
     * 注意: 当前 [HEADROOM_INITIAL] 也是 4, 所以本项**在任何峰值下都不会单独生效**
     * (`peak + 4 >= 4` 恒成立) —— 它是安全网, 不是一条能独立触发的分支。只有把
     * [HEADROOM_INITIAL] 调到 4 以下时它才真正兜底 (单测只能钉住"不低于 FLOOR"这一性质)。
     */
    const val FLOOR: Int = 4

    /** 无上限时按峰值留的余量; 已有上限时留的余量 (上调判断用)。 */
    private const val HEADROOM_INITIAL = 4
    private const val HEADROOM_RAISE = 2

    fun eligible(summary: AppUsageSummary): Boolean =
        summary.days >= MIN_DAYS && summary.conns >= MIN_CONNS && summary.totalBytes >= MIN_BYTES

    /**
     * @param summaries 窗口内聚合后的用量 (按 uid 聚合)
     * @param currentCaps 已生效的单应用上限 (uid -> cap); 不在表里 = 跟随分类
     */
    fun recommend(
        summaries: List<AppUsageSummary>,
        currentCaps: Map<Int, Int>,
        manualUids: Set<Int> = emptySet(),
    ): List<AppRecommendation> {
        val out = ArrayList<AppRecommendation>()
        for (summary in summaries) {
            if (summary.uid in manualUids) continue
            if (!eligible(summary)) {
                // 样本不足: 不出建议 (避免"2 天数据"把上限定死)
            } else {
                val current = currentCaps[summary.uid] ?: 0
                val kind: RecommendationKind
                val suggested: Int
                if (current <= 0) {
                    kind = RecommendationKind.INITIAL
                    suggested = maxOf(FLOOR, summary.peakConns + HEADROOM_INITIAL)
                } else {
                    kind = RecommendationKind.RAISE
                    suggested = maxOf(current, summary.peakConns + HEADROOM_RAISE)
                }
                if (suggested > current) {
                    out +=
                        AppRecommendation(
                            uid = summary.uid,
                            pkg = summary.pkg,
                            currentMaxConns = current,
                            suggestedMaxConns = suggested,
                            peakConns = summary.peakConns,
                            days = summary.days,
                            conns = summary.conns,
                            kind = kind,
                        )
                }
            }
        }
        out.sortByDescending { it.suggestedMaxConns - it.currentMaxConns }
        return out
    }
}
