package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.testing.FakeTunSink
import cn.srv0.sshinjector.testing.TcpStateMachineFixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 锁等待 / TUN 批量写 / 回程排队峰值的可观测性 (流 9: 只计数, 行为不变)。
 *
 * 覆盖四件事:
 * 1. 真实竞争到的锁等待会进诊断串 (累计与峰值都不再是 0) —— 竞争由"另一线程持锁 +
 *    等待方 BLOCKED"确定性构造, 不靠 sleep 赌时序;
 * 2. TUN 批量写的阻塞时长、批量段数峰值、pendingReturn 深度峰值被记录;
 * 3. `resetSessionCounters()` (会话边界) 把全部新计数清零, 诊断串随之归零;
 * 4. `LockWaits` 自身的口径 (直接实例化, 不经竞争构造): 单位自适应、累计与峰值、
 *    峰值只升不降、批量/回程排队峰值取最大、`reset()` 与字段顺序。
 *
 * 断言走用户可见的 `diagnostics()` 文案而不是内部字段: 交付物就是快照里那一节,
 * 文案碎了等于观测面不存在。
 */
class TcpLockWaitDiagnosticsTest {
    private val fixture = TcpStateMachineFixture()

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `uplink write lock wait is recorded and session reset zeroes it`() {
        ServerSocket(0).use { listener ->
            val peer = AtomicReference<Socket>()
            val accepted = CountDownLatch(1)
            Thread {
                try {
                    peer.set(listener.accept())
                } catch (_: Exception) {
                } finally {
                    accepted.countDown()
                }
            }.apply { isDaemon = true }.start()

            val channel = SocketChannel.open(InetSocketAddress("127.0.0.1", listener.localPort))
            try {
                channel.configureBlocking(false)
                assertTrue("对端必须在 5s 内 accept", accepted.await(5, TimeUnit.SECONDS))
                val sm = fixture.newStateMachine()
                val conn = newConnection().apply { socksChannel = channel }

                val held = CountDownLatch(1)
                val release = CountDownLatch(1)
                val holder = holdLock(conn.uplinkWriteLock, held, release)
                assertTrue("持锁线程必须在 5s 内拿到锁", held.await(5, TimeUnit.SECONDS))

                val written = AtomicInteger(-1)
                val forwarder =
                    Thread {
                        written.set(
                            sm.forwardToSocks(conn, ByteBuffer.wrap("AB".toByteArray()), 0, 2, payloadSeq = 1001L),
                        )
                    }
                forwarder.isDaemon = true
                forwarder.start()
                try {
                    awaitBlocked(forwarder)
                } finally {
                    release.countDown()
                }
                forwarder.join(5_000)
                holder.join(5_000)
                assertFalse("转发线程必须在锁释放后结束", forwarder.isAlive)
                assertEquals("锁释放后数据必须写出", 2, written.get())

                val diag = sm.diagnostics()
                assertTrue("锁等待节必须出现: $diag", diag.contains("锁等待"))
                assertFalse("uplinkWriteLock 确实竞争过, 不能显示 0: $diag", diag.contains("上行写 0µs/0µs"))

                sm.resetSessionCounters()
                val resetDiag = sm.diagnostics()
                assertTrue("会话边界必须清零累计: $resetDiag", resetDiag.contains("上行写 0µs/0µs"))
            } finally {
                channel.close()
            }
        }
    }

