package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ProfileLimits
import kotlin.math.abs
import kotlin.math.ceil

/** 自动优化产生的一条应用上限变更。 */
data class AutoCapChange(
    val uid: Int,
    val maxConns: Int,
    /** true = 新建/上调; false = 撤销 (长期明显用不到) */
    val create: Boolean,
    val reason: AutoReason,
)

enum class AutoReason {
    /** 峰值高 (≥ [AutoTuner.AUTO_CAP_PEAK_THRESHOLD]) 且没有上限: 按峰值 + 余量自动设一条。 */
    PEAK,

    /** 已有自动上限但连续窗口内峰值远低于它: 撤销, 回到跟随分类。 */
    UNUSED,
}

/**
 * 自动优化 (P0-P3 的"智能化"层) —— **纯逻辑**, 可 JVM 单测。
 *
 * 设计原则:
 * 1. **默认开启、可一键关**: 用户只在"系统判断错了"时才手动接管, 而不是先手工配一遍;
 * 2. **每次只动一点点**: 分类配额与当前值混合 (70% 观测 + 30% 现状) 且变化 < 5 个百分点不落库,
 *    避免"看一次页面改一次";
 * 3. **只升不降应用上限**: 与 [UsageRecommendation] 同一条反 ratchet 纪律;
 * 4. **不碰手动值**: `source=MANUAL` 的应用上限由用户锁定, 自动逻辑既不创建也不撤销;
 * 5. **可解释**: 每个决定带 [AutoReason]/百分比, UI 直接展示"为什么".
 */
object AutoTuner {
    /** 分类配额最少要累计这么多连接才敢自动调整。 */
    const val MIN_SAMPLES: Long = 50

    /** 单个分类占比下限 (与 UI 的 MIN_PERCENT 一致)。 */
    const val MIN_PERCENT: Int = 5

    /** 变化小于该值不落库 (防抖)。 */
    const val QUOTA_DELTA_THRESHOLD: Int = 5

    /** 峰值达到该值才值得给单应用设上限 (低于它全局配额足够)。 */
    const val AUTO_CAP_PEAK_THRESHOLD: Int = 8

    /** 自动上限相对峰值的余量。 */
    const val AUTO_CAP_HEADROOM: Int = 2

    /** 自动上限被"明显用不到"的判据: 峰值 ≤ 上限的一半, 且样本足够。 */
    const val UNUSED_RATIO: Int = 2

    /**
     * 按实际连接分布重新分配分类份额。
     *
     * @param categoryConns 窗口内每类连接数
     * @param current 当前配额 (含保底)
     * @param limits 当前档位 (要拿 maxConnections 与保底约束)
     * @return null = 样本不足 / 无显著变化 / 结果不自洽 (调用方保持现状)
     */
    fun quotasFromUsage(
        categoryConns: Map<AppCategory, Long>,
        current: Map<AppCategory, CategoryQuota>,
        limits: ProfileLimits,
    ): Map<AppCategory, CategoryQuota>? {
        val total = categoryConns.values.sum()
        if (total < MIN_SAMPLES) return null
        val blended =
            AppCategory.entries.associateWith { category ->
                val observed = (categoryConns[category] ?: 0L) * 100.0 / total
                val now = (current[category]?.percent ?: 0).toDouble()
                0.7 * observed + 0.3 * now
            }
        val normalized = allocate(blended, current, limits) ?: return null
        val changed =
            AppCategory.entries.any { category ->
                abs((normalized[category]?.percent ?: 0) - (current[category]?.percent ?: 0)) >=
                    QUOTA_DELTA_THRESHOLD
            }
        if (!changed) return null
        return if (limits.validateQuotas(normalized) == null) normalized else null
    }

    /**
     * 单应用上限的自动创建/撤销。
     *
     * @param summaries 窗口内的应用用量
     * @param currentCaps 已生效的上限 (uid → cap)
     * @param manualUids 用户手动锁定过的 uid (不自动改)
     * @param categoryOf uid → 分类 (配额份额用于判断"是不是大户")
     */
    @Suppress("LongParameterList") // 纯函数入参: 摘要/现状/锁定集合/分类函数/档位/配额
    fun appCapChanges(
        summaries: List<AppUsageSummary>,
        currentCaps: Map<Int, Int>,
        manualUids: Set<Int>,
        categoryOf: (Int) -> AppCategory,
        limits: ProfileLimits,
        quotas: Map<AppCategory, CategoryQuota>,
    ): List<AutoCapChange> {
        val out = ArrayList<AutoCapChange>()
        for (summary in summaries) {
            val eligible =
                summary.uid !in manualUids &&
                    summary.conns >= UsageRecommendation.MIN_CONNS &&
                    summary.days >= UsageRecommendation.MIN_DAYS
            if (!eligible) {
                // 手动锁定的值不动; 样本不足不猜
            } else {
                val current = currentCaps[summary.uid] ?: 0
                if (current <= 0) {
                    if (summary.peakConns >= AUTO_CAP_PEAK_THRESHOLD &&
                        isBigUser(summary, categoryOf, limits, quotas)
                    ) {
                        out +=
                            AutoCapChange(
                                uid = summary.uid,
                                maxConns = summary.peakConns + AUTO_CAP_HEADROOM,
                                create = true,
                                reason = AutoReason.PEAK,
                            )
                    }
                } else if (summary.peakConns * UNUSED_RATIO <= current) {
                    // 连续窗口都只用到上限的一半 → 撤销自动上限 (手动值已被 manualUids 挡掉)
                    out += AutoCapChange(uid = summary.uid, maxConns = -1, create = false, reason = AutoReason.UNUSED)
                }
            }
        }
        return out
    }

