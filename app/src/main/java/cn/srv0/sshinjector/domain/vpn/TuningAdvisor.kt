package cn.srv0.sshinjector.domain.vpn

import androidx.annotation.StringRes
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ProfileLimits
import cn.srv0.sshinjector.domain.model.ResourceTier

/** 建议方向 (UI 用颜色/箭头区分)。 */
enum class TuningDirection {
    UP,
    DOWN,
    KEEP,
    MANUAL,
}

/** 一条可读的“为什么这么调”的依据。 */
data class TuningSignal(
    @StringRes val messageRes: Int,
    val args: List<Any> = emptyList(),
    val direction: TuningDirection,
)

/**
 * 一键资源调优建议 (2026-12)。
 *
 * 输入只有**历史用量 + 当前档位/配额/上限 + 设备内存**，不依赖 adb 或实时日志：用户点一次
 * 就能得到“升/降档、连接上限、分类配额、单应用上限”的具体建议并一键应用。
 *
 * 日志判读的方向在 UI/帮助里单独说明（例如「回程缓存溢出」→ 调大 pendingReturn），
 * 本类负责把这些方向变成**可执行的数值**，而不是让人自己算。
 */
data class TuningReport(
    val suggestedTier: ResourceTier,
    val suggestedMaxConns: Int,
    val suggestedLimits: ProfileLimits,
    val suggestedQuotas: Map<AppCategory, CategoryQuota>,
    /** uid → 新上限；-1 = 撤销自动上限。 */
    val capChanges: Map<Int, Int>,
    val signals: List<TuningSignal>,
    val hasData: Boolean,
)

object TuningAdvisor {
    private const val MIN_CONNS = 20
    private const val UPGRADE_CONN_RATIO = 0.85
    private const val DOWNGRADE_CONN_RATIO = 0.40
    private const val UPGRADE_BYTES = 1536L * 1024 * 1024
    private const val DOWNGRADE_BYTES = 128L * 1024 * 1024
    private const val CUSTOM_HEADROOM = 8