    @Test
    fun `downlink lock wait, TUN batch blocking and pendingReturn peak are recorded`() {
        val tun = FakeTunSink()
        val sm = fixture.newStateMachine(tunSink = tun)
        val conn = newConnection()

        // ① downlinkLock: 另一线程持锁 → 回程写线程确定性 BLOCKED。
        val held = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = holdLock(conn.downlinkLock, held, releaseLock)
        assertTrue("持锁线程必须在 5s 内拿到锁", held.await(5, TimeUnit.SECONDS))

        // ② TUN 批量写: 闸住 sink 的阻塞写, 由本线程在确认进入后放开。
        tun.gateBlockingWrites()
        val payload = ByteArray(3000)
        val writer = Thread { sm.writeTcpPayloadToTun(conn, payload, 0, payload.size) }
        writer.isDaemon = true
        writer.start()
        try {
            awaitBlocked(writer)
        } finally {
            releaseLock.countDown()
        }
        assertTrue(
            "写线程必须进入被闸住的 TUN 批量写",
            tun.blockingWriteEntered.await(5, TimeUnit.SECONDS),
        )
        tun.releaseBlockingWrites()
        writer.join(5_000)
        holder.join(5_000)
        assertFalse("回程写线程必须结束", writer.isAlive)

        // ③ pendingReturn 深度峰值: SYN-ACK 未写 → 回程只能入队。
        val queued = newConnection().apply { synAckWritten = false }
        sm.writeTcpPayloadToTun(queued, ByteArray(700), 0, 700)

        val diag = sm.diagnostics()
        assertFalse("downlinkLock 确实竞争过, 不能显示 0: $diag", diag.contains("回程写 0µs/0µs"))
        assertFalse("TUN 批量写确实阻塞过, 不能显示 0: $diag", diag.contains("TUN 批量写 0µs/0µs"))
        assertTrue("3000B / 1460 段长 = 3 段: $diag", diag.contains("批量峰值 3 段"))
        assertTrue("回程排队深度峰值必须记录: $diag", diag.contains("回程排队峰值 700B"))

        sm.resetSessionCounters()
        val resetDiag = sm.diagnostics()
        assertTrue(resetDiag.contains("回程写 0µs/0µs"))
        assertTrue(resetDiag.contains("TUN 批量写 0µs/0µs"))
        assertTrue(resetDiag.contains("批量峰值 0 段"))
        assertTrue(resetDiag.contains("回程排队峰值 0B"))
    }

