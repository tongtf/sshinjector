package cn.srv0.sshinjector.testing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** harness 骨架自测: 每个替身至少一条行为断言, 等待工具的成功/失败路径都走到。 */
@OptIn(ExperimentalCoroutinesApi::class)
class HarnessSelfTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Test
    fun `main dispatcher rule installs a test dispatcher`() {
        val ran = AtomicInteger()
        val job = CoroutineScope(Dispatchers.Main).launch { ran.incrementAndGet() }
        assertEquals("StandardTestDispatcher: 推进前不得执行", 0, ran.get())
        mainRule.advanceUntilIdle()
        assertEquals("推进虚拟时间后必须执行", 1, ran.get())
        job.cancel()
    }

    @Test
    fun `runRuleTest runs the body on the rule scheduler`() =
        mainRule.runRuleTest {
            assertEquals("新 scheduler 起点必须是 0", 0L, mainRule.scheduler.currentTime)
            delay(123)
            assertEquals("用例体的虚拟时间必须记在规则 scheduler 上", 123L, mainRule.scheduler.currentTime)
        }

    @Test
    fun `runRuleTest propagates a failing body`() {
        val failure = failureOf { mainRule.runRuleTest { assertEquals("expected", "actual") } }
        assertNotNull("断言失败必须上抛, 不能被吞掉", failure)
        assertTrue("失败信息必须原样带回: ${failure?.message}", failure?.message?.contains("expected") == true)
    }

    @Test
    fun `runRuleTest exposes the rule scheduler as testScheduler`() =
        mainRule.runRuleTest {
            assertSame("testScheduler 必须就是规则那一个实例", mainRule.scheduler, testScheduler)
        }

    @Test
    fun `runRuleTest does not create a second scheduler`() {
        val ticks = AtomicInteger()
        val mainJob =
            CoroutineScope(Dispatchers.Main).launch {
                delay(5)
                ticks.incrementAndGet()
            }
        try {
            mainRule.runRuleTest {
                delay(10)
                assertEquals("Main 协程与用例体必须共用一个 scheduler", 1, ticks.get())
            }
        } finally {
            mainJob.cancel()
        }
    }

    @Test
    fun `runRuleTest default timeout still runs long virtual delays`() =
        mainRule.runRuleTest {
            delay(10_000)
            assertEquals("默认 60s 是墙钟看门狗, 不限制虚拟时间", 10_000L, testScheduler.currentTime)
        }

    @Test
    fun `runRuleTest timeout is wall clock, not a virtual time budget`() =
        mainRule.runRuleTest(timeout = 50.milliseconds) {
            assertSame("显式 timeout 不得换掉规则的 scheduler", mainRule.scheduler, testScheduler)
            delay(10_000)
            assertEquals("虚拟时间 10s 远超 50ms 墙钟 timeout, 照样成功", 10_000L, testScheduler.currentTime)
        }

    @Test
    fun `runRuleTest timeout fails a body that never completes`() {
        // 看门狗失效时这里会永久挂起, 所以放到 daemon 线程并用有界闩锁收口 (同下方阻塞写用例)。
        val failure = AtomicReference<AssertionError?>()
        val finished = CountDownLatch(1)
        Thread {
            try {
                failure.set(failureOf { mainRule.runRuleTest(timeout = 100.milliseconds) { awaitCancellation() } })
            } finally {
                finished.countDown()
            }
        }.apply { isDaemon = true }.start()
        assertTrue("墙钟看门狗必须在界内触发 (timeout = 100ms)", finished.await(5, TimeUnit.SECONDS))
        assertNotNull("永不完成的主体必须被墙钟看门狗判失败", failure.get())
        assertTrue(
            "失败信息必须指出等待超时: ${failure.get()?.message}",
            failure.get()?.message?.contains("After waiting for") == true,
        )
    }

    @Test
    fun `runRuleTest propagates a failing body with an explicit timeout`() {
        val failure =
            failureOf {
                mainRule.runRuleTest(timeout = 5.seconds) { assertEquals("expected", "actual") }
            }
        assertNotNull("断言失败必须上抛, 不能被吞掉", failure)
        assertTrue("失败信息必须原样带回: ${failure?.message}", failure?.message?.contains("expected") == true)
    }

    @Test
    fun `tun sink records packets and counts failures`() {
        val sink = FakeTunSink()
        assertTrue(sink.write("a".toByteArray()))
        assertTrue(sink.writeBlocking("b".toByteArray()))
        assertEquals(2, sink.packetCount)
        assertEquals("ab", sink.text())
        sink.acceptWrites = false
        assertFalse(sink.write("c".toByteArray()))
        assertFalse(sink.writeBlocking("d".toByteArray()))
        assertEquals("失败写入不得被捕获", 2, sink.packetCount)
        assertEquals("每次失败都必须计数", 2, sink.dropped.get())
    }

    @Test
    fun `tun sink blocking write can be gated and released`() {
        val sink = FakeTunSink()
        val gate = sink.gateBlockingWrites()
        val done = CountDownLatch(1)
        val written = AtomicInteger()
        Thread {
            if (sink.writeBlocking("x".toByteArray())) written.incrementAndGet()
            done.countDown()
        }.apply { isDaemon = true }.start()
        assertTrue("写线程应进入闸门", sink.blockingWriteEntered.await(5, TimeUnit.SECONDS))
        assertFalse("闸门未放开前不得完成", done.await(100, TimeUnit.MILLISECONDS))
        gate.countDown()
        assertTrue("放开后必须在界内完成", done.await(5, TimeUnit.SECONDS))
        assertEquals(1, written.get())
        assertEquals("x", sink.text())
    }

    @Test
    fun `tun sink batch write succeeds by default and records packets in order`() {
        val sink = FakeTunSink()
        assertTrue(sink.writeBlockingBatch(listOf("a".toByteArray(), "b".toByteArray())))
        assertEquals("默认批量写必须逐包捕获且保序", "ab", sink.text())
        assertEquals(1, sink.batchAttempts.get())
        assertEquals("成功的批量不得计入失败", 0, sink.failedBatches.get())
        assertEquals(0, sink.dropped.get())
    }

    @Test
    fun `tun sink can fail only batch writes while individual writes still succeed`() {
        val sink = FakeTunSink()
        sink.failBatchWrites = true
        assertFalse(sink.writeBlockingBatch(listOf("a".toByteArray(), "b".toByteArray())))
        assertEquals("失败的批量不得捕获任何包", 0, sink.packetCount)
        assertEquals(1, sink.batchAttempts.get())
        assertEquals(1, sink.failedBatches.get())
        assertEquals("批量写失败不是队列丢弃, 不得计 dropped", 0, sink.dropped.get())

        assertTrue("控制包写不受批量失败开关影响", sink.write("c".toByteArray()))
        assertTrue("阻塞单包写不受批量失败开关影响", sink.writeBlocking("d".toByteArray()))
        assertEquals("单包写照常捕获", "cd", sink.text())
        assertEquals("单包写不得动批量计数", 1, sink.batchAttempts.get())
        assertEquals(1, sink.failedBatches.get())

        sink.failBatchWrites = false
        assertTrue(sink.writeBlockingBatch(listOf("e".toByteArray())))
        assertEquals("恢复后批量写重新捕获", "cde", sink.text())
        assertEquals(2, sink.batchAttempts.get())
        assertEquals("恢复后不得再记失败", 1, sink.failedBatches.get())
    }

    @Test
    fun `tun sink global write failure also marks the batch as failed`() {
        val sink = FakeTunSink()
        sink.acceptWrites = false
        assertFalse(sink.writeBlockingBatch(listOf("a".toByteArray(), "b".toByteArray())))
        assertEquals(0, sink.packetCount)
        assertEquals(1, sink.batchAttempts.get())
        assertEquals("全局失败导致的批量失败同样计数", 1, sink.failedBatches.get())
        assertEquals("全局失败按包数计入 dropped", 2, sink.dropped.get())
    }

    @Test
    fun `tun sink per-packet predicate fails only matching writes`() {
        val sink = FakeTunSink()
        sink.failWritesWhen = { it.contentEquals("bad".toByteArray()) }

        assertFalse("命中的包必须按失败结算", sink.write("bad".toByteArray()))
        assertTrue("未命中的包照常成功", sink.write("good".toByteArray()))
        assertEquals("失败包不得被捕获", "good", sink.text())
        assertEquals("每次非阻塞写都是一次尝试", 2, sink.writeAttempts.get())
        assertEquals("writeCalls 是 writeAttempts 的旧名", 2, sink.writeCalls.get())
        assertEquals("只有谓词命中才计失败写", 1, sink.failedWrites.get())
        assertEquals("谓词失败不是队列丢弃, 不得计 dropped", 0, sink.dropped.get())
    }

    @Test
    fun `tun sink predicate sees the exact bytes`() {
        val sink = FakeTunSink()
        val seen = mutableListOf<ByteArray>()
        sink.failWritesWhen = {
            seen += it.copyOf()
            false
        }
        val payload = byteArrayOf(0, 1, 0x7F, -1, 42)
        assertTrue(sink.write(payload))
        assertEquals("谓词每条写都要被问一次", 1, seen.size)
        assertArrayEquals("谓词必须拿到完整原始字节 (含 0 与高位)", payload, seen.single())
    }

    @Test
    fun `tun sink predicate can be toggled off`() {
        val sink = FakeTunSink()
        sink.failWritesWhen = { true }
        assertFalse(sink.write("dropped".toByteArray()))
        assertEquals(1, sink.failedWrites.get())

        sink.failWritesWhen = null
        assertTrue("谓词清空后恢复成功", sink.write("kept".toByteArray()))
        assertEquals("清空谓词不得回退已记失败", 1, sink.failedWrites.get())
        assertEquals("尝试数继续累计", 2, sink.writeAttempts.get())
        assertEquals("kept", sink.text())
    }

    @Test
    fun `tun sink predicate does not affect blocking or batch writes`() {
        val sink = FakeTunSink()
        sink.failWritesWhen = { true }

        assertTrue("阻塞单包写不受逐包谓词影响", sink.writeBlocking("a".toByteArray()))
        assertTrue("批量写不受逐包谓词影响", sink.writeBlockingBatch(listOf("b".toByteArray())))
        assertEquals("ab", sink.text())
        assertEquals("谓词只作用于非阻塞 write", 0, sink.writeAttempts.get())
        assertEquals(0, sink.failedWrites.get())
        assertEquals(0, sink.dropped.get())
        assertEquals(1, sink.batchAttempts.get())
        assertEquals(0, sink.failedBatches.get())
    }

    @Test
    fun `tunnel channel streams input and records output`() {
        val channel = FakeTunnelChannel(sessionId = "S-self")
        assertEquals("S-self", channel.sessionId)
        assertTrue(channel.transportAlive)
        val input = channel.inputStream!!
        channel.feed("hello")
        val buf = ByteArray(5)
        assertEquals("应读满 5 字节", 5, input.read(buf))
        assertArrayEquals("hello".toByteArray(), buf)
        channel.outputStream!!.write("ping".toByteArray())
        assertEquals("ping", channel.writtenText())
        assertTrue(channel.isConnected)
        channel.disconnect()
        assertEquals(1, channel.disconnectCalls.get())
        assertFalse(channel.isConnected)
        assertEquals("断开后读到 EOF", -1, input.read())
    }

    @Test
    fun `tunnel channel connect returns the configured result`() {
        assertTrue("默认 connect 成功", FakeTunnelChannel().connect(1_000))

        val rejecting = FakeTunnelChannel(connectResult = false)
        assertFalse("connectResult=false 必须返回 false", rejecting.connect(1_000))
        assertEquals("每次调用都必须计数", 1, rejecting.connectCalls.get())
    }

    @Test
    fun `tunnel channel connect throws the configured exception after counting`() {
        val boom = IllegalStateException("tunnel connect exploded")
        val channel = FakeTunnelChannel(connectThrows = boom)
        val thrown = assertThrows(IllegalStateException::class.java) { channel.connect(1_000) }
        assertSame("必须原样抛出同一实例", boom, thrown)
        assertEquals("抛出前必须记录调用", 1, channel.connectCalls.get())
    }

    @Test
    fun `losing the session flips transportAlive and ends input`() {
        val channel = FakeTunnelChannel()
        channel.loseSession()
        assertFalse(channel.transportAlive)
        assertEquals(-1, channel.inputStream!!.read())
    }

    @Test
    fun `awaitUntil succeeds once the condition flips`() {
        val counter = AtomicInteger()
        Thread { counter.incrementAndGet() }.apply { isDaemon = true }.start()
        awaitUntil(5_000, "counter 达到 1") { counter.get() == 1 }
        assertEquals(1, counter.get())
    }

    @Test
    fun `awaitUntil fails loudly on timeout`() {
        val error = failureOf { awaitUntil(100, "永不满足的条件") { false } }
        assertNotNull("超时必须抛 AssertionError 而不是静默返回", error)
        assertTrue("失败信息必须带条件描述: ${error?.message}", error?.message?.contains("永不满足的条件") == true)
    }

    @Test
    fun `awaitCount reports the last observed value`() {
        val error = failureOf { awaitCount(expected = 3, timeoutMs = 100, description = "计数") { 1 } }
        assertNotNull("超时必须抛 AssertionError 而不是静默返回", error)
        assertTrue("失败信息必须带实际值: ${error?.message}", error?.message?.contains("实际 1") == true)
    }

    @Test
    fun `awaitValue returns the first matching value without delay`() =
        runTest(timeout = 30.seconds) {
            val calls = AtomicInteger()
            val value =
                awaitValue(description = "首个值", supplier = { calls.incrementAndGet() }, predicate = { it == 1 })
            assertEquals(1, value)
            assertEquals("首个值即命中, 不得再轮询", 1, calls.get())
            assertEquals("立即命中不得消耗虚拟时间", 0, testScheduler.currentTime)
        }

    @Test
    fun `awaitValue polls on virtual time until the value appears`() =
        runTest(timeout = 30.seconds) {
            val calls = AtomicInteger()
            val value =
                awaitValue(
                    timeoutMs = 1_000,
                    description = "counter 达到 3",
                    pollMs = 20,
                    supplier = { calls.incrementAndGet() },
                    predicate = { it >= 3 },
                )
            assertEquals(3, value)
            assertEquals(3, calls.get())
            assertEquals("两次轮询间隔 = 40ms 虚拟时间", 40, testScheduler.currentTime)
        }

    @Test
    fun `awaitValue timeout reports description and last observed value`() =
        runTest(timeout = 30.seconds) {
            val error =
                throwableOf {
                    awaitValue<Int>(
                        timeoutMs = 100,
                        description = "大于 100",
                        pollMs = 10,
                        supplier = { 7 },
                        predicate = { it > 100 },
                    )
                }
            assertTrue("超时必须抛 AssertionError 而不是静默返回: $error", error is AssertionError)
            assertTrue("失败信息必须带描述: ${error?.message}", error?.message?.contains("大于 100") == true)
            assertTrue("失败信息必须带最后观测值: ${error?.message}", error?.message?.contains("7") == true)
        }

    @Test
    fun `awaitValue propagates predicate exceptions`() =
        runTest(timeout = 30.seconds) {
            val thrown =
                throwableOf {
                    val value =
                        awaitValue(description = "谓词抛异常", supplier = { "v" }, predicate = { error("predicate boom") })
                    fail("谓词异常时必须抛出, 不能正常返回: $value")
                }
            assertTrue("谓词异常必须原样上抛, 不能被误判成超时: $thrown", thrown is IllegalStateException)
            assertEquals("predicate boom", thrown?.message)
        }

    @Test
    fun `awaitValue uses real delays and a real timeout off the test scheduler`() =
        runTest(timeout = 30.seconds) {
            val startedAt = System.nanoTime()
            val observed =
                withContext(Dispatchers.Default) {
                    awaitValue(
                        timeoutMs = 2_000,
                        description = "真实等待 20ms",
                        pollMs = 5,
                        supplier = { (System.nanoTime() - startedAt) / 1_000_000 },
                        predicate = { it >= 20 },
                    )
                }
            assertTrue("真实调度器上 delay 必须真实流逝: 观测 ${observed}ms", observed >= 20)

            val timeoutStartedAt = System.nanoTime()
            val error =
                withContext(Dispatchers.Default) {
                    throwableOf {
                        awaitValue<Int>(
                            timeoutMs = 60,
                            description = "真实时钟",
                            pollMs = 5,
                            supplier = { -1 },
                            predicate = { it > 0 },
                        )
                    }
                }
            val elapsedMs = (System.nanoTime() - timeoutStartedAt) / 1_000_000
            assertTrue("真实调度器上超时也必须失败: $error", error is AssertionError)
            assertTrue("失败信息必须带最后观测值: ${error?.message}", error?.message?.contains("-1") == true)
            assertTrue("超时必须按真实时间计时 (elapsed=${elapsedMs}ms)", elapsedMs >= 50)
            assertEquals("真实调度器上的等待不得计入虚拟时间", 0, testScheduler.currentTime)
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