    @Suppress("LongParameterList", "CyclomaticComplexMethod", "LongMethod") // 一次性输入: 用量/当前配置/设备能力
    fun advise(
        usage: List<AppUsageSummary>,
        currentTier: ResourceTier,
        currentLimits: ProfileLimits,
        currentQuotas: Map<AppCategory, CategoryQuota>,
        currentCaps: Map<Int, Int>,
        manualAppUids: Set<Int>,
        manualQuotas: Boolean,
        autoOptimize: Boolean,
        lowRamDevice: Boolean,
        memoryClassMb: Int,
        categoryOf: (Int) -> AppCategory,
    ): TuningReport {
        val totalConns = usage.sumOf { it.conns }
        val totalBytes = usage.sumOf { it.totalBytes }
        val peak = usage.maxOfOrNull { it.peakConns } ?: 0
        val hasData = usage.isNotEmpty() && totalConns >= MIN_CONNS

        val suggestedTier =
            if (!hasData) {
                currentTier
            } else {
                val cap = currentLimits.maxConnections
                when {
                    lowRamDevice || memoryClassMb <= 256 -> ResourceTier.LITE
                    peak >= cap * UPGRADE_CONN_RATIO || totalBytes >= UPGRADE_BYTES -> ResourceTier.BULK
                    currentTier == ResourceTier.BULK &&
                        peak <= cap * DOWNGRADE_CONN_RATIO &&
                        totalBytes <= DOWNGRADE_BYTES -> ResourceTier.DAY
                    currentTier == ResourceTier.DAY &&
                        peak <= ResourceTier.LITE.preset().maxConnections / 2 &&
                        totalBytes <= DOWNGRADE_BYTES -> ResourceTier.LITE
                    else -> currentTier
                }
            }

        val base = suggestedTier.preset()
        val suggestedMax =
            if (suggestedTier == ResourceTier.CUSTOM) {
                if (!hasData) {
                    // 无数据时保留用户自定义容量, 不能把 120 悄悄降到 48
                    currentLimits.maxConnections
                } else {
                    (peak + CUSTOM_HEADROOM).coerceIn(ResourceProfileConstants.MIN_CUSTOM, SshIoDispatcher.MAX_THREADS)
                }
            } else {
                base.maxConnections
            }
        val limits =
            if (suggestedTier == ResourceTier.CUSTOM) {
                // CUSTOM 的 preset() 是 DAY: 必须基于 currentLimits, 否则一键应用会把
                // windowScale/pendingReturnBytes/buffer 等自定义参数全部重置成 DAY
                currentLimits.copy(maxConnections = suggestedMax)
            } else {
                base
            }

        val categoryConns =
            usage.groupBy { categoryOf(it.uid) }.mapValues { entry -> entry.value.sumOf { it.conns }.toLong() }
        val suggestedQuotas =
            if (!manualQuotas && hasData) {
                AutoTuner.quotasFromUsage(categoryConns, currentQuotas, limits)
                    ?: if (suggestedTier != currentTier) suggestedTier.defaultQuotas() else currentQuotas
            } else {
                currentQuotas
            }

        val capChanges =
            if (!hasData) {
                emptyMap()
            } else {
                val changes =
                    AutoTuner
                        .appCapChanges(
                            summaries = usage,
                            currentCaps = currentCaps,
                            manualUids = manualAppUids,
                            categoryOf = categoryOf,
                            limits = limits,
                            quotas = suggestedQuotas,
                        ).associate { it.uid to it.maxConns }
                        .toMutableMap()
                // AutoTuner 只管"新建/撤销"; 已有上限的**只升不降**由 UsageRecommendation 负责。
                val recs =
                    UsageRecommendation.recommend(
                        summaries = usage,
                        currentCaps = currentCaps,
                        manualUids = manualAppUids,
                    )
                for (rec in recs) {
                    if (rec.uid !in changes && rec.suggestedMaxConns > (currentCaps[rec.uid] ?: 0)) {
                        changes[rec.uid] = rec.suggestedMaxConns
                    }
                }
                changes
            }

        val signals = mutableListOf<TuningSignal>()
        if (!hasData) {
            signals += TuningSignal(R.string.tuning_signal_no_data, direction = TuningDirection.KEEP)
        } else {
            if (peak >= currentLimits.maxConnections * UPGRADE_CONN_RATIO) {
                signals +=
                    TuningSignal(
                        R.string.tuning_signal_cap_up,
                        listOf(peak, currentLimits.maxConnections),
                        TuningDirection.UP,
                    )
            } else if (peak <= currentLimits.maxConnections * DOWNGRADE_CONN_RATIO) {
                signals +=
                    TuningSignal(
                        R.string.tuning_signal_cap_down,
                        listOf(peak, currentLimits.maxConnections),
                        TuningDirection.DOWN,
                    )
            } else {
                signals += TuningSignal(R.string.tuning_signal_keep, direction = TuningDirection.KEEP)
            }
            if (suggestedTier != currentTier) {
                signals +=
                    TuningSignal(
                        if (suggestedTier.ordinal > currentTier.ordinal) {
                            R.string.tuning_signal_tier_up
                        } else {
                            R.string.tuning_signal_tier_down
                        },
                        listOf(labelFor(currentTier), labelFor(suggestedTier)),
                        if (suggestedTier.ordinal > currentTier.ordinal) {
                            TuningDirection.UP
                        } else {
                            TuningDirection.DOWN
                        },
                    )
            }
            val raised =
                capChanges.count { (uid, cap) ->
                    cap > 0 && (currentCaps[uid] ?: 0) > 0 && cap > currentCaps[uid]!!
                }
            if (raised > 0) {
                signals +=
                    TuningSignal(
                        cn.srv0.sshinjector.R.string.tuning_signal_caps_raise,
                        listOf(raised),
                        TuningDirection.UP,
                    )
            }
            if (capChanges.any { it.value > 0 && (currentCaps[it.key] ?: 0) <= 0 }) {
                signals +=
                    TuningSignal(
                        R.string.tuning_signal_caps_create,
                        listOf(capChanges.count { it.value > 0 && (currentCaps[it.key] ?: 0) <= 0 }),
                        TuningDirection.UP,
                    )
            }
            if (capChanges.any { it.value < 0 }) {
                signals +=
                    TuningSignal(
                        R.string.tuning_signal_caps_revoke,
                        listOf(capChanges.count { it.value < 0 }),
                        TuningDirection.DOWN,
                    )
            }
        }
        if (manualQuotas) {
            signals += TuningSignal(R.string.tuning_signal_quotas_manual, direction = TuningDirection.MANUAL)
        }
        if (!autoOptimize) {
            signals += TuningSignal(R.string.tuning_signal_auto_off, direction = TuningDirection.UP)
        }

        return TuningReport(
            suggestedTier = suggestedTier,
            suggestedMaxConns = suggestedMax,
            suggestedLimits = limits,
            suggestedQuotas = suggestedQuotas,
            capChanges = capChanges,
            signals = signals,
            hasData = hasData,
        )
    }

    /** 档位显示名由 UI 资源决定；这里给稳定的 key 供 UI 映射。 */
    private fun labelFor(tier: ResourceTier): String = tier.name
}

private object ResourceProfileConstants {
    const val MIN_CUSTOM = 48
}
