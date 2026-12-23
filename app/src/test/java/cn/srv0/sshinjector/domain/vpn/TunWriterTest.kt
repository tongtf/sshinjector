package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * [TunWriter] 的单写者语义: FIFO 顺序、满队列时"控制包丢 / 数据包等"、写失败计数、
 * close 排空并释放等待者。
 *
 * 全部用假 OutputStream 在纯 JVM 上跑 (无需设备)。所有等待**有界**并显式 fail ——
 * AGENTS.md 记录过无界 `await` 把 CI 挂死 26 分钟的前例。
 */
class TunWriterTest {
    /** 记录写入内容, 可选: 进入 write 时置位 [entered], 然后等 [gate] 放开。 */
    private class GateSink(
        private val entered: CountDownLatch? = null,
        private val gate: CountDownLatch? = null,
        private val failEveryWrite: Boolean = false,
    ) : OutputStream() {
        val written: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        val bytes = ByteArrayOutputStream()

        override fun write(b: Int): Unit = throw AssertionError("TunWriter 必须以整个 byte[] 写入, 不应调用单字节 write")

        override fun write(b: ByteArray) {
            entered?.countDown()
            gate?.await(5, TimeUnit.SECONDS)
            if (failEveryWrite) throw IOException("boom")
            bytes.write(b)
            written += String(b, Charsets.UTF_8)
        }
    }

    private fun runAsync(block: () -> Unit): CountDownLatch {
        val done = CountDownLatch(1)
        Thread {
            block()
            done.countDown()
        }.apply { isDaemon = true }.start()
        return done
    }

    /**
     * 写线程卡死替身: [write] 一直等到 [close] 被调用, 然后抛 [IOException] (真实 TUN 流被关闭后
     * 的写入行为)。用来验证 [TunWriter.close] 在 join 超时后会主动关流解阻塞, 而不是只释放
     * 等待者、把写线程继续留在那里。
     */
    private class BlockingOnCloseSink : OutputStream() {
        val entered = CountDownLatch(1)
        val closeCalls = AtomicInteger()
        private val closed = CountDownLatch(1)

        override fun write(b: Int): Unit = throw AssertionError("TunWriter 必须以整个 byte[] 写入, 不应调用单字节 write")

        override fun write(b: ByteArray) {
            entered.countDown()
            // 有界等待: close 不来时用例显式失败 (IOException 计失败), 而不是把 CI 挂死
            if (!closed.await(5, TimeUnit.SECONDS)) throw IOException("close() 未关闭输出流")
            throw IOException("stream closed")
        }

        override fun close() {
            closeCalls.incrementAndGet()
            closed.countDown()
        }
    }

    @Before
    fun setUpLogThrottle() {
        // 标签拒绝会写一条节流 WARNING: 节流表是进程级的, 隔离掉其它用例留下的窗口
        AppLogHub.resetForTest()
    }

    @After
    fun tearDownLogThrottle() {
        AppLogHub.resetForTest()
    }

    // ---------------------------------------------------------------- 顺序

    @Test
    fun `writes reach the stream in enqueue order`() {
        val sink = GateSink()
        val writer = TunWriter(onWritten = {})
        writer.attach(sink)
        for (i in 1..50) assertTrue(writer.write("c$i".toByteArray()))
        for (i in 1..50) assertTrue(writer.writeBlocking("d$i".toByteArray()))
        writer.close()

        val expected = (1..50).joinToString("") { "c$it" } + (1..50).joinToString("") { "d$it" }
        assertEquals(expected, sink.bytes.toString("UTF-8"))
    }

    // ------------------------------------------------- 满队列: 控制丢 / 数据等

    @Test
    fun `a full queue drops control packets but blocks data writes`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val dropped = AtomicInteger()
        val sink = GateSink(entered, gate)
        val writer = TunWriter(capacity = 2, onWritten = {}, onControlDropped = { dropped.addAndGet(it) })
        writer.attach(sink)

        // 第 1 包被写线程取走并卡在 gate 上 → 队列空出 2 个位置
        assertTrue(writer.write("a".toByteArray()))
        assertTrue("写线程未取走第 1 包", entered.await(5, TimeUnit.SECONDS))

        assertTrue(writer.write("b".toByteArray()))
        assertTrue(writer.write("c".toByteArray()))
        assertFalse("队列满时必须丢弃控制包", writer.write("d".toByteArray()))
        assertEquals(1, dropped.get())

