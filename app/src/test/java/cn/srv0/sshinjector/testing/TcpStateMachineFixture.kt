package cn.srv0.sshinjector.testing

import android.content.Context
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGate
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
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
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
 * 多出口: [stubExit]/[stubExits] 把 `tunnelManager.exit(id)` 与 `exitsSnapshot()` 配成真实返回
 * (TcpExitSelection 那类用例); [stubExitsState] 单独把 UI 消费的 `exitsState` 换成可推送的
 * MutableStateFlow; `getActiveOrFallback()` 由 [newStateMachine] 的 `plugin` 参数 (固定一个)
 * 或 [stubActiveOrFallback] (连续序列, MultiExitCallback 那类用例) 负责。
 *
 * 交互断言: [verifyActiveOrFallbackReads] / [verifyExitLookups] / [verifyNoExitLookups] /
 * [verifyExitStops] / [verifyNoExitStops] / [verifyNoTunnelStart] 覆盖生产读取与出口停止路径
 * (只作用于夹具自己的 [tunnelManager]); 更细的 Mockito 交互由调用方直接对 [tunnelManager] verify。
 *
 * 不覆盖 (需要时自行装配后传入): 包级断言 (直接读 `sm.tcpConnections` / 各计数原子量,
 * 它们是 internal 而非私有)。
 *
 * 运行中替换 TUN 出口由 [newStateMachine] 的 `tunWriterProvider` 参数支持 (返回不同 sink 即切换)。
 *
 * 生命周期: [close] 幂等, 见该方法。
 */
