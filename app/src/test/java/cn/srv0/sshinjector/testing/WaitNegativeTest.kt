package cn.srv0.sshinjector.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * `Wait.awaitNever` (有界反向等待) 的自测, 2026-12-23。
 *
 * 锁死六条不变量:
 * 1. 条件全程不成立 → 等满窗口后正常返回 (不是立即返回);
 * 2. 条件一开始就成立 → 立即失败, 不等窗口;
 * 3. 条件中途成立 → 在成立的那次判定上失败, 不再继续轮询;
 * 4. 条件抛出的异常原样上抛 (不会被当成"没发生"而静默通过);
 * 5. 轮询按 pollMs 让出 CPU, 不是忙轮询;
 * 6. 0/负窗口与负轮询间隔被显式拒绝, 且拒绝时不求值条件。
 *
 * 全部用计数/原子量或时间下界判定, 不用 `Thread.sleep` 赌时序。
 */
class WaitNegativeTest {
    @Test
    fun `awaitNever returns after the full window when the condition never holds`() {
        val startedAt = System.nanoTime()
        awaitNever(timeoutMs = 60, description = "不得出现的事件") { false }
        val elapsedMs = elapsedMsSince(startedAt)
        assertTrue("必须等满窗口才返回 (elapsed=${elapsedMs}ms)", elapsedMs >= 60)
        assertTrue("不得远超窗口 (elapsed=${elapsedMs}ms)", elapsedMs < 10_000)
    }

    @Test
    fun `awaitNever fails immediately when the condition already holds`() {
        val startedAt = System.nanoTime()
        val error = failureOf { awaitNever(timeoutMs = 5_000, description = "已经发生的事件") { true } }
        val elapsedMs = elapsedMsSince(startedAt)
        assertNotNull("条件成立必须抛 AssertionError, 不能等满窗口后静默返回", error)
        val message = error?.message
        assertTrue("失败信息必须带描述: $message", message?.contains("已经发生的事件") == true)
        assertTrue("失败信息必须说明是反向等待: $message", message?.contains("awaitNever") == true)
        assertTrue("条件成立必须立即失败, 不得等满窗口 (elapsed=${elapsedMs}ms)", elapsedMs < 5_000)
    }

    @Test
    fun `awaitNever fails as soon as the condition flips mid-way`() {
        val calls = AtomicInteger()
        val error =
            failureOf {
                awaitNever(timeoutMs = 5_000, description = "中途翻转", pollMs = 1) {
                    calls.incrementAndGet() >= 3
                }
            }
        assertNotNull("中途成立也必须失败", error)
        assertEquals("必须在第 3 次判定时停下, 不得继续轮询", 3, calls.get())
    }

    @Test
    fun `awaitNever propagates condition exceptions unchanged`() {
        val thrown =
            assertThrows(IllegalStateException::class.java) {
                awaitNever(timeoutMs = 5_000, description = "抛异常的条件") { error("condition boom") }
            }
        assertEquals("condition boom", thrown.message)
    }

    @Test
    fun `awaitNever polls on the requested interval instead of spinning`() {
        val calls = AtomicInteger()
        val startedAt = System.nanoTime()
        awaitNever(timeoutMs = 120, description = "轮询间隔", pollMs = 20) {
            calls.incrementAndGet()
            false
        }
        val elapsedMs = elapsedMsSince(startedAt)
        val observed = calls.get()
        assertTrue("必须等满窗口 (elapsed=${elapsedMs}ms)", elapsedMs >= 120)
        assertTrue("窗口内至少要判定一次: $observed", observed >= 1)
        // 120ms / 20ms 约 6 次; 给调度抖动留足余量。忙轮询会是几十万次。
        assertTrue("轮询必须按 pollMs 让出 CPU (实际判定 $observed 次)", observed <= 30)
    }

    @Test
    fun `awaitNever ignores what only becomes true after the deadline`() {
        val startedAt = System.nanoTime()
        // 阈值远超窗口: 若 deadline 之后还做最后一次判定, 这里必然误报失败。
        awaitNever(timeoutMs = 40, description = "窗口外才成立", pollMs = 5) {
            elapsedMsSince(startedAt) >= 80
        }
    }

    @Test
    fun `awaitNever rejects non-positive windows and negative poll intervals`() {
        val calls = AtomicInteger()
        assertThrows(IllegalArgumentException::class.java) {
            awaitNever(timeoutMs = 0, description = "零窗口") { calls.incrementAndGet() > 0 }
        }
        assertThrows(IllegalArgumentException::class.java) {
            awaitNever(timeoutMs = -1, description = "负窗口") { calls.incrementAndGet() > 0 }
        }
        assertThrows(IllegalArgumentException::class.java) {
            awaitNever(timeoutMs = 10, description = "负轮询", pollMs = -1) { calls.incrementAndGet() > 0 }
        }
        assertEquals("参数非法时不得求值条件", 0, calls.get())
    }

    private fun elapsedMsSince(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000

    private fun failureOf(block: () -> Unit): AssertionError? =
        try {
            block()
            null
        } catch (e: AssertionError) {
            e
        }
}
