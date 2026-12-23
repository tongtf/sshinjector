package cn.srv0.sshinjector.domain.usecase

import android.content.Context
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.ResourceContext
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * N1-09: 数据面快照的**强制出口**与 60s 周期闸门 (见 `VpnStatsPublisher.emitDataPlaneSnapshot`)。
 *
 * 退役风险 (AGENTS.md「观测/诊断」+「两个指标口径」): 快照是无 adb 现场唯一的观测面。
 * - 周期路径只在 60s 间隔之后输出; 断开前强制那条**无视间隔**立即输出 (手测会话普遍 30~50s,
 *   60s 周期一次都打不出来 = 观测面等于不存在);
 * - 输出串行在 `synchronized(VpnController)` 上: `statsFlushLoop` 被取消时可能正跑到这里,
 *   与强制快照并发会同时推进 `lastSnapshotAtMs`/基线 → 速率算错或重复输出;
 * - 方向语义: `upBytes` = 读 TUN = 上行, `downBytes` = 写 TUN = 下行 (历史上弄反过一次);
 * - 强制那条**不吃** `failureSummary`: 紧接着就是 disconnect 的独立 `故障归因` 行, 且不得消耗
 *   `summaryOnce` 的"本会话一次"额度;
 * - 快照对计数器只读: 一次输出只推进一次窗口基线, 不改写计数器。
 *
 * 装置: 最小 16 参 [VpnController] 构造 (照 `VpnControllerLifecycleTest`), 只替换边界。
 * 快照间隔读**墙钟** (`System.currentTimeMillis`) 而非虚拟时间, 所以闸门用例直接推进
 * `lastSnapshotAtMs`; 只有循环节拍用 `runTest` 的虚拟时间。所有等待都是**有界**闩锁或
 * `runTest` 虚拟时间, 不用 `Thread.sleep`。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VpnSnapshotForceEmitTest {
    private companion object {
        const val SNAPSHOT_INTERVAL_MS = 60_000L
        const val WINDOW_MS = 10_000L
        const val RATE_WINDOW_MS = 1_000_000L
        const val AWAIT_SECONDS = 5L
    }

    @Before
    fun setUp() {
        // 进程级单例: 节流表与 replay 缓存必须逐用例隔离
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        AppLogHub.clearLogs()
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    // ------------------------------------------------------------ ① 60s 周期闸门

    @Test
    fun `periodic snapshot is gated by the 60s interval and does not advance the baseline`() {
        val controller = newController()
        controller.bytesUpCounter.set(42)
        val seededAt = System.currentTimeMillis()
        controller.lastSnapshotAtMs = seededAt

        controller.emitDataPlaneSnapshot(force = false)

        assertTrue("60s 内不得输出周期快照", snapshotLines().isEmpty())
        assertEquals("被闸掉的调用不得推进时间戳", seededAt, controller.lastSnapshotAtMs)
        assertEquals("被闸掉的调用不得推进窗口基线", 0L, controller.lastSnapshotUp)
        assertEquals(0L, controller.lastSnapshotDown)

        controller.lastSnapshotAtMs = System.currentTimeMillis() - SNAPSHOT_INTERVAL_MS - 1
        controller.emitDataPlaneSnapshot(force = false)

        assertEquals("间隔已过必须输出一条", 1, snapshotLines().size)
        assertEquals("输出后基线前进到本窗口末值", 42L, controller.lastSnapshotUp)
    }

    @Test
    fun `forced snapshot emits immediately inside the interval and advances the baseline`() {
        val controller = newController()
        // 刚刚输出过: 周期路径必然被闸, 强制路径必须无视它
        controller.lastSnapshotAtMs = System.currentTimeMillis()
        controller.bytesUpCounter.set(10)
        controller.bytesDownCounter.set(20)

        controller.emitDataPlaneSnapshot(force = true)

        assertEquals("force=true 必须立即输出", 1, snapshotLines().size)
        assertEquals(10L, controller.lastSnapshotUp)
        assertEquals(20L, controller.lastSnapshotDown)
    }

    @Test
    fun `periodic loop stays silent on the first tick and emits once the gate opens`() =
        runTest {
            val controller = newController()
            controller.markRunningForTest()
            controller.bytesUpCounter.set(700)
            controller.bytesDownCounter.set(900)
            val loop = launch { controller.statsFlushLoop() }
            try {
                advanceTimeBy(101)
                assertTrue(
                    "首帧不得打空基线快照 (基线在循环开始时已置为当前值)",
                    snapshotLines().isEmpty(),
                )

                // 快照间隔读墙钟, 虚拟时间推不动它: 直接回拨一个完整窗口
                controller.lastSnapshotAtMs -= SNAPSHOT_INTERVAL_MS + 1
                advanceTimeBy(101)

                val first = snapshotLines().single()
                assertTrue("循环驱动的快照必须采样真实计数器: $first", first.contains("上行 700 B / 下行 900 B"))
                assertTrue("无新流量时速率为 0 而不是除零/NaN: $first", first.contains("↑0 B/s ↓0 B/s"))

                advanceTimeBy(101)
                assertEquals("同一窗口内的后续节拍不得重复输出", 1, snapshotLines().size)
            } finally {
                controller.isRunning = false
                advanceTimeBy(101)
            }
            assertTrue("isRunning=false 后统计循环必须退出", loop.isCompleted)
        }

    // ------------------------------------------------------------ ② 与周期循环串行

    @Test
    fun `concurrent periodic emissions are serialized into a single snapshot`() {
        val controller = newController()
        controller.bytesUpCounter.set(11)
        controller.bytesDownCounter.set(22)
        // 两个线程都会判定"已到期" —— 没有串行化就会各打一条
        controller.lastSnapshotAtMs = System.currentTimeMillis() - SNAPSHOT_INTERVAL_MS - 1
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder =
            Thread {
                synchronized(controller) {
                    held.countDown()
                    // 上限给足: finally 必定 countDown, 这里的超时只是防"永不放开"的兜底
                    release.await(30, TimeUnit.SECONDS)
                }
            }.apply {
                name = "snapshot-holder"
                isDaemon = true
                start()
            }
        try {
            assertTrue("持锁线程必须拿到控制器监视器", held.await(AWAIT_SECONDS, TimeUnit.SECONDS))
            val first = emitterThread(controller, "snapshot-emitter-1")
            awaitThreadBlocked(first)
            val second = emitterThread(controller, "snapshot-emitter-2")
            awaitThreadBlocked(second)
            release.countDown()
            first.join(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS))
            second.join(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS))

            assertFalse("第一个输出线程必须结束", first.isAlive)
            assertFalse("第二个输出线程必须结束", second.isAlive)
            assertEquals(
                "第二个调用必须看到已推进的 lastSnapshotAtMs 而跳过 (串行化, 不重复输出)",
                1,
                snapshotLines().size,
            )
            assertEquals("基线只由真正输出的那一次推进", 11L, controller.lastSnapshotUp)
        } finally {
            release.countDown()
            holder.join(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS))
        }
    }

    // ------------------------------------------------------------ ③ 方向语义

    @Test
    fun `forced snapshot keeps up as the TUN read side and down as the TUN write side`() {
        val controller = newController()
        controller.bytesUpCounter.set(1500)
        controller.bytesDownCounter.set(2500)
        // 1000s 窗口: 速率取整后稳定为 ↑1 B/s ↓2 B/s (窗口哪怕漂到 1001~1249s 也不变),
        // 方向拼反则会得到 ↑2 ↓1。
        controller.lastSnapshotAtMs = System.currentTimeMillis() - RATE_WINDOW_MS

        controller.emitDataPlaneSnapshot(force = true)

        val text = snapshotLines().single()
        assertTrue("上行必须来自读 TUN 计数: $text", text.contains("上行 1500 B"))
        assertTrue("下行必须来自写 TUN 计数: $text", text.contains("下行 2500 B"))
        assertTrue("方向顺序固定, 不得拼反: $text", text.contains("上行 1500 B / 下行 2500 B"))
        assertTrue("速率同样分方向 (↑读 TUN ↓写 TUN): $text", text.contains("↑1 B/s ↓2 B/s"))
        assertTrue("隧道诊断节必须接线: $text", text.contains("SA 通道数=2"))
    }

    // ------------------------------------------------------------ ④ failureSummary 语义

    @Test
    fun `forced snapshot omits the failure summary and leaves the attribution line for disconnect`() {
        val controller = newController()
        // 经唯一落盘出口记一条 WARNING → AppMetrics 归因为静态前缀
        AppLogHub.addLog("上行背压丢段 ·example.com — 1448B", LogLevel.WARNING)
        controller.lastSnapshotAtMs = System.currentTimeMillis() - SNAPSHOT_INTERVAL_MS - 1

        controller.emitDataPlaneSnapshot(force = false)
        val periodic = snapshotLines().single()
        assertTrue("周期快照带故障归因节: $periodic", periodic.contains("故障归因"))
        assertTrue(periodic.contains("上行背压丢段"))

        controller.emitDataPlaneSnapshot(force = true)
        val forced = snapshotLines().last()
        assertFalse("强制快照不吃归因节 (紧接着是独立的故障归因行): $forced", forced.contains("故障归因"))

        val attribution = AppMetrics.summaryOnce()
        assertTrue("强制快照不得消耗 disconnect 的归因行: $attribution", attribution.contains("上行背压丢段"))
        assertEquals("归因行同一会话只打一次", "", AppMetrics.summaryOnce())
    }

    // ------------------------------------------------------------ ⑤ 只读计数器

    @Test
    fun `a snapshot only reads counters and advances the window baseline once`() {
        val controller = newController()
        controller.bytesUpCounter.set(1000)
        controller.bytesDownCounter.set(2000)
        controller.lastSnapshotAtMs = System.currentTimeMillis() - WINDOW_MS

        controller.emitDataPlaneSnapshot(force = true)

        assertEquals("快照不得改写计数器", 1000L, controller.bytesUpCounter.get())
        assertEquals(2000L, controller.bytesDownCounter.get())
        assertEquals("基线前进到本窗口末值", 1000L, controller.lastSnapshotUp)
        assertEquals(2000L, controller.lastSnapshotDown)

        controller.lastSnapshotAtMs = System.currentTimeMillis() - WINDOW_MS
        controller.emitDataPlaneSnapshot(force = true)

        val second = snapshotLines().last()
        assertTrue("第二个窗口无新流量 → 速率为 0, 说明基线只推进了一次: $second", second.contains("↑0 B/s ↓0 B/s"))
        assertTrue(second.contains("上行 1000 B / 下行 2000 B"))
        assertEquals("两次输出后计数器仍未被改写", 1000L, controller.bytesUpCounter.get())
    }

    // ------------------------------------------------------------ 装置

    /**
     * 最小 [VpnController] 构造 (照 `VpnControllerLifecycleTest.newController`):
     * 只把边界换成 mock; 快照会读的协作者给出确定性返回值。
     */
    private fun newController(): VpnController {
        val plugin =
            mock<TunnelPlugin>().also {
                whenever(it.tunnelDiagnostics()).thenReturn("SA 通道数=2")
            }
        val tunnelManager =
            mock<TunnelManager>().also {
                whenever(it.getActiveOrFallback()).thenReturn(plugin)
                whenever(it.exitsSnapshot()).thenReturn(emptyList())
            }
        val packetProcessor =
            mock<PacketProcessor>().also {
                whenever(it.tcpDiagnostics()).thenReturn("")
                whenever(it.udpDiagnostics()).thenReturn("")
                whenever(it.ipv6Diagnostics()).thenReturn("")
                whenever(it.domainStatsDiagnostics()).thenReturn("")
                whenever(it.appUidDiagnostics()).thenReturn("")
            }
        val routingTableStore =
            mock<RoutingTableStore>().also {
                whenever(it.current()).thenReturn(RoutingSnapshot.DISABLED)
            }
        val proxyExitRepository =
            mock<ProxyExitRepository>().also {
                // init 里的出口对账 collector 会订阅它 (独立 scope, 不随会话取消)
                whenever(it.allExitsFlow).thenReturn(MutableStateFlow<List<ProxyExit>>(emptyList()))
            }
        return VpnController(
            tunnelManager = tunnelManager,
            packetProcessor = packetProcessor,
            dnsInterceptor = DnsInterceptor(),
            adBlocker = mock(),
            settingsDataStore = mock(),
            domainListManager = mock(),
            adBlockManager = mock<AdBlockManager>(),
            connectionBudgetHolder = mock(),
            serverRepository = mock(),
            routingTableStore = routingTableStore,
            proxyExitRepository = proxyExitRepository,
            domainStats = mock(),
            sshIoDispatcher = mock<SshIoDispatcher>(),
            appIdentity = mock(),
            context = mock<Context>(),
            resource =
                ResourceContext(limits = ResourceLimits(), arbiter = mock(), usage = mock(), classifier = mock()),
        )
    }

    /** 已输出的快照行 (按写入顺序); 其它日志 (如种下的 WARNING) 不参与断言。 */
    private fun snapshotLines(): List<String> =
        AppLogHub.logFlow.replayCache
            .filter { it.message.startsWith("数据面快照") }
            .map { it.message }

    private fun emitterThread(
        controller: VpnController,
        threadName: String,
    ): Thread =
        Thread { controller.emitDataPlaneSnapshot(force = false) }.apply {
            name = threadName
            isDaemon = true
            start()
        }

    /** 有界自旋: 等到线程真的阻塞在控制器监视器上 (不 sleep)。 */
    private fun awaitThreadBlocked(thread: Thread) {
        val deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(AWAIT_SECONDS)
        while (thread.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) Thread.yield()
        assertEquals(
            "线程必须阻塞在控制器监视器上 (${thread.name})",
            Thread.State.BLOCKED,
            thread.state,
        )
    }
}
