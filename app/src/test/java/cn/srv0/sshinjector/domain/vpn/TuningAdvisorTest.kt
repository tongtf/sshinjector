package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.ResourceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 一键调优建议 (2026-12)。锁死三条:
 * - 峰值接近上限 → 升档/调大；长期低使用 → 降档；
 * - 手动固定的分类配额不被自动改写；
 * - 样本不足不猜数值。
 */
class TuningAdvisorTest {
    private val categoryOf: (Int) -> AppCategory = { AppCategory.BROWSER }
    private val current = ResourceTier.DAY.preset()
    private val quotas = ResourceTier.DAY.defaultQuotas()

    @Test
    fun `high peak suggests a larger tier and cap with an explicit reason`() {
        val usage = listOf(summary(uid = 1, conns = 200, peak = 90, bytes = 2L * 1024 * 1024 * 1024))
        val report =
            TuningAdvisor.advise(
                usage = usage,
                currentTier = ResourceTier.DAY,
                currentLimits = current,
                currentQuotas = quotas,
                currentCaps = emptyMap(),
                manualAppUids = emptySet(),
                manualQuotas = false,
                autoOptimize = true,
                lowRamDevice = false,
                memoryClassMb = 512,
                categoryOf = categoryOf,
            )

        assertEquals(ResourceTier.BULK, report.suggestedTier)
        // 字面量而不是 BULK.preset(): 否则调大建议与档位定义一起漂移时用例仍绿 (自指断言)
        assertEquals(144, report.suggestedMaxConns)
        assertTrue(
            "必须给出调大依据",
            report.signals.any { it.messageRes == cn.srv0.sshinjector.R.string.tuning_signal_cap_up },
        )
    }

    @Test
    fun `long term low usage suggests downgrading from bulk`() {
        val usage = listOf(summary(uid = 1, conns = 30, peak = 8, bytes = 10L * 1024 * 1024))
        val report =
            TuningAdvisor.advise(
                usage = usage,
                currentTier = ResourceTier.BULK,
                currentLimits = ResourceTier.BULK.preset(),
                currentQuotas = quotas,
                currentCaps = emptyMap(),
                manualAppUids = emptySet(),
                manualQuotas = false,
                autoOptimize = true,
                lowRamDevice = false,
                memoryClassMb = 512,
                categoryOf = categoryOf,
            )

        assertEquals(ResourceTier.DAY, report.suggestedTier)
        assertTrue(report.signals.any { it.messageRes == cn.srv0.sshinjector.R.string.tuning_signal_tier_down })
    }

    @Test
    fun `manual quotas are never rewritten`() {
        val usage = listOf(summary(uid = 1, conns = 200, peak = 90))
        val report =
            TuningAdvisor.advise(
                usage = usage,
                currentTier = ResourceTier.DAY,
                currentLimits = current,
                currentQuotas = quotas,
                currentCaps = emptyMap(),
                manualAppUids = emptySet(),
                manualQuotas = true,
                autoOptimize = true,
                lowRamDevice = false,
                memoryClassMb = 512,
                categoryOf = categoryOf,
            )

        assertEquals(quotas, report.suggestedQuotas)
        assertTrue(report.signals.any { it.messageRes == cn.srv0.sshinjector.R.string.tuning_signal_quotas_manual })
    }

    @Test
    fun `insufficient data produces no numeric advice`() {
        val report =
            TuningAdvisor.advise(
                usage = emptyList(),
                currentTier = ResourceTier.DAY,
                currentLimits = current,
                currentQuotas = quotas,
                currentCaps = emptyMap(),
                manualAppUids = emptySet(),
                manualQuotas = false,
                autoOptimize = true,
                lowRamDevice = false,
                memoryClassMb = 512,
                categoryOf = categoryOf,
            )

        assertFalse(report.hasData)
        assertTrue(report.capChanges.isEmpty())
        assertEquals(ResourceTier.DAY, report.suggestedTier)
        assertTrue(report.signals.any { it.messageRes == cn.srv0.sshinjector.R.string.tuning_signal_no_data })
    }

    @Test
    fun `existing app cap is raised but never lowered`() {
        val usage = listOf(summary(uid = 1, conns = 200, peak = 30))
        val report =
            TuningAdvisor.advise(
                usage = usage,
                currentTier = ResourceTier.DAY,
                currentLimits = current,
                currentQuotas = quotas,
                currentCaps = mapOf(1 to 20),
                manualAppUids = emptySet(),
                manualQuotas = false,
                autoOptimize = true,
                lowRamDevice = false,
                memoryClassMb = 512,
                categoryOf = categoryOf,
            )

        assertEquals(32, report.capChanges[1])
        assertTrue(report.signals.any { it.messageRes == cn.srv0.sshinjector.R.string.tuning_signal_caps_raise })
    }

    @Test
    fun `low memory device never suggests bulk`() {
        val usage = listOf(summary(uid = 1, conns = 300, peak = 140, bytes = 4L * 1024 * 1024 * 1024))
        val report =
            TuningAdvisor.advise(
                usage = usage,
                currentTier = ResourceTier.DAY,
                currentLimits = current,
                currentQuotas = quotas,
                currentCaps = emptyMap(),
                manualAppUids = emptySet(),
                manualQuotas = false,
                autoOptimize = true,
                lowRamDevice = true,
                memoryClassMb = 192,
                categoryOf = categoryOf,
            )

        assertEquals(ResourceTier.LITE, report.suggestedTier)
    }

    private fun summary(
        uid: Int,
        conns: Int,
        peak: Int,
        bytes: Long = 50L * 1024 * 1024,
    ) = AppUsageSummary(
        uid = uid,
        pkg = "com.example.$uid",
        days = 7,
        upBytes = bytes / 2,
        downBytes = bytes / 2,
        conns = conns,
        peakConns = peak,
        activeMs = 60_000L,
        lastSeen = 1L,
    )
}