        var dataResult = false
        val dataDone =
            runAsync {
                dataResult = writer.writeBlocking("e".toByteArray())
            }
        // 队列仍满 → 数据写入必须一直等 (既不返回也不丢 —— 丢了就是回程永久洞)
        assertFalse("队列满时数据写入不得提前返回", dataDone.await(300, TimeUnit.MILLISECONDS))

        gate.countDown()
        assertTrue("放开写线程后数据写入应完成", dataDone.await(5, TimeUnit.SECONDS))
        assertTrue(dataResult)

        writer.close()
        assertEquals(listOf("a", "b", "c", "e"), sink.written.toList())
    }

    @Test
    fun `a data write that cannot enqueue within the budget is counted as failure`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                capacity = 1,
                queueWaitTimeoutMs = 200,
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(GateSink(entered, gate))

        // 写线程卡住 → 队列满且永不腾出空间
        assertTrue(writer.write("a".toByteArray()))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue(writer.write("b".toByteArray()))

        assertFalse("队列长时间满 → 回程数据写入必须失败返回 (不能无限等)", writer.writeBlocking("c".toByteArray()))
        assertTrue("必须计数为失败 (可观测), 而不是静默丢弃", failures.get() >= 1)
        gate.countDown()
        writer.close()
    }

    // ---------------------------------------------------------------- 批量

    @Test
    fun `batched data write preserves order and counts every packet`() {
        val sink = GateSink()
        val packets = AtomicInteger()
        val writer = TunWriter(onWritten = { packets.incrementAndGet() })
        writer.attach(sink)

        assertTrue(writer.writeBlockingBatch(listOf("x".toByteArray(), "y".toByteArray(), "z".toByteArray())))
        writer.close()

        assertEquals("批量写入必须保持包序", "xyz", sink.bytes.toString("UTF-8"))
        assertEquals("每个包都要回调 (packetsSentCounter 按包计数)", 3, packets.get())
    }

    @Test
    fun `batch write reports failure when the stream throws mid batch`() {
        val failures = AtomicInteger()
        val writer = TunWriter(onWriteFailed = { failures.incrementAndGet() })
        writer.attach(
            object : OutputStream() {
                private var writes = 0

                override fun write(b: Int) = throw IOException("boom")

                override fun write(b: ByteArray) {
                    if (++writes == 2) throw IOException("boom")
                }
            },
        )

        assertFalse(writer.writeBlockingBatch(listOf(ByteArray(1), ByteArray(1), ByteArray(1))))
        assertTrue("批量中途失败必须计数", failures.get() >= 1)
        writer.close()
    }

    @Test
    fun `a batch failing on the second packet still counts the first and releases the writer`() {
        val packets = AtomicInteger()
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                onWritten = { packets.incrementAndGet() },
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(
            object : OutputStream() {
                private var writes = 0

                override fun write(b: Int) = throw IOException("boom")

                override fun write(b: ByteArray) {
                    if (++writes == 2) throw IOException("boom")
                }
            },
        )

        // 返回 (而不是挂起) 本身就证明 done 闩锁被释放
        assertFalse(
            writer.writeBlockingBatch(listOf("a".toByteArray(), "b".toByteArray(), "c".toByteArray())),
        )
        writer.close()

        assertEquals("失败前已写出的第 1 个包必须计入成功 (逐包口径), 失败包及其后不计", 1, packets.get())
        assertEquals("这次失败本身只计一次", 1, failures.get())
    }

    // ---------------------------------------------------------------- 失败

    @Test
    fun `a stream failure is reported and fails the blocking write`() {
        val failures = AtomicInteger()
        val writtenBytes = AtomicInteger()
        val writer =
            TunWriter(
                onWritten = { writtenBytes.addAndGet(it) },
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(
            object : OutputStream() {
                override fun write(b: Int) = throw IOException("boom")

                override fun write(b: ByteArray) = throw IOException("boom")
            },
        )

        assertFalse(writer.writeBlocking(ByteArray(10)))
        assertEquals(1, failures.get())
        assertEquals("写失败不得计入成功字节", 0, writtenBytes.get())
        writer.close()
    }

    @Test
    fun `writes without an attached stream count as failures`() {
        val failures = AtomicInteger()
        val writer = TunWriter(onWriteFailed = { failures.incrementAndGet() })

        // 控制包仍然入队成功 (不能阻塞 packetLoop), 只是写的时候算失败
        assertTrue(writer.write(ByteArray(4)))
        // 数据写入返回真实结果: 没写出去就是 false
        assertFalse(writer.writeBlocking(ByteArray(4)))
        awaitUntil(5_000, "未挂载流时的写入必须计失败") { failures.get() >= 2 }
        writer.close()
    }

    // ---------------------------------------------------------------- 生命周期

    @Test
    fun `close drains what was already queued and exits the write thread`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val sink = GateSink(entered, gate)
        val writer = TunWriter(capacity = 8, joinTimeoutMs = 2000, onWritten = {})
        writer.attach(sink)

        assertTrue(writer.write("x".toByteArray()))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue(writer.write("y".toByteArray()))
        assertTrue(writer.write("z".toByteArray()))
        gate.countDown()

        writer.close()
        assertEquals("close 必须排空已入队的数据再退出", "xyz", sink.bytes.toString("UTF-8"))
        // "退出写线程"本身必须被断言: 只查字节排空无法发现写线程仍在跑 (close 的 join 超时后
        // 线程可能活着), 而残留写线程会在下一次 attach/新实例并发写同一个流。
        awaitUntil(2_000, "close 后写线程必须退出") { !writer.isWriterThreadAliveForTest() }
    }

    @Test
    fun `close releases a data write whose writer thread is stuck`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                capacity = 4,
                joinTimeoutMs = 200,
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(GateSink(entered, gate))

        assertTrue(writer.write("a".toByteArray())) // 被写线程取走并卡在 gate
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        var result = true
        val done = runAsync { result = writer.writeBlocking("b".toByteArray()) }
        // 容量 4 → 立即入队成功; 等它真的落到"等待写入"状态 (队列里能看到这条), 不用 sleep 赌时序
        awaitUntil(5_000, "数据写入必须已入队并保持等待") { writer.depth() >= 1 }
        assertFalse("写线程卡死时数据写入应保持等待", done.await(200, TimeUnit.MILLISECONDS))

        writer.close() // 写线程卡死 → join 超时 → 必须释放等待者
        assertTrue("close 必须释放仍在等待的回程写入", done.await(5, TimeUnit.SECONDS))
        assertFalse("写线程卡死时该写入按失败结算", result)
        assertTrue(failures.get() >= 1)
        gate.countDown()
    }

    /**
     * 写线程卡在流写上时, 只释放等待者并不能回收线程 (它持着流与队列, 醒来后还会继续写)。
     * `close()` 必须在第一次有界 join 超时后主动关闭输出流解阻塞, 再做第二次有界 join。
     */
    @Test
    fun `close unblocks a writer stuck in a stream write by closing the stream`() {
        val sink = BlockingOnCloseSink()
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                capacity = 4,
                joinTimeoutMs = 1_000,
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(sink)

        assertTrue(writer.write("a".toByteArray())) // 写线程取走并卡在 sink.write
        assertTrue("写线程必须已卡在流写上", sink.entered.await(5, TimeUnit.SECONDS))
        assertTrue("关流前写线程仍在 (卡在写上)", writer.isWriterThreadAliveForTest())

        var result = true
        val done = runAsync { result = writer.writeBlocking("b".toByteArray()) }
        awaitUntil(5_000, "数据写入必须已入队并保持等待") { writer.depth() >= 1 }

        val startedAt = System.nanoTime()
        writer.close()
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue("close 必须在有界时间内返回 (实测 ${elapsedMs}ms)", elapsedMs < 5_000)
        assertEquals("join 超时只计一次", 1L, writer.stuckJoinCountForTest())
        assertEquals("close 必须真的关闭输出流一次", 1, sink.closeCalls.get())
        assertFalse("关流解阻塞后写线程必须真正退出", writer.isWriterThreadAliveForTest())
        assertTrue("排队的数据必须被结算", done.await(5, TimeUnit.SECONDS))
        assertFalse("未写出的数据按失败返回", result)
        assertTrue("卡住的写与排队的数据都必须计失败", failures.get() >= 2)
        assertFalse("关闭后的写入不得再被接受", writer.write("late".toByteArray()))
    }

    /**
     * 被中断的 close 调用者不能因此跳过关流 (评审 1.5): 中断位恢复之后, 只要写线程仍存活,
     * 仍必须尽力关闭输出流解阻塞, 并做第二次有界 join。旧行为是 InterruptedException →
     * 直接 failRemaining + stream = null, 卡在 TUN 写上的线程连同输出流一起留在原地。
     */
    @Test
    fun `an interrupted close still closes the stream and reaps the stuck writer`() {
        val sink = BlockingOnCloseSink()
        val writer = TunWriter(capacity = 4, joinTimeoutMs = 2_000, onWriteFailed = {})
        writer.attach(sink)

        assertTrue(writer.write("a".toByteArray())) // 写线程取走并卡在 sink.write
        assertTrue("写线程必须已卡在流写上", sink.entered.await(5, TimeUnit.SECONDS))
        assertTrue("关流前写线程仍在 (卡在写上)", writer.isWriterThreadAliveForTest())

        val interruptRestored = AtomicBoolean(false)
        val closeDone = CountDownLatch(1)
        val closer =
            Thread {
                writer.close()
                interruptRestored.set(Thread.currentThread().isInterrupted)
                closeDone.countDown()
            }.apply {
                isDaemon = true
                start()
            }

        try {
            awaitUntil(5_000, "close 必须已开始 (不再接收新写入)") { !writer.isAcceptingForTest() }
            assertFalse(
                "打断前 close 必须仍在等待卡住的写线程",
                closeDone.await(200, TimeUnit.MILLISECONDS),
            )
            closer.interrupt() // 第一次 join 被中断

            assertTrue("被中断的 close 仍必须在有界时间内完成", closeDone.await(5, TimeUnit.SECONDS))
            assertTrue("调用者的中断位必须被恢复", interruptRestored.get())
            assertEquals("中断路径同样必须关闭输出流一次", 1, sink.closeCalls.get())
            assertEquals("一次卡住的 close 只计一次", 1L, writer.stuckJoinCountForTest())
            assertFalse("关流解阻塞后写线程必须退出", writer.isWriterThreadAliveForTest())
        } finally {
            closer.interrupt()
            sink.close() // 兜底解阻塞: 断言失败时也不让写线程多等
            assertTrue("cleanup: close 线程必须结束", closeDone.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `writes after close are rejected without being counted as data plane failures`() {
        val failures = AtomicInteger()
        val dropped = AtomicInteger()
        val writer =
            TunWriter(
                onWriteFailed = { failures.incrementAndGet() },
                onControlDropped = { dropped.addAndGet(it) },
            )
        writer.attach(GateSink())
        writer.close()

        assertFalse(writer.write(ByteArray(4)))
        assertFalse(writer.writeBlocking(ByteArray(4)))
        assertFalse(writer.writeBlockingBatch(listOf(ByteArray(4), ByteArray(4))))
        assertEquals("会话已结束的写入不是数据面故障, 不得计数", 0, failures.get())
        assertEquals(0, dropped.get())
        writer.close() // 幂等
    }

    /**
     * 关闭**已开始但未完成**时的控制包写入必须被拒绝: 接受与否要和 close 的占位在同一个原子步里决定。
     * 被拒绝的包没有任何等待者, 一旦入队就再没人处理 —— 所以返回值与 sink 两侧都要断言。
     *
     * 用卡在流写上的写线程把 close 钉在 join 里, 从而确定性地停在"close 已开始"的窗口, 不靠 sleep。
     */
    @Test
    fun `a control write attempted after close started is rejected and never reaches the sink`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val sink = GateSink(entered, gate)
        val failures = AtomicInteger()
        val dropped = AtomicInteger()
        val writer =
            TunWriter(
                capacity = 4,
                joinTimeoutMs = 5_000,
                onWriteFailed = { failures.incrementAndGet() },
                onControlDropped = { dropped.addAndGet(it) },
            )
        writer.attach(sink)

        assertTrue(writer.write("a".toByteArray()))
        assertTrue("写线程必须已卡在流写上", entered.await(5, TimeUnit.SECONDS))

        val closeDone = runAsync { writer.close() }
        awaitUntil(5_000, "close 必须已开始 (不再接收新写入)") { !writer.isAcceptingForTest() }

        assertFalse("close 已开始后, 控制包不得再被接受", writer.write("late".toByteArray()))
        assertEquals("被拒绝的控制包不是队列满, 不得计丢弃", 0, dropped.get())

        gate.countDown()
        assertTrue("close 必须完成", closeDone.await(5, TimeUnit.SECONDS))
        assertEquals("只有 close 之前接受的包才允许到达 sink", listOf("a"), sink.written.toList())
        assertEquals("被拒绝的写入不是数据面故障, 不得计数", 0, failures.get())
    }

    /**
     * 反方向: close 开始**之前**被接受的控制包必须被排空 (写线程只在队列空且不再接收时才退出),
     * 不能因为 close 随即开始就被当成孤儿。
     */
    @Test
    fun `a control write accepted before close is still drained after close starts`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val sink = GateSink(entered, gate)
        val writer = TunWriter(capacity = 4, joinTimeoutMs = 5_000)
        writer.attach(sink)

        assertTrue(writer.write("a".toByteArray()))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // 写线程卡在 "a" 上 → "b" 一定还在队列里, 而它是在 close 之前被接受的
        assertTrue(writer.write("b".toByteArray()))

        val closeDone = runAsync { writer.close() }
        awaitUntil(5_000, "close 必须已开始") { !writer.isAcceptingForTest() }

        gate.countDown()
        assertTrue(closeDone.await(5, TimeUnit.SECONDS))
        assertEquals("close 之前入队的控制包必须被排出", listOf("a", "b"), sink.written.toList())
        awaitUntil(2_000, "写线程必须退出") { !writer.isWriterThreadAliveForTest() }
    }

    // ------------------------------------------- 入队与 close 的竞态 (不得永久挂起)

    /**
     * 竞态形态: [TunWriter.enqueue] 通过 `accepting` 检查后, close() 才跑完整条收尾链
     * (写线程排空退出 + failRemaining 排空), 之后这次 offer 才成功 —— 这条数据再没人处理。
     * 旧实现裸 `pending.done.await()` 会把回程线程永久搁浅; 现在必须自我结算。
     */
    @Test
    fun `a data write enqueued right after close settles instead of hanging`() {
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                settleTimeoutMs = 100,
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(GateSink())
        writer.onBeforeOfferForTest = {
            // 只触发一次, 且必须在 close() 之前清掉 (close 不会再入队)
            writer.onBeforeOfferForTest = null
            writer.close()
        }

        var result = true
        val done = runAsync { result = writer.writeBlocking("late".toByteArray()) }
        assertTrue("入队后无人结算必须自我结算, 不能永久挂起", done.await(5, TimeUnit.SECONDS))
        assertFalse("没写出去的条目必须按失败返回", result)
        assertTrue("失败必须计数 (可观测), 不能静默消失", failures.get() >= 1)
    }

    /** 批量路径走的是同一条等待纪律, 单独钉一次 (它与单包不是同一段代码)。 */
    @Test
    fun `a batch write enqueued right after close settles instead of hanging`() {
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                settleTimeoutMs = 100,
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(GateSink())
        writer.onBeforeOfferForTest = {
            writer.onBeforeOfferForTest = null
            writer.close()
        }

        var result = true
        val done = runAsync { result = writer.writeBlockingBatch(listOf("x".toByteArray(), "y".toByteArray())) }
        assertTrue("批量写入同样不得永久挂起", done.await(5, TimeUnit.SECONDS))
        assertFalse("批量未写出必须按失败返回", result)
        assertTrue("批量失败必须计数", failures.get() >= 1)
    }

    /**
     * close **进行中** (不是已完成) 时入队的阻塞写: enqueue 等待期间 close 已占位, offer 仍可能成功,
     * 但条目可能落在 failRemaining 之后而无人处理。awaitSettled 必须自我结算 (有界), 返回 false 并计数。
     *
     * 写线程被 gate 卡住 → close 停在 join 里; 钩子确定性地等到"不再接收"再放行 offer。
     *
     * 同步协议 (顺序不能换): 必须先让写线程**通过入口检查并进入 enqueue** (钩子里的 [inEnqueue]
     * 闩锁), 之后才启动 close。反过来的话, close 可能先占位, 写入在 `writeBlocking` 入口就静默
     * 返回 false (那是 `writes after close ...` 用例覆盖的行为), 本用例要测的窗口根本不会发生
     * —— 断言失败计数时就会在两种交错间摇摆 (2026-12-23 L78 报告: 9 轮 8 败)。
     */
    @Test
    fun `a data write enqueued while close is in progress settles instead of hanging`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                capacity = 4,
                joinTimeoutMs = 5_000,
                settleTimeoutMs = 100,
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(GateSink(entered, gate))
        try {
            assertTrue(writer.write("a".toByteArray()))
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val inEnqueue = CountDownLatch(1)
            writer.onBeforeOfferForTest = {
                writer.onBeforeOfferForTest = null
                inEnqueue.countDown()
                awaitUntil(5_000, "close 必须已开始") { !writer.isAcceptingForTest() }
            }

            var result = true
            val done = runAsync { result = writer.writeBlocking("late".toByteArray()) }
            assertTrue(
                "写入必须已通过入口检查并进入 enqueue (否则 close 先占位时本用例测不到目标窗口)",
                inEnqueue.await(5, TimeUnit.SECONDS),
            )
            val closeDone = runAsync { writer.close() }

            assertTrue("close 进行中入队的写必须自我结算, 不能永久挂起", done.await(5, TimeUnit.SECONDS))
            assertFalse("没有写出去的条目必须按失败返回", result)
            assertTrue("失败必须计数 (可观测), 不能静默消失", failures.get() >= 1)

            gate.countDown()
            assertTrue(closeDone.await(5, TimeUnit.SECONDS))
        } finally {
            gate.countDown()
            writer.close()
        }
    }

    // ------------------------------------- 会话代际标签 (DNS 投递身份, INV-D)
    //
    // 设计: docs/specs/next-phase/2026-12-23-dns-delivery-generation-design.md (Option B)。
    // 出口身份不可变, 带标签写入只在标签相等时入队 —— 检查对象就是写入对象, 不需要锁。

    @Test
    fun `a tagged write with the matching session tag reaches the stream`() {
        val sink = GateSink()
        val written = AtomicInteger()
        val writer = TunWriter(sessionTag = 7L, onWritten = { written.addAndGet(it) })
        writer.attach(sink)

        assertTrue(writer.writeBlockingTagged("p".toByteArray(), 7L))
        writer.close()

        assertEquals("p", sink.bytes.toString("UTF-8"))
        assertEquals("成功写出必须恰好回调一次", 1, written.get())
        assertEquals(0L, writer.tagRejectedForTest())
    }

    @Test
    fun `a tagged write with a foreign tag is rejected before enqueue`() {
        val sink = GateSink()
        val written = AtomicInteger()
        val failures = AtomicInteger()
        val writer =
            TunWriter(
                sessionTag = 7L,
                onWritten = { written.addAndGet(it) },
                onWriteFailed = { failures.incrementAndGet() },
            )
        writer.attach(sink)

        assertFalse(writer.writeBlockingTagged("p".toByteArray(), 8L))
        assertEquals("异标签写不得入队", 0, writer.depth())
        writer.close()

        assertEquals("", sink.bytes.toString("UTF-8"))
        assertEquals(0, written.get())
        assertEquals(1L, writer.tagRejectedForTest())
        assertEquals("代际不符不是数据面故障, 不得调 onWriteFailed", 0, failures.get())
    }

    @Test
    fun `an outlet without a session tag rejects tagged writes (fail closed)`() {
        val writer = TunWriter()
        writer.attach(GateSink())

        assertFalse("无身份出口必须 fail-closed", writer.writeBlockingTagged("p".toByteArray(), 0L))
        writer.close()

        assertEquals(1L, writer.tagRejectedForTest())
    }

    @Test
    fun `a foreign tag is rejected immediately even when the queue is full`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val writer = TunWriter(capacity = 1, queueWaitTimeoutMs = 10_000, sessionTag = 7L)
        writer.attach(GateSink(entered, gate))
        try {
            assertTrue(writer.write("a".toByteArray()))
            assertTrue("写线程必须卡在流上", entered.await(5, TimeUnit.SECONDS))
            assertTrue(writer.write("b".toByteArray())) // 占满仅剩的 1 个位置

            val startedAt = System.nanoTime()
            assertFalse(writer.writeBlockingTagged("p".toByteArray(), 8L))
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

            assertTrue(
                "标签检查必须先于入队等待 (队列满时也不得等 10s, 实测 ${elapsedMs}ms)",
                elapsedMs < 1_000,
            )
            assertEquals(1L, writer.tagRejectedForTest())
        } finally {
            gate.countDown()
            writer.close()
        }
    }

    @Test
    fun `a matching tag still waits for queue space and succeeds`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val sink = GateSink(entered, gate)
        val writer = TunWriter(capacity = 1, sessionTag = 7L)
        writer.attach(sink)
        try {
            assertTrue(writer.write("a".toByteArray()))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(writer.write("b".toByteArray()))

            var result = false
            val done = runAsync { result = writer.writeBlockingTagged("p".toByteArray(), 7L) }
            assertFalse(
                "同标签写在队列满时必须等待, 标签检查不能替代阻塞语义",
                done.await(300, TimeUnit.MILLISECONDS),
            )

            gate.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(result)
        } finally {
            gate.countDown()
            writer.close()
        }
        assertEquals(listOf("a", "b", "p"), sink.written.toList())
    }

    @Test
    fun `a tagged write after close fails without waiting`() {
        val writer = TunWriter(sessionTag = 7L)
        writer.attach(GateSink())
        writer.close()

        val startedAt = System.nanoTime()
        assertFalse(writer.writeBlockingTagged("p".toByteArray(), 7L))
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue("关闭后的带标签写必须立即失败 (实测 ${elapsedMs}ms)", elapsedMs < 1_000)
    }

    @Test
    fun `close releases a tagged write waiting for queue space`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val writer = TunWriter(capacity = 4, joinTimeoutMs = 200, sessionTag = 7L)
        writer.attach(GateSink(entered, gate))
        try {
            assertTrue(writer.write("a".toByteArray()))
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            var result = true
            val done = runAsync { result = writer.writeBlockingTagged("p".toByteArray(), 7L) }
            awaitUntil(5_000, "带标签写入必须已入队并保持等待") { writer.depth() >= 1 }
            assertFalse("写线程卡死时带标签写应保持等待", done.await(200, TimeUnit.MILLISECONDS))

            writer.close()
            assertTrue("close 必须释放仍在等待的带标签写入", done.await(5, TimeUnit.SECONDS))
            assertFalse("写线程卡死时该写入按失败结算", result)
        } finally {
            gate.countDown()
            writer.close()
        }
    }

    @Test
    fun `attaching a second stream fails instead of redirecting the outlet`() {
        val writer = TunWriter()
        writer.attach(GateSink())
        try {
            writer.attach(GateSink())
            fail("出口不允许重定向: 第二次 attach 必须抛 IllegalStateException")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("只能挂载一次"))
        } finally {
            writer.close()
        }
    }

    /**
     * 锁独立性回归 (防 Option C 回潮): 队列满的带标签写只在 `TunWriter` 自己的队列上等待,
     * 绝不持 `sessionLock`。若有人把写入挪进 `synchronized(sessionLock)`, reset 会被 10s 级的
     * TUN 写一起卡住, 本用例的 1s 有界等待必然超时。
     */
    @Test
    fun `a session reset completes while a tagged write is blocked on a full queue`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val generation = dnsSessionGeneration.get()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val writer = TunWriter(capacity = 4, joinTimeoutMs = 200, sessionTag = generation)
        writer.attach(GateSink(entered, gate))
        try {
            assertTrue(writer.write("a".toByteArray()))
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val writeDone = runAsync { writer.writeBlockingTagged("p".toByteArray(), generation) }
            awaitUntil(5_000, "带标签写入已入队并保持等待") { writer.depth() >= 1 }
            assertFalse(writeDone.await(200, TimeUnit.MILLISECONDS))

            val resetDone = CountDownLatch(1)
            Thread {
                synchronized(dns.sessionLock) { dns.resetSessionState() }
                resetDone.countDown()
            }.apply { isDaemon = true }.start()

            assertTrue(
                "resetSessionState 不得被阻塞的 TUN 写拖住 (sessionLock 绝不跨 TUN 写)",
                resetDone.await(1, TimeUnit.SECONDS),
            )
            writer.close()
            assertTrue("close 后等待的写入必须被释放", writeDone.await(5, TimeUnit.SECONDS))
        } finally {
            gate.countDown()
            writer.close()
        }
    }
}
