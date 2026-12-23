package cn.srv0.sshinjector.testing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * `Wait.kt` 懒描述变体的自测 (2026-12-23)。
 *
 * 锁死四条不变量:
 * 1. 描述 lambda 只在**超时**时求值, 成功路径零调用;
 * 2. 超时信息包含"失败那一刻"才计算出的状态 (eager 版做不到);
 * 3. 条件/谓词抛出的异常原样上抛, 不被误判成超时, 也不触发描述;
 * 4. 超时预算与 eager 版一致 (挂起版用虚拟时间精确对比), eager 版行为逐字不变。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WaitLazyDescriptionTest {
    @Test
    fun `awaitUntilLazy never evaluates the description on the success path`() {
        val attempts = AtomicInteger()
        val descriptionCalls = AtomicInteger()
        awaitUntilLazy(
            timeoutMs = 5_000,
            description = {
                descriptionCalls.incrementAndGet()
                "不应被求值"
            },
            pollMs = 1,
        ) {
            attempts.incrementAndGet() >= 3
        }
        assertEquals("条件应在第 3 次判定时满足", 3, attempts.get())
        assertEquals("成功路径不得求值描述 lambda", 0, descriptionCalls.get())
    }

    @Test
    fun `awaitUntilLazy timeout message carries the failure-time state`() {
        val observed = AtomicInteger()
        val descriptionCalls = AtomicInteger()
        val error =
            failureOf {
                awaitUntilLazy(
                    timeoutMs = 100,
                    description = {
                        descriptionCalls.incrementAndGet()
                        "最后一次观测: ${observed.get()}"
                    },
                ) {
                    observed.incrementAndGet() > 1_000
                }
            }
        assertNotNull("超时必须抛 AssertionError 而不是静默返回", error)
        assertTrue(
            "失败信息必须带失败那一刻的观测值: ${error?.message}",
            error?.message?.contains("最后一次观测: ${observed.get()}") == true,
        )
        assertEquals("描述 lambda 恰好求值一次", 1, descriptionCalls.get())
    }

    @Test
    fun `awaitUntilLazy propagates condition exceptions without evaluating the description`() {
        var described = false
        val thrown =
            assertThrows(IllegalStateException::class.java) {
                awaitUntilLazy(
                    description = {
                        described = true
                        "不应被求值"
                    },
                ) { error("condition boom") }
            }
        assertEquals("condition boom", thrown.message)
        assertFalse("异常不是超时, 不得求值描述", described)
    }

    @Test
    fun `awaitUntilLazy propagates assertion errors from the condition unchanged`() {
        val boom = AssertionError("condition assertion")
        var described = false
        val thrown =
            assertThrows(AssertionError::class.java) {
                awaitUntilLazy(
                    description = {
                        described = true
                        "不应被求值"
                    },
                ) { throw boom }
            }
        assertSame("条件抛出的 AssertionError 必须原样上抛, 不能被包装成超时", boom, thrown)
        assertFalse(described)
    }

    @Test
    fun `awaitUntilLazy honours the same timeout budget`() {
        val startedAt = System.nanoTime()
        val error = failureOf { awaitUntilLazy(timeoutMs = 100) { false } }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertNotNull("超时必须失败", error)
        assertTrue("不得提前放弃 (elapsed=${elapsedMs}ms)", elapsedMs >= 100)
        assertTrue("不得远超预算 (elapsed=${elapsedMs}ms)", elapsedMs < 10_000)
    }

    @Test
    fun `awaitValueLazy never evaluates the description on the success path`() =
        runTest(timeout = 30.seconds) {
            val calls = AtomicInteger()
            val descriptionCalls = AtomicInteger()
            val value =
                awaitValueLazy(
                    description = {
                        descriptionCalls.incrementAndGet()
                        "不应被求值"
                    },
                    pollMs = 10,
                    supplier = { calls.incrementAndGet() },
                ) { it >= 3 }
            assertEquals(3, value)
            assertEquals(3, calls.get())
            assertEquals("成功路径不得求值描述 lambda", 0, descriptionCalls.get())
            assertEquals("命中即停: 两次轮询间隔 = 20ms 虚拟时间", 20, testScheduler.currentTime)
        }

    @Test
    fun `awaitValueLazy timeout message carries the lazily computed last observed value`() =
        runTest(timeout = 30.seconds) {
            val observed = AtomicInteger()
            val descriptionCalls = AtomicInteger()
            val error =
                throwableOf {
                    awaitValueLazy<Int>(
                        timeoutMs = 100,
                        description = {
                            descriptionCalls.incrementAndGet()
                            "轮询 ${observed.get()} 次仍未满足"
                        },
                        pollMs = 10,
                        supplier = { observed.incrementAndGet() },
                    ) { it > 100 }
                }
            assertTrue("超时必须抛 AssertionError: $error", error is AssertionError)
            assertTrue(
                "描述必须带失败那一刻的观测值: ${error?.message}",
                error?.message?.contains("轮询 ${observed.get()} 次仍未满足") == true,
            )
            assertTrue(
                "辅助函数仍要追加最后观测值: ${error?.message}",
                error?.message?.contains("最后观测值: ${observed.get()}") == true,
            )
            assertEquals("描述 lambda 恰好求值一次", 1, descriptionCalls.get())
        }

    @Test
    fun `awaitValueLazy propagates predicate exceptions without evaluating the description`() =
        runTest(timeout = 30.seconds) {
            var described = false
            val thrown =
                throwableOf {
                    awaitValueLazy<String>(
                        description = {
                            described = true
                            "不应被求值"
                        },
                        supplier = { "v" },
                    ) { error("predicate boom") }
                }
            assertTrue("谓词异常必须原样上抛, 不能被误判成超时: $thrown", thrown is IllegalStateException)
            assertEquals("predicate boom", thrown?.message)
            assertFalse("异常不是超时, 不得求值描述", described)
        }

    @Test
    fun `awaitValueLazy keeps the same virtual timeout budget as awaitValue`() =
        runTest(timeout = 30.seconds) {
            val eagerError =
                throwableOf {
                    awaitValue<Int>(timeoutMs = 100, description = "eager", pollMs = 10, supplier = { 0 }) { it > 0 }
                }
            val eagerElapsed = testScheduler.currentTime
            val lazyError =
                throwableOf {
                    awaitValueLazy<Int>(
                        timeoutMs = 100,
                        description = { "lazy" },
                        pollMs = 10,
                        supplier = { 0 },
                    ) { it > 0 }
                }
            val lazyElapsed = testScheduler.currentTime - eagerElapsed
            assertTrue("eager 必须超时: $eagerError", eagerError is AssertionError)
            assertTrue("lazy 必须超时: $lazyError", lazyError is AssertionError)
            assertTrue("超时必须用满预算 (eager=${eagerElapsed}ms)", eagerElapsed >= 100)
            assertEquals(
                "lazy 不得改变超时预算 (eager=${eagerElapsed}ms, lazy=${lazyElapsed}ms)",
                eagerElapsed,
                lazyElapsed,
            )
        }

    @Test
    fun `awaitValueLazy uses the real clock off the test scheduler`() =
        runTest(timeout = 30.seconds) {
            val startedAt = System.nanoTime()
            val error =
                withContext(Dispatchers.Default) {
                    throwableOf {
                        awaitValueLazy<Int>(
                            timeoutMs = 60,
                            description = { "真实时钟" },
                            pollMs = 5,
                            supplier = { -1 },
                        ) { it > 0 }
                    }
                }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("真实调度器上超时也必须失败: $error", error is AssertionError)
            assertTrue("失败信息必须带懒描述: ${error?.message}", error?.message?.contains("真实时钟") == true)
            assertTrue("失败信息必须带最后观测值: ${error?.message}", error?.message?.contains("-1") == true)
            assertTrue("超时必须按真实时间计时 (elapsed=${elapsedMs}ms)", elapsedMs >= 50)
            assertEquals("真实调度器上的等待不得计入虚拟时间", 0, testScheduler.currentTime)
        }

    @Test
    fun `eager helpers keep their exact failure messages`() =
        runTest(timeout = 30.seconds) {
            val untilError = failureOf { awaitUntil(50, "eager 条件") { false } }
            assertEquals("awaitUntil 超时 (50ms): eager 条件", untilError?.message)

            val countError = failureOf { awaitCount(expected = 3, timeoutMs = 50, description = "eager 计数") { 1 } }
            assertEquals("awaitCount 超时 (50ms): eager 计数 期望 >= 3, 实际 1", countError?.message)

            val latchError = failureOf { awaitLatch(CountDownLatch(1), 50, "eager latch") }
            assertEquals("awaitLatch 超时 (50ms): eager latch", latchError?.message)

            val valueError =
                throwableOf {
                    awaitValue<Int>(
                        timeoutMs = 100,
                        description = "eager 值",
                        pollMs = 10,
                        supplier = { 7 },
                    ) { it > 100 }
                }
            assertEquals("awaitValue 超时 (100ms): eager 值 最后观测值: 7", valueError?.message)
        }

    private fun failureOf(block: () -> Unit): AssertionError? =
        try {
            block()
            null
        } catch (e: AssertionError) {
            e
        }

    private suspend fun throwableOf(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (e: Throwable) {
            e
        }
}