    /**
     * 只对"自动分类为 OTHER"的应用做流量形状归类 (误判成本最低: OTHER 只拿 5% 份额)。
     *
     * 形状判据:
     * - 平均每连接 > 2MB 且连接数不多 → 下载;
     * - 连接数多、平均每连接 < 256KB → 浏览器;
     * - 平均连接寿命 > 5 分钟且平均每连接 < 256KB → 社交通讯 (长连接保活形态)。
     */
    fun categoryForUnknown(summary: AppUsageSummary): AppCategory? {
        if (summary.conns <= 0) return null
        val bytesPerConn = summary.totalBytes / summary.conns
        val avgLifetimeMs = summary.activeMs / summary.conns
        return when {
            bytesPerConn > 2L * 1024 * 1024 -> AppCategory.DOWNLOAD
            avgLifetimeMs > 5 * 60 * 1000L && bytesPerConn < 256L * 1024 -> AppCategory.SOCIAL
            summary.conns >= 50 && bytesPerConn < 256L * 1024 -> AppCategory.BROWSER
            else -> null
        }
    }

    /** 该应用在本分类里是不是"大户" (峰值占分类份额一半以上, 或占用分类连接数 10%+)。 */
    private fun isBigUser(
        summary: AppUsageSummary,
        categoryOf: (Int) -> AppCategory,
        limits: ProfileLimits,
        quotas: Map<AppCategory, CategoryQuota>,
    ): Boolean {
        val category = categoryOf(summary.uid)
        val percent = quotas[category]?.percent ?: (100 / AppCategory.entries.size)
        val share = (limits.maxConnections * percent / 100).coerceAtLeast(1)
        return summary.peakConns * 2 >= share
    }

    /**
     * 把权重分配成整数百分比: 每类先拿 [MIN_PERCENT], 其余按权重比例分配, 舍入误差给最大的一类;
     * 最后按保底 (`minConns` 对应的最小份额) 抬升, 差额从最大的一类扣。
     */
    private fun allocate(
        weights: Map<AppCategory, Double>,
        current: Map<AppCategory, CategoryQuota>,
        limits: ProfileLimits,
    ): Map<AppCategory, CategoryQuota>? {
        val categories = AppCategory.entries
        val weightSum = weights.values.sum().takeIf { it > 0 } ?: return null

        // 1) 按权重归一化到 100, 先取整, 余数按小数部分从大到小补
        val exact = HashMap<AppCategory, Double>()
        val pct = HashMap<AppCategory, Int>()
        categories.forEach { category ->
            val value = (weights[category] ?: 0.0) * 100.0 / weightSum
            exact[category] = value
            pct[category] = value.toInt()
        }
        var rest = 100 - pct.values.sum()
        while (rest > 0) {
            val next = categories.maxByOrNull { (exact.getValue(it)) - (pct[it] ?: 0) } ?: break
            pct[next] = (pct[next] ?: 0) + 1
            rest--
        }

        // 2) 每类至少 MIN_PERCENT: 差额从当前最大的一类扣 (扣完仍不低于 MIN_PERCENT)
        categories.forEach { category ->
            val value = pct[category] ?: 0
            if (value < MIN_PERCENT) {
                val deficit = MIN_PERCENT - value
                val donor =
                    categories
                        .filter { it != category }
                        .maxByOrNull { pct[it] ?: 0 }
                        ?: return null
                pct[category] = MIN_PERCENT
                pct[donor] = ((pct[donor] ?: 0) - deficit).coerceAtLeast(MIN_PERCENT)
            }
        }

        // 3) 保底约束 (minConns 对应的最小份额): 不足的抬到下限, 差额从最大的一类扣
        categories.forEach { category ->
            val floor = current[category]?.minConns ?: 0
            val minPct = ceil(floor * 100.0 / limits.maxConnections).toInt().coerceAtLeast(MIN_PERCENT)
            val value = pct[category] ?: 0
            if (value < minPct) {
                val deficit = minPct - value
                val donor =
                    categories
                        .filter { it != category }
                        .maxByOrNull { pct[it] ?: 0 }
                        ?: return null
                pct[category] = minPct
                pct[donor] = ((pct[donor] ?: 0) - deficit).coerceAtLeast(MIN_PERCENT)
            }
        }

        // 4) 收尾: 总和必须是 100 (上面的扣减可能让最大值又低于 MIN_PERCENT, 统一修正到最大的一类)
        val sum = pct.values.sum()
        if (sum != 100) {
            val adjust = categories.maxByOrNull { pct[it] ?: 0 } ?: return null
            pct[adjust] = (pct[adjust] ?: 0) + (100 - sum)
        }
        return categories.associateWith { category ->
            CategoryQuota(
                percent = pct.getValue(category),
                minConns = current[category]?.minConns ?: 0,
            )
        }
    }
}