    /**
     * 会话边界的完整语义 (在上面两条之上收紧):
     * 1. 计时字段由**真实阻塞**填值: `uplinkWriteLock` 竞争 + 回程窗口闸门阻塞;
     * 2. `resetSessionCounters()` 之后 `锁等待` 节必须是**精确的全零形态** (逐字段 total/max
     *    加两个峰值), 同一快照里的 `回程闸门阻塞` 也归零;
     * 3. 复位后的一次**无竞争**操作 (锁立刻可得, 低于 1µs 噪声下限) 不得把旧峰值带回来。
     *
     * 竞争构造与既有用例同一套 (另一线程持锁 + BLOCKED/TIMED_WAITING 有界等待 + latch 释放),
     * 唯一的时间保证是 2ms 的 `holdAtLeast`: 等待方至少被挡 2ms, 旧峰值才稳稳高于复位后
     * 任何无竞争获取可能记到的值, ③ 的"不得复活"才有可判定的上界 (不 sleep)。
     */
    @Test
    fun `session reset zeroes every lock wait counter and an uncontended op cannot resurrect the maxima`() {
        ServerSocket(0).use { listener ->
            val peer = AtomicReference<Socket>()
            val accepted = CountDownLatch(1)
            Thread {
                try {
                    peer.set(listener.accept())
                } catch (_: Exception) {
                } finally {
                    accepted.countDown()
                }
            }.apply { isDaemon = true }.start()

            val channel = SocketChannel.open(InetSocketAddress("127.0.0.1", listener.localPort))
            try {
                channel.configureBlocking(false)
                assertTrue("对端必须在 5s 内 accept", accepted.await(5, TimeUnit.SECONDS))
                val sm = fixture.newStateMachine()
                val conn = newConnection().apply { socksChannel = channel }

                // ① 真实竞争: 另一线程持 uplinkWriteLock, 转发线程确定性 BLOCKED。
                val held = CountDownLatch(1)
                val release = CountDownLatch(1)
                val holder = holdLock(conn.uplinkWriteLock, held, release)
                assertTrue("持锁线程必须在 5s 内拿到锁", held.await(5, TimeUnit.SECONDS))
                val forwarder =
                    Thread {
                        sm.forwardToSocks(conn, ByteBuffer.wrap("AB".toByteArray()), 0, 2, payloadSeq = 1001L)
                    }
                forwarder.isDaemon = true
                forwarder.start()
                try {
                    awaitBlocked(forwarder)
                } finally {
                    holdAtLeast(2_000_000L)
                    release.countDown()
                }
                forwarder.join(5_000)
                holder.join(5_000)
                assertFalse("转发线程必须在锁释放后结束", forwarder.isAlive)

                // ② 回程窗口闸门真阻塞一次: flowBlockedMillis 有真值, "复位"断言才不是 0 → 0。
                val gated =
                    newConnection().apply {
                        clientAck = 4000
                        clientWindowRaw = 0
                    }
                val writer = Thread { sm.writeTcpPayloadToTun(gated, ByteArray(500), 0, 500) }
                writer.isDaemon = true
                writer.start()
                // TIMED_WAITING = 已进入 flowLock.wait(1000) (该线程唯一的限时等待), 此时它
                // 不可能自己先醒 (1s 超时未到), 再压 2ms 后放行 → 记录值必然 ≥ 2。
                awaitState(writer, Thread.State.TIMED_WAITING)
                holdAtLeast(2_000_000L)
                synchronized(gated.flowLock) {
                    gated.clientWindowRaw = 65535
                    gated.flowLock.notifyAll()
                }
                writer.join(5_000)
                assertFalse("回程写线程必须结束", writer.isAlive)
                // 真实等待时长不确定, 断言读字段; 渲染文案 (ms / 一位小数秒) 的边界由
                // `blocked millis text …` 与 `diagnostics renders …` 两条用例单独钉死。
                assertTrue(
                    "回程闸门阻塞必须已真实记录: ${sm.flowBlockedMillis.get()}ms",
                    sm.flowBlockedMillis.get() > 0L,
                )

                val populated = sm.diagnostics()
                assertFalse(
                    "上行写确实竞争过, 不可能是全零形态: $populated",
                    populated.endsWith("锁等待 $ZERO_WAIT_TEXT"),
                )
                val oldMax = sampleOf(populated, "上行写").maxNs
                assertTrue("旧峰值必须 ≥ 2ms (holdAtLeast 保证): $oldMax", oldMax >= 2_000_000L)

                // ③ 会话边界: 锁等待节逐字段归零 (含两个峰值), 同一快照里的闸门阻塞也归零。
                sm.resetSessionCounters()
                val reset = sm.diagnostics()
                assertTrue("复位后必须是精确的全零形态: $reset", reset.endsWith("锁等待 $ZERO_WAIT_TEXT"))
                assertTrue("回程闸门阻塞必须同时复位: $reset", reset.contains("回程闸门阻塞 0ms"))
                assertEquals("flowBlockedMillis 必须归零", 0L, sm.flowBlockedMillis.get())

                // ④ 复位后的无竞争操作: 锁立刻可得 (低于 1µs 噪声下限), 旧峰值不得复活。
                val written = sm.forwardToSocks(conn, ByteBuffer.wrap("CD".toByteArray()), 0, 2, payloadSeq = 1001L)
                assertEquals("无竞争转发必须正常写出", 2, written)
                val after = sm.diagnostics()
                assertTrue(
                    "无竞争操作不得复活旧峰值 (旧 ${oldMax}ns): $after",
                    sampleOf(after, "上行写").maxNs < oldMax,
                )
                assertTrue("批量峰值不得复活: $after", after.contains("批量峰值 0 段"))
                assertTrue("回程排队峰值不得复活: $after", after.contains("回程排队峰值 0B"))
            } finally {
                channel.close()
            }
        }
    }

    // ---- LockWaits 直接覆盖: 不经真实竞争也能钉死的口径 ----

