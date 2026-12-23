package cn.srv0.sshinjector.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.usecase.VpnController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * `VpnNetworkMonitor` 的回调接线 (2026-12-23 优化波次 A / S-C, 对应 N1-11)。
 *
 * 纯策略 (`NetworkReconnectPolicy` / `PhysicalNetworkSelector`) 已有单测; 这里锁的是接线本身:
 * 闸门先去重、回调自带 capabilities 优先、VALIDATED 首次才算、
 * 快照 revision 只随视图变化自增、onLost 的视图与判定、
 * 注册预置当前网络、注销保留最后快照。
 *
 * 全部确定性: `Network` / `NetworkCapabilities` / `NetworkRequest` 是 mock, 直接调用
 * [VpnNetworkMonitor.networkCallback] 的方法; 不注册真实 `ConnectivityManager`, 不 sleep。
 *
 * 进程级状态: 快照流是 companion 里的单例, 断言只用相对 revision (不依赖初值), 每个用例前后经
 * [VpnNetworkMonitor.resetPhysicalNetworkStateForTest] 复位; 日志/指标 hub 与 [VpnController]
 * 的切换窗口由 [setUp] / [tearDown] 逐用例复位 (见 [resetNetworkSwitchWindow])。
 */
class VpnNetworkMonitorStateTest {
    @Before
    fun setUp() {
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
        resetNetworkSwitchWindow()
        VpnNetworkMonitor.resetPhysicalNetworkStateForTest()
    }

    @After
    fun tearDown() {
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
        resetNetworkSwitchWindow()
        VpnNetworkMonitor.resetPhysicalNetworkStateForTest()
    }

    /**
     * [VpnController] 的"网络切换窗口"是进程级静态状态 (20s 墙钟): 本类真的会调度重连,
     * 生产代码在调度成功时调用 `noteNetworkSwitch()`。后续用例若落在窗口内会被降噪影响,
     * 而对外只有读接口, 所以这里走 [VpnController.resetNetworkSwitchWindowForTest] 复位。
     */
    private fun resetNetworkSwitchWindow() {
        VpnController.resetNetworkSwitchWindowForTest()
    }

    @Test
    fun `callback supplied capabilities drive VALIDATED and only the first one counts`() {
        val harness = Harness()
        val network = harness.network(7L, caps(validated = false))

        harness.callback.onCapabilitiesChanged(network, caps(validated = false))
        assertEquals("未 VALIDATED 不得算切换", emptyList<Long>(), harness.scheduled)
        assertEquals("回调自带 capabilities 时不得回查", 0, harness.capsLookups.get())

        harness.callback.onCapabilitiesChanged(network, caps(validated = true))
        assertEquals("首个 VALIDATED 必须触发", listOf(2000L), harness.scheduled)
        assertEquals(
            "调度路径只有 handleNetworkEvent 的防御性 VPN 检查回查一次",
            1,
            harness.capsLookups.get(),
        )

        harness.callback.onCapabilitiesChanged(network, caps(validated = true))
        assertEquals("同一网络的重复 VALIDATED 只算一次", listOf(2000L), harness.scheduled)
        assertEquals("重复事件不得再进入 handleNetworkEvent", 1, harness.capsLookups.get())
    }

    @Test
    fun `a gated event does not consume the dedupe state`() {
        val harness = Harness()
        val network = harness.network(1L, caps(validated = true))

        harness.callback.onAvailable(network)
        assertEquals(listOf(2000L), harness.scheduled)

        harness.allowReconnect = false
        harness.callback.onLost(network)
        assertEquals("闸门拒绝时不得调度", listOf(2000L), harness.scheduled)

        harness.allowReconnect = true
        harness.callback.onAvailable(network)
        assertEquals(
            "被闸掉的 onLost 不得消费 (id, 可用) 去重键, 否则会误判成重复",
            listOf(2000L),
            harness.scheduled,
        )
    }

    @Test
    fun `an ungated onLost does consume the dedupe state`() {
        val harness = Harness()
        val network = harness.network(1L, caps(validated = true))

        harness.callback.onAvailable(network)
        harness.callback.onLost(network)
        harness.callback.onAvailable(network)
        assertEquals(
            "onLost 消费 (id, 丢失) 后, 再次可用必须重新调度",
            listOf(2000L, 2000L, 2000L),
            harness.scheduled,
        )
    }

