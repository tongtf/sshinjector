package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 单应用连接上限推荐 (P3) 的三条纪律:
 * 1. **只升不降** (观测峰值被封顶时不能逐轮往下砍);
 * 2. 样本门槛 (天数/连接数/流量) 不达标不出建议;
 * 3. 结果不低于下限 4。
 */
class UsageRecommendationTest {
    private fun summary(
        uid: Int,
        peak: Int,
        conns: Int = 100,
        days: Int = 7,
        bytes: Long = 50L * 1024 * 1024,
    ) = AppUsageSummary(
        uid = uid,
        pkg = null,
        days = days,
        upBytes = bytes / 10,
        downBytes = bytes - bytes / 10,
        conns = conns,
        peakConns = peak,
        activeMs = 60_000,
        lastSeen = 0,
    )

    @Test
    fun `initial suggestion is peak plus headroom`() {
        val recs = UsageRecommendation.recommend(listOf(summary(uid = 1, peak = 12)), currentCaps = emptyMap())
        assertEquals(1, recs.size)
        assertEquals(RecommendationKind.INITIAL, recs[0].kind)
        assertEquals(0, recs[0].currentMaxConns)
        assertEquals(16, recs[0].suggestedMaxConns)
    }

    @Test
    fun `suggestion never lowers an existing cap`() {
        // 当前上限 20, 观测峰值只有 3 (限制在生效) → 不得建议下调
        val quiet = UsageRecommendation.recommend(listOf(summary(uid = 2, peak = 3)), currentCaps = mapOf(2 to 20))
        assertTrue("ratchet guard: must not suggest a smaller cap", quiet.isEmpty())

        // 峰值 25 已顶到上限 20 → 上调到 27
        val hitting = UsageRecommendation.recommend(listOf(summary(uid = 3, peak = 25)), currentCaps = mapOf(3 to 20))
        assertEquals(1, hitting.size)
        assertEquals(RecommendationKind.RAISE, hitting[0].kind)
        assertEquals(27, hitting[0].suggestedMaxConns)
    }

    @Test
    fun `floor is applied`() {
        val recs = UsageRecommendation.recommend(listOf(summary(uid = 4, peak = 0)), currentCaps = emptyMap())
        assertEquals("峰值 0 也要给到下限 4 条, 否则应用起不来", UsageRecommendation.FLOOR, recs[0].suggestedMaxConns)
    }

    @Test
    fun `insufficient samples produce no recommendation`() {
        assertTrue(UsageRecommendation.recommend(listOf(summary(5, peak = 10, days = 2)), emptyMap()).isEmpty())
        assertTrue(UsageRecommendation.recommend(listOf(summary(6, peak = 10, conns = 5)), emptyMap()).isEmpty())
        assertTrue(
            UsageRecommendation.recommend(listOf(summary(7, peak = 10, bytes = 1024)), emptyMap()).isEmpty(),
        )
    }

    @Test
    fun `eligibility honours every threshold`() {
        assertTrue(UsageRecommendation.eligible(summary(8, peak = 1)))
        assertTrue(!UsageRecommendation.eligible(summary(9, peak = 1, days = UsageRecommendation.MIN_DAYS - 1)))
        assertTrue(!UsageRecommendation.eligible(summary(10, peak = 1, conns = UsageRecommendation.MIN_CONNS - 1)))
        assertTrue(
            !UsageRecommendation.eligible(
                summary(11, peak = 1, bytes = UsageRecommendation.MIN_BYTES - 1),
            ),
        )
    }

    @Test
    fun `recommendations are sorted by biggest increase`() {
        val recs =
            UsageRecommendation.recommend(
                listOf(summary(20, peak = 8), summary(21, peak = 30)),
                currentCaps = emptyMap(),
            )
        assertEquals(listOf(21, 20), recs.map { it.uid })
    }

    @Test
    fun `unknown app without samples is ignored`() {
        assertNull(UsageRecommendation.recommend(emptyList(), emptyMap()).firstOrNull())
    }
}
