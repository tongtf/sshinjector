package cn.srv0.sshinjector.testing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** harness 骨架自测: 每个替身至少一条行为断言, 等待工具的成功/失败路径都走到。 */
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

    private fun failureOf(block: () -> Unit): AssertionError? =
        try {
            block()
            null
        } catch (e: AssertionError) {
            e
        }
}