internal typealias ExitSnapshots = List<TunnelManager.ExitSnapshot>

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

    /** [stubExit]/[stubExits] 已配置的出口 (插入序 = `exitsSnapshot()` 顺序); 只在测试线程访问。 */
    private val stubbedExits = LinkedHashMap<String, TunnelManager.ActiveExit>()

    /**
     * 按参数装配一台状态机, 并登记给 [close]。
     *
     * @param plugin 非 null 时 stub `tunnelManager.getActiveOrFallback() = plugin` (要求
     *   tunnelManager 是 mock); null = 不 stub, 保持 mock 的默认返回。
     * @param tunSink null = 该状态机没有 TUN 出口 (`tunWriterProvider = { null }`)。
     * @param tunWriterProvider 非 null 时**优先于** [tunSink]: 每次写点都会重新调用它,
     *   所以返回不同 sink 就能让一条已建好的状态机中途切换 TUN 出口 (生产代码从不缓存
     *   解析结果)。默认 null = 与改造前完全一致, 固定解析 [tunSink]。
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
        tunWriterProvider: (() -> TunSink?)? = null,
    ): TcpStateMachine {
        if (plugin != null) {
            whenever(tunnelManager.getActiveOrFallback()).thenReturn(plugin)
        }
        val machine =
            TcpStateMachine(
                tunnelManager = tunnelManager,
                tunWriterProvider = tunWriterProvider ?: { tunSink },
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
     * 多出口: 让夹具的 [tunnelManager] 按出口 id 解析插件, 与生产的读法一致。
     *
     * 只 stub 生产真正读的两条路径:
     * - `exit(id)` → 该条目 (`selectExit` 选路 / `retryOnPrimaryIfAllowed` 读 `default`);
     * - `exitsSnapshot()` → 全部已 stub 条目 (插入序的即时副本, 诊断口径)。
     *
     * `getActiveOrFallback()` **不在这里** stub: 它无 id 参数, 语义是"主出口插件",
     * 由 [newStateMachine] 的 `plugin` 参数、[stubActiveOrFallback] 或调用方直接 stub 决定。
     *
     * 前提: [tunnelManager] 必须是 mock (与 `plugin` 参数相同)。同一 id 重复 stub 时后一次
     * 覆盖前一次, 快照里的位置保持在首次插入处。只作用于夹具自己的 [tunnelManager] ——
     * 给 [newStateMachine] 传了别的管理器时, 那些由调用方自行 stub。
     * 未调用时 mock 默认行为不变。
     */
    fun stubExit(
        id: String,
        exit: TunnelManager.ActiveExit,
    ) {
        stubExits(id to exit)
    }

    /** [stubExit] 的批量形式: 一次配置多个出口; 无参数调用等价于把快照 stub 成空列表。 */
    fun stubExits(vararg pairs: Pair<String, TunnelManager.ActiveExit>) {
        pairs.forEach { (id, exit) ->
            stubbedExits[id] = exit
            whenever(tunnelManager.exit(id)).thenReturn(exit)
        }
        whenever(tunnelManager.exitsSnapshot()).thenReturn(stubbedExits.values.toList())
    }

    /**
     * 出口运行态 Flow: 把 `tunnelManager.exitsState` 换成真实的 [MutableStateFlow], 初始值为
     * [exits]; 返回它, 用例可继续 `value = ...` 推送新帧 (UI 消费方只读这个快照)。
     *
     * 元素类型是 [TunnelManager.ExitSnapshot] 而不是 [TunnelManager.ActiveExit]: 生产发布的
     * 就是不含 `plugin` 的不可变快照, ActiveExit 列表赋不进去 (也不要为了测试把生产类型改宽)。
     *
     * 与 [stubExit]/[stubExits] **相互独立**: 后者配 `exit(id)`/`exitsSnapshot()`, 这里配
     * `exitsState`, 三条读取路径互不覆盖。前提同 [stubExit]: [tunnelManager] 必须是 mock;
     * 只作用于夹具自己的 [tunnelManager], 给 [newStateMachine] 传了别的管理器时由调用方自行 stub。
     * 无参数调用等价于先 stub 成空列表。
     */
    fun stubExitsState(exits: ExitSnapshots = emptyList()): MutableStateFlow<ExitSnapshots> =
        MutableStateFlow(exits).also { flow ->
            whenever(tunnelManager.exitsState).thenReturn(flow)
        }

    /**
     * 连续返回: 第 N 次读取 `getActiveOrFallback()` 取 [plugins] 的第 N 个, 序列用完后
     * **最后一个值一直重复** (Mockito `thenReturn(first, rest...)` 的语义)。
     *
     * 与 [newStateMachine] 的 `plugin` 参数是**同一条读取路径**: 后 stub 整体覆盖先 stub,
     * 所以调用本方法之后再建的连接都按这里的序列取插件, `plugin` 参数对之后的调用不再生效
     * (已有序列也被重置)。并发建连时"哪条连接拿到哪个值"由调度决定, 只保证序列单调前进
     * (MultiExitCallback 正是按"谁先谁后不确定"写的断言)。
     *
     * 无参数调用 = 恒返回 null (与 mock 默认一致, 也可把已有序列重置成"隧道未就绪")。
     * 与 [stubExit]/[stubExits]/[stubExitsState] **相互独立**: 它们分别配 `exit(id)`/
     * `exitsSnapshot()`/`exitsState`, 这里只配 `getActiveOrFallback()`。
     * 前提同 [stubExit]: [tunnelManager] 必须是 mock; 只作用于夹具自己的 [tunnelManager]。
     */
    fun stubActiveOrFallback(vararg plugins: TunnelPlugin?) {
        if (plugins.isEmpty()) {
            whenever(tunnelManager.getActiveOrFallback()).thenReturn(null)
            return
        }
        whenever(tunnelManager.getActiveOrFallback())
            .thenReturn(plugins.first(), *plugins.drop(1).toTypedArray())
    }

    /**
     * 生产读取断言 (opt-in): `getActiveOrFallback()` 恰好被读 [times] 次。
     *
     * 生产只有两处读它 (`TcpHandshake` 建连取插件、`TcpDiagnostics` 回退主出口), 所以这个数
     * 直接反映"一条连接取了几次插件"。异步建连路径在后台线程读取, 断言前先等流程
     * 结束 (awaitUntil), 否则计数不稳定。只作用于夹具自己的 [tunnelManager] —— 给
     * [newStateMachine] 传了别的管理器时, 对那个实例自行 verify。
     *
     * 参数名 `times` 遮蔽同名导入函数, 实现里用全限定名。
     */
    fun verifyActiveOrFallbackReads(times: Int) {
        verify(tunnelManager, org.mockito.kotlin.times(times)).getActiveOrFallback()
    }

    /**
     * 生产读取断言 (opt-in): 每个出口 id 都恰好被 `exit(id)` 查过 1 次 (逐 id 独立计数,
     * 与查询顺序无关)。
     *
     * `exit(id)` 是 `selectExit` 选路与 `retryOnPrimaryIfAllowed` 读 default 的入口。只断言
     * 列出的 id; 无参数调用不做任何断言 (恒真) —— 要断言"完全没有查询"用
     * [verifyNoExitLookups]。
     */
    fun verifyExitLookups(vararg ids: String) {
        ids.forEach { id ->
            verify(tunnelManager, times(1)).exit(id)
        }
    }

    /**
     * 生产读取断言 (opt-in): `exit(id)` 一次都没被调用过 (任何 id)。
     *
     * 失败信息会带出实际调用参数 (哪个 id 被查了), 不是笼统的 "never wanted here"。
     */
    fun verifyNoExitLookups() {
        verify(tunnelManager, never()).exit(any())
    }

    /**
     * 出口回收断言 (opt-in): 每个出口 id 都恰好被 `stopExit(id)` 停过 1 次 (逐 id 独立计数,
     * 与停止顺序无关)。
     *
     * `stopExit(id)` 是出口回收的入口 (断开/禁用/降级)。只断言列出的 id; 无参数调用不做任何
     * 断言 (恒真) —— 要断言"完全没有停止"用 [verifyNoExitStops]。`stopExit` 是 suspend 函数,
     * 所以走 [verifyBlocking] (内部自己跑协程), 调用点不需要是协程。只作用于夹具自己的
     * [tunnelManager] —— 给 [newStateMachine] 传了别的管理器时, 对那个实例自行 verify。
     */
    fun verifyExitStops(vararg ids: String) {
        ids.forEach { id ->
            verifyBlocking(tunnelManager, times(1)) { stopExit(id) }
        }
    }

    /**
     * 出口回收断言 (opt-in): `stopExit(id)` 一次都没被调用过 (任何 id)。
     *
     * 失败信息会带出实际调用参数 (哪个 id 被停了), 不是笼统的 "never wanted here"。
     * 与 [verifyExitStops] 相同: suspend 函数经 [verifyBlocking] 断言, 且只作用于夹具自己的
     * [tunnelManager] (调用方传入别的管理器时对那个实例自行 verify)。
     */
    fun verifyNoExitStops() {
        verifyBlocking(tunnelManager, never()) { stopExit(any()) }
    }

    /**
     * 生产读取断言 (opt-in): `TunnelManager.startExit(...)` 一次都没被调用过 (任何参数)。
     *
     * 数据面 (`TcpStateMachine`) 只消费已有出口, 启动出口是 `VpnController` 的职责; 数据处理
     * 用例里出现启动调用说明职责串了。`startExit` 是 suspend 函数, 所以用 [verifyBlocking]
     * (内部自己跑协程), 调用点不需要是协程。
     */
    fun verifyNoTunnelStart() {
        verifyBlocking(tunnelManager, never()) {
            startExit(any(), any(), any(), any(), any())
        }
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
        hostKeyTrustGate: HostKeyTrustGate? = null,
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
                hostKeyTrustGate = hostKeyTrustGate,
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
