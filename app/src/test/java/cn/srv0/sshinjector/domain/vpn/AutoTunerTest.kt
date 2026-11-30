package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ResourceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动优化 (AutoTuner) 的行为约束:
 * - 样本不足/变化太小 → 不改 (防抖);
 * - 结果必须自洽 (和=100、保底 ≤ 份额) 才落库;
 * - 手动锁定的应用上限永不触碰; 自动上限只在"明显用不到"时撤销;
 * - 未知应用只在流量形状明显时才归类。
 */
class AutoTunerTest {
    private val day = ResourceTier.DAY

    @Suppress("LongParameterList") // 测试构造函数: 参数全带默认值, 拆对象只会更啰嗦
    private fun summary(
        uid: Int,
        conns: Int,
        peak: Int,
        bytes: Long,
        activeMs: Long = 60_000,
        days: Int = 7,
    ) = AppUsageSummary(
        uid = uid,
        pkg = null,
        days = days,
        upBytes = bytes / 10,
        downBytes = bytes - bytes / 10,
        conns = conns,
        peakConns = peak,
        activeMs = activeMs,
        lastSeen = 0,
    )

    @Test
    fun `quota tuning needs enough samples`() {
        val conns = AppCategory.entries.associateWith { 1L }
        assertNull(
            AutoTuner.quotasFromUsage(conns, day.defaultQuotas(), day.preset()),
        )
    }

    @Test
    fun `quota tuning keeps sum and floors valid`() {
        val conns =
            mapOf(
                AppCategory.BROWSER to 600L,
                AppCategory.VIDEO to 150L,
                AppCategory.DOWNLOAD to 100L,
                AppCategory.SOCIAL to 100L,
                AppCategory.SYSTEM to 40L,
                AppCategory.OTHER to 10L,
            )
        val quotas = AutoTuner.quotasFromUsage(conns, day.defaultQuotas(), day.preset())
        assertNotNull("significant shift must produce new quotas", quotas)
        assertNull("result must validate", day.preset().validateQuotas(quotas!!))
        assertEquals(100, quotas.values.sumOf { it.percent })
        assertTrue("browser should dominate", quotas.getValue(AppCategory.BROWSER).percent >= 50)
    }

    @Test
    fun `quota tuning is debounced for tiny changes`() {
        // 观测与默认几乎一致 → 差值 < 5 个百分点, 不该落库
        val conns =
            mapOf(
                AppCategory.BROWSER to 96L,
                AppCategory.VIDEO to 48L,
                AppCategory.DOWNLOAD to 36L,
                AppCategory.SOCIAL to 24L,
                AppCategory.SYSTEM to 24L,
                AppCategory.OTHER to 12L,
            )
        assertNull(AutoTuner.quotasFromUsage(conns, day.defaultQuotas(), day.preset()))
    }

    @Test
    fun `app cap is created for heavy users only`() {
        val light = summary(uid = 1, conns = 100, peak = 3, bytes = 5L * 1024 * 1024)
        val heavy = summary(uid = 2, conns = 100, peak = 20, bytes = 5L * 1024 * 1024)
        val changes =
            AutoTuner.appCapChanges(
                summaries = listOf(light, heavy),
                currentCaps = emptyMap(),
                manualUids = emptySet(),
                categoryOf = { AppCategory.BROWSER },
                limits = day.preset(),
                quotas = day.defaultQuotas(),
            )
        assertEquals(1, changes.size)
        assertEquals(2, changes[0].uid)
        assertEquals(AutoReason.PEAK, changes[0].reason)
        assertEquals(22, changes[0].maxConns)
    }

    @Test
    fun `manual caps are never touched`() {
        val heavy = summary(uid = 3, conns = 100, peak = 30, bytes = 5L * 1024 * 1024)
        val changes =
            AutoTuner.appCapChanges(
                summaries = listOf(heavy),
                currentCaps = mapOf(3 to 10),
                manualUids = setOf(3),
                categoryOf = { AppCategory.BROWSER },
                limits = day.preset(),
                quotas = day.defaultQuotas(),
            )
        assertTrue("manual uid must be skipped entirely", changes.isEmpty())
    }