    /**
     * 单位自适应: < 1ms 用 µs, < 1s 用 ms, 否则秒 + 一位小数。
     *
     * 时间值来自 `record()` 内部的 `System.nanoTime() - startNs`, 所以只能回拨起点:
     * 渲染值是**下界**且带截断, 精确的 0/999ns、999µs、999ms 无法对着活时钟钉死
     * (差 1ns 就越过档位边界)。这里钉可稳定判定的部分: 低于下限不记、每档的单位与下界;
     * 全零文案与字段顺序另由 [ZERO_WAIT_TEXT] 精确锁死。
     */
    @Test
    fun `wait text switches units by magnitude and drops sub-microsecond waits`() {
        val waits = LockWaits()

        // 低于噪声下限 (MIN_CONTENDED_WAIT_NS = 1µs): 起点在未来 1s → 等待为负。
        // 0ns / 999ns 走同一个 `< 下限` 守卫, 只是无法在活时钟上精确构造。
        waits.recordUplink(System.nanoTime() + 1_000_000_000L)
        val belowFloor = sampleOf(waits.text(), "上行写")
        assertEquals("低于下限不得累计: ${waits.text()}", 0L, belowFloor.totalNs)
        assertEquals("低于下限不得刷峰值: ${waits.text()}", 0L, belowFloor.maxNs)

        // µs 档: 回拨 1µs → 必然被记录, 且离 1ms 边界还有 999µs 余量。
        waits.recordUplink(System.nanoTime() - 1_000L)
        sampleOf(waits.text(), "上行写").let {
            assertEquals("µs", it.maxUnit)
            assertTrue("回拨 1µs 后至少记到 1µs: $it", it.maxNs >= 1_000L)
        }

        // ms 档: 回拨 1ms → 离 1s 边界还有 999ms 余量。
        waits.recordDownlink(System.nanoTime() - 1_000_000L)
        sampleOf(waits.text(), "回程写").let {
            assertEquals("ms", it.maxUnit)
            assertTrue("回拨 1ms 后至少记到 1ms: $it", it.maxNs >= 1_000_000L)
        }

        // s 档: 回拨 1.5s → 一位小数的秒, 至少 1.5s。
        waits.recordPendingReturn(System.nanoTime() - 1_500_000_000L)
        sampleOf(waits.text(), "回程排队").let {
            assertEquals("s", it.maxUnit)
            assertTrue("回拨 1.5s 后至少记到 1.5s: $it", it.maxNs >= 1_500_000_000L)
        }
    }

    @Test
    fun `multiple records accumulate the total and keep the largest as max`() {
        val waits = LockWaits()
        waits.recordPendingReturn(System.nanoTime() - 200_000_000L)
        waits.recordPendingReturn(System.nanoTime() - 50_000_000L)

        val sample = sampleOf(waits.text(), "回程排队")
        assertTrue("max 不得大于 total: $sample", sample.maxNs <= sample.totalNs)
        assertTrue("max = 两条里较大的那条 (≥200ms): $sample", sample.maxNs >= 200_000_000L)
        assertTrue("total = 两条之和 (≥250ms): $sample", sample.totalNs >= 250_000_000L)
    }

    @Test
    fun `a smaller wait after a larger one does not lower the max`() {
        val waits = LockWaits()
        waits.recordTunBatch(System.nanoTime() - 300_000_000L)
        val before = sampleOf(waits.text(), "TUN 批量写")
        assertTrue("首条至少 300ms: $before", before.maxNs >= 300_000_000L)

        waits.recordTunBatch(System.nanoTime() - 5_000_000L)
        val after = sampleOf(waits.text(), "TUN 批量写")
        assertTrue("峰值只升不降: $before → $after", after.maxNs >= before.maxNs)
        assertTrue("更小的一条不得覆盖峰值: $after", after.maxNs >= 300_000_000L)
        assertTrue("更小的一条仍要累加进 total: $after", after.totalNs >= 305_000_000L)
    }

    @Test
    fun `batch and pending return peaks keep the maximum not the last value`() {
        val waits = LockWaits()
        waits.noteBatchSize(3)
        waits.noteBatchSize(1)
        waits.noteBatchSize(2)
        waits.notePendingReturnDepth(700L)
        waits.notePendingReturnDepth(200L)
        waits.notePendingReturnDepth(500L)

        val text = waits.text()
        assertTrue("批量峰值取最大: $text", text.contains("批量峰值 3 段"))
        assertTrue("回程排队峰值取最大: $text", text.contains("回程排队峰值 700B"))
    }

