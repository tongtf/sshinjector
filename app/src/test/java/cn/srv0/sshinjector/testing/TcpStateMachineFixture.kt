package cn.srv0.sshinjector.testing

import android.content.Context
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.usecase.VpnSettingsStore
import cn.srv0.sshinjector.domain.usecase.closeTunWriter
import cn.srv0.sshinjector.domain.vpn.AdBlocker
import cn.srv0.sshinjector.domain.vpn.AppIdentity
import cn.srv0.sshinjector.domain.vpn.AppUidResolver
import cn.srv0.sshinjector.domain.vpn.ConnectionBudgetHolder
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.PacketStats
import cn.srv0.sshinjector.domain.vpn.ResourceContext
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.TcpStateMachine
import cn.srv0.sshinjector.domain.vpn.TunSink
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshotSource
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `TcpStateMachine` 的唯一测试装配入口: 取代 9 个测试文件里 10 份手抄的 `newStateMachine`
 * (TcpConnectionLifecycle / TcpEstablishedGuard / TcpExitSelection / TcpPacketBuilder /
 * MultiExitCallback / TcpWindowGate x2 / TcpDomainStats / TcpUplinkFlush / TcpCloseBanner)。
 *
 * 默认值 = 多数派取值 (2026-12-23 盘点; 括号里是偏离者):
 *
 * | 参数 | 默认 | 多数派 | 偏离者 |
 * |---|---|---|---|
 * | tunnelManager | 裸 `mock()` (插件 null) | 10/10 mock | 6 份 stub getActiveOrFallback (plugin 覆盖) |
 * | tunSink | `FakeTunSink()` | 8/10 捕获进列表 | TcpEstablishedGuard / TcpPacketBuilder 传 null (`{ null }`) |
 * | packetStats | `PacketStats()` | 10/10 | 无 |
 * | sshIoDispatcher | 夹具自建并负责关闭 | 10/10 真实例 | 无 |
 * | dnsInterceptor | null | 8/10 不传 | TcpWindowGate / TcpConnectionLifecycle 注入 |
 * | domainStats | `DomainStatsStore()` | 9/10 用默认 | TcpDomainStats 注入 |
 * | appUidResolver | `AppUidResolver.NONE` | 8/10 用默认 | TcpDomainStats / TcpWindowGate 资源用例注入 |
 * | routingSnapshotSource | null | 9/10 | TcpExitSelection 注入 |
 * | appIdentity | null | 10/10 | 从未使用 |
 * | resource | null | 8/10 | TcpConnectionLifecycle / TcpWindowGate 资源用例注入 |
 *
 * 不覆盖 (需要时自行装配后传入): 多出口 `tunnelManager.exit(id)` 的 stub (TcpExitSelection)、
 * 两次调用依次返回不同插件 (`thenReturn(first, second)`, MultiExitCallback)、包级断言
 * (直接读 `sm.tcpConnections` / 各计数原子量, 它们是 internal 而非私有)。
 *
 * 生命周期: [close] 幂等, 见该方法。
 */
class TcpStateMachineFixture(
    /** 隧道管理器; 默认裸 mock = 隧道未就绪的安全默认 (建连路径只打日志并 RST)。 */
    val tunnelManager: TunnelManager = mock(),
    /** TUN 写出口; 默认捕获型 [FakeTunSink], 可换成任何 TunSink。 */
    val tunSink: TunSink = FakeTunSink(),
    val packetStats: PacketStats = PacketStats(),
    val domainStats: DomainStatsStore = DomainStatsStore(),
    val appUidResolver: AppUidResolver = AppUidResolver.NONE,
    val routingSnapshotSource: RoutingSnapshotSource? = null,
    val appIdentity: AppIdentity? = null,
    val resource: ResourceContext? = null,
    val dnsInterceptor: DnsInterceptor? = null,
) : AutoCloseable {
    private val machines = CopyOnWriteArrayList<TcpStateMachine>()
    private val ownedDispatchers = CopyOnWriteArrayList<SshIoDispatcher>()
    private var sharedDispatcher: SshIoDispatcher? = null

    /**
     * 按参数装配一台状态机, 并登记给 [close]。
     *
     * @param plugin 非 null 时 stub `tunnelManager.getActiveOrFallback() = plugin` (要求
     *   tunnelManager 是 mock); null = 不 stub, 保持 mock 的默认返回。
     * @param tunSink null = 该状态机没有 TUN 出口 (`tunWriterProvider = { null }`)。
     */
    @Suppress("LongParameterList")
    fun newStateMachine(
        plugin: TunnelPlugin? = null,
        tunnelManager: TunnelManager = this.tunnelManager,
        tunSink: TunSink? = this.tunSink,
        packetStats: PacketStats = this.packetStats,
        sshIoDispatcher: SshIoDispatcher = dispatcherForBuild(),
        dnsInterceptor: DnsInterceptor? = this.dnsInterceptor,
        domainStats: DomainStatsStore = this.domainStats,
        appUidResolver: AppUidResolver = this.appUidResolver,
        routingSnapshotSource: RoutingSnapshotSource? = this.routingSnapshotSource,
        appIdentity: AppIdentity? = this.appIdentity,
        resource: ResourceContext? = this.resource,
    ): TcpStateMachine {
        if (plugin != null) {
            whenever(tunnelManager.getActiveOrFallback()).thenReturn(plugin)
        }
        val machine =
            TcpStateMachine(
                tunnelManager = tunnelManager,
                tunWriterProvider = { tunSink },
                stats = packetStats,
                sshIoDispatcher = sshIoDispatcher,
                domainStats = domainStats,
                appUidResolver = appUidResolver,
                routingSnapshotSource = routingSnapshotSource,
                appIdentity = appIdentity,
                resource = resource,
            )
        dnsInterceptor?.let(machine::setDnsInterceptor)
        machines += machine
        return machine
    }

    /**
     * 幂等清理: 先对每条建出的状态机 [TcpStateMachine.reset] (关闭连接、唤醒回程线程),
     * 再关闭夹具自建的 [SshIoDispatcher] (经 `dispatcher` 的 executor shutdown)。
     * 调用方显式传入的 dispatcher / sink 归调用方所有, 这里不关闭。
     */
    override fun close() {
        machines.forEach { it.reset() }
        machines.clear()
        ownedDispatchers.forEach { sshDispatcher ->
            (sshDispatcher.dispatcher as? ExecutorCoroutineDispatcher)?.close()
        }
        ownedDispatchers.clear()
        sharedDispatcher = null
    }

    /** 同一夹具复用一个自建 dispatcher (线程懒创建, 空闲 60s 自动回收)。 */
    private fun dispatcherForBuild(): SshIoDispatcher =
        sharedDispatcher ?: SshIoDispatcher().also {
            sharedDispatcher = it
            ownedDispatchers += it
        }
}