    @Test
    fun `onLost forgets known networks and publishes only real removals`() {
        val harness = Harness()
        val network = harness.network(5L, caps())

        harness.callback.onAvailable(network)
        val afterAvailable = VpnNetworkMonitor.physicalNetworkState.value
        assertEquals(listOf(5L), afterAvailable.networks.map { it.id })

        harness.callback.onLost(network)
        val afterLost = VpnNetworkMonitor.physicalNetworkState.value
        assertEquals("已记录网络断开必须发布新 revision", afterAvailable.revision + 1, afterLost.revision)
        assertTrue("断开后视图不得再含该网络", afterLost.networks.isEmpty())
        assertEquals("从未 VALIDATED 的网络断开不算切换", emptyList<Long>(), harness.scheduled)

        // 从未见过的网络: 视图无变化, 不发布
        harness.callback.onLost(harness.network(6L))
        assertEquals(afterLost.revision, VpnNetworkMonitor.physicalNetworkState.value.revision)

        // 同一条已知网络的第二次断开: 第一次已移除, 第二次无变化
        harness.callback.onLost(network)
        assertEquals(afterLost.revision, VpnNetworkMonitor.physicalNetworkState.value.revision)
    }

    @Test
    fun `revision increments only when the mapped network view changes`() {
        val harness = Harness()
        val network = harness.network(9L, caps())

        fun revision(): Long = VpnNetworkMonitor.physicalNetworkState.value.revision

        harness.callback.onAvailable(network)
        val first = revision()

        harness.callback.onAvailable(network)
        assertEquals("同一视图的重复回调不得重复发布", first, revision())

        harness.callback.onCapabilitiesChanged(network, caps(validated = true))
        assertEquals("VALIDATED 属于视图字段", first + 1, revision())
        val validated = revision()

        // 信号强度这类不在快照里的能力变化: caps 对象换了, 映射结果不变
        harness.callback.onCapabilitiesChanged(network, caps(validated = true))
        assertEquals("信号强度抖动不得发布新 revision", validated, revision())
    }

    @Test
    fun `vpn transport callback never schedules a reconnect`() {
        val harness = Harness()
        harness.callback.onAvailable(harness.network(11L, caps(validated = true, vpn = true)))
        assertEquals("VPN 网络必须被忽略", emptyList<Long>(), harness.scheduled)
    }

    @Test
    @Suppress("DEPRECATION") // getAllNetworks 是注册预置的现有实现, 测试沿用同一入口
    fun `register seeds the current physical network and unregister keeps the last snapshot`() {
        val harness = Harness()
        val connectivity: ConnectivityManager = mock()
        whenever(harness.context.getSystemService(ConnectivityManager::class.java)).thenReturn(connectivity)

        val seedCaps = caps(validated = true)
        val seed = harness.network(SEED_ID, seedCaps)
        // currentPhysicalNetworkId 走真实 Network.networkHandle (不是 idResolver), mock 必须给值
        whenever(seed.networkHandle).thenReturn(SEED_ID)
        whenever(connectivity.activeNetwork).thenReturn(null)
        whenever(connectivity.allNetworks).thenReturn(arrayOf(seed))
        whenever(connectivity.getNetworkCapabilities(seed)).thenReturn(seedCaps)

        harness.monitor.register()
        verify(connectivity).registerNetworkCallback(harness.request, harness.callback)
        assertEquals(
            "注册必须先发布一版快照: 系统回调到达前当前物理网络 id 就可见",
            SEED_ID,
            VpnNetworkMonitor.physicalNetworkState.value.primaryNetworkId,
        )

        harness.callback.onAvailable(seed)
        assertEquals(
            "注册已把当前物理网络预置进去重键: 它的首个 VALIDATED 不是切换",
            emptyList<Long>(),
            harness.scheduled,
        )

        harness.callback.onAvailable(harness.network(SEED_ID + 1, caps(validated = true)))
        assertEquals("新网络仍必须触发", listOf(2000L), harness.scheduled)

        val before = VpnNetworkMonitor.physicalNetworkState.value
        harness.monitor.unregister()
        verify(connectivity).unregisterNetworkCallback(harness.callback)
        assertEquals("注销不得清空最后一份快照", before, VpnNetworkMonitor.physicalNetworkState.value)
    }

    /**
     * 保留契约 (见 `VpnNetworkMonitor.unregister` KDoc): 服务停止后最后一份快照仍是
     * "已知的物理网络", 不做假丢失。快照只喂 UI (不参与重连判定), 所以保留也不会排重连。
     */
    @Test
    fun `unregister keeps the last snapshot instead of faking a network loss`() {
        val (harness, connectivity) = registeredHarness()
        harness.callback.onAvailable(harness.network(5L, caps()))
        val last = VpnNetworkMonitor.physicalNetworkState.value
        assertEquals("前置: 回调已发布该网络", listOf(5L), last.networks.map { it.id })

        harness.monitor.unregister()

        verify(connectivity).unregisterNetworkCallback(harness.callback)
        assertEquals(
            "服务停止不得清空最后一份快照 (清空 = 向消费方伪造一次网络丢失)",
            last,
            VpnNetworkMonitor.physicalNetworkState.value,
        )
        assertEquals("保留快照不等于上报事件", emptyList<Long>(), harness.scheduled)
    }