    @Test
    fun `reset zeroes every counter and the rendered text`() {
        val waits = LockWaits()
        val now = System.nanoTime()
        waits.recordUplink(now - 1_000L)
        waits.recordDownlink(now - 1_000L)
        waits.recordPendingReturn(now - 1_000L)
        waits.recordTunBatch(now - 1_000L)
        waits.noteBatchSize(4)
        waits.notePendingReturnDepth(4096L)

        val populated = waits.text()
        listOf("上行写", "回程写", "回程排队", "TUN 批量写").forEach { label ->
            val sample = sampleOf(populated, label)
            assertTrue("$label 已有记录, 不能渲染成 0: $populated", sample.totalNs > 0L && sample.maxNs > 0L)
        }
        assertTrue("批量峰值已记录: $populated", populated.contains("批量峰值 4 段"))
        assertTrue("回程排队峰值已记录: $populated", populated.contains("回程排队峰值 4096B"))

        waits.reset()
        assertEquals("reset 必须清零全部计数 (含峰值) 且字段顺序不变", ZERO_WAIT_TEXT, waits.text())
    }

    @Test
    fun `diagnostics always carries the lock wait section in a stable field order`() {
        val sm = fixture.newStateMachine()
        val diag = sm.diagnostics()
        assertTrue("锁等待节必须始终存在 (全零也打印): $diag", diag.contains("锁等待 "))
        assertTrue("锁等待节固定是快照的最后一段, 字段顺序固定: $diag", diag.endsWith("锁等待 $ZERO_WAIT_TEXT"))

        // 同一个实例被快照渲染 (不是另建一份): 写进 lockWaits 的峰值必须出现在 diagnostics() 里。
        sm.lockWaits.noteBatchSize(7)
        assertTrue(
            "diagnostics() 必须渲染这台状态机自己的计数: ${sm.diagnostics()}",
            sm.diagnostics().contains("批量峰值 7 段"),
        )
    }

    // ---- 回程闸门阻塞的渲染: 单位切换 + 十分位截断 ----

    /**
     * 毫秒级真值不再被整秒截断: 1s 以下保留 ms, 1s 以上一位小数秒且**截断**。
     *
     * 1999 → `1.9s` 是核心: 四舍五入会得到 `2.0s`, 把"快 2 秒"读成"已 2 秒"。
     * 负数只可能是异常累计, 统一按 0 显示 (绝不输出 `-1ms` 污染快照)。
     */
    @Test
    fun `blocked millis text keeps milliseconds below one second and truncates tenths above`() {
        assertEquals("0ms", blockedMillisText(0))
        assertEquals("1ms", blockedMillisText(1))
        assertEquals("999ms", blockedMillisText(999))
        assertEquals("1.0s", blockedMillisText(1000))
        assertEquals("1.5s", blockedMillisText(1500))
        assertEquals("1.9s", blockedMillisText(1999))
        assertEquals("60.0s", blockedMillisText(60_000))
        assertEquals("86400.0s", blockedMillisText(86_400_000))
        assertEquals("0ms", blockedMillisText(-1))
        assertEquals("0ms", blockedMillisText(-1500))
    }

    /**
     * 渲染是只读的: `flowBlockedMillis` 是累计源, 快照拼装不得推进/归零它
     * (同一会话的后续快照必须还能看到同一个值)。
     */
    @Test
    fun `diagnostics renders blocked millis without mutating the raw counter`() {
        val sm = fixture.newStateMachine()
        listOf(
            0L to "0ms",
            999L to "999ms",
            1000L to "1.0s",
            1999L to "1.9s",
            60_000L to "60.0s",
            -5L to "0ms",
        ).forEach { (raw, expected) ->
            sm.flowBlockedMillis.set(raw)
            val diag = sm.diagnostics()
            assertTrue(
                "$raw ms 必须渲染成 `回程闸门阻塞 $expected`: $diag",
                diag.contains("回程闸门阻塞 $expected ·"),
            )
            assertEquals("渲染不得改动原始计数 ($raw)", raw, sm.flowBlockedMillis.get())
        }
    }

