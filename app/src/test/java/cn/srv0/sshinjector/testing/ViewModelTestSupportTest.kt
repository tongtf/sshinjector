package cn.srv0.sshinjector.testing

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [ViewModelTestSupport] 的通道/Deferred 等待助手自测 (2026-12-23)。
 *
 * 锁死四条不变量:
 * 1. 成功路径原样返回值, 且不推进 `runTest` 的虚拟时间;
 * 2. 超时抛带函数名/预算/描述的 [AssertionError], 不是裸 [TimeoutCancellationException];
 * 3. 等待永远有界: 空通道/未完成 Deferred 在预算内失败, 不挂死 CI;
 * 4. 超时按**真实**毫秒计: `runTest` 的虚拟时钟既推不动真实线程, 也不得把预算自动推进掉。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelTestSupportTest {
    @Test
    fun `awaitChannelValue returns the first queued value`() =
        runTest(timeout = 30.seconds) {
            val channel = Channel<Int>(Channel.UNLIMITED)
            channel.send(7)
            channel.send(8)

            assertEquals(7, awaitChannelValue(channel, description = "数值通道"))
            assertEquals("成功路径不得推进虚拟时间", 0L, testScheduler.currentTime)
        }

    @Test
    fun `awaitChannelValue observes a value produced on a real thread`() =
        runTest(timeout = 30.seconds) {
            val channel = Channel<Int>(Channel.UNLIMITED)
            backgroundScope.launch(Dispatchers.Default) { channel.send(9) }

            assertEquals(9, awaitChannelValue(channel, timeoutMs = 5_000, description = "真实线程通道"))
        }

    @Test
    fun `awaitDeferred returns the completed value`() =
        runTest(timeout = 30.seconds) {
            assertEquals("done", awaitDeferred(CompletableDeferred("done"), description = "完成信号"))
        }

    @Test
    fun `awaitDeferred observes a coroutine on the test dispatcher without advancing time`() =
        runTest(timeout = 30.seconds) {
            val deferred = async(UnconfinedTestDispatcher(testScheduler)) { 42 }

            assertEquals(42, awaitDeferred(deferred, description = "计算任务"))
            assertEquals("成功路径不得推进虚拟时间", 0L, testScheduler.currentTime)
        }

    @Test
    fun `awaitChannelValue timeout names the helper, budget and description`() =
        runTest(timeout = 30.seconds) {
            val error =
                throwableOf {
                    awaitChannelValue(Channel<Int>(Channel.UNLIMITED), timeoutMs = 100, description = "错误通道")
                }

            assertTrue("超时必须抛 AssertionError: $error", error is AssertionError)
            assertFalse("不得暴露裸 TimeoutCancellationException", error is TimeoutCancellationException)
            assertTrue(
                "信息必须带函数名与预算: ${error?.message}",
                error?.message?.contains("awaitChannelValue 超时 (100ms)") == true,
            )
            assertTrue("信息必须带描述: ${error?.message}", error?.message?.contains("错误通道") == true)
        }

    @Test
    fun `awaitDeferred timeout names the helper, budget and description`() =
        runTest(timeout = 30.seconds) {
            val error =
                throwableOf {
                    awaitDeferred(CompletableDeferred<Int>(), timeoutMs = 100, description = "未完成任务")
                }

            assertTrue("超时必须抛 AssertionError: $error", error is AssertionError)
            assertFalse("不得暴露裸 TimeoutCancellationException", error is TimeoutCancellationException)
            assertTrue(
                "信息必须带函数名与预算: ${error?.message}",
                error?.message?.contains("awaitDeferred 超时 (100ms)") == true,
            )
            assertTrue("信息必须带描述: ${error?.message}", error?.message?.contains("未完成任务") == true)
        }

    @Test
    fun `both helpers give up after their budget instead of waiting forever`() =
        runTest(timeout = 30.seconds) {
            val startedAt = System.nanoTime()

            throwableOf { awaitChannelValue(Channel<Int>(Channel.UNLIMITED), timeoutMs = 150, description = "空通道") }
            throwableOf { awaitDeferred(CompletableDeferred<Int>(), timeoutMs = 150, description = "未完成 Deferred") }

            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("不得提前放弃 (elapsed=${elapsedMs}ms)", elapsedMs >= 300)
            assertTrue("必须有界, 不得挂死 CI (elapsed=${elapsedMs}ms)", elapsedMs < 10_000)
        }

    @Test
    fun `runTest virtual time does not consume the real timeout budget`() =
        runTest(timeout = 30.seconds) {
            val channelError =
                throwableOf {
                    awaitChannelValue(Channel<Int>(Channel.UNLIMITED), timeoutMs = 100, description = "虚拟时钟")
                }
            val deferredError =
                throwableOf {
                    awaitDeferred(CompletableDeferred<Int>(), timeoutMs = 100, description = "虚拟时钟")
                }

            assertTrue("通道等待必须超时: $channelError", channelError is AssertionError)
            assertTrue("Deferred 等待必须超时: $deferredError", deferredError is AssertionError)
            assertEquals("超时按真实毫秒计, runTest 不得把虚拟时间推进掉", 0L, testScheduler.currentTime)
        }

    private suspend fun throwableOf(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (e: Throwable) {
            e
        }
}