    /**
     * 测试专用复位: 快照回到初值 (revision 0), 但**不**碰实例级去重/重连判定,
     * 也不产生任何重连调度。
     */
    @Test
    fun `reset for test clears the snapshot without faking a network event`() {
        val harness = Harness()
        val network = harness.network(1L, caps(validated = true))
        harness.callback.onAvailable(network)
        assertEquals("前置: VALIDATED 网络触发一次重连", listOf(2000L), harness.scheduled)
        assertTrue(VpnNetworkMonitor.physicalNetworkState.value.revision > 0)

        harness.scheduled.clear()
        VpnNetworkMonitor.resetPhysicalNetworkStateForTest()

        assertEquals(
            "复位必须回到初始值 (revision 复位为 0, 见 KDoc)",
            PhysicalNetworkState(),
            VpnNetworkMonitor.physicalNetworkState.value,
        )
        assertEquals("复位不得伪造重连事件", emptyList<Long>(), harness.scheduled)

        // 去重与重连策略是实例状态, 复位不碰: 同一网络再次可用仍是重复事件
        harness.callback.onAvailable(network)
        assertEquals(emptyList<Long>(), harness.scheduled)
        assertEquals("实例视图仍持有该网络 → 无变化, 不发布", 0L, revision())

        // 复位后流仍可正常发布: 新网络从 revision 1 重新开始
        harness.callback.onAvailable(harness.network(2L, caps()))
        assertEquals(1L, revision())
    }

    // ---------------------------------------------------------------- harness

    /** 注册成功的最小装置 (无当前物理网络): 注销/复位用例共用。 */
    @Suppress("DEPRECATION") // getAllNetworks 是注册预置的现有实现, 与上面的注册用例同一入口
    private fun registeredHarness(): Pair<Harness, ConnectivityManager> {
        val harness = Harness()
        val connectivity: ConnectivityManager = mock()
        whenever(harness.context.getSystemService(ConnectivityManager::class.java)).thenReturn(connectivity)
        whenever(connectivity.activeNetwork).thenReturn(null)
        whenever(connectivity.allNetworks).thenReturn(emptyArray<Network>())
        harness.monitor.register()
        return harness to connectivity
    }

    /** 当前进程级快照的 revision。 */
    private fun revision(): Long = VpnNetworkMonitor.physicalNetworkState.value.revision

    /** 回调形态的 capabilities: 只有显式打开的能力为 true (mock 默认 false)。 */
    private fun caps(
        validated: Boolean = false,
        vpn: Boolean = false,
        wifi: Boolean = true,
        internet: Boolean = true,
    ): NetworkCapabilities {
        val capabilities: NetworkCapabilities = mock()
        whenever(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)).thenReturn(validated)
        whenever(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(internet)
        whenever(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)).thenReturn(vpn)
        whenever(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(wifi)
        whenever(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)).thenReturn(false)
        return capabilities
    }

    /**
     * 最小装置: mock Context + mock VpnController + 记录型调度回调, 网络 id / capabilities /
     * 网络请求全部注入。
     *
     * `Network` 是 mock (`networkHandle` 在 JVM stub 上没有意义), capabilities 也不能来自真实
     * `ConnectivityManager`, `NetworkRequest.Builder` 在 mockable android.jar 上是空 stub
     * (链式调用恒 null) —— 三者都走 [VpnNetworkMonitor] 的可注入构造参数。
     */
    private class Harness(
        /** register() 实际注册的假请求; 经构造参数注入, 不再 mockConstruction Builder。 */
        val request: NetworkRequest = mock(),
    ) {
        val context: Context = mock()
        val scheduled = mutableListOf<Long>()
        val capsLookups = AtomicInteger()
        var allowReconnect = true
        private val ids = IdentityHashMap<Network, Long>()
        private val capsByNetwork = IdentityHashMap<Network, NetworkCapabilities>()

        val monitor =
            VpnNetworkMonitor(
                service = context,
                vpnController = mock(),
                serviceState = { VpnState() },
                canReconnect = { allowReconnect },
                isReconnecting = { false },
                onScheduleReconnect = { scheduled.add(it) },
                networkIdOf = { network -> network?.let { ids[it] } ?: -1L },
                capsOf = { network ->
                    capsLookups.incrementAndGet()
                    network?.let { capsByNetwork[it] }
                },
                networkRequestFactory = { request },
            )

        val callback: ConnectivityManager.NetworkCallback get() = monitor.networkCallback

        fun network(
            id: Long,
            capabilities: NetworkCapabilities? = null,
        ): Network {
            val network: Network = mock()
            ids[network] = id
            if (capabilities != null) capsByNetwork[network] = capabilities
            return network
        }
    }
}

/** 注册预置用例里的"当前物理网络" id。 */
private const val SEED_ID = 42L