    private fun newConnection() =
        TcpConnection(
            id = 1L,
            srcIp = InetAddress.getByName("10.0.0.2"),
            dstIp = InetAddress.getByName("93.184.216.34"),
            srcPort = 41000,
            dstPort = 443,
        ).apply {
            state = TcpConnection.TcpState.Established
            browserSeq = 1000
            serverSeq = 5000
            synAckSeq = 4000
            synAckWritten = true
        }

    /** 在守护线程里持有 [lock], [held] 在临界区内归零, 直到 [release] 才退出。 */
    private fun holdLock(
        lock: Any,
        held: CountDownLatch,
        release: CountDownLatch,
    ): Thread =
        Thread {
            synchronized(lock) {
                held.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }.apply {
            isDaemon = true
            start()
        }

    /** 有界等待 [thread] 进入 BLOCKED (等 monitor 的唯一形态), 超时即失败。 */
    private fun awaitBlocked(thread: Thread) = awaitState(thread, Thread.State.BLOCKED)

    /** 有界等待 [thread] 进入 [state] (只 yield, 不 sleep), 超时即失败。 */
    private fun awaitState(
        thread: Thread,
        state: Thread.State,
    ) {
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.state != state) {
            if (System.nanoTime() > deadlineNs) {
                throw AssertionError("线程未在 5s 内进入 $state: ${thread.state}")
            }
            Thread.yield()
        }
    }

    /**
     * 忙等至 [nanos] 纳秒 (yield 让出时间片, 不 sleep)。
     *
     * 用途: 让被观测的阻塞至少持续这么久。锁等待低于 1µs 噪声下限不记, 2ms 的保证让
     * "旧峰值"稳稳大于复位后任何无竞争获取可能记到的值, 断言才有可判定的上界。
     */
    private fun holdAtLeast(nanos: Long) {
        val until = System.nanoTime() + nanos
        while (System.nanoTime() < until) Thread.yield()
    }

    /**
     * 从 `text()` 里取出 [label] 字段的 `总/峰` 两个值。
     *
     * 渲染是截断的 (µs/ms 向下取整, 秒只留一位小数), 所以换算回纳秒后只保证是**下界**。
     */
    private fun sampleOf(
        text: String,
        label: String,
    ): WaitSample {
        val pattern = Regex("${Regex.escape(label)} (\\d+(?:\\.\\d)?)(µs|ms|s)/(\\d+(?:\\.\\d)?)(µs|ms|s)")
        val field = pattern.find(text) ?: throw AssertionError("缺少 `$label` 等待字段: $text")
        val groups = field.groupValues
        return WaitSample(
            totalNs = toNanos(groups[1], groups[2]),
            maxNs = toNanos(groups[3], groups[4]),
            totalUnit = groups[2],
            maxUnit = groups[4],
        )
    }

    /** 渲染文本 → 纳秒下界 (秒格式固定 `整.十分位`)。 */
    private fun toNanos(
        text: String,
        unit: String,
    ): Long {
        val whole = text.substringBefore('.').toLong()
        val tenth = text.substringAfter('.', "0").toLong()
        return when (unit) {
            "µs" -> whole * 1_000L
            "ms" -> whole * 1_000_000L
            else -> whole * 1_000_000_000L + tenth * 100_000_000L
        }
    }

    private data class WaitSample(
        val totalNs: Long,
        val maxNs: Long,
        val totalUnit: String,
        val maxUnit: String,
    )

    private companion object {
        /** 全零时的 `锁等待` 正文: 同时钉住字段文案与顺序 (它是 diagnostics() 的末段)。 */
        const val ZERO_WAIT_TEXT =
            "上行写 0µs/0µs · 回程写 0µs/0µs · 回程排队 0µs/0µs · TUN 批量写 0µs/0µs · " +
                "批量峰值 0 段 · 回程排队峰值 0B"
    }
}
