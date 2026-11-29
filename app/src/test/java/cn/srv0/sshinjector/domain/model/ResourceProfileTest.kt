package cn.srv0.sshinjector.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 档位预设的自洽性 (P0): 任何一档都必须满足
 * "最坏估算 ≤ 目标 PSS"、"分类份额和 = 100"、"保底之和 ≤ 连接上限"、"保底 ≤ 自身份额"。
 *
 * 这些数字是给用户的承诺 (设置页会显示"最坏估算 PSS") —— 改常量时这里会先红。
 */
class ResourceProfileTest {
    private val tiers = listOf(ResourceTier.LITE, ResourceTier.DAY, ResourceTier.BULK)

    @Test
    fun `every preset fits its own PSS target`() {
        for (tier in tiers) {
            val limits = tier.preset()
            assertTrue(
                "$tier worst-case ${limits.estimateWorstPssMb()}MB must not exceed target ${limits.targetPssMb}MB",
                limits.estimateWorstPssMb() <= limits.targetPssMb,
            )
        }
    }

    @Test
    fun `every preset has consistent quotas`() {
        for (tier in ResourceTier.entries) {
            val limits = tier.preset()
            val quotas = tier.defaultQuotas()
            assertEquals("$tier 必须覆盖全部 6 类", AppCategory.entries.size, quotas.size)
            assertEquals("$tier 份额和必须为 100", 100, quotas.values.sumOf { it.percent })
            assertTrue(
                "$tier 保底之和不能超过连接上限",
                quotas.values.sumOf { it.minConns } <= limits.maxConnections,
            )
            assertNull("$tier 配额应通过校验: " + limits.validateQuotas(quotas), limits.validateQuotas(quotas))
        }
    }

    @Test
    fun `presets are ordered from cheap to expensive`() {
        val lite = ResourceTier.LITE.preset()
        val day = ResourceTier.DAY.preset()
        val bulk = ResourceTier.BULK.preset()
        assertTrue(lite.maxConnections < day.maxConnections)
        assertTrue(day.maxConnections < bulk.maxConnections)
        assertTrue(lite.sshPipeBytes <= day.sshPipeBytes)
        assertTrue(day.sshPipeBytes <= bulk.sshPipeBytes)
        assertTrue(lite.targetPssMb < day.targetPssMb)
        assertTrue(day.targetPssMb < bulk.targetPssMb)
    }

    @Test
    fun `pendingReturn must cover the advertised window`() {
        for (tier in tiers) {
            val limits = tier.preset()
            val window = 65535 shl limits.windowScale
            assertTrue(
                "$tier pendingReturn (${limits.pendingReturnBytes}) 必须 ≥ 通告窗口 ($window): " +
                    "否则窗口灌满时回程无处安放 (本栈无重传 = 永久洞)",
                limits.pendingReturnBytes >= window,
            )
        }
    }

    @Test
    fun `invalid quotas are rejected`() {
        val limits = ResourceTier.DAY.preset()
        val bad = ResourceTier.DAY.defaultQuotas().toMutableMap()
        bad[AppCategory.BROWSER] = CategoryQuota(percent = 50, minConns = 8) // 和变 110
        assertNotNull(limits.validateQuotas(bad))

        val overFloor = ResourceTier.DAY.defaultQuotas().toMutableMap()
        overFloor[AppCategory.SOCIAL] = CategoryQuota(percent = 10, minConns = 999)
        assertNotNull(limits.validateQuotas(overFloor))
    }

    @Test
    fun `unknown tier name falls back to DAY`() {
        assertEquals(ResourceTier.DAY, ResourceTier.fromName(null))
        assertEquals(ResourceTier.DAY, ResourceTier.fromName("nonsense"))
        assertEquals(ResourceTier.LITE, ResourceTier.fromName("LITE"))
    }

    @Test
    fun `low ram devices default to LITE`() {
        assertEquals(ResourceTier.LITE, ResourceTier.recommendFor(isLowRamDevice = true, memoryClassMb = 512))
        assertEquals(ResourceTier.LITE, ResourceTier.recommendFor(isLowRamDevice = false, memoryClassMb = 192))
        assertEquals(ResourceTier.DAY, ResourceTier.recommendFor(isLowRamDevice = false, memoryClassMb = 512))
    }
}