    @Test
    fun `unused auto caps are removed`() {
        val quiet = summary(uid = 4, conns = 100, peak = 4, bytes = 5L * 1024 * 1024)
        val changes =
            AutoTuner.appCapChanges(
                summaries = listOf(quiet),
                currentCaps = mapOf(4 to 20),
                manualUids = emptySet(),
                categoryOf = { AppCategory.BROWSER },
                limits = day.preset(),
                quotas = day.defaultQuotas(),
            )
        assertEquals(1, changes.size)
        assertEquals(false, changes[0].create)
        assertEquals(AutoReason.UNUSED, changes[0].reason)
    }

    @Test
    fun `insufficient samples never produce caps`() {
        val few = summary(uid = 5, conns = 5, peak = 20, bytes = 1024, days = 1)
        val changes =
            AutoTuner.appCapChanges(
                listOf(few),
                emptyMap(),
                emptySet(),
                { AppCategory.BROWSER },
                day.preset(),
                day.defaultQuotas(),
            )
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `unknown apps are classified by traffic shape`() {
        assertEquals(
            AppCategory.DOWNLOAD,
            AutoTuner.categoryForUnknown(summary(6, conns = 3, peak = 1, bytes = 30L * 1024 * 1024)),
        )
        assertEquals(
            AppCategory.BROWSER,
            AutoTuner.categoryForUnknown(summary(7, conns = 120, peak = 6, bytes = 6L * 1024 * 1024)),
        )
        assertEquals(
            AppCategory.SOCIAL,
            AutoTuner.categoryForUnknown(
                summary(8, conns = 10, peak = 2, bytes = 500L * 1024, activeMs = 10 * 10 * 60 * 1000L),
            ),
        )
        assertNull(
            "形状不明显的应用必须保持 OTHER",
            AutoTuner.categoryForUnknown(summary(9, conns = 10, peak = 1, bytes = 1024, activeMs = 1000)),
        )
    }

    @Test
    fun `quota result never violates floors`() {
        // 极端分布: 浏览器吃掉绝大部分, 但社交/系统保底仍要满足
        val conns =
            mapOf(
                AppCategory.BROWSER to 990L,
                AppCategory.VIDEO to 1L,
                AppCategory.DOWNLOAD to 1L,
                AppCategory.SOCIAL to 1L,
                AppCategory.SYSTEM to 1L,
                AppCategory.OTHER to 1L,
            )
        val quotas = AutoTuner.quotasFromUsage(conns, day.defaultQuotas(), day.preset())
        assertNotNull("极端分布也必须产出新配额 (全量重分配不允许放弃)", quotas)
        val tuned = quotas!!
        for (category in AppCategory.entries) {
            val minPct = ceilPct(day.defaultQuotas().getValue(category).minConns, day.preset().maxConnections)
            assertTrue(
                "$category 份额 ${tuned[category]?.percent}% 低于保底所需 $minPct%",
                (tuned[category]?.percent ?: 0) >= minPct,
            )
        }
    }

    private fun ceilPct(
        minConns: Int,
        cap: Int,
    ): Int = (minConns * 100 + cap - 1) / cap

    @Test
    fun `quota tuning preserves minConns values`() {
        val conns = AppCategory.entries.associateWith { 100L }
        val quotas = AutoTuner.quotasFromUsage(conns, day.defaultQuotas(), day.preset())
        assertNotNull("均匀分布也必须能全量重分配", quotas)
        val tuned = quotas!!
        for (category in AppCategory.entries) {
            assertEquals(
                day.defaultQuotas().getValue(category).minConns,
                tuned[category]?.minConns,
            )
        }
    }

    @Test
    fun `partial current quotas still produce a valid distribution`() {
        val quotas =
            AutoTuner.quotasFromUsage(
                mapOf(AppCategory.BROWSER to 100L),
                mapOf(AppCategory.BROWSER to CategoryQuota(100, 8)),
                day.preset(),
            )
        assertNotNull("缺失的分类按 0% 处理, 结果仍要能落库", quotas)
        assertNull("结果必须通过档位校验", day.preset().validateQuotas(quotas!!))
    }
}
