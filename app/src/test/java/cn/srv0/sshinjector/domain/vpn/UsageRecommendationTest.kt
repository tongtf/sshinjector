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
    fun `initial suggestion never drops below the floor`() {
        // HEADROOM_INITIAL 是 private: 从结果反推余量 (取一个 FLOOR 必然不生效的高峰值)
        val probe = UsageRecommendation.recommend(listOf(summary(uid = 100, peak = 40)), emptyMap())
        assertEquals(1, probe.size)
        val headroom = probe[0].suggestedMaxConns - 40
        assertTrue("余量必须为正 (建议值必须高于观测峰值, 否则上限一碰就顶)", headroom > 0)

        for (peak in 0..64) {
            val recs = UsageRecommendation.recommend(listOf(summary(uid = 200 + peak, peak = peak)), emptyMap())
            assertEquals("peak=$peak 必须给出初始建议", 1, recs.size)
            assertEquals(RecommendationKind.INITIAL, recs[0].kind)
            val suggested = recs[0].suggestedMaxConns
            assertTrue(
                "peak=$peak: 建议 $suggested 不得低于下限 ${UsageRecommendation.FLOOR}",
                suggested >= UsageRecommendation.FLOOR,
            )
            assertEquals(
                "peak=$peak: 建议值必须是 max(FLOOR, 峰值 + 余量)",
                maxOf(UsageRecommendation.FLOOR, peak + headroom),
                suggested,
            )
        }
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
