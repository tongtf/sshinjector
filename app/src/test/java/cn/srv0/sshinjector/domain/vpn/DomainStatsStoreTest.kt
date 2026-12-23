package cn.srv0.sshinjector.domain.vpn

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * [DomainStatsStore] 的聚合语义 + 热路径纪律。
 *
 * 最重要的一条是"淘汰不在热路径": 超限后 [DomainStatsStore.recordClose] 只置标志,
 * [DomainStatsStore.size] 会一直 > MAX_DOMAINS 直到 trim 被显式调用 —— CI 曾因无界自旋挂死,
 * 所以并发验证用 daemon 线程 + 有界 await。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DomainStatsStoreTest {
    private val windowMs = DomainStatsStore.WINDOW_MS

    @Test
    fun `first recordClose creates entry with counts and timestamps`() {
        val store = DomainStatsStore()
        store.recordClose("example.com", false, 443, 100L, 200L, 7_000L, CloseKind.REMOTE_EOF, 7_000L)

        val s = store.snapshot().single()
        assertEquals("example.com", s.domain)
        assertEquals(1L, s.connCount)
        assertEquals(0L, s.failedConnCount)
        assertEquals(100L, s.upBytes)
        assertEquals(200L, s.downBytes)
        assertEquals(7_000L, s.firstSeenAt)
        assertEquals(7_000L, s.lastSeenAt)
        assertEquals(443, s.lastPort)
        assertNull(s.realIp)
        assertNull(s.realIp2)
    }

    @Test
    fun `second recordClose accumulates but keeps firstSeenAt`() {
        val store = DomainStatsStore()
        store.recordClose("example.com", false, 443, 100L, 200L, 7_000L, CloseKind.REMOTE_EOF, 7_000L)
        store.recordClose("example.com", false, 80, 1L, 2L, 7_500L, CloseKind.CLIENT_CLOSED, 8_000L)

        val s = store.snapshot().single()
        assertEquals(2L, s.connCount)
        assertEquals(101L, s.upBytes)
        assertEquals(202L, s.downBytes)
        assertEquals(7_000L, s.firstSeenAt) // 不变
        assertEquals(8_000L, s.lastSeenAt) // 前进
        assertEquals(80, s.lastPort) // 最近一次的端口
    }

    @Test
    fun `only internal failure increments failed count`() {
        val store = DomainStatsStore()
        store.recordClose("a.com", false, 443, 1L, 1L, 0L, CloseKind.INTERNAL_FAILURE, 1L)
        store.recordClose("a.com", false, 443, 1L, 1L, 0L, CloseKind.CLIENT_CLOSED, 2L)
        store.recordClose("a.com", false, 443, 1L, 1L, 0L, CloseKind.REMOTE_EOF, 3L)

        val s = store.snapshot().single()
        assertEquals(3L, s.connCount)
        assertEquals(1L, s.failedConnCount)
    }

    @Test
    fun `attachRealIp does not create a missing entry`() {
        val store = DomainStatsStore()
        store.attachRealIp("ghost.com", listOf("1.1.1.1"))
        assertEquals(0, store.size())
    }

    @Test
    fun `attachRealIp keeps two slots and exposes the truncation via realIpTotal`() {
        val store = DomainStatsStore()
        store.recordClose("a.com", false, 443, 0L, 0L, 0L, CloseKind.REMOTE_EOF, 0L)

        // 单地址: 只占第一槽, 没有截断 (+0 不显示)
        store.attachRealIp("a.com", listOf("1.1.1.1"))
        val one = store.snapshot().single()
        assertEquals("1.1.1.1", one.realIp)
        assertNull(one.realIp2)
        assertEquals(1, one.realIpTotal)

        // 三地址: 只留前两槽, 但 realIpTotal = 3 → UI 显示 "1.1.1.1 +2"
        store.attachRealIp("a.com", listOf("1.1.1.1", "2.2.2.2", "3.3.3.3"))
        val three = store.snapshot().single()
        assertEquals("1.1.1.1", three.realIp)
        assertEquals("2.2.2.2", three.realIp2)
        assertEquals(3, three.realIpTotal)
    }

    @Test
    fun `attachRealIp replaces the previous pair instead of appending to empty slots`() {
        val store = DomainStatsStore()
        store.recordClose("a.com", false, 443, 0L, 0L, 0L, CloseKind.REMOTE_EOF, 0L)

        store.attachRealIp("a.com", listOf("1.1.1.1", "2.2.2.2"))
        // 第二次解析 (远端视角可能给出不同的 CDN 节点) 必须整对覆盖 —— 追加语义会让第二个地址永远进不来
        store.attachRealIp("a.com", listOf("9.9.9.9", "8.8.8.8"))
        val s = store.snapshot().single()
        assertEquals("9.9.9.9", s.realIp)
        assertEquals("8.8.8.8", s.realIp2)
        assertEquals(2, s.realIpTotal)
    }

    @Test
    fun `attachRealIp ignores an empty result`() {
        val store = DomainStatsStore()
        store.recordClose("a.com", false, 443, 0L, 0L, 0L, CloseKind.REMOTE_EOF, 0L)
        store.attachRealIp("a.com", emptyList())
        val s = store.snapshot().single()
        assertNull(s.realIp)
        assertEquals(0, s.realIpTotal)
    }

    @Test
    fun `attachAppUid does not create a missing entry`() {
        val store = DomainStatsStore()
        store.attachAppUid("ghost.com", 10086)
        assertEquals(0, store.size())
    }

    @Test
    fun `attachAppUid fills three slots, dedupes and counts the overflow`() {
        val store = DomainStatsStore()
        store.recordClose("a.com", false, 443, 0L, 0L, 0L, CloseKind.REMOTE_EOF, 0L)
        assertEquals("未反查到归属时三个槽都是哨兵", DomainStatsStore.NO_UID, store.snapshot().single().appUid1)

        store.attachAppUid("a.com", 101)
        store.attachAppUid("a.com", 101) // 重复: 不占新槽
        store.attachAppUid("a.com", DomainStatsStore.NO_UID) // 无归属哨兵: 必须忽略
        store.attachAppUid("a.com", 102)
        store.attachAppUid("a.com", 103)
        val three = store.snapshot().single()
        assertEquals(101, three.appUid1)
        assertEquals(102, three.appUid2)
        assertEquals(103, three.appUid3)
        assertEquals("三槽内的重复不算溢出", 0L, store.appUidOverflow())

        // 第四 / 第五个不同 uid: 只计数, 不动槽 (固定槽位 = 内存可预测)
        store.attachAppUid("a.com", 104)
        store.attachAppUid("a.com", 105)
        assertEquals(2L, store.appUidOverflow())
        val after = store.snapshot().single()
        assertEquals(101, after.appUid1)
        assertEquals(103, after.appUid3)
        assertTrue("溢出必须在资源节可见", store.diagnostics().contains("归属溢出 2"))
    }

    @Test
    fun `clear resets the uid overflow counter`() {
        val store = DomainStatsStore()
        store.recordClose("a.com", false, 443, 0L, 0L, 0L, CloseKind.REMOTE_EOF, 0L)
        repeat(5) { store.attachAppUid("a.com", 200 + it) }
        assertEquals(2L, store.appUidOverflow())

        store.clear()
        assertEquals(0L, store.appUidOverflow())
        assertEquals(0, store.size())
    }

    @Test
    fun `snapshot is a copy and does not reflect later writes`() {
        val store = DomainStatsStore()
        store.recordClose("a.com", false, 443, 10L, 20L, 0L, CloseKind.REMOTE_EOF, 1L)
        val before = store.snapshot().single()

        store.recordClose("a.com", false, 80, 5L, 5L, 0L, CloseKind.REMOTE_EOF, 2L)
        val after = store.snapshot().single()

        assertEquals(1L, before.connCount)
        assertEquals(10L, before.upBytes)
        assertEquals(443, before.lastPort)
        assertEquals(2L, after.connCount)
        assertEquals(15L, after.upBytes)
        assertEquals(80, after.lastPort)
    }

    @Test
    fun `clear resets size and trimmed total`() {
        val store = DomainStatsStore()
        val old = 1_000L
        store.recordClose("a.com", false, 443, 0L, 0L, old, CloseKind.REMOTE_EOF, old)
        store.recordClose("b.com", false, 443, 0L, 0L, old, CloseKind.REMOTE_EOF, old)
        // 全部超窗 → 被扫掉, 顺带把 trimmedTotal 抬起来
        assertTrue(store.trimNowForTest(old + windowMs + 1) > 0)
        assertTrue(store.trimmedTotal() > 0L)

        store.clear()
        assertEquals(0, store.size())
        assertEquals(0L, store.trimmedTotal())
    }

    @Test
    fun `overflow trim happens only in trim, never in recordClose`() {
        val store = DomainStatsStore()
        val now = 1_000_000L
        repeat(DomainStatsStore.MAX_DOMAINS + 1) { i ->
            store.recordClose("d$i.com", false, 443, 1L, 1L, now, CloseKind.REMOTE_EOF, now)
        }

        // recordClose 只置标志、不排序: 超限后 size 仍 > MAX (这条锁死"trim 不在热路径")。
        assertTrue(store.size() > DomainStatsStore.MAX_DOMAINS)
        assertEquals(DomainStatsStore.MAX_DOMAINS + 1, store.size())

        val removed = store.trimNowForTest(now)
        assertTrue(removed > 0)
        assertEquals(DomainStatsStore.MAX_DOMAINS * 9 / 10, store.size())
        assertTrue(store.trimmedTotal() > 0L)
    }

    @Test
    fun `maybeTrim drops entries outside the retention window`() =
        runTest(timeout = 30.seconds) {
            val store = DomainStatsStore(CoroutineScope(StandardTestDispatcher(testScheduler)))
            val old = 1_000L
            val now = old + windowMs + 1
            store.recordClose("stale.com", false, 443, 1L, 1L, old, CloseKind.REMOTE_EOF, old)
            store.recordClose("fresh.com", false, 443, 1L, 1L, now, CloseKind.REMOTE_EOF, now)

            assertTrue(store.maybeTrim(now))
            advanceUntilIdle()
            assertEquals(1, store.size())
            assertEquals("fresh.com", store.snapshot().single().domain)
        }

    @Test
    fun `diagnostics format matches`() {
        val store = DomainStatsStore()
        assertEquals("域名统计 0/${DomainStatsStore.MAX_DOMAINS}(淘汰 0)", store.diagnostics())
        store.recordClose("a.com", false, 443, 0L, 0L, 0L, CloseKind.REMOTE_EOF, 0L)
        assertEquals("域名统计 1/${DomainStatsStore.MAX_DOMAINS}(淘汰 0)", store.diagnostics())
    }

    @Test
    fun `concurrent recordClose does not lose updates`() {
        val store = DomainStatsStore()
        val threads = 8
        val perThread = 200
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) {
            Thread {
                try {
                    start.await()
                    repeat(perThread) {
                        store.recordClose("hot.com", false, 443, 10L, 20L, 0L, CloseKind.REMOTE_EOF, 1L)
                    }
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true }.start()
        }
        start.countDown()
        if (!done.await(30, TimeUnit.SECONDS)) fail("并发 recordClose 未在 30s 内完成")

        val s = store.snapshot().single()
        assertEquals(1600L, s.connCount)
        assertEquals(16_000L, s.upBytes)
        assertEquals(32_000L, s.downBytes)
    }

    @Test
    fun `maybeTrim is a no-op within the trim interval`() =
        runTest(timeout = 30.seconds) {
            val store = DomainStatsStore(CoroutineScope(StandardTestDispatcher(testScheduler)))
            val t0 = 1_000_000L
            assertTrue(store.maybeTrim(t0)) // 首次: 消费本窗口
            advanceUntilIdle()

            repeat(DomainStatsStore.MAX_DOMAINS + 1) { i ->
                store.recordClose("e$i.com", false, 443, 1L, 1L, t0, CloseKind.REMOTE_EOF, t0)
            }
            val oversized = store.size()

            // 窗口内二次调用: 直接返回 false, 且不做任何淘汰 (size 不变)
            assertFalse(store.maybeTrim(t0 + DomainStatsStore.TRIM_INTERVAL_MS - 1))
            advanceUntilIdle()
            assertEquals(oversized, store.size())

            // 越过窗口后才真正淘汰
            assertTrue(store.maybeTrim(t0 + DomainStatsStore.TRIM_INTERVAL_MS))
            advanceUntilIdle()
            assertTrue(store.size() < oversized)
        }

    /**
     * 流 7: 淘汰从 packetLoop 移到后台作用域。
     *
     * 下面两条用 [StandardTestDispatcher] 的**虚拟时间**钉住"maybeTrim 只排队、不推进时间、不淘汰";
     * 需要断言"排了几个任务"(合并/门控/取消) 的用例用 [ManualDispatcher] 逐条执行 —— 虚拟时间
     * 调度器不暴露队列长度, 而 sleep 会让"是否合并"变成时序赌博。
     */
    @Test
    fun `maybeTrim schedules the sweep instead of running it inline`() =
        runTest(timeout = 30.seconds) {
            val store = DomainStatsStore(CoroutineScope(StandardTestDispatcher(testScheduler)))
            val old = 1_000L
            val now = old + windowMs + 1
            store.recordClose("stale.com", false, 443, 1L, 1L, old, CloseKind.REMOTE_EOF, old)

            assertTrue(store.maybeTrim(now))
            assertEquals("不得推进虚拟时间", 0L, testScheduler.currentTime)
            assertEquals("任务还没被调度器执行", 1, store.size())
            assertEquals("淘汰计数只在 sweep 之后更新", 0L, store.trimmedTotal())

            advanceUntilIdle()
            assertEquals(0, store.size())
            assertEquals(1L, store.trimmedTotal())
        }

    @Test
    fun `the sweep runs on the injected dispatcher`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        val old = 1_000L
        val now = old + windowMs + 1
        store.recordClose("stale.com", false, 443, 1L, 1L, old, CloseKind.REMOTE_EOF, old)

        assertTrue(store.maybeTrim(now))
        assertEquals("热路径只排队", 1, dispatcher.pending())
        assertEquals("排队期间不得淘汰", 1, store.size())

        assertTrue(dispatcher.runNext())
        assertEquals(0, store.size())
        assertEquals(1L, store.trimmedTotal())
    }

    @Test
    fun `default stores share one process-level trim scope while an injected scope is kept`() {
        val first = DomainStatsStore()
        val second = DomainStatsStore()
        assertSame("默认实例不得各建一个 scope (进程级共享)", first.trimScopeForTest(), second.trimScopeForTest())

        val injected = CoroutineScope(ManualDispatcher())
        try {
            val store = DomainStatsStore(injected)
            assertSame("注入的 scope 必须原样使用", injected, store.trimScopeForTest())
            assertNotSame("注入不得被共享 scope 替换", first.trimScopeForTest(), store.trimScopeForTest())
        } finally {
            // 注入的 scope 归调用方所有: 本类从不取消它, 由用例收尾。
            injected.cancel()
        }
    }

    @Test
    fun `concurrent maybeTrim requests coalesce into one queued sweep`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        val t0 = 1_000_000L

        assertTrue(store.maybeTrim(t0))
        assertFalse("在途时必须合并", store.maybeTrim(t0 + 1))
        assertFalse("force 也不能绕过合并", store.maybeTrim(t0 + 2, force = true))
        assertEquals("同一时刻最多一个任务", 1, dispatcher.pending())

        assertTrue(dispatcher.runNext())

        // 被合并的请求不消费门控: 窗口仍从第一次算起 (若被 t0+2 推后, 下一条会返回 false)。
        assertFalse(store.maybeTrim(t0 + DomainStatsStore.TRIM_INTERVAL_MS - 1))
        assertTrue(store.maybeTrim(t0 + DomainStatsStore.TRIM_INTERVAL_MS))
        assertEquals(1, dispatcher.pending())
    }

    @Test
    fun `a request during an in-flight sweep re-arms and runs a second sweep promptly`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        store.maxDomains = 4
        val t0 = 1_000_000L
        repeat(6) { i -> store.recordClose("a$i.com", false, 443, 1L, 1L, t0, CloseKind.REMOTE_EOF, t0) }

        assertTrue(store.maybeTrim(t0))
        assertEquals(1, dispatcher.pending())

        // 扫描还没跑时又来一次请求: 被合并, 但不能被丢掉。
        assertFalse("在途请求被合并", store.maybeTrim(t0 + 1))

        assertTrue(dispatcher.runNext())
        assertEquals("第一轮淘汰到 90%", 4 * 9 / 10, store.size())
        assertEquals(3L, store.trimmedTotal())
        assertEquals("被合并的请求必须在完成时补排, 而不是等满 30s", 1, dispatcher.pending())

        // 补排的扫描还没跑时再来 6 条: 第二轮必须真的淘汰它们, 不是空转。
        repeat(6) { i -> store.recordClose("b$i.com", false, 443, 1L, 1L, t0, CloseKind.REMOTE_EOF, t0) }
        assertTrue(dispatcher.runNext())
        assertEquals(4 * 9 / 10, store.size())
        assertEquals(9L, store.trimmedTotal())
        assertEquals("表回到 90% 后不得继续自旋", 0, dispatcher.pending())
    }

    @Test
    fun `a sweep under the limit does not schedule a follow-up`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        val t0 = 1_000_000L
        store.recordClose("a.com", false, 443, 1L, 1L, t0, CloseKind.REMOTE_EOF, t0)

        assertTrue(store.maybeTrim(t0))
        assertFalse("在途请求被合并", store.maybeTrim(t0 + 1, force = true))
        assertTrue(dispatcher.runNext())

        assertEquals("未超限时补排就是自旋", 0, dispatcher.pending())
        // 门控保持原窗口: 合并的请求既不消费也不重置它。
        assertFalse(store.maybeTrim(t0 + DomainStatsStore.TRIM_INTERVAL_MS - 1))
        assertTrue(store.maybeTrim(t0 + DomainStatsStore.TRIM_INTERVAL_MS))
        assertTrue(dispatcher.runNext())
        assertEquals(0, dispatcher.pending())
    }

    @Test
    fun `hard overflow bypasses the interval gate and trims to ninety percent`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        store.maxDomains = 4
        val t0 = 1_000_000L
        assertTrue(store.maybeTrim(t0))
        dispatcher.runNext()

        // 6 > 4 + 4/4 → 即使门控窗口未过也必须排队。
        repeat(6) { i -> store.recordClose("h$i.com", false, 443, 1L, 1L, t0, CloseKind.REMOTE_EOF, t0) }
        assertTrue(store.maybeTrim(t0 + 1))
        dispatcher.runNext()

        assertEquals("淘汰到容量的 90%", 4 * 9 / 10, store.size())
    }

    @Test
    fun `trimNowForTest still sweeps synchronously without queueing`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        val old = 1_000L
        val now = old + windowMs + 1
        store.recordClose("stale.com", false, 443, 1L, 1L, old, CloseKind.REMOTE_EOF, old)

        assertEquals(1, store.trimNowForTest(now))
        assertEquals(0, store.size())
        assertEquals("同步钩子不得排队", 0, dispatcher.pending())
    }

    @Test
    fun `cancelling a queued trim restores the gate and the in-flight marker`() {
        val dispatcher = ManualDispatcher()
        val scope = CoroutineScope(dispatcher)
        val store = DomainStatsStore(scope)
        val stale = 1_000L
        val t0 = stale + windowMs + 1
        store.recordClose("stale.com", false, 443, 1L, 1L, stale, CloseKind.REMOTE_EOF, stale)

        assertTrue(store.maybeTrim(t0))
        assertEquals(1, dispatcher.pending())
        scope.cancel()

        // 取消的收尾发生在被取消的任务执行之后 (真实调度器上就是下一拍): 处理掉它。
        assertTrue("已排队的任务必须还在队列里", dispatcher.runNext())

        // 门控未被消费 + 在途标记已清: 同一时刻可以立刻重新排队 (任一残留都会返回 false)。
        assertTrue(store.maybeTrim(t0))

        // 已取消的任务即使被调度器执行也不得跑 sweep / 更新计数。
        while (dispatcher.runNext()) {
            // drain: 只剩已取消的任务
        }
        assertEquals("超窗条目仍在 (sweep 没跑)", 1, store.size())
        assertEquals(0L, store.trimmedTotal())
    }

    /**
     * 流 7 (2026-12-23): `clear()` 与在途 trim 的代际协议。
     *
     * 旧 sweep 在排队时捕获会话代际, 落地前在 `gate` 内复核; `clear()` 自增代际并复位
     * 门控/在途标记/补排请求。下面三条分别锁: 旧 sweep 不碰新表; 新 sweep 照常淘汰;
     * 旧完成回调不清掉新 sweep 的在途标记 (否则新会话的请求会被永久"合并")。
     */
    @Test
    fun `a sweep queued before clear aborts without touching the new session`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        store.maxDomains = 4
        val stale = 1_000L
        val now = stale + windowMs + 1
        store.recordClose("stale1.com", false, 443, 1L, 1L, stale, CloseKind.REMOTE_EOF, stale)
        store.recordClose("stale2.com", false, 443, 1L, 1L, stale, CloseKind.REMOTE_EOF, stale)
        assertTrue(store.maybeTrim(now))
        assertEquals(1, dispatcher.pending())

        // 会话重建: 旧 sweep 仍排在队列里, 还没落地。
        store.clear()
        assertEquals(0, store.size())
        // 新条目按旧 sweep 的时钟同样"已超窗", 且超过容量 → 没有代际保护必被淘汰。
        repeat(6) { i ->
            store.recordClose("new$i.com", false, 443, 1L, 1L, stale, CloseKind.REMOTE_EOF, stale)
        }

        assertTrue(dispatcher.runNext())
        assertEquals("旧 sweep 不得淘汰 clear 之后的条目", 6, store.size())
        assertEquals("旧 sweep 不得把淘汰数记到新会话", 0L, store.trimmedTotal())
        assertEquals("旧完成回调不得补排", 0, dispatcher.pending())
    }

    @Test
    fun `a sweep requested after clear still trims the new session`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        store.maxDomains = 4
        val t0 = 1_000_000L
        assertTrue(store.maybeTrim(t0))
        store.clear()
        repeat(6) { i ->
            store.recordClose("n$i.com", false, 443, 1L, 1L, t0, CloseKind.REMOTE_EOF, t0)
        }

        assertTrue("clear 必须放开在途标记与门控", store.maybeTrim(t0 + 1))
        assertEquals(2, dispatcher.pending()) // 旧 sweep + 新 sweep

        assertTrue(dispatcher.runNext()) // 旧 sweep: 代际不符, 整轮放弃
        assertEquals(6, store.size())
        assertTrue(dispatcher.runNext()) // 新 sweep: 正常淘汰
        assertEquals(4 * 9 / 10, store.size())
        assertEquals((6 - 4 * 9 / 10).toLong(), store.trimmedTotal())
        assertEquals("回到 90% 后不得自旋", 0, dispatcher.pending())
    }

    @Test
    fun `counters reset by clear stay zero for the old sweep and keep a later sweep's total`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        store.maxDomains = 4
        val stale = 1_000L
        val now = stale + windowMs + 1
        repeat(6) { i ->
            store.recordClose("old$i.com", false, 443, 1L, 1L, stale, CloseKind.REMOTE_EOF, stale)
        }
        assertTrue(store.maybeTrim(now)) // 旧会话的 sweep 排队 (代际在排队时捕获)
        assertEquals(1, dispatcher.pending())

        store.clear()
        assertEquals(0L, store.trimmedTotal())
        assertEquals(0L, store.appUidOverflow())

        // 旧 sweep 落地: 代际不符 → 整轮放弃, 计数保持 0, 也不得补排。
        assertTrue(dispatcher.runNext())
        assertEquals(0L, store.trimmedTotal())
        assertEquals(0L, store.appUidOverflow())
        assertEquals(0, store.size())
        assertEquals(0, dispatcher.pending())

        // 新会话的 sweep 提交必须完整保留: clear 的复位已经发生, 不得再抹掉它。
        repeat(6) { i ->
            store.recordClose("new$i.com", false, 443, 1L, 1L, now, CloseKind.REMOTE_EOF, now)
        }
        assertTrue(store.maybeTrim(now + 1))
        assertTrue(dispatcher.runNext())
        assertEquals(4 * 9 / 10, store.size())
        assertEquals((6 - 4 * 9 / 10).toLong(), store.trimmedTotal())
    }

    @Test
    fun `an old completion does not clear the in-flight marker of a newer sweep`() {
        val dispatcher = ManualDispatcher()
        val store = DomainStatsStore(CoroutineScope(dispatcher))
        val t0 = 1_000_000L
        assertTrue(store.maybeTrim(t0)) // 旧 sweep 排队
        store.clear()
        assertTrue(store.maybeTrim(t0)) // 新 sweep 排队 (clear 已复位在途标记与门控)
        assertEquals(2, dispatcher.pending())

        assertTrue(dispatcher.runNext()) // 旧 sweep 完成
        // 新 sweep 仍在途: force 绕过门控, 所以这里只能因在途被合并 (不得排第三个任务)。
        assertFalse(store.maybeTrim(t0 + 1, force = true))
        assertEquals(1, dispatcher.pending())
        assertTrue(dispatcher.runNext())
        assertEquals(0, dispatcher.pending())
    }

    @Test
    fun `async sweep produces the same result and counters as the synchronous hook`() {
        val dispatcher = ManualDispatcher()
        val async = DomainStatsStore(CoroutineScope(dispatcher))
        val sync = DomainStatsStore()
        val now = 1_000_000L
        repeat(120) { i ->
            val seen = i.toLong()
            sync.recordClose("d$i.com", false, 443, 1L, 1L, seen, CloseKind.REMOTE_EOF, seen)
            async.recordClose("d$i.com", false, 443, 1L, 1L, seen, CloseKind.REMOTE_EOF, seen)
        }
        sync.maxDomains = 100
        async.maxDomains = 100

        val syncRemoved = sync.trimNowForTest(now)
        assertTrue(async.maybeTrim(now))
        dispatcher.runNext()

        assertTrue(syncRemoved > 0)
        assertEquals(syncRemoved.toLong(), async.trimmedTotal())
        assertEquals(sync.size(), async.size())
        assertEquals(sync.diagnostics(), async.diagnostics())
    }

    /**
     * 并发复核 4.3 的结构守卫 (行为面见 `counters reset by clear stay zero for the old sweep
     * and keep a later sweep's total`): `clear()` 的计数复位必须与代际推进同在一个 `gate` 块内,
     * `attachAppUid` 的溢出累加也必须在 `gate` 内 —— 否则新会话的累加可以插进"代际已推进、
     * 计数还没复位"的窗口被清零。
     */
    @Test
    fun `the diagnostic counters are reset and incremented under the gate`() {
        val source = readDomainStatsStoreSource()

        val clear = source.substringAfter("fun clear()")
        val clearGate = braceBlockAfter(clear, "synchronized(gate) {")
        listOf("trimmedTotalCount.set(0L)", "appUidOverflowCount.set(0L)").forEach { reset ->
            val at = indexesOf(clear, reset)
            assertTrue("clear() 必须复位 $reset", at.isNotEmpty())
            assertTrue(
                "$reset 必须在 clear 的 gate 块内 (与代际同一临界区): $at vs $clearGate",
                at.all { it in clearGate },
            )
        }

        val attach = source.substringAfter("fun attachAppUid(")
        val attachGate = braceBlockAfter(attach, "synchronized(gate) {")
        val increments = indexesOf(attach, "appUidOverflowCount.incrementAndGet()")
        assertTrue("attachAppUid 必须累加溢出计数", increments.isNotEmpty())
        assertTrue(
            "溢出累加必须在 gate 块内 (复位原子性): $increments vs $attachGate",
            increments.all { it in attachGate },
        )
    }

    /**
     * OCR 26 的结构守卫: `map.clear()` 与 `trimPending = false` 必须与代际推进同在一个
     * `gate` 块内。
     *
     * 行为面无法确定性重放这个交错 (需要在 clear 的"代际已推进、表还没清"两步之间插进
     * 另一个线程的 maybeTrim), 所以这里钉结构: 放在块外时, 该窗口里被接受的 sweep 捕获
     * **新**代际却收集**旧**条目, 提交能通过代际复核 → 旧淘汰数记进新会话的「淘汰 K」。
     */
    @Test
    fun `clear empties the map and the pending flag inside the gate block`() {
        val source = readDomainStatsStoreSource()
        val clear = functionBody(source, "fun clear()")
        val gate = braceBlockAfter(clear, "synchronized(gate) {")

        listOf("map.clear()", "trimPending = false").forEach { statement ->
            val at = indexesOf(clear, statement)
            assertTrue("clear() 必须执行 `$statement`: $clear", at.isNotEmpty())
            assertTrue(
                "`$statement` 必须在 clear 的 gate 块内 (与代际推进同一临界区, 否则捕获新代际的 " +
                    "sweep 能收集到旧条目并把淘汰数记进新会话): $at vs $gate",
                at.all { it in gate },
            )
        }
    }

    /** 从 [signature] 起的函数体 (含两端花括号), 花括号配对; 被检查的源码里没有字符串花括号。 */
    private fun functionBody(
        text: String,
        signature: String,
    ): String {
        val start = text.indexOf(signature)
        assertTrue("缺少 `$signature`", start >= 0)
        val open = text.indexOf('{', start)
        assertTrue("`$signature` 必须带函数体", open > start)
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(open, i + 1)
                }
            }
        }
        throw AssertionError("`$signature` 的花括号不配对")
    }

    /** [marker] (以 `{` 结尾) 之后第一个配对 `}` 的区间; 被检查的块内没有嵌套花括号。 */
    private fun braceBlockAfter(
        text: String,
        marker: String,
    ): IntRange {
        val open = text.indexOf(marker)
        assertTrue("缺少标记 `$marker`", open >= 0)
        val close = text.indexOf('}', startIndex = open)
        assertTrue("`$marker` 的块必须闭合", close > open)
        return open..close
    }

    private fun indexesOf(
        text: String,
        marker: String,
    ): List<Int> = Regex(Regex.escape(marker)).findAll(text).map { it.range.first }.toList()

    /** 兼容 cwd = `app/` (Gradle) 与仓库根; 找不到就带绝对路径失败, 绝不静默跳过。 */
    private fun readDomainStatsStoreSource(): String {
        val relative = "src/main/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStore.kt"
        val file =
            listOf(File(relative), File("app/$relative")).firstOrNull { it.isFile }
                ?: error("缺少源码 $relative (cwd=${File(".").absolutePath})")
        return file.readText()
    }

    /**
     * 手动驱动的 [CoroutineDispatcher]: 任务只排队, 由用例逐条执行。
     * 用它才能确定性断言"排了几个任务"(合并/门控/取消), 不需要虚拟时间或 sleep。
     */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.addLast(block)
        }

        fun pending(): Int = tasks.size

        fun runNext(): Boolean {
            val next = tasks.removeFirstOrNull() ?: return false
            next.run()
            return true
        }
    }
}
