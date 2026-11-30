package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import kotlin.math.ceil

/**
 * 分类配额的**纯数学** (P1 审计修复, 2026-11-30)。
 *
 * 之前 `ResourceProfileViewModel.normalize` 把"100 - 总和"一股脑加给最大的一类,
 * 拖到 80% 时会出现 **-1%** 的份额: `ResourceArbiter` 把负数 coerce 成 1 条,
 * 该分类的新连接被直接拒绝, 下次重进页面又因校验失败静默回退默认。
 *
 * 这里把规则收敛成三条, 并由 `CategoryQuotaMathTest` 全量枚举锁死:
 * 1. 每类 ≥ [MIN_PERCENT];
 * 2. 每类份额 ≥ 自身保底对应的最小百分比 (`ceil(minConns*100/cap)`);
 * 3. 总和恒为 100。
 */
object CategoryQuotaMath {
    const val MIN_PERCENT: Int = 5

    /** 该类最多能占的百分比 = 100 - 其它类的保底之和 (不低于自身保底)。 */
    fun maxPercentFor(
        current: Map<AppCategory, CategoryQuota>,
        category: AppCategory,
        maxConnections: Int,
    ): Int {
        val othersFloor =
            AppCategory.entries
                .filter { it != category }
                .sumOf { floorPercent(current[it] ?: CategoryQuota(0, 0), maxConnections) }
        return (100 - othersFloor).coerceAtLeast(floorPercent(current[category] ?: CategoryQuota(0, 0), maxConnections))
    }

    /** 某类的保底折算成的最小百分比。 */
    fun floorPercent(
        quota: CategoryQuota,
        maxConnections: Int,
    ): Int {
        if (maxConnections <= 0) return MIN_PERCENT
        return ceil(quota.minConns * 100.0 / maxConnections).toInt().coerceAtLeast(MIN_PERCENT)
    }

    /**
     * 把 [target] 类调到 [requested]%, 其余类按当前比例吸收, 返回完整的 6 类百分比 (和恒为 100)。
     * 入参 [requested] 会被夹到 `[floorPercent(target), maxPercentFor(target)]`。
     */
    fun normalize(
        current: Map<AppCategory, CategoryQuota>,
        target: AppCategory,
        requested: Int,
        maxConnections: Int,
    ): Map<AppCategory, Int> {
        val floorOf = { category: AppCategory ->
            floorPercent(current[category] ?: CategoryQuota(0, 0), maxConnections)
        }
        val targetPct = requested.coerceIn(floorOf(target), maxPercentFor(current, target, maxConnections))
        val others = AppCategory.entries.filter { it != target }
        val remaining = 100 - targetPct

        val weights = others.associateWith { (current[it]?.percent ?: MIN_PERCENT).coerceAtLeast(MIN_PERCENT) }
        val weightSum = weights.values.sum().coerceAtLeast(1)
        val alloc = HashMap<AppCategory, Int>()
        others.forEach { category ->
            val share = remaining * weights.getValue(category) / weightSum
            alloc[category] = share.coerceAtLeast(floorOf(category))
        }

        // 先补/削到恰好 remaining: 差额给"离理论值最远"的一类, 且不越过上下限
        var diff = remaining - alloc.values.sum()
        var guard = 0
        while (diff != 0 && guard++ < 500) {
            val candidates =
                if (diff > 0) {
                    others
                } else {
                    others.filter { (alloc[it] ?: 0) > floorOf(it) }
                }
            val pick = candidates.maxByOrNull { alloc[it] ?: 0 } ?: break
            alloc[pick] = (alloc[pick] ?: 0) + if (diff > 0) 1 else -1
            diff += if (diff > 0) -1 else 1
        }
        return alloc + (target to targetPct)
    }
}
