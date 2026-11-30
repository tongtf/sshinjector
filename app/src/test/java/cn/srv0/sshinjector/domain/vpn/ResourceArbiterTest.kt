package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ResourceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分类并发仲裁 (P1) 的三条不变量:
 * 1. 份额内直接放行 (只要全局未满);
 * 2. 借用要给"其它分类尚未满足的保底"留位 —— 否则浏览器会把社交/系统挤到保底以下;
 * 3. 全局是硬顶; release 与 acquire 严格配对。
 *
 * 用一把锁 + 一个 10 条上限的小配置, 让每条断言都是确定性的 (没有并发时序赌运气)。
 */
class ResourceArbiterTest {
    private fun arbiter(): Pair<ResourceLimits, ResourceArbiter> {
        val limits = ResourceLimits()
        limits.apply(
            tier = ResourceTier.CUSTOM,
            limits = ResourceTier.DAY.preset().copy(maxConnections = 10),
            quotas =
                mapOf(
                    AppCategory.BROWSER to CategoryQuota(50, 1),
                    AppCategory.VIDEO to CategoryQuota(10, 1),
                    AppCategory.DOWNLOAD to CategoryQuota(10, 1),
                    AppCategory.SOCIAL to CategoryQuota(20, 3),
                    AppCategory.SYSTEM to CategoryQuota(5, 1),
                    AppCategory.OTHER to CategoryQuota(5, 1),
                ),
        )
        return limits to ResourceArbiter(limits)
    }

    @Test
    fun `acquire within own share succeeds`() {
        val (_, arbiter) = arbiter()
        repeat(5) { assertTrue(arbiter.tryAcquire(AppCategory.BROWSER, uid = 100 + it)) }
        assertEquals(5, arbiter.activeOf(AppCategory.BROWSER))
        assertEquals(5, arbiter.activeTotal())
    }

    @Test
    fun `borrowing is denied while other categories still need their floors`() {
        val (_, arbiter) = arbiter()
        repeat(5) { assertTrue(arbiter.tryAcquire(AppCategory.BROWSER, 1000 + it)) }
        // 第 6 条要借用: 全局还剩 5, 但其它分类未满足的保底 = 1+1+3+1+1 = 7 > 5 → 拒绝
        assertFalse("borrow must not starve other categories' floors", arbiter.tryAcquire(AppCategory.BROWSER, 999))
        assertEquals("rejected acquire must not leak a permit", 5, arbiter.activeTotal())
    }

    @Test
    fun `floors are reachable even when another category exhausted its share`() {
        val (_, arbiter) = arbiter()
        repeat(5) { assertTrue(arbiter.tryAcquire(AppCategory.BROWSER, 2000 + it)) }
        // 社交保底 3 条: 份额只有 2, 第 3 条靠借用 —— 必须能拿到
        repeat(3) { assertTrue(arbiter.tryAcquire(AppCategory.SOCIAL, 3000)) }
        assertEquals(3, arbiter.activeOf(AppCategory.SOCIAL))
    }

    @Test
    fun `global cap is a hard ceiling`() {
        val (_, arbiter) = arbiter()
        var granted = 0
        for (category in AppCategory.entries) {
            repeat(10) { if (arbiter.tryAcquire(category, uid = 4000 + it)) granted++ }
        }
        assertEquals("never exceed maxConnections", 10, granted)
        assertEquals(10, arbiter.activeTotal())
    }

    @Test
    fun `per-app cap rejects only that uid`() {
        val (limits, arbiter) = arbiter()
        limits.setAppCaps(mapOf(1001 to 2))
        assertTrue(arbiter.tryAcquire(AppCategory.BROWSER, 1001))
        assertTrue(arbiter.tryAcquire(AppCategory.BROWSER, 1001))
        assertFalse("同一 uid 超过 cap 必须被拒", arbiter.tryAcquire(AppCategory.BROWSER, 1001))
        assertTrue("其它 uid 不受影响", arbiter.tryAcquire(AppCategory.BROWSER, 1002))
        arbiter.release(AppCategory.BROWSER, 1001)
        assertTrue("释放后名额归还", arbiter.tryAcquire(AppCategory.BROWSER, 1001))
    }

    @Test
    fun `forced max from watchdog tightens the global cap`() {
        val (limits, arbiter) = arbiter()
        repeat(3) { assertTrue(arbiter.tryAcquire(AppCategory.BROWSER, 2000 + it)) }
        limits.setForcedMax(3)
        assertFalse("看门狗收紧后不得再放行", arbiter.tryAcquire(AppCategory.BROWSER, 2003))
        limits.setForcedMax(0)
        assertTrue("恢复后重新放行", arbiter.tryAcquire(AppCategory.BROWSER, 2004))
    }

    @Test
    fun `release is paired and never goes negative`() {
        val (_, arbiter) = arbiter()
        assertTrue(arbiter.tryAcquire(AppCategory.SOCIAL, uid = 7))
        assertEquals(1, arbiter.activeOfUid(7))
        arbiter.release(AppCategory.SOCIAL, uid = 7)
        assertEquals(0, arbiter.activeOf(AppCategory.SOCIAL))
        assertEquals(0, arbiter.activeOfUid(7))
        // 重复 release (调用方 bug) 不能把计数减成负数
        arbiter.release(AppCategory.SOCIAL, uid = 7)
        assertEquals(0, arbiter.activeOf(AppCategory.SOCIAL))
        assertEquals(0, arbiter.activeTotal())
    }

    @Test
    fun `tightening the global cap is enforced for new acquires`() {
        val (limits, arbiter) = arbiter()
        repeat(5) { assertTrue(arbiter.tryAcquire(AppCategory.BROWSER, 5000 + it)) }
        limits.apply(
            tier = ResourceTier.CUSTOM,
            limits = ResourceTier.DAY.preset().copy(maxConnections = 5),
            quotas = limits.quotas,
        )
        assertFalse("已满 (5/5) 时任何新连接都必须被拒", arbiter.tryAcquire(AppCategory.SOCIAL, 6000))
    }
}
