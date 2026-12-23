package cn.srv0.sshinjector.testing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [awaitMainQueueUntil] 的自测: 每次采样先 `runCurrent()` 驱动 Main 队列, 但绝不 `advanceUntilIdle`。
 *
 * 六条不变量:
 * 1. 条件一开始就为 true → 立即返回, 不推进虚拟时间;
 * 2. Main 队列上 `delay` 到期的主体会由 helper 的 `runCurrent()` 执行, 条件随后成立;
 * 3. 永不满足的条件 → 在预算内带描述失败 (不提前放弃, 也不挂死);
 * 4. 条件抛出的异常原样上抛, 不被折成超时;
 * 5. 连续调用各带自己的描述, 前一次的状态不泄漏到后一次;
 * 6. Main 上有 `while(true)` 轮询时, 已为 true 的条件照样立即返回 (未用 `advanceUntilIdle`)。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TestScopeWaitTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Test
    fun `already true condition returns immediately without consuming virtual time`() =
        runTest(mainRule.testDispatcher) {
            var evaluations = 0

            awaitMainQueueUntil(timeoutMs = 1_000, description = "立即满足") {
                evaluations++
                true
            }

            assertEquals("条件只需被求值一次", 1, evaluations)
            assertEquals("立即满足不得推进虚拟时间", 0L, testScheduler.currentTime)
        }

    @Test
    fun `runCurrent drives a delayed Main coroutine until the condition flips`() =
        runTest(mainRule.testDispatcher) {
            var ready = false
            val job =
                launch(Dispatchers.Main) {
                    delay(10)
                    ready = true
                }
            try {
                // 只把时钟拨到续体的到期时刻 (advanceTimeBy 不执行恰好落在目标时刻的任务),
                // 任务本身仍留在 Main 队列里, 由 helper 的 runCurrent 执行。
                advanceTimeBy(10)
                assertFalse("到期时刻的续体必须仍在队列里", ready)

                awaitMainQueueUntil(timeoutMs = 1_000, description = "Main 续体在 delay 到期后置位") { ready }

                assertTrue("helper 返回时条件必须已成立", ready)
                assertEquals(
                    "helper 只跑当前时刻的任务, 不得再推进虚拟时间",
                    10L,
                    testScheduler.currentTime,
                )
            } finally {
                job.cancel()
            }
        }

    @Test
    fun `a never true condition fails with the description inside the budget`() =
        runTest(mainRule.testDispatcher) {
            val startedAt = System.nanoTime()

            val error =
                thrownOf { awaitMainQueueUntil(timeoutMs = 100, description = "永不满足的条件") { false } }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

            assertTrue("超时必须抛 AssertionError 而不是静默返回: $error", error is AssertionError)
            assertTrue(
                "失败信息必须带描述: ${error?.message}",
                error?.message?.contains("永不满足的条件") == true,
            )
            assertTrue("预算必须被真正等完, 不得提前放弃 (elapsed=${elapsedMs}ms)", elapsedMs >= 100)
            assertTrue("必须有界, 不得挂死 (elapsed=${elapsedMs}ms)", elapsedMs < 5_000)
        }

    @Test
    fun `a condition exception propagates unchanged`() =
        runTest(mainRule.testDispatcher) {
            val boom = IllegalStateException("condition exploded")

            val thrown =
                thrownOf {
                    awaitMainQueueUntil(timeoutMs = 1_000, description = "会抛异常的条件") { throw boom }
                }

            assertSame("条件异常必须原样上抛 (不得转成超时)", boom, thrown)
            assertEquals("condition exploded", thrown?.message)
        }

    @Test
    fun `sequential calls keep their own descriptions and do not leak state`() =
        runTest(mainRule.testDispatcher) {
            var first = false
            val firstJob = launch(Dispatchers.Main) { first = true }
            try {
                awaitMainQueueUntil(timeoutMs = 1_000, description = "第一次: Main 队列置位") { first }
            } finally {
                firstJob.cancel()
            }
            assertTrue("第一次调用必须驱动 Main 队列", first)

            var second = false
            val secondJob = launch(Dispatchers.Main) { second = true }
            try {
                awaitMainQueueUntil(timeoutMs = 1_000, description = "第二次: 另一个条件") { second }
            } finally {
                secondJob.cancel()
            }
            assertTrue("第二次调用必须独立驱动 Main 队列", second)

            val error =
                thrownOf { awaitMainQueueUntil(timeoutMs = 50, description = "第三次: 自己的描述") { false } }
            assertTrue("永不满足的条件必须抛 AssertionError: $error", error is AssertionError)
            val message = error?.message.orEmpty()
            assertTrue("失败信息必须带本次描述: $message", message.contains("第三次: 自己的描述"))
            assertFalse(
                "前两次的描述不得泄漏进来: $message",
                message.contains("第一次") || message.contains("第二次"),
            )
        }

    @Test
    fun `an infinite Main polling loop never blocks an already true condition`() =
        runTest(mainRule.testDispatcher, timeout = 5.seconds) {
            var ticks = 0
            val spinner =
                launch(Dispatchers.Main) {
                    while (true) {
                        delay(100)
                        ticks++
                    }
                }
            try {
                awaitMainQueueUntil(timeoutMs = 1_000, description = "已有 true 条件") { true }

                assertEquals(
                    "不得推进虚拟时间 (advanceUntilIdle 会被无限轮询永远卡住)",
                    0L,
                    testScheduler.currentTime,
                )
                assertEquals("不得驱动无限轮询", 0, ticks)
            } finally {
                spinner.cancel()
                runCurrent()
            }
        }

    /** 捕获 [block] 抛出的任意异常 (含 [AssertionError]), 正常返回时给 null。 */
    private fun thrownOf(block: () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (e: Throwable) {
            e
        }
}
