package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.testing.awaitUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 有界结算 (并发评审 finding 1.3): 条目被写线程取走且卡在内核写里时, 等待者必须在预算内放弃,
 * 而不是每隔一个复查间隔永远醒来重试 (那会每次重连沉积线程, 最终打满 SshIoDispatcher 上限)。
 *
 * 全部用假 OutputStream 在纯 JVM 上跑; 每个等待都有界, 不 sleep 赌时序。
 */
class TunWriterSettlementBoundTest {
    /** 写线程卡在 write 上: close 被刻意忽略, 只有测试放行 [release] 才返回。 */
    private class StuckForeverSink : OutputStream() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeCalls = AtomicInteger()

        override fun write(b: Int): Unit = throw AssertionError("TunWriter 必须以整个 byte[] 写入, 不应调用单字节 write")

        override fun write(b: ByteArray) {
            entered.countDown()
            // 有界等待只为不把测试 JVM 挂死: 用例结束总会放行; 到期按写失败收敛。
            if (!release.await(30, TimeUnit.SECONDS)) throw IOException("test sink never released")
        }

        override fun close() {
            closeCalls.incrementAndGet()
            // 刻意不解阻塞: 模拟"内核里已阻塞的 write(2) 不会因 close 而返回"
        }
    }

    /** 写线程卡在 write 上, 但测试放行 [gate] 后能正常写完。 */
    private class GateSink : OutputStream() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)

        override fun write(b: Int): Unit = throw AssertionError("TunWriter 必须以整个 byte[] 写入, 不应调用单字节 write")

        override fun write(b: ByteArray) {
            entered.countDown()
            gate.await(5, TimeUnit.SECONDS)
        }
    }

    private fun runAsync(block: () -> Unit): CountDownLatch {
        val done = CountDownLatch(1)
        Thread {
            try {
                block()
            } finally {
                done.countDown()
            }
        }.apply { isDaemon = true }.start()
        return done
    }

    /**
     * finding 1.3 的核心形态: 阻塞条目已被写线程 poll 走并卡在永不返回的 write 里, close 的
     * failRemaining 够不到它、关流也解不了阻塞。等待者必须在一个预算内放弃并按失败结算,
     * 而不是无限循环。
     */
    @Test
    fun `a write owned by a permanently stuck writer is abandoned within the settle budget`() {
        val sink = StuckForeverSink()
        val failures = AtomicInteger()
        val writtenCallbacks = AtomicInteger()
        val writer =
            TunWriter(
                capacity = 4,
                joinTimeoutMs = 100,
                settleTimeoutMs = 100,
                onWritten = { writtenCallbacks.incrementAndGet() },
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(sink)
        try {
            var result = true
            val done = runAsync { result = writer.writeBlocking("a".toByteArray()) }
            assertTrue("写线程必须先取走条目并卡在写上", sink.entered.await(5, TimeUnit.SECONDS))

            // close: 两次有界 join 都超时 (写线程卡死), 关流也不解阻塞。
            writer.close()

            assertTrue(
                "写线程永不结算时等待者必须在预算内放弃, 不能无限循环",
                done.await(5, TimeUnit.SECONDS),
            )
            assertFalse("被放弃的等待按失败返回", result)
            assertTrue("放弃必须计一次失败 (可观测)", failures.get() >= 1)
            assertEquals("放弃结算只发生一次", 1L, writer.abandonedSettleCountForTest())
            assertEquals("close 必须真的尝试关流一次", 1, sink.closeCalls.get())
        } finally {
            sink.release.countDown()
            writer.close() // 幂等: 断言提前失败时也保证写线程收敛
        }
        awaitUntil(2_000, "放行后被放弃的写线程必须收敛退出") { !writer.isWriterThreadAliveForTest() }
        assertEquals("被放弃的条目在写线程迟到完成时不得重复结算", 0, writtenCallbacks.get())
    }

    /** 正常结算必须保持今天的快路径: 闩锁一响就返回真实结果, 绝不先等满一个复查间隔。 */
    @Test
    fun `a normally settling entry still returns its true result quickly`() {
        val sink = GateSink()
        val failures = AtomicInteger()
        // settleTimeoutMs 故意很大: 若实现先等间隔再判断, 本用例的 5s 等待必然超时。
        val writer = TunWriter(settleTimeoutMs = 10_000, onWriteFailed = { failures.incrementAndGet() })
        writer.attach(sink)
        try {
            var result = false
            val done = runAsync { result = writer.writeBlocking("a".toByteArray()) }
            assertTrue("写线程必须已取走条目", sink.entered.await(5, TimeUnit.SECONDS))
            sink.gate.countDown()

            assertTrue("闩锁一响就必须返回, 不得等满复查间隔", done.await(5, TimeUnit.SECONDS))
            assertTrue("正常写出的条目必须返回真实结果", result)
            assertEquals("正常结算不得计失败", 0, failures.get())
            assertEquals("正常结算不得记放弃", 0L, writer.abandonedSettleCountForTest())
        } finally {
            sink.gate.countDown()
            writer.close()
        }
    }

    /** close 的既有语义不变: 队列里还没被取走的阻塞写仍由 close 结算为失败 (不是放弃)。 */
    @Test
    fun `close still settles a queued blocking write`() {
        val sink = GateSink()
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                capacity = 4,
                joinTimeoutMs = 100,
                settleTimeoutMs = 100,
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(sink)
        try {
            assertTrue(writer.write("a".toByteArray()))
            assertTrue("写线程必须卡在 a 的写上", sink.entered.await(5, TimeUnit.SECONDS))

            var result = true
            val done = runAsync { result = writer.writeBlocking("b".toByteArray()) }
            awaitUntil(5_000, "阻塞写必须已入队") { writer.depth() >= 1 }

            writer.close()

            assertTrue("close 必须结算仍在队列里的阻塞写", done.await(5, TimeUnit.SECONDS))
            assertFalse("未写出的排队条目按失败返回", result)
            assertTrue("失败必须计数", failures.get() >= 1)
            assertEquals("队列里的条目由 close/摘除结算, 不是有界放弃", 0L, writer.abandonedSettleCountForTest())
        } finally {
            sink.gate.countDown()
            writer.close()
        }
    }

    /**
     * 上限只对"出口已关闭"生效: 出口仍健康时, 慢写只是 TUN 背压, 多个复查间隔过去也必须继续等
     * (把健康写入判失败 = 丢回程数据, 本栈无重传)。
     */
    @Test
    fun `a slow but healthy write is never abandoned`() {
        val sink = GateSink()
        val failures = AtomicInteger()
        val writer = TunWriter(settleTimeoutMs = 100, onWriteFailed = { failures.incrementAndGet() })
        writer.attach(sink)
        try {
            var result = false
            val done = runAsync { result = writer.writeBlocking("a".toByteArray()) }
            assertTrue(sink.entered.await(5, TimeUnit.SECONDS))

            // 多个复查间隔过去, 但还没 close: 必须继续等。
            assertFalse("健康但慢的写入不得被判失败", done.await(300, TimeUnit.MILLISECONDS))

            sink.gate.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(result)
            assertEquals("不得计失败", 0, failures.get())
            assertEquals("不得记放弃", 0L, writer.abandonedSettleCountForTest())
        } finally {
            sink.gate.countDown()
            writer.close()
        }
    }
}
