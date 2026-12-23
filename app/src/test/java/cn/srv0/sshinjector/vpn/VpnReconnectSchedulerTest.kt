package cn.srv0.sshinjector.vpn

import cn.srv0.sshinjector.domain.model.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * N1-01: [VpnReconnectScheduler] 的调度契约 (L2, 只替换 scope 与四个边界 lambda)。
 *
 * 覆盖:
 * - 去抖合并**只提前不推后** (Wi-Fi 掉线 500ms 与蜂窝可用 2s 接连到达的真实回归形态);
 * - 重连在途时入队的切换请求由 [VpnReconnectScheduler.finishReconnect] **恰好交回一次**;
 * - 池失败退避补跑去重、执行前复查条件、可取消;
 * - 取消后不留悬空任务, 且截止时间清零
 *   (否则同长度的新计划会被旧截止时间静默吞掉)。
 *
 * 时间全部是 `runTest` 虚拟时间。唯一与真实时钟耦合的是 `scheduleReconnect` 用
 * `System.currentTimeMillis()` 算截止时间, 因此边界取 501/2001 留 1ms 余量而不是卡 500/2000。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VpnReconnectSchedulerTest {
    @Test
    fun `earlier reconnect request replaces a later deadline`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)
            harness.scheduler.scheduleReconnect(2000)
            harness.scheduler.scheduleReconnect(500)

            advanceTimeBy(501)
            assertEquals("only the 500ms reconnect may fire", 1, harness.autoReconnectCalls.size)
            assertNull(
                "a debounced network-switch reconnect carries no explicit config",
                harness.autoReconnectCalls.single(),
            )
            assertEquals("debounce must allow recovering from Failed", listOf(true), harness.canReconnectArgs)

            advanceTimeBy(1500)
            assertEquals("the replaced 2000ms job must not fire later", 1, harness.autoReconnectCalls.size)
        }

    @Test
    fun `later reconnect request never pushes an existing deadline out`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)
            harness.scheduler.scheduleReconnect(500)
            harness.scheduler.scheduleReconnect(2000)

            advanceTimeBy(501)
            assertEquals("the already scheduled 500ms reconnect must win", 1, harness.autoReconnectCalls.size)

            advanceTimeBy(1600)
            assertEquals("the later request must not add a second reconnect", 1, harness.autoReconnectCalls.size)
        }

    @Test
    fun `cancel leaves no job behind and clears the deadline`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)
            harness.scheduler.scheduleReconnect(2000)
            harness.scheduler.cancelPendingReconnect()

            advanceTimeBy(2001)
            assertEquals("a cancelled reconnect must never run", 0, harness.autoReconnectCalls.size)

            // 若 cancel 没有清零 deadline, 这条同长度计划会因"已有更早截止时间"被静默丢弃。
            harness.scheduler.scheduleReconnect(2000)
            advanceTimeBy(2001)
            assertEquals(
                "a fresh schedule must not be suppressed by a stale deadline",
                1,
                harness.autoReconnectCalls.size,
            )
        }

    @Test
    fun `reconnect gate is checked when the debounce fires`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)
            harness.scheduler.scheduleReconnect(100)
            harness.canReconnect = false

            advanceTimeBy(101)
            assertEquals("gate denied at fire time: no reconnect", 0, harness.autoReconnectCalls.size)

            harness.canReconnect = true
            harness.scheduler.scheduleReconnect(100)
            advanceTimeBy(101)
            assertEquals(
                "the gated fire must reset the deadline for a fresh schedule",
                1,
                harness.autoReconnectCalls.size,
            )
        }

    @Test
    fun `pending switch is handed back exactly once when reconnect finishes`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)
            val first = serverConfig("first")
            val second = serverConfig("second")

            assertFalse(
                "no reconnect in flight: the switch must not queue",
                harness.scheduler.queuePendingSwitch(first),
            )
            assertTrue("the CAS must win while idle", harness.scheduler.tryBeginReconnect())
            assertFalse("a second begin must lose the CAS", harness.scheduler.tryBeginReconnect())
            assertTrue(harness.scheduler.isReconnecting)
            assertTrue("a switch during reconnect must queue", harness.scheduler.queuePendingSwitch(first))
            harness.scheduler.poolFailReconnectPending = true

            assertEquals("finish must hand the queued switch back", first, harness.scheduler.finishReconnect())
            assertFalse("finish must release the reconnect CAS", harness.scheduler.isReconnecting)
            assertFalse("finish must reset the pool-fail flag", harness.scheduler.poolFailReconnectPending)
            assertNull("the handoff must happen exactly once", harness.scheduler.finishReconnect())
            assertFalse("after finish nothing is in flight to queue onto", harness.scheduler.queuePendingSwitch(second))
        }

    @Test
    fun `user disconnect drops a queued switch`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)
            val target = serverConfig("target")
            assertTrue(harness.scheduler.tryBeginReconnect())
            assertTrue(harness.scheduler.queuePendingSwitch(target))

            harness.scheduler.clearPendingSwitch()

            assertNull("a cleared switch must not be handed back", harness.scheduler.finishReconnect())
        }

    @Test
    fun `pool fail retry is deduplicated and fires after the backoff window`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)
            harness.scheduler.schedulePoolFailReconnectRetry(1000)
            harness.scheduler.schedulePoolFailReconnectRetry(1000)

            advanceTimeBy(999)
            assertEquals("nothing may run before the backoff window elapses", 0, harness.autoReconnectCalls.size)

            advanceTimeBy(2)
            assertEquals("two requests must produce exactly one retry", 1, harness.autoReconnectCalls.size)
            assertEquals(
                "the retry reconnects the captured current server",
                harness.server,
                harness.autoReconnectCalls.single(),
            )
            assertTrue(
                "a fired retry marks the pool-fail reconnect pending",
                harness.scheduler.poolFailReconnectPending,
            )
            assertTrue("a fired retry stamps the backoff timestamp", harness.scheduler.lastPoolFailReconnectAt > 0)

            advanceTimeBy(1001)
            assertEquals("a completed retry must not re-run by itself", 1, harness.autoReconnectCalls.size)
        }

    @Test
    fun `pool fail retry re-checks its preconditions at fire time`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)

            harness.server = null
            harness.scheduler.schedulePoolFailReconnectRetry(1000)
            advanceTimeBy(1001)
            assertEquals("no current config: the retry must stay silent", 0, harness.autoReconnectCalls.size)

            harness.server = serverConfig("current")
            harness.vpnRunning = false
            harness.scheduler.schedulePoolFailReconnectRetry(1000)
            advanceTimeBy(1001)
            assertEquals("vpn not running: the retry must stay silent", 0, harness.autoReconnectCalls.size)

            harness.vpnRunning = true
            assertTrue(harness.scheduler.tryBeginReconnect())
            harness.scheduler.schedulePoolFailReconnectRetry(1000)
            advanceTimeBy(1001)
            assertEquals("a reconnect already in flight must not be duplicated", 0, harness.autoReconnectCalls.size)
            assertFalse("a skipped retry must not mark the pool-fail flag", harness.scheduler.poolFailReconnectPending)
            harness.scheduler.finishReconnect()

            harness.scheduler.schedulePoolFailReconnectRetry(1000)
            advanceTimeBy(1001)
            assertEquals("idle with a live session: the retry runs", 1, harness.autoReconnectCalls.size)
        }

    @Test
    fun `cancelPoolFailRetry prevents the deferred retry`() =
        runTest(timeout = 30.seconds) {
            val harness = Harness(backgroundScope)
            harness.scheduler.schedulePoolFailReconnectRetry(1000)
            harness.scheduler.cancelPoolFailRetry()

            advanceTimeBy(1001)
            assertEquals("a cancelled retry must never run", 0, harness.autoReconnectCalls.size)
            assertFalse(harness.scheduler.poolFailReconnectPending)
        }

    /** 记录 lambda 的边界: scope 用 `backgroundScope`, 测试结束时挂起的任务自动取消。 */
    private class Harness(
        scope: CoroutineScope,
    ) {
        val autoReconnectCalls = mutableListOf<ServerConfig?>()
        val canReconnectArgs = mutableListOf<Boolean>()
        var canReconnect = true
        var server: ServerConfig? = serverConfig("current")
        var vpnRunning = true

        val scheduler =
            VpnReconnectScheduler(
                scope = scope,
                canReconnect = { allowFailed ->
                    canReconnectArgs += allowFailed
                    canReconnect
                },
                autoReconnect = { config ->
                    autoReconnectCalls += config
                    true
                },
                currentConfig = { server },
                isVpnRunning = { vpnRunning },
            )
    }
}

private fun serverConfig(name: String): ServerConfig =
    ServerConfig(
        id = 1L,
        name = name,
        host = "$name.example.com",
        username = "tester",
        keyAlias = "key-$name",
    )
