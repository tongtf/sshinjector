package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.ResourceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分类配额归一化 (2026-11-30 审计 P1): 拖到任意值都不得算出负数/低于保底的份额。
 *
 * 旧实现会把"100 - 总和"一股脑加给最大的一类, 拖到 80% 时 VIDEO 变成 -1%:
 * 仲裁器把负数 coerce 成 1 条, 该分类新连接被拒; 下次连接校验失败又静默回退默认。
 */
class CategoryQuotaMathTest {
    private val tiers = listOf(ResourceTier.LITE, ResourceTier.DAY, ResourceTier.BULK)

    @Test
    fun `normalization always yields a valid distribution`() {
        for (tier in tiers) {
            val limits = tier.preset()
            val quotas = tier.defaultQuotas()
            for (target in AppCategory.entries) {
                for (requested in 0..100 step 5) {
                    val pct =
                        CategoryQuotaMath.normalize(
                            current = quotas,
                            target = target,
                            requested = requested,
                            maxConnections = limits.maxConnections,
                        )
                    assertEquals("$tier/$target/$requested 份额和必须为 100", 100, pct.values.sum())
                    for (category in AppCategory.entries) {
                        val floor = CategoryQuotaMath.floorPercent(quotas.getValue(category), limits.maxConnections)
                        assertTrue(
                            "$tier/$target/$requested: $category 份额 ${pct[category]} 低于下限 $floor",
                            (pct[category] ?: 0) >= floor,
                        )
                    }
                    val next = quotas.mapValues { (category, quota) -> quota.copy(percent = pct.getValue(category)) }
                    assertNull("$tier/$target/$requested 结果必须通过档位校验", limits.validateQuotas(next))
                }
            }
        }
    }

    @Test
    fun `target is clamped to the maximum achievable`() {
        val limits = ResourceTier.DAY.preset()
        val quotas = ResourceTier.DAY.defaultQuotas()
        val max = CategoryQuotaMath.maxPercentFor(quotas, AppCategory.BROWSER, limits.maxConnections)
        val pct = CategoryQuotaMath.normalize(quotas, AppCategory.BROWSER, 100, limits.maxConnections)
        assertEquals(max, pct[AppCategory.BROWSER])
        assertTrue("上限必须小于 100 (其余 5 类各留保底)", max < 100)
    }

    @Test
    fun `lower bound respects the category floor`() {
        val limits = ResourceTier.DAY.preset()
        val quotas = ResourceTier.DAY.defaultQuotas()
        // 社交保底 6 条 / 96 = 7%
        val floor = CategoryQuotaMath.floorPercent(quotas.getValue(AppCategory.SOCIAL), limits.maxConnections)
        val pct = CategoryQuotaMath.normalize(quotas, AppCategory.SOCIAL, 0, limits.maxConnections)
        assertEquals(floor, pct[AppCategory.SOCIAL])
    }

    @Test
    fun `drifting a category up does not push others negative`() {
        // 审计复现: 默认 DAY 配额下把 BROWSER 拖到 80/90 曾得到 VIDEO = -1/-11
        val limits = ResourceTier.DAY.preset()
        val quotas = ResourceTier.DAY.defaultQuotas()
        for (requested in listOf(75, 80, 90, 100)) {
            val pct = CategoryQuotaMath.normalize(quotas, AppCategory.BROWSER, requested, limits.maxConnections)
            assertTrue(
                "requested=$requested: 所有分类必须 ≥5%, 实际 $pct",
                pct.values.all { it >= CategoryQuotaMath.MIN_PERCENT },
            )
        }
    }
}