/**
 * `VpnController` 的最小装配入口: 取代 5 份手抄的 `newController`
 * (VpnControllerLifecycle / VpnRoutePlanner / VpnSnapshotForceEmit / VpnTunIoFraming /
 * VpnTunWriterWiring)。
 *
 * 默认值 = 多数派 (2026-12-23 盘点):
 * - tunnelManager: mock + `exitsSnapshot() = []` (5/5) + `getActiveOrFallback() = null` (3/5);
 * - packetProcessor: mock + 5 个 diagnostics 返回 "" (快照文案的确定性默认);
 * - proxyExitRepository: mock + `allExitsFlow` 空流 (5/5; init 的出口对账 collector 必须订阅到);
 * - dnsInterceptor: 真 [DnsInterceptor] (5/5); 其余协作者 mock, context 也是 mock;
 * - resource: `ResourceContext(ResourceLimits(), mock(), mock(), mock())` (5/5);
 * - sshIoDispatcher: mock (5/5, 这些用例都不碰真实 SSH IO)。
 *
 * 偏离者: VpnControllerLifecycle 给 stopAll/startExit/各 Flow 配了行为; VpnSnapshotForceEmit
 * 让 getActiveOrFallback 返回带 diagnostics 的插件; VpnRoutePlanner 配了 dnsMode 与
 * routingTableStore.current()。默认装配刻意都不带, 需要时由用例传入自己的 mock。
 *
 * 清理: [close] 取消会话 scope 与 reconcilerScope (出口对账 collector), 并关闭已启动的
 * TunWriter。`VpnController` 没有 close API, 这是测试侧能做到的最全清理。
 */
class VpnControllerFixture : AutoCloseable {
    private val controllers = CopyOnWriteArrayList<VpnController>()

    @Suppress("LongParameterList")
    fun newController(
        tunnelManager: TunnelManager = newTunnelManager(),
        packetProcessor: PacketProcessor = newPacketProcessor(),
        dnsInterceptor: DnsInterceptor = DnsInterceptor(),
        adBlocker: AdBlocker = mock(),
        settingsDataStore: VpnSettingsStore = mock(),
        domainListManager: DomainListManager = mock(),
        adBlockManager: AdBlockManager = mock(),
        connectionBudgetHolder: ConnectionBudgetHolder = mock(),
        serverRepository: ServerRepository = mock(),
        routingTableStore: RoutingTableStore = mock(),
        proxyExitRepository: ProxyExitRepository = newProxyExitRepository(),
        domainStats: DomainStatsStore = mock(),
        sshIoDispatcher: SshIoDispatcher = mock(),
        appIdentity: AppIdentity = mock(),
        context: Context = mock(),
        resource: ResourceContext = ResourceContext(ResourceLimits(), mock(), mock(), mock()),
    ): VpnController {
        val controller =
            VpnController(
                tunnelManager = tunnelManager,
                packetProcessor = packetProcessor,
                dnsInterceptor = dnsInterceptor,
                adBlocker = adBlocker,
                settingsDataStore = settingsDataStore,
                domainListManager = domainListManager,
                adBlockManager = adBlockManager,
                connectionBudgetHolder = connectionBudgetHolder,
                serverRepository = serverRepository,
                routingTableStore = routingTableStore,
                proxyExitRepository = proxyExitRepository,
                domainStats = domainStats,
                sshIoDispatcher = sshIoDispatcher,
                appIdentity = appIdentity,
                context = context,
                resource = resource,
            )
        controllers += controller
        return controller
    }

    /** 幂等清理, 见类 KDoc。 */
    override fun close() {
        controllers.forEach { controller ->
            controller.closeTunWriter()
            controller.reconcilerScope.cancel()
            controller.cancel()
        }
        controllers.clear()
    }

    private fun newTunnelManager(): TunnelManager =
        mock<TunnelManager>().also {
            whenever(it.getActiveOrFallback()).thenReturn(null)
            whenever(it.exitsSnapshot()).thenReturn(emptyList())
        }

    private fun newPacketProcessor(): PacketProcessor =
        mock<PacketProcessor>().also {
            whenever(it.tcpDiagnostics()).thenReturn("")
            whenever(it.udpDiagnostics()).thenReturn("")
            whenever(it.ipv6Diagnostics()).thenReturn("")
            whenever(it.domainStatsDiagnostics()).thenReturn("")
            whenever(it.appUidDiagnostics()).thenReturn("")
        }

    private fun newProxyExitRepository(): ProxyExitRepository =
        mock<ProxyExitRepository>().also {
            whenever(it.allExitsFlow).thenReturn(MutableStateFlow<List<ProxyExit>>(emptyList()))
        }
}
