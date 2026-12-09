package cn.srv0.sshinjector.domain.usecase

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Debug
import android.util.Log
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.ConnectionStats
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.ProfileLimits
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.model.connectFailureState
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.StrictModeReporter
import cn.srv0.sshinjector.domain.vpn.AdBlocker
import cn.srv0.sshinjector.domain.vpn.AppIdentity
import cn.srv0.sshinjector.domain.vpn.AutoTuner
import cn.srv0.sshinjector.domain.vpn.CidrRoute
import cn.srv0.sshinjector.domain.vpn.ConnectionBudgetHolder
import cn.srv0.sshinjector.domain.vpn.ConnectivityProber
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.domain.vpn.DataPlaneSnapshot
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.GfwListMatcher
import cn.srv0.sshinjector.domain.vpn.IpPacketParser
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.ResourceContext
import cn.srv0.sshinjector.domain.vpn.SessionTeardown
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.StageCounters
import cn.srv0.sshinjector.domain.vpn.StageHealthEvaluator
import cn.srv0.sshinjector.domain.vpn.TunWriter
import cn.srv0.sshinjector.domain.vpn.VpnNetwork
import cn.srv0.sshinjector.domain.vpn.dnsTransportFor
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealthChange
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealthEvaluator
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.DomainExitPromotion
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.routing.staleExitIds
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelConfig
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import cn.srv0.sshinjector.ui.viewmodel.LogLine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** 每包级 DEBUG 日志门: 开启后才进应用内日志, 否则只走 logcat (防刷穿 replay 缓存)。 */
private val IS_DEBUG = Log.isLoggable("VpnController", Log.DEBUG)

/**
 * VPN 控制器 - 管理 VPN 连接的完整生命周期
 * 协调隧道插件、DNS 拦截、数据包处理
 */
@Singleton
// 编排 + TUN 读写 + DNS 投递 + 统计 + 健康 + 多出口装配都在这里; 拆分是独立重构 (F-03), 不在功能分支做
@Suppress("TooManyFunctions", "LargeClass")
class VpnController
    @Inject
    @Suppress("LongParameterList") // 会话装配点: 各协作者都是单例, 拆 holder 只会把参数换个地方堆
    constructor(
        private val tunnelManager: TunnelManager,
        private val packetProcessor: PacketProcessor,
        private val dnsInterceptor: DnsInterceptor,
        private val adBlocker: AdBlocker,
        private val settingsDataStore: cn.srv0.sshinjector.data.local.preferences.SettingsDataStore,
        private val domainListManager: DomainListManager,
        private val adBlockManager: cn.srv0.sshinjector.data.local.AdBlockManager,
        private val connectionBudgetHolder: ConnectionBudgetHolder,
        private val serverRepository: ServerRepository,
        private val routingTableStore: RoutingTableStore,
        private val proxyExitRepository: ProxyExitRepository,
        private val domainStats: DomainStatsStore,
        private val sshIoDispatcher: SshIoDispatcher,
        private val appIdentity: AppIdentity,
        @ApplicationContext private val context: Context,
        private val resource: ResourceContext,
    ) : CoroutineScope by CoroutineScope(Dispatchers.IO + SupervisorJob()) {
        @Volatile private var vpnInterface: FileDescriptor? = null

        /** 最近一次 PSS 采样 (MB), 进快照资源节。 */
        @Volatile private var lastPssMb: Int = 0

        /** 看门狗是否处于"已收紧"状态 (滞回用: 92% 收紧 / 80% 恢复)。 */
        @Volatile private var watchdogTightened = false

        @Volatile private var inputStream: FileInputStream? = null

        @Volatile private var outputStream: FileOutputStream? = null

        // 健康线程在 stats/健康环里读它算 packetLoopActive, 不加 @Volatile 会读到陈旧 Job
        // → 虚假 TUN FAIL (需连续 2 窗才降级, 影响小但不该有)
        @Volatile private var packetLoopJob: Job? = null

        // @Volatile: 旁路 DNS 线程要读它判会话代际; 64KB 读缓冲来自 main 的 2.5G 优化
        @Volatile private var tunGeneration = 0L
        private val readBuffer = ByteBuffer.allocate(65536).order(ByteOrder.BIG_ENDIAN)

        // 分阶段健康 (TUN/DNS/转发三段): 端到端探测探不到的盲区由它补
        private val stageEvaluator = StageHealthEvaluator()

        // F12-i: TUN 读连续失败计数 (成功读取即清零), 防止死流 fd 的无退避忙循环
        @Volatile private var consecutiveReadFailures = 0

        // 热点路径只累加原子计数, 由 statsFlushLoop 节流发布到 connectionStats。
        // 方向语义 (勿再弄反 —— 弄反过一次, 导致"上行是下行 12 倍"的误判):
        //   bytesDownCounter = 写 TUN = 隧道下行 (远端 → 应用), 在 writeToTun 累加;
        //   bytesUpCounter   = 读 TUN = 隧道上行 (应用 → 远端), 在 packetLoop 累加。
        private val bytesDownCounter =
            AtomicLong(0)
        private val bytesUpCounter =
            AtomicLong(0)
        private val packetsSentCounter =
            AtomicLong(0)
        private val packetsReceivedCounter =
            AtomicLong(0)

        // 数据面快照的上一窗口基线 (用于算速率)
        private var lastSnapshotUp = 0L
        private var lastSnapshotDown = 0L
        private var lastSnapshotAtMs = 0L

        /** TUN 写出口 (单写者)。null = 当前无出口 (未连接/正在重建)。 */
        @Volatile private var tunWriter: TunWriter? = null

        /** 因写队列满被丢弃的**控制包** (SYN-ACK/ACK/关闭包); 客户端会重传, 但连续增长说明 TUN 写跟不上。 */
        private val droppedTunControlPackets = AtomicLong(0)
        private val droppedTunControlBytes = AtomicLong(0)

        /** 一次 TUN 读取里没能解析成包的残留字节 (批量读取路径的监控点)。 */
        private val trailingBytesDropped = AtomicLong(0)

        /** TUN 接口为空时被整包跳过的计数 —— 隧道看似在线但流量全被吞, 必须进快照可见。 */
        private val droppedNoTun = AtomicLong(0)

        // 用于 SYSTEM 模式 DNS 绕过的 socket 保护函数。
        // @Volatile (I-2): 由 SshVpnService 在 connect 前注入, 而 DNS bypass 线程在 executor 上读它
        // —— 不加 @Volatile 时那条线程可能永远看不到注入值, 查询落回 VPN 回环 (静默 5s 超时)。
        @Volatile private var protectDatagramChannel: ((DatagramSocket) -> Boolean)? = null

        // F1: TCP 用户态直连的 protect (必须在 connect 前调用, 由 SshVpnService 注入)
        @Volatile private var protectTcpSocket: ((java.net.Socket) -> Boolean)? = null

        /**
         * 出口对账专用 scope (P0-1)。
         *
         * 必须**独立于本类的 CoroutineScope**: `disconnect()`/`forceReset()` 会
         * `coroutineContext.cancelChildren()`, 把 `init` 里的 collector 一起干掉 —— 那之后
         * "服务器被删除 → 运行中的出口回收" 这条对账在**本进程剩余生命周期内永久失效**,
         * 泄漏的端口 + 3 条 SSH 会话再也没人收 (且没有任何可见迹象)。
         * 它只观察出口表并调用幂等的 `stopExit`, 与连接会话无关, 因此不随会话取消。
         * SupervisorJob: 单次 collect 抛异常不会终止整个对账。
         *
         * 声明顺序: 必须在 `init` **之前** —— Kotlin 的初始化块按声明顺序执行, 反了会在
         * `reconcilerScope` 还是 null 时被 init 里的 launch 访问。
         */
        private val reconcilerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            // TCP bypass 策略实时读 excludedRoutes/transportMode (无需随配置变化重挂)
            packetProcessor.setTcpBypass(::shouldBypassTcp) { socket -> protectTcpSocket?.invoke(socket) ?: false }
            // 数据面 (TcpStateMachine/UdpRelay) 由 DI 独立提供、拿不到本实例,
            // 经静态 sink 写应用内诊断日志 (VpnController 是 @Singleton, 注册一次即可)
            setAppLogSink { message, level -> addLog(message, level) }
            // 出口对账: 服务器删除会由外键级联删掉 proxy_exits, 但运行中的隧道对象不会自己消失。
            // 不回收就是"端口 + 3 条 SSH 会话"跨会话泄漏, 而且新连接仍可能被派发到它。
            // P0-1: 跑在 reconcilerScope 上 —— 不能被 disconnect() 的 cancelChildren() 取消。
            reconcilerScope.launch {
                proxyExitRepository.allExitsFlow
                    // 注意: 这里用**全部**出口行 (含 disabled)。禁用出口由 onExitDisabled
                    // 等空闲后回收, 不能在这里直接 stopExit —— 那会把已有连接全部 RST,
                    // 违反"出口状态只影响新连接" (I-1)。
                    .map { list -> list.mapTo(HashSet()) { it.name } }
                    .distinctUntilChanged()
                    .collect { desired ->
                        delay(EXIT_RECONCILE_DEBOUNCE_MS)
                        if (!isRunning) return@collect
                        val running =
                            tunnelManager
                                .exitsSnapshot()
                                .filter { it.id != ExitId.DEFAULT }
                                .map { it.id }
                        val stale = staleExitIds(running, desired)
                        if (stale.isEmpty()) return@collect
                        stale.forEach { tunnelManager.stopExit(it) }
                        routingTableStore.refresh()
                        addLog("出口对账 · 已回收 ${stale.size} 个 (服务器/出口已删除)", LogLevel.INFO)
                    }
            }
        }

        /**
         * 编译广告过滤规则, 优先级从高到低:
         * 1) 基础规则取 [AdBlockManager] 缓存内的远程清单(已内含内置规则)优先, 未配置远程 URL /
         *    缓存过期(≥3 天未更新) / 首次启动时回退内置 assets/adblock.txt;
         * 2) 用户手写规则 (设置页可编辑) —— 仅用于查漏补缺(增/减), 叠加其上, 不整体替换;
         * 3) 统计生成规则 (`ad_block_rules_from_stats`, P1 建议→应用) —— **独立键**,
         *    这样"移出"永远是精确删行, 绝不会误删用户手写规则 (设计 §8.0 纪律 ①)。
         * 连接时与"应用/撤销"时调用; 任一来源读取失败都不影响其它来源, 仅降级。
         *
         * 挂在 [Dispatchers.Default] 上执行: 解析可能上千行 + 读 assets, 而调用点之一是
         * "应用建议"的 UI 路径 (`StatsListApplier`), 放主线程会卡顿。
         */
        private suspend fun loadAdBlockRules(): GfwListMatcher =
            withContext(Dispatchers.Default) {
                val localEdit = readRules { settingsDataStore.adBlockRules.first() }
                val fromStats = readRules { settingsDataStore.adBlockRulesFromStats.first() }
                // 基础规则: 优先用缓存内的远程清单(已内含内置), 否则回退内置 assets/adblock.txt。
                val base = remoteOrBuiltIn()
                val overlays = listOfNotNull(localEdit, fromStats).filter { it.isNotBlank() }
                GfwListMatcher.parse(if (overlays.isEmpty()) base else base + "\n" + overlays.joinToString("\n"))
            }

        /** 读一条规则来源; 异常/空白 → null (不影响其它来源)。 */
        private suspend fun readRules(reader: suspend () -> String): String? =
            try {
                reader().takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                // Flow.first() 是挂起点: 取消必须原样上抛, 不能被当成"读取失败"吞掉
                throw e
            } catch (e: Exception) {
                Log.w("VpnController", "读取广告规则失败: ${e.message}")
                null
            }

        /**
         * 按当前三源编译一份广告规则匹配器 (P1 UI 查询"某域名是否在名单里")。
         * 只读: 不动运行中的 [adBlocker] matcher, 也不看总开关 (名单成员 ≠ 是否正在拦截)。
         */
        suspend fun adBlockMatcherSnapshot(): GfwListMatcher = loadAdBlockRules()

        /**
         * 名单改变后重编译广告 matcher, 让规则**无需重连**即时生效 (设计 §8.2)。
         *
         * 未连接时只落库 (DataStore 已写) 并记 INFO —— 不是错误: 下次连接 [loadAdBlockRules] 自然带上。
         */
        suspend fun reloadAdBlockRules() {
            if (!isRunning) {
                addLog("广告名单已保存 · 未连接 — 下次连接生效", LogLevel.INFO)
                return
            }
            try {
                adBlocker.setMatcher(loadAdBlockRules())
                addLog("广告名单已重载 — 命中规则即时生效 (无需重连)", LogLevel.INFO)
            } catch (e: CancellationException) {
                // loadAdBlockRules 会在挂起点读取 DataStore: 取消不能被记成"重载失败"
                throw e
            } catch (e: Exception) {
                addLog("广告名单重载失败 — ${e.message}", LogLevel.WARNING)
            }
        }

        /** 基础规则源: 缓存内的远程清单(已内含内置规则)优先, 未配置/首次则回退内置清单。 */
        private suspend fun remoteOrBuiltIn(): String {
            val remote = runCatching { adBlockManager.currentRules() }.getOrNull().orEmpty()
            return if (remote.isNotBlank()) remote else readBuiltinAsset()
        }

        /** 读取编译期内置广告清单 assets/adblock.txt, 失败返回空串。 */
        private fun readBuiltinAsset(): String =
            try {
                context.assets.open("adblock.txt").use { it.readBytes().toString(Charsets.UTF_8) }
            } catch (e: Exception) {
                Log.w("VpnController", "load adblock.txt failed: ${e.message}")
                appLogThrottled(
                    "广告清单加载失败 — ${e.message} · 内置规则未生效",
                    level = LogLevel.WARNING,
                    throttleKey = "广告清单加载失败",
                )
                ""
            }

        fun setProtectTcpFunction(protectSocket: ((java.net.Socket) -> Boolean)?) {
            addLog(">>> [VpnController] setProtectTcpFunction 被调用", LogLevel.DEBUG)
            protectTcpSocket = protectSocket
        }

        // 只读暴露: 注入者 (ViewModel/Service) 只允许 collect/读 value, 状态真相只由本类更新
        private val _vpnState = MutableStateFlow<VpnState>(VpnState())
        val vpnState: StateFlow<VpnState> = _vpnState.asStateFlow()
        private val _connectionStats = MutableStateFlow<ConnectionStats>(ConnectionStats())
        val connectionStats: StateFlow<ConnectionStats> = _connectionStats.asStateFlow()

        // replay=500: 日志界面未打开时保留最近 500 条 (无订阅者时 replay 缓存是唯一副本);
        // 界面打开时订阅者先收到 replay 批量, 再持续接收增量。
        private val _logFlow =
            MutableSharedFlow<LogLine>(
                replay = 500,
                extraBufferCapacity = 10,
            )
        val logFlow: SharedFlow<LogLine> = _logFlow.asSharedFlow()

        private var currentServer: ServerConfig? = null

        @Volatile private var isRunning = false

        // I-2: packetLoop (读) 与 connect/updateDnsMode (写) 在不同线程, 不加 @Volatile 时
        // 数据包循环可能长期读到空的排除路由/旧的传输模式 → 该直连的被塞进隧道 (或反之)。
        @Volatile private var excludedRoutes: List<CidrRoute> = emptyList()

        /** 只经本字段读写 (I-2); 外部消费者一律走 [dnsInterceptor.setTransportMode]。 */
        @Volatile private var transportMode: DnsInterceptor.DnsTransport = DnsInterceptor.DnsTransport.REMOTE

        // 白名单模式 (dnsMode=2) 的启用应用; 空名单 → DNS 退化为本地直连解析 (见 dnsTransportFor)
        @Volatile private var whitelistPackages: List<String> = emptyList()

        // 用于 SYSTEM 模式 DNS 转发的线程池
        // R5: daemon 线程, 进程退出不被 DNS bypass 任务挂住
        private val executor = Executors.newCachedThreadPool { r -> Thread(r, "dns-bypass").apply { isDaemon = true } }

        fun setProtectFunction(protectDatagramChannel: ((DatagramSocket) -> Boolean)?) {
            addLog(">>> [VpnController] setProtectFunction 被调用", LogLevel.DEBUG)
            this.protectDatagramChannel = protectDatagramChannel
        }

        /**
         * 注入白名单模式的启用应用 (SshVpnService 在 establish 前 / 白名单增删重建时调用)。
         * 空名单 = 全部流量不走隧道, DNS 必须退化为本地直连解析 —— 否则假 IP 无路由会破坏直连。
         *
         * @param whitelistEnabled 是否处于白名单模式 (dnsMode==2)。非白名单模式下调用方**本来就传
         *   空列表** (它只代表"没有白名单"), 此时必须为 false —— 否则默认 REMOTE 模式每次连接都会
         *   打出「白名单为空 · 所有应用均直连 (DNS 退化为 SYSTEM)」这条**完全相反**的 WARNING,
         *   在"日志是唯一诊断面"的前提下等于主动误导排障。
         */
        fun setWhitelistPackages(
            packages: List<String>,
            whitelistEnabled: Boolean = false,
        ) {
            whitelistPackages = packages
            if (!whitelistEnabled) {
                // 中性表述: 非白名单模式下"空列表"只代表没有白名单, 流量其实**全部走隧道**,
                // 说成"所有应用均直连"是反的 (这条曾是 WARNING, 会直接把排障带偏)
                addLog("白名单未启用 · 全部应用流量走隧道", LogLevel.INFO)
                return
            }
            // 记录名单本身 (连接/重建/白名单变更时): 无需口述即可核对某应用是否走隧道
            if (packages.isEmpty()) {
                addLog(
                    "白名单为空 · 所有应用均直连 (DNS 退化为 SYSTEM 模式)",
                    LogLevel.WARNING,
                )
            } else {
                addLog(
                    "白名单生效 · ${packages.size} 个应用走隧道: ${packages.joinToString()}",
                    LogLevel.INFO,
                )
            }
        }

        fun addLog(
            message: String,
            level: LogLevel,
        ) {
            // 故障归因: **全仓唯一的落盘出口**, WARNING/ERROR 按静态前缀计数 (见 AppMetrics)。
            // 放这里而不是 appLogThrottled: 后者经 appLogSink 转调本函数, 两处都记会重复计数。
            AppMetrics.record(level, message)
            // 时间戳在写入侧生成: LogViewModel 打开界面时回放 replay 缓存不会把历史条目
            // 全部伪造成 "现在"; clear 也能按 cutoff 精确剔除存量
            _logFlow.tryEmit(
                LogLine(System.currentTimeMillis(), level, message),
            )
        }

        /** 清空日志 (replay 缓存 + 订阅方各自的列表由 LogViewModel 同步清理)。 */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        fun clearLogs() {
            _logFlow.resetReplayCache()
        }

        companion object {
            /** 附加出口启动错峰 (设计 §9.3): 避免多个 SSH 握手同时撞服务器 MaxStartups。 */
            private const val ADDITIONAL_EXIT_STAGGER_MS = 300L

            /** 出口表变化后的合并窗口: rename 是 delete+insert, 不合并会误停一次。 */
            private const val EXIT_RECONCILE_DEBOUNCE_MS = 200L

            /** 附加出口单次探测预算: 4 条并发, 最坏只把 15s 节拍拉长 3s。 */
            private const val EXIT_PROBE_TIMEOUT_MS = 3_000L
            private const val TAG = "VpnController"
            private const val IPPROTO_UDP = 17
            private const val DNS_PORT = 53
            private const val SOCKET_TIMEOUT_MS = 5000

            /** 禁用出口后等待连接排空的窗口 (空闲即回收 SSH 池 + 本地监听)。 */
            private const val EXIT_RECLAIM_TIMEOUT_MS = 120_000L
            private const val EXIT_RECLAIM_POLL_MS = 2_000L
            private const val CONNECTION_CLEANUP_INTERVAL_MS = 60000L
            private const val STALE_CONNECTION_TIMEOUT_MS = 300000L
            private const val STATS_FLUSH_INTERVAL_MS = 100L

            /** 30s = 300 × 100ms: 看门狗与用量刷盘的节拍。 */
            private const val WATCHDOG_TICKS = 300

            /** 自定义档连接下限 (低于它分类保底无法自洽)。 */
            private const val CUSTOM_MIN_CONNS = 32

            /** 自动优化使用的统计窗口 (天)。 */
            private const val AUTO_WINDOW_DAYS = 7

            /** 最小合法 IP 包长度 (IPv4 头 20 / IPv6 头 40); 小于此视为无法解析的残留字节。 */
            private const val MIN_IP_PACKET_BYTES = 20

            /** 数据面快照周期: 60s 一条, 让"隧道此刻是否还在搬数据"可见 (应用内日志唯一诊断面)。 */
            private const val DATA_SNAPSHOT_INTERVAL_MS = 60_000L

            // ---- 数据面静态诊断日志: TcpStateMachine/UdpRelay 由 DI 独立提供, 无本实例引用 ----
            private const val APP_LOG_THROTTLE_MS = 10_000L

            /** 节流表淘汰阈值: 取最大节流窗口 (SOCKS 失败/零回程等) 的 6 倍, 安全起见取 60s。 */
            private const val APP_LOG_THROTTLE_PRUNE_MS = 60_000L

            private var appLogSink: ((String, LogLevel) -> Unit)? = null

            /** 由 [init] 注册 (companion 无法引用实例 addLog, 只能走 sink)。 */
            private fun setAppLogSink(sink: (String, LogLevel) -> Unit) {
                appLogSink = sink
            }

            /**
             * 应用内日志 (用户无 adb, 这是唯一可见的诊断面)。
             * 默认 INFO —— **异常必须显式声明级别**, 否则正常的生命周期/观测日志会被刷成警告,
             * 真正的故障反而淹没在噪声里 (曾把"隧道通道就绪/连接结束"全标成 WARNING)。
             */
            fun appLog(
                message: String,
                level: LogLevel =
                    LogLevel.INFO,
            ) {
                appLogSink?.invoke(message, level)
            }

            // 同文案节流表: Play 下载失败会按秒级重试, 不节流会把应用内日志刷穿
            private val appLogThrottleMap = java.util.concurrent.ConcurrentHashMap<String, Long>()

            /**
             * 同 [appLog], 同文案节流窗口内只记一次 (高频故障/重试风暴会刷穿 replay 缓存)。
             *
             * @param throttleKey 节流表的键, 默认 = [message]。**文案里拼进了动态内容
             *   (域名/IP/异常信息/计数) 的失败类日志必须传静态前缀**: 默认键随每条动态内容变化,
             *   重试风暴 (Play 每秒重连、每条连接的异常文案都不同) 会同时造成两件事 ——
             *   节流形同虚设 (每条都放行), 以及节流表被不同键灌爆后触发整表 clear,
             *   把其它文案已建立的节流窗口一次性全部解除, 正好刷穿 replay=500 日志缓存。
             *   生命周期类 (每连接一条、需要看域名区分) 的 INFO 日志保持默认键即可。
             *   节流表只存 Long 时间戳, 键短而固定才安全; [message] 仍按原样输出 (含动态细节)。
             */
            fun appLogThrottled(
                message: String,
                windowMs: Long = APP_LOG_THROTTLE_MS,
                level: LogLevel =
                    LogLevel.INFO,
                throttleKey: String = message,
            ) {
                val now = System.currentTimeMillis()
                val last = appLogThrottleMap[throttleKey]
                if (last != null && now - last < windowMs) return
                // 溢出时**只淘汰过期条目**, 不能整表 clear: 那会一次性解除所有节流窗口,
                // 让积压的高频文案同时放行, 正好刷穿 replay=500 缓存
                if (appLogThrottleMap.size > 512) {
                    appLogThrottleMap.entries.removeIf { now - it.value > APP_LOG_THROTTLE_PRUNE_MS }
                }
                if (appLogThrottleMap.size > 2048) appLogThrottleMap.clear()
                appLogThrottleMap[throttleKey] = now
                appLog(message, level)
            }

            /**
             * 纯策略函数 (可单测): 排除路由命中 → 直连; DOMAIN_SPLIT 非假 IP → 直连。
             * UDP 不走此判定 (UDP 已降级, 非 53 丢弃计数)。
             */
            internal fun computeShouldBypassTcp(
                dstIp: InetAddress,
                excludedRoutes: List<CidrRoute>,
                transportMode: DnsInterceptor.DnsTransport,
            ): Boolean {
                if (excludedRoutes.any { CidrRoute.matches(dstIp, it) }) return true
                return transportMode == DnsInterceptor.DnsTransport.DOMAIN_SPLIT && !isFakeIp(dstIp)
            }

            /**
             * 判定 IP 是否为 DnsInterceptor 分配的假 IP (198.18.0.0/15, fd00::/8)。
             */
            internal fun isFakeIp(ip: InetAddress): Boolean = VpnNetwork.isFakeIp(ip)

            /** 最近一次网络切换的时间戳 (0 = 本进程还没切换过)。 */
            @Volatile private var sessionMultiExitEnabled = false

            @Volatile private var networkSwitchAtMs: Long = 0

            /** onTrimMemory 请求的缓存裁剪 (主线程只置位, 巡检线程执行)。 */
            @Volatile private var trimRequested = false

            /**
             * 网络切换窗口 (诊断分级用): 切换后 20s 内, "SSH 会话未连接" 这类必然现象降 INFO,
             * 不计入 `故障归因`; 窗口结束仍连不上才恢复 WARNING。自过期, 不依赖调用方清标志。
             */
            fun noteNetworkSwitch() {
                networkSwitchAtMs = System.currentTimeMillis()
            }

            private const val NETWORK_SWITCH_WINDOW_MS = 20_000L

            fun isNetworkSwitchWindow(): Boolean = networkSwitchWindowRemainingMs() > 0

            /**
             * 切换窗口剩余毫秒数 (0 = 不在窗口内)。供"窗口内先别探测, 等窗口结束立刻补一次"
             * 使用: 直接 return 会让下一次探测再等满一个 15s 周期, 首次真实探测被推到
             * 切网后 30s, UI 一直停在"网络验证中"(OCR 2026-12-09)。
             */
            fun networkSwitchWindowRemainingMs(windowMs: Long = NETWORK_SWITCH_WINDOW_MS): Long {
                val at = networkSwitchAtMs
                if (at <= 0) return 0
                return (at + windowMs - System.currentTimeMillis()).coerceAtLeast(0)
            }

            /** 假 IP 的字符串形式 (是假 IP 才返回, 否则 null); 供引用计数表做 key。 */
            internal fun fakeIpOrNull(ip: InetAddress): String? = ip.hostAddress?.takeIf { isFakeIp(ip) }
        }

        /**
         * 启动 VPN 连接
         * 正确顺序: 隧道连接 → DNS 设置 → 数据包处理
         */
        @Suppress("LongMethod", "ThrowsCount") // 会话装配单链路; 每条失败分支都必须原样抛出给服务层归因
        suspend fun connect(
            server: ServerConfig,
            password: String? = null,
        ): Result<Unit> {
            if (isRunning) {
                addLog("VPN 已在运行中", LogLevel.WARNING)
                return Result.failure(IllegalStateException("VPN already running"))
            }

            currentServer = server
            isRunning = true
            // 新一轮连接: 分阶段计数与评估窗口清零, 避免上一会话的增量污染本轮归因
            StageCounters.reset()
            stageEvaluator.reset()
            // I-6: TUN 丢弃计数是**进程级** AtomicLong, 不清零会让新会话的快照带着上一会话的
            // 累计值 (无 adb 现场判读"刚连上就丢了 5MB"会被严重带偏)。清零发生在会话开始,
            // 而快照取样在 disconnect 之前 (R8), 两者无交叉。
            droppedTunControlPackets.set(0)
            droppedTunControlBytes.set(0)
            trailingBytesDropped.set(0)
            droppedNoTun.set(0)
            // 故障归因按会话清零: "本会话 N 类 M 次" 必须名副其实
            AppMetrics.resetSession()
            // 进程级只读计数/滞回状态: 不清零会让上一会话的 TUN 死流计数/内存收紧状态
            // 带进新会话 (第一包失败就判死 / 92% 内存看门狗被静默跳过)
            consecutiveReadFailures = 0
            watchdogTightened = false
            // 新一轮连接: 清掉上一次的健康归因/出口 IP/流程阶段, 重新从"未验证"开始
            updateState {
                it.copy(
                    status = VpnState.VpnStatus.Connecting,
                    server = server,
                    verified = false,
                    failedStep = null,
                    exitIp = null,
                    connectStage = null,
                )
            }

            return try {
                // 0. 载入资源档位 (P0) 并按档位建立全出口共享连接预算。
                //    档位参数在**连接时**一次性下发: 连接级参数只对新连接生效, 全局上限立即生效。
                applyResourceProfile()
                connectionBudgetHolder.startSession(resource.limits.limits.maxConnections)
                // 自动优化要读 Room/写 DataStore, **不能**挡在建连之前 (会拖慢建连/重连);
                // 它只影响新连接, 放在会话启动后异步跑即可。
                launch {
                    try {
                        autoOptimize()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
                // DNS 会话边界: 清空在途查询/缓存/待投递应答 (跨会话投递会污染新 TUN)
                dnsInterceptor.resetSessionState()
                // 域名统计是**会话级**: 新会话从零开始; 断开后数据保留供页面/导出查看
                // (下次连接才清, 不是断开就清)
                domainStats.clear()

                // 1. 启动隧道插件 (内含 SSH TCP+握手, 连接流程中最慢阶段)
                val tunnelConfig = TunnelConfig.forSocks5(server, password)
                updateState { it.copy(connectStage = ConnectStage.TUNNEL) }
                addLog("正在连接隧道 (socks5)...", LogLevel.INFO)
                val tunnelResult =
                    tunnelManager.startExit(
                        id = ExitId.DEFAULT,
                        protocolId = "socks5",
                        label = "",
                        serverHost = server.host,
                        config = tunnelConfig,
                    )
                if (tunnelResult.isFailure) {
                    val errorMsg = tunnelResult.exceptionOrNull()?.message ?: "Tunnel connection failed"
                    addLog("隧道连接失败: $errorMsg", LogLevel.ERROR)
                    throw Exception(errorMsg)
                }
                addLog("隧道连接成功: socks5", LogLevel.SUCCESS)

                // 多出口: 会话开始解析规则快照 (关闭时 snapshot = DISABLED, 连规则文本都不解析),
                // 再按快照启动附加出口。启动失败只降级该出口 (规则在匹配时跳过), 绝不阻断主出口。
                appIdentity.clear()
                val routing = routingTableStore.refresh()
                // D-5 (2026-11-25 决策): 只判规则文本, 不看出口可用性。出口没起来时也要提升成假 IP
                // 把连接拉进隧道, 由 TCP 阶段的 selectExit 回退主出口; 否则真实 IP 不进 TUN, 规则静默失效。
                // 会话级开关: 中途打开多出口时不改变 DNS 提升 (附加出口要等下次连接才启动,
                // 否则规则命中的域名被拉进 TUN 却找不到出口 → failover=off 时直接 RST)
                sessionMultiExitEnabled = routing.enabled
                val promotesDomain: (String) -> Boolean = { domain ->
                    DomainExitPromotion.shouldPromoteInSession(
                        sessionMultiExitEnabled = sessionMultiExitEnabled,
                        snapshot = routingTableStore.current(),
                        domain = domain,
                    )
                }
                dnsInterceptor.setExitDomainRulePredicate(promotesDomain)
                if (routing.enabled) startAdditionalExits(routing)

                // 3. 设置 DNS 拦截器
                updateState { it.copy(connectStage = ConnectStage.DNS) }
                packetProcessor.setDnsInterceptor(dnsInterceptor)
                // S5: IPv6 开关联动 — TUN 侧丢弃 v6 包 + DNS AAAA 回空应答
                packetProcessor.setEnableIPv6(server.enableIPv6)
                packetProcessor.setMtu(server.mtu)
                dnsInterceptor.setEnableIPv6(server.enableIPv6)
                val dnsModeValue = settingsDataStore.dnsMode.first()
                this.transportMode = dnsTransportFor(dnsModeValue, whitelistPackages)
                dnsInterceptor.setTransportMode(this.transportMode)
                if (dnsModeValue == DNS_MODE_WHITELIST && whitelistPackages.isEmpty()) {
                    addLog(
                        "白名单为空: 全部流量不走隧道, DNS 按本地直连解析 (避免假 IP 无路由)",
                        LogLevel.INFO,
                    )
                }
                dnsInterceptor.setDomainListManager(domainListManager)

                // 广告过滤: 连接时配置, 对所有 DNS 传输模式统一生效 (命中即回 0.0.0.0,
                //   不解析 / 不进缓存 / 不消耗隧道或系统 DNS); 规则 = 内置清单 + 用户自定义域名
                val adEnabled = settingsDataStore.adBlockEnabled.first()
                // 必须先接线再设开关: DnsInterceptor.adBlocker 不注入就是死代码
                // (isBlocked 恒 null 放行, 开关/规则全是摆设), 与本控制器持有同一 @Singleton 实例
                dnsInterceptor.setAdBlocker(adBlocker)
                dnsInterceptor.setEnabledAdBlock(adEnabled)
                if (adEnabled) {
                    launch {
                        try {
                            adBlocker.setMatcher(loadAdBlockRules())
                            addLog("广告过滤规则已加载", LogLevel.INFO)
                        } catch (e: CancellationException) {
                            // 会话被取消/重建时 loadAdBlockRules 会抛出取消, 不能降级成"加载失败"
                            throw e
                        } catch (e: Exception) {
                            addLog(
                                "广告规则加载失败, 将仅使用可用清单: ${e.message}",
                                LogLevel.WARNING,
                            )
                        }
                    }
                }

                // 传递系统 DNS 服务器到 DnsInterceptor (SYSTEM/DOMAIN_SPLIT 模式需要)
                val systemDns = getSystemDnsServers()
                dnsInterceptor.setSystemDnsServers(systemDns)

                // 设置 socket 保护函数: SYSTEM/DOMAIN_SPLIT 用于 DNS 绕过 VPN 直查;
                // REMOTE/WHITELIST 用于非 A/AAAA 查询 (MX/TXT/PTR) 走系统 DNS 直查, 避免被吞
                dnsInterceptor.setProtectFunction { socket ->
                    protectDatagramChannel?.invoke(socket) ?: false
                }

                // 域名分流模式: 启动时检查并后台刷新域名列表 (24h 间隔)
                if (transportMode == DnsInterceptor.DnsTransport.DOMAIN_SPLIT) {
                    launch {
                        val needRefresh = domainListManager.shouldRefresh()
                        addLog(
                            "域名列表刷新检查: ${if (needRefresh) "需要" else "无需"}",
                            LogLevel.DEBUG,
                        )
                        if (needRefresh) {
                            addLog("正在更新域名列表...", LogLevel.INFO)
                            domainListManager.update()
                        }
                    }
                }

                addLog("DNS 拦截器已配置 (模式: $transportMode)", LogLevel.INFO)

                // 4. 解析排除路由 (CIDR)
                updateState { it.copy(connectStage = ConnectStage.ROUTES) }
                excludedRoutes = baseExcludedRoutes()

                // SYSTEM 模式: DNS 服务器必须走 protected socket, 不能被本 VPN 路由吞掉
                addSystemDnsBypassRoutes(systemDns)

                if (excludedRoutes.isNotEmpty()) {
                    addLog("排除路由: ${excludedRoutes.size} 条规则", LogLevel.INFO)
                }

                // 5. 建 TUN 写出口 (单写者队列) 并接上 PacketProcessor
                startTunWriter()
                addLog("TUN 写回通道已就绪", LogLevel.DEBUG)

                // 6. 启动连接清理定时任务
                launch { connectionCleanupLoop() }
                addLog("连接清理任务已启动", LogLevel.DEBUG)

                // 6.1 启动独立 DNS 响应投递协程 (修复 DNS 死锁)
                launch { dnsResponseDeliveryLoop() }
                addLog("DNS 响应投递协程已启动", LogLevel.DEBUG)

                // 6.2 启动统计节流发布协程
                launch { statsFlushLoop() }
                addLog("统计发布协程已启动", LogLevel.DEBUG)
                // 冷启动阶段 (Application/首个 Activity) 的违规在这里落一行
                logStrictModeViolations("connect")

                updateState {
                    it.copy(
                        status = VpnState.VpnStatus.Connected,
                        stats = it.stats.copy(startTime = java.util.Date()),
                    )
                }

                addLog("VPN 连接已建立，开始处理数据包", LogLevel.SUCCESS)

                // 7. 启动数据包处理循环
                // 代际必须在 launch 之外同步递增: rebuildTunInterface 会同步 ++, 若这里在
                // 协程体内才求值, 新旧两个 loop 可能拿到同一代际而并发读同一个 readBuffer。
                packetLoopJob?.cancel()
                val generation = ++tunGeneration
                packetLoopJob = launch { packetLoop(generation) }

                Result.success(Unit)
            } catch (e: CancellationException) {
                // I-5: 取消 ≠ 连接失败。必须走完整清理并原样上抛 —— 折进下面的 catch (Exception)
                // 会被记成 ERROR「连接失败」并吞掉取消语义 (调用方以为会话仍在建)。
                // NonCancellable: 清理链本身不能再被同一个取消打断 (stopAll 是 suspend)。
                withContext(NonCancellable) { disconnect() }
                throw e
            } catch (e: Exception) {
                addLog("连接失败: ${e.message}", LogLevel.ERROR)
                disconnect()
                Result.failure(e)
            }
        }

        /**
         * 启动快照里的附加出口 (设计 §8.4 / §9.1)。
         *
         * 两条纪律:
         * - **本地 SOCKS 端口用 0 (ephemeral)**: 每个出口一个 `Socks5ProxyServer`, 都绑配置里的
         *   `socksPort` (默认 1080) 会互相冲突, 第二个出口必然 bind 失败;
         * - 单出口失败只记 WARNING 并继续: 该出口的路由在匹配时因插件不存在被跳过 (回主出口),
         *   不能让一个坏出口把整个会话拖死。
         */
        private fun startAdditionalExits(snapshot: RoutingSnapshot) {
            if (snapshot.exits.isEmpty()) return
            // 设计 §5.4 / I-13: **不阻塞 connect() 返回**。每个出口都是一次完整 SSH 建池 (可达数秒),
            // awaitAll 会让 UI 一直停在 Connecting —— 用户看到的就是"点连接没反应"。
            // 300ms 错峰: N 个出口同时 handshake 容易撞 sshd 的 MaxStartups (默认 10:30:100),
            // 随机 reset 表现为"某个出口莫名其妙启动失败"。
            snapshot.exits.forEachIndexed { index, exit ->
                launch {
                    delay(ADDITIONAL_EXIT_STAGGER_MS * (index + 1))
                    // 错峰窗口内可能已断开, 或用户在 UI 上禁用了该出口 —— 别再把它拉起来
                    if (!isRunning) return@launch
                    if (routingTableStore.current().exits.none { it.name == exit.name }) return@launch
                    // 单出口异常不能取消兄弟任务 (SupervisorJob 下各自独立), 更不能冒泡到 connect()
                    try {
                        startAdditionalExit(exit)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        addLog("出口 ${exit.name} 启动异常 · ${e.message}", LogLevel.WARNING)
                    }
                }
            }
        }

        private suspend fun startAdditionalExit(exit: ProxyExit) {
            val server =
                try {
                    serverRepository.getServerById(exit.serverId)
                } catch (e: CancellationException) {
                    // Room 挂起查询: 会话取消不能被当成"读取服务器失败"而继续建出口
                    throw e
                } catch (e: Exception) {
                    addLog("出口 ${exit.name} 跳过 · 读取服务器失败 (${e.message})", LogLevel.WARNING)
                    null
                }
            if (server == null) {
                addLog("出口 ${exit.name} 跳过 · 服务器不存在 (id=${exit.serverId})", LogLevel.WARNING)
                return
            }
            // 本地 SOCKS 端口必须 ephemeral: 每个出口一个监听, 都绑配置里的 socksPort 会互相冲突
            val config = TunnelConfig.forSocks5(server).copy(socksPort = 0)
            val startedAt = System.currentTimeMillis()
            val result =
                tunnelManager.startExit(
                    id = exit.name,
                    protocolId = "socks5",
                    label = exit.name,
                    serverHost = server.host,
                    config = config,
                )
            if (result.isFailure) {
                addLog(
                    "出口 ${exit.name} 启动失败 · ${result.exceptionOrNull()?.message}",
                    LogLevel.WARNING,
                )
            } else {
                addLog(
                    "出口 ${exit.name} 已就绪 (${server.host}) · 建连耗时 ${System.currentTimeMillis() - startedAt}ms",
                    LogLevel.INFO,
                )
            }
        }

        /**
         * 会话中途**禁用**某个附加出口 (UI 开关)。
         *
         * 两条纪律:
         * - 已经建立的连接不受影响 (设计 I-1: 出口状态只影响新连接), 所以**有活跃连接时不能立刻
         *   `stopExit`** —— 那会把正在下载的连接全部 RST;
         * - 空闲后回收资源 (SSH 会话池 3 条 + 本地监听), 否则"禁用"只是把规则停掉而资源一直占着。
         *
         * 最多等 [EXIT_RECLAIM_TIMEOUT_MS]: 超时只记 INFO 留给下次断开, 不在会话中途强杀。
         */
        fun onExitDisabled(exitId: String) {
            if (!isRunning) return
            launch {
                val deadline = System.currentTimeMillis() + EXIT_RECLAIM_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    val exit = tunnelManager.exit(exitId) ?: return@launch
                    // 等待窗口内用户又启用了它 → 立刻放弃回收 (否则"启用"2s 后又被停掉,
                    // 而且本会话不会再拉起, 用户看到的是"开关自己弹回去了")
                    if (routingTableStore.current().exits.any { it.name == exitId }) {
                        addLog("出口 $exitId 已重新启用 · 取消回收", LogLevel.INFO)
                        return@launch
                    }
                    if (exit.plugin.activeConnections == 0) {
                        tunnelManager.stopExit(exitId)
                        addLog("出口 $exitId 已停止 (规则在下次连接生效)", LogLevel.INFO)
                        return@launch
                    }
                    delay(EXIT_RECLAIM_POLL_MS)
                }
                addLog("出口 $exitId 仍有活跃连接 · 保留到断开 (规则已停止派发)", LogLevel.INFO)
            }
        }

        /**
         * 断开 VPN 连接。
         *
         * @param forReconnect true = 网络切换/池失败触发的重建: 不把状态打成 Disconnected,
         *   不打印"完全断开"与故障归因汇总 —— 否则 UI 会闪一下"已断开", 归因里也会把
         *   一次正常切换的池死亡算成故障。
         */
        suspend fun disconnect(forReconnect: Boolean = false) {
            // F12-j: 释放对 VpnService 的 lambda 引用 (早退路径也必须清)
            setProtectFunction(null)
            setProtectTcpFunction(null)
            dnsInterceptor.setProtectFunction(null)
            // 建连早期失败走不到下面完整清理段: 先补一次汇总 (幂等, 重复调用不会重复打)。
            // 重建路径不打: 一次正常网络切换的池死亡不是"故障", 打出来只会误导归因。
            if (!forReconnect) {
                AppMetrics.summaryOnce().takeIf { it.isNotEmpty() }?.let { addLog(it, LogLevel.INFO) }
            }
            if (!isRunning) return

            addLog(if (forReconnect) "正在切换网络 (重建连接)…" else "正在断开 VPN 连接...", LogLevel.INFO)
            isRunning = false
            // 重建路径发 Connecting 而不是 Disconnecting: 否则状态卡/通知会在整段重建窗口显示"断开中"
            updateState {
                it.copy(
                    status =
                        if (forReconnect) VpnState.VpnStatus.Connecting else VpnState.VpnStatus.Disconnecting,
                )
            }

            // 取消所有子协程
            coroutineContext.cancelChildren()
            packetLoopJob?.cancel()
            packetLoopJob = null
            addLog("已取消所有子任务", LogLevel.DEBUG)

            // 核心清理段与 forceReset() 共用同一份有序步骤 (见 SessionTeardown):
            // 快照取样 → DNS 会话作废 → 清 TCP 表 → 用量落盘 → 停隧道 → 清预算/路由 → 关流 → 再落盘。
            runSessionTeardown()
            logStrictModeViolations("disconnect")
            sessionMultiExitEnabled = false
            // 清理状态
            vpnInterface = null
            inputStream = null
            outputStream = null
            currentServer = null

            if (forReconnect) {
                // 重建路径: 状态交由 autoReconnect 直接置 Connecting, 这里不落 Disconnected
                addLog("旧会话已清理, 准备重连", LogLevel.INFO)
            } else {
                updateState {
                    it.copy(
                        status = VpnState.VpnStatus.Disconnected,
                        server = null,
                    )
                }
                // 会话结束前打一次最终归因: 导出的日志末尾就能看到"这次会话哪类故障占主导",
                // 不用在几百行里数 (无 adb 现场的唯一判据)
                AppMetrics.summaryOnce().takeIf { it.isNotEmpty() }?.let { addLog(it, LogLevel.INFO) }
                addLog("VPN 连接已完全断开", LogLevel.INFO)
            }
        }

        /**
         * 会话清理核心段 —— `disconnect()` 与 `forceReset()` 共用。
         *
         * 顺序与"单步失败不跳过后续步骤"的语义收敛在 [SessionTeardown]; 这里只负责把各步骤
         * 接到真实协作者上。任何一步失败都只记日志, 不能让断开链卡在中途 (否则后续的
         * `stopAll` / 关流 / 状态复位全部跳过, 从"断开慢"变成"断不开")。
         */
        private suspend fun runSessionTeardown() {
            SessionTeardown(
                emitSnapshot = { emitDataPlaneSnapshot(force = true) },
                resetDnsSession = { dnsInterceptor.resetSessionState() },
                resetTcpState = { packetProcessor.resetTcpState() },
                flushUsage = { withContext(NonCancellable) { resource.usage.flush() } },
                stopTunnels = {
                    addLog("正在断开隧道连接...", LogLevel.INFO)
                    tunnelManager.stopAll()
                    addLog("隧道连接已断开", LogLevel.INFO)
                },
                clearBudgetAndRouting = {
                    connectionBudgetHolder.clearSession()
                    routingTableStore.reset()
                },
                closeStreams = {
                    closeAllStreamsSafely()
                    addLog("TUN 数据流已关闭", LogLevel.DEBUG)
                },
                onStepError = { step, e ->
                    if (step == SessionTeardown.STEP_STOP_TUNNELS) {
                        addLog("隧道断开错误: ${e.message}", LogLevel.ERROR)
                    } else {
                        Log.w("VpnController", "会话清理步骤失败 · $step — ${e.message}")
                    }
                },
            ).run()
        }

        /** 三个 close 各自兜底: 第一个抛异常不能跳过后面两个。 */
        private fun closeAllStreamsSafely() {
            try {
                inputStream?.close()
            } catch (_: Exception) {
            }
            try {
                closeTunWriter()
            } catch (_: Exception) {
            }
            try {
                outputStream?.close()
            } catch (_: Exception) {
            }
        }

        /** 当前服务器配置的基础排除路由 (IP 字面量 CIDR, 无法解析的条目跳过)。 */
        private fun baseExcludedRoutes() = currentServer?.excludedRoutes?.mapNotNull(CidrRoute::parse) ?: emptyList()

        /** DNS 服务器 IP → 单主机排除路由 (/32 或 /128); 解析失败上报并返回 null。 */
        private fun dnsHostRouteOrNull(dnsIp: String): CidrRoute? =
            try {
                val addr = InetAddress.getByName(dnsIp)
                CidrRoute(addr, if (addr is Inet6Address) 128 else 32)
            } catch (e: Exception) {
                appLogThrottled(
                    "排除路由 DNS 解析失败 · $dnsIp — ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "排除路由 DNS 解析失败",
                )
                null
            }

        /** SYSTEM 模式下把 DNS 服务器加入绕过列表; connect 与 updateDnsMode 共用同一份逻辑。 */
        private fun addSystemDnsBypassRoutes(dnsServers: List<String>) {
            if (transportMode != DnsInterceptor.DnsTransport.SYSTEM) return
            if (dnsServers.isNotEmpty()) {
                for (dnsIp in dnsServers) dnsHostRouteOrNull(dnsIp)?.let { excludedRoutes += it }
                addLog(
                    "SYSTEM 模式: 绕过 VPN 的 DNS 服务器: ${dnsServers.joinToString(", ")}",
                    LogLevel.INFO,
                )
            } else {
                addLog("SYSTEM 模式: 未获取到系统 DNS，使用默认 8.8.8.8", LogLevel.WARNING)
                for (dnsIp in listOf("8.8.8.8", "1.1.1.1", "114.114.114.114")) {
                    dnsHostRouteOrNull(dnsIp)?.let { excludedRoutes += it }
                }
            }
        }

        /**
         * 实时更新 DNS 传输模式
         */
        suspend fun updateDnsMode() {
            if (!isRunning) return
            val dnsModeValue = settingsDataStore.dnsMode.first()
            this.transportMode = dnsTransportFor(dnsModeValue, whitelistPackages)
            dnsInterceptor.setTransportMode(this.transportMode)
            dnsInterceptor.setDomainListManager(domainListManager)

            // SYSTEM/DOMAIN_SPLIT 模式: 设置/更新 socket 保护函数，用于 DNS 查询绕过 VPN
            if (this.transportMode == DnsInterceptor.DnsTransport.SYSTEM ||
                this.transportMode == DnsInterceptor.DnsTransport.DOMAIN_SPLIT
            ) {
                addLog(
                    ">>> [VpnController] updateDnsMode: 设置 DNS Interceptor 保护函数 ($transportMode)",
                    LogLevel.DEBUG,
                )
                dnsInterceptor.setProtectFunction { socket ->
                    if (IS_DEBUG) {
                        addLog(
                            ">>> [VpnController] 保护函数被调用: socket=$socket",
                            LogLevel.DEBUG,
                        )
                    }
                    val result = protectDatagramChannel?.invoke(socket) ?: false
                    if (IS_DEBUG) {
                        addLog(
                            ">>> [VpnController] 保护函数返回: $result",
                            LogLevel.DEBUG,
                        )
                    }
                    result
                }
            }

            excludedRoutes = baseExcludedRoutes()
            // 切回 SYSTEM 时必须重新加上 DNS 服务器 /32(/128) 排除路由, 否则 protected socket
            // 的 DNS 查询会被本 VPN 路由接走 → SYSTEM 模式直到重连才能解析
            addSystemDnsBypassRoutes(getSystemDnsServers())
            addLog(
                "DNS 模式已切换: $transportMode, 排除路由: ${excludedRoutes.size} 条",
                LogLevel.INFO,
            )
        }

        /**
         * 强制重置状态 (超时后调用)
         *
         * 必须与 [disconnect] 的清理段保持一致 —— 少了任意一项就会跨会话泄漏:
         * ① `clearPendingResponses()` 不做, 未排空的 DNS 应答会在下一次 connect 重开的
         *    dnsResponseDeliveryLoop 里被投给**新会话**的 TUN;
         * ② `resetTcpState()` 不做, 旧连接表原样留到新会话 (新 SYN 虽会关旧重建,
         *    但关闭包/黑洞统计会算在新会话头上);
         * ③ `tunnelManager.stopAll()` 不做, SSH 会话池与本地 SOCKS 监听 socket 泄漏 ——
         *    本函数先置 `isRunning=false`, 之后 Service onDestroy 里的 `disconnect()` 会在
         *    开头提前 return, 永远轮不到它清理隧道;
         * ④ TUN 流不关, fd 泄漏 (与 ③ 同因, disconnect 的关闭段也被跳过)。
         * 调用点: 断开卡在 Disconnecting 超 3s 后 MainViewModel 直接 stopService + forceReset。
         */
        suspend fun forceReset() {
            // F12-j: 释放对 VpnService 的 lambda 引用
            setProtectFunction(null)
            setProtectTcpFunction(null)
            dnsInterceptor.setProtectFunction(null)
            isRunning = false
            try {
                coroutineContext.cancelChildren()
            } catch (_: Exception) {
            }
            packetLoopJob?.cancel()
            packetLoopJob = null

            // 最终归因先打 (与 disconnect 的 !forReconnect 分支对齐); 核心清理段与 disconnect 共用,
            // 顺序/单步失败语义见 SessionTeardown —— 这里曾漏掉用量落盘, 导致强制断开后本会话
            // 的用量统计丢失 (两条路径各维护一份清理段的典型漂移)。
            AppMetrics.summaryOnce().takeIf { it.isNotEmpty() }?.let { addLog(it, LogLevel.INFO) }
            runSessionTeardown()
            logStrictModeViolations("forceReset")
            sessionMultiExitEnabled = false

            vpnInterface = null
            inputStream = null
            outputStream = null
            currentServer = null
            updateState {
                it.copy(
                    status = VpnState.VpnStatus.Disconnected,
                    server = null,
                )
            }
        }

        /**
         * 设置 VPN 接口 (由 VpnService 调用)
         */
        fun setVpnInterface(fd: FileDescriptor) {
            vpnInterface = fd
            inputStream = FileInputStream(fd)
            outputStream = FileOutputStream(fd)
        }

        /**
         * 重建 TUN 接口 (白名单/模式热更新时由 VpnService 调用)
         * 关闭旧 TUN 流, 替换为新的 fd, 并重启数据包循环。SSH 隧道不受影响。
         */
        fun rebuildTunInterface(fd: FileDescriptor) {
            if (!isRunning) {
                // 未运行时不换流, 关闭传入 fd 防止泄漏
                try {
                    java.io.FileInputStream(fd).close()
                } catch (_: Exception) {
                }
                return
            }
            val generation = ++tunGeneration
            try {
                inputStream?.close()
            } catch (_: Exception) {
            }
            try {
                closeTunWriter()
            } catch (_: Exception) {
            }
            try {
                outputStream?.close()
            } catch (_: Exception) {
            }
            vpnInterface = fd
            inputStream = FileInputStream(fd)
            outputStream = FileOutputStream(fd)
            startTunWriter()
            packetLoopJob?.cancel()
            packetLoopJob = launch { packetLoop(generation) }
            addLog("TUN 接口已重建", LogLevel.INFO)
        }

        /**
         * 数据包处理主循环
         * @param generation 接口代次, 用于检测接口重建后旧循环退出
         */
        private fun packetLoop(generation: Long) {
            Log.d("VpnController", "packetLoop started gen=$generation")
            while (isRunning && inputStream != null && generation == tunGeneration) {
                try {
                    // T-A05: 帧边界。下面的 read 会整块覆盖 readBuffer, 惰性地址必须在本次迭代内读完
                    // (越帧读取会被 IpPacketParser.staleAddressReads 计数, 见 ParsedPacket 的类 KDoc)。
                    IpPacketParser.newFrame()
                    val bytesRead = inputStream!!.read(readBuffer.array())
                    // EOF 不忙循环: 转异常走 catch 的连续失败计数 + backoff
                    if (bytesRead < 0) throw IOException("TUN read EOF")
                    // 空读不 continue — detekt LoopWithTooManyJumpStatements: loop 内只留 catch 的 break
                    if (bytesRead > 0) {
                        consecutiveReadFailures = 0
                        bytesUpCounter.addAndGet(bytesRead.toLong())

                        readBuffer.limit(bytesRead)
                        readBuffer.position(0)

                        // 一次 TUN read 常常包含**多个粘连的 IP 包** (内核批量投递)。
                        // 旧实现只处理第一个就 clear, 其余全部静默丢弃 —— 客户端因此不断重传,
                        // 现场表现为"上行 5.6MB 而隧道只收到 166KB, 各丢弃计数全为 0"。
                        // 按**实际解析出的包数**计: 原来是"每次 read 计 1 个", 定界失败时会虚高。
                        val received = drainPackets(readBuffer)
                        if (received > 0) packetsReceivedCounter.addAndGet(received.toLong())

                        readBuffer.clear()
                    }
                } catch (e: java.io.InterruptedIOException) {
                    // 接口重建/断开时我们会主动关 fd 并 cancel 循环, 阻塞 read 抛
                    // InterruptedIOException("read interrupted") —— 这是预期收尾, 不是 TUN 故障。
                    // 旧实现计一次 WARNING, 于是**每次网络切换**都会在日志里留下一条假的
                    // "TUN 读取失败 · InterruptedIOException", 把真正的 TUN 故障淹掉。
                    if (generation != tunGeneration || !isRunning) {
                        Log.d("VpnController", "packetLoop interrupted by teardown (gen=$generation)")
                        return
                    }
                    // 非收尾的中断仍按普通失败处理 (计数/上报/退避口径必须与下面完全一致)
                    if (handlePacketLoopFailure(e)) return
                } catch (e: Exception) {
                    // 连续失败已达阈值 → 直接退出循环 (用 return 而不是 break:
                    // detekt LoopWithTooManyJumpStatements 只允许一个跳出点)
                    if (handlePacketLoopFailure(e)) return
                }
            }
            Log.d("VpnController", "packetLoop ended")
        }

        /**
         * packetLoop 单次读取失败的**唯一**收尾口径 (两个 catch 共用, 避免复制后漂移)。
         *
         * 旧实现把这段内联在 catch (Exception) 里, 新增 InterruptedIOException 分支时只复制了
         * 前半段 → 那条分支永远不会因连续失败升级成 Failed, 也没有 100ms 退避 (OCR 2026-12-09)。
         *
         * @return true = 连续失败已达阈值, 调用方必须 `break` 退出循环
         */
        private fun handlePacketLoopFailure(e: Exception): Boolean {
            if (!isRunning) return false
            consecutiveReadFailures++
            Log.e("VpnController", "packetLoop error ($consecutiveReadFailures): ${e.message}")
            // 计数不进文案: appLogThrottled 以整条 message 为节流 key,
            // "#$N" 每次唯一会让节流彻底失效 (>=20 那条 ERROR 才带计数)
            appLogThrottled(
                "TUN 读取失败 · ${e::class.simpleName}: ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "TUN 读取失败",
            )
            if (consecutiveReadFailures >= 20) {
                // F12-i 兜底: 连续失败说明 TUN 已死 (如断开竞态), 停止忙循环并上报 Failed,
                // 由 SshVpnService 观察到后执行完整清理 (保留 lastServerId 供重连)。
                // 不在此置 isRunning=false — 否则 disconnect 的资源清理链在
                // isVpnRunning() 检查处短路, SSH tunnel 会泄漏
                Log.e("VpnController", "packetLoop failing continuously, stopping")
                appLog(
                    "TUN 连续读取失败 $consecutiveReadFailures 次 · 数据循环已停止 (接口已死)",
                    LogLevel.ERROR,
                )
                updateState {
                    it.copy(
                        status = VpnState.VpnStatus.Failed,
                        error = e.message,
                        failedStep = HealthStep.TUN,
                    )
                }
                return true
            }
            updateState { it.copy(error = e.message) }
            Thread.sleep(100)
            return false
        }

        /**
         * 处理一次读取内的所有粘连 IP 包。
         *
         * 一次 TUN read 常包含多个包 (内核批量投递); 旧实现只处理第一个就 clear, 其余静默
         * 丢弃 —— 客户端因此不断重传, 现场表现为"上行 5.6MB 而隧道只收到 166KB,
         * 各类丢弃计数全为 0"。返回本次解析出的包数。
         */
        private fun drainPackets(buffer: ByteBuffer): Int {
            var count = 0
            var progressed = true
            while (progressed && buffer.remaining() >= MIN_IP_PACKET_BYTES) {
                if (processPacket(buffer) <= 0) break
                count++
                progressed = buffer.remaining() >= MIN_IP_PACKET_BYTES
            }
            if (buffer.remaining() > 0) trailingBytesDropped.addAndGet(buffer.remaining().toLong())
            return count
        }

        /**
         * 处理一个 IP 包 (进入时 `buffer.position()` 即包起点)。
         *
         * @return 本次消费的字节数; 0 = 未能识别/未定界 (调用方丢弃剩余避免死循环)。
         */
        private fun processPacket(buffer: ByteBuffer): Int {
            val outerLimit = buffer.limit()
            try {
                // 解析 IP 版本
                val firstByte = buffer.get(buffer.position()).toInt() and 0xFF
                val version = firstByte shr 4
                // 用启动时缓存的 IS_DEBUG: Log.isLoggable 是 JNI 调用, 每包一次在
                // 200k pps 下就是实打实的开销。
                if (IS_DEBUG) {
                    Log.d(
                        TAG,
                        "processPacket: firstByte=0x${"%02x".format(firstByte)} " +
                            "version=$version remaining=${buffer.remaining()}",
                    )

                    // Debug: dump first 16 bytes
                    val debugBytes = ByteArray(16)
                    val origPos = buffer.position()
                    buffer.get(debugBytes)
                    buffer.position(origPos)
                    Log.d(
                        TAG,
                        "raw bytes: ${debugBytes.joinToString("") { "%02x".format(it) }}",
                    )
                }

                val fd = vpnInterface
                if (fd == null) {
                    droppedNoTun.incrementAndGet()
                    Log.w("VpnController", "VPN interface is null, skipping packet")
                    appLogThrottled(
                        "TUN 接口为空 · 数据包被丢弃 (计数进快照)",
                        level = LogLevel.WARNING,
                        throttleKey = "TUN 接口为空",
                    )
                    return 0
                }

                // 某些 Android 设备返回的包带前缀 (tun_pi flags+proto 或 PacketInfo)，版本字段为 0
                // 逐字节扫描寻找有效 IP 版本 (4 或 6)。**只算偏移, 不动 position/limit** ——
                // 定界 (clamp limit) 必须等 packetStart 确定后一次完成, 提前 slice 会让
                // `parseIpv4Header` 的 payloadLength 又变回"到 buffer 末尾"。
                var packetStart = buffer.position()
                var workVersion = version
                if (version == 0 && buffer.remaining() >= 5) {
                    val maxSkip = minOf(buffer.remaining() - 1, 8) // 最多跳 8 字节
                    var found = false
                    for (skip in 1..maxSkip) {
                        val probeVersion = (buffer.get(packetStart + skip).toInt() shr 4) and 0x0F
                        if (probeVersion == 4 || probeVersion == 6) {
                            packetStart += skip
                            workVersion = probeVersion
                            found = true
                            Log.d(
                                "VpnController",
                                "skipped $skip bytes prefix, version=$probeVersion",
                            )
                            break
                        }
                    }
                    if (!found) {
                        val dump = ByteArray(minOf(16, buffer.remaining())) { buffer.get(packetStart + it) }
                        Log.d(
                            "VpnController",
                            "unrecognized packet prefix, first bytes: ${dump.joinToString("") { "%02x".format(it) }}",
                        )
                        return 0
                    }
                }

                // 定界: 用 IP 头自带的长度字段, 而不是 buffer.remaining() —— 一次 TUN read 里
                // 粘连的后续包必须排除在本包之外, 否则会被算进本包 payload 转发进隧道
                // (字节流被污染 + 本包 ACK 推过了头), 而后续包又被丢弃。
                // 版本未知 (ipPacketTotalLength 返回 -1) 与截断/字段非法走同一个出口:
                // 无法确定下一个包起点, 丢弃剩余避免死循环。
                val totalLen = IpPacketParser.ipPacketTotalLength(buffer, packetStart)
                if (totalLen < MIN_IP_PACKET_BYTES || packetStart + totalLen > outerLimit) {
                    if (workVersion != 4 && workVersion != 6) {
                        addLog(">>> [VpnController] 未知 IP 版本: $workVersion，丢弃", LogLevel.DEBUG)
                    }
                    return 0
                }

                buffer.position(packetStart)
                buffer.limit(packetStart + totalLen)
                try {
                    // 排除路由/域名分流: 不再 writeToTun 回注 —— 包已进 TUN, 用户态无法塞回物理网卡,
                    // 回注 = ip_forward 黑洞或 0/0 路由读写死循环 (F1)。
                    // 仅 SYSTEM 模式 DNS(UDP:53) 走 protected socket 直接转发 (对 UDP 有效, 非回注);
                    // TCP 落入 PacketProcessor → forwardSynToTunnel → shouldBypassTcp → 用户态直连;
                    // UDP 非 53 由 UdpRelay 丢弃计数。
                    // 旁路判定改为**直接在报文缓冲区里做前缀匹配** (T-A04): 旧路径为每个包构造 dstIp
                    // 并对每条排除路由克隆一次地址字节 (N 条规则 = N+1 次分配/包)。dstIp 只在真正要
                    // 转发 (SYSTEM 模式 DNS:53) 时才构造。
                    val bypassVpn =
                        excludedRoutes.isNotEmpty() && shouldBypassVpnRaw(buffer, workVersion)
                    val dstIp =
                        if (bypassVpn && isSystemDnsQuery(buffer, workVersion)) {
                            extractDstIp(buffer, workVersion)
                        } else {
                            null
                        }
                    if (dstIp != null) {
                        forwardDnsBypassPacket(buffer, dstIp, workVersion)
                    } else {
                        when (workVersion) {
                            // F12-e: false = 未处理 → 丢弃计数已在 PacketProcessor 内完成;
                            // 不 writeToTun 回注 —— 包已进 TUN, 回注是黑洞或读写死循环 (F1 同类)
                            4 -> packetProcessor.processIpv4Packet(buffer)
                            6 -> packetProcessor.processIpv6Packet(buffer)
                        }
                    }
                } finally {
                    // limit 必须还原, 否则 drainPackets 后续所有包都按错位的边界解析
                    buffer.limit(outerLimit)
                }
                buffer.position(packetStart + totalLen)
                return totalLen
            } catch (e: Exception) {
                // 异常路径同样要还原 limit (正常路径由内层 finally 负责)
                try {
                    buffer.limit(outerLimit)
                } catch (_: Exception) {
                }
                Log.e("VpnController", "processPacket error: ${e.message}")
                appLogThrottled(
                    "数据包处理异常 · ${e::class.simpleName}: ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "数据包处理异常",
                )
                return 0
            }
        }

        private fun extractDstIp(
            buffer: ByteBuffer,
            version: Int,
        ): InetAddress? =
            try {
                buffer.mark()
                buffer.position(buffer.position() + (if (version == 4) 16 else 24)) // Skip to dst IP
                if (version == 4) {
                    val bytes = ByteArray(4)
                    buffer.get(bytes)
                    InetAddress.getByAddress(bytes)
                } else {
                    val bytes = ByteArray(16)
                    buffer.get(bytes)
                    InetAddress.getByAddress(bytes)
                }
            } catch (_: Exception) {
                null
            } finally {
                buffer.reset()
            }

        /**
         * SYSTEM 模式下的 DNS 查询 (UDP:53) —— 只有它能走 protected socket 直接转发 (F1)。
         * 单独拆出来是因为合并进调用点会让条件数超过 detekt 的 ComplexCondition 阈值。
         */
        private fun isSystemDnsQuery(
            buffer: ByteBuffer,
            version: Int,
        ): Boolean =
            transportMode == DnsInterceptor.DnsTransport.SYSTEM &&
                extractProtocol(buffer, version) == IPPROTO_UDP &&
                extractDstPort(buffer, version) == DNS_PORT

        private fun extractProtocol(
            buffer: ByteBuffer,
            version: Int,
        ): Int =
            try {
                buffer.mark()
                val protoOffset = if (version == 4) 9 else 6
                val proto = buffer.get(buffer.position() + protoOffset).toInt() and 0xFF
                buffer.reset()
                proto
            } catch (_: Exception) {
                -1
            }

        private fun extractDstPort(
            buffer: ByteBuffer,
            version: Int,
        ): Int =
            try {
                buffer.mark()
                val ipHeaderLen =
                    if (version == 4) {
                        (buffer.get(buffer.position()).toInt() and 0x0F) * 4
                    } else {
                        40
                    }
                val portOffset = buffer.position() + ipHeaderLen + 2
                val port =
                    ((buffer.get(portOffset).toInt() and 0xFF) shl 8) or
                        (buffer.get(portOffset + 1).toInt() and 0xFF)
                buffer.reset()
                port
            } catch (_: Exception) {
                -1
            }

        /**
         * 排除路由直连判定 (**零分配**): 直接在报文缓冲区里对每条路由做前缀匹配。
         *
         * 旧写法 `excludedRoutes.any { CidrRoute.matches(dstIp, it) }` 需要先为每个包构造 dstIp
         * (另一次 InetAddress 分配), 再对每条路由克隆 `InetAddress.address`。
         * 语义与 [computeShouldBypassTcp] 里的同一分支一致 (同一 [CidrRoute] 算法), 差别只是
         * 数据来源是报文缓冲区而非 InetAddress; 由 `CidrRouteTest` 的等价性矩阵锁定。
         *
         * @param buffer 当前包缓冲区 (position 已指向包起点)
         * @param version 4 / 6
         */
        private fun shouldBypassVpnRaw(
            buffer: ByteBuffer,
            version: Int,
        ): Boolean {
            val routes = excludedRoutes
            if (routes.isEmpty()) return false
            val isV4 = version == 4
            val dstOffset = buffer.position() + if (isV4) 16 else 24
            val ipSize = if (isV4) 4 else 16
            for (i in routes.indices) {
                if (CidrRoute.matchesRaw(buffer, dstOffset, ipSize, routes[i])) {
                    Log.d("VpnController", "shouldBypassVpn: TRUE (excludedRoutes=${routes.size})")
                    return true
                }
            }
            return false
        }

        /**
         * F1: TCP 是否走用户态直连 (不经隧道)。
         * 排除路由命中, 或 DOMAIN_SPLIT 模式下未命中域名列表 (拿到真实 IP 而非假 IP)。
         */
        fun shouldBypassTcp(
            dstIp: InetAddress,
            @Suppress("UNUSED_PARAMETER") dstPort: Int,
        ): Boolean = computeShouldBypassTcp(dstIp, excludedRoutes, transportMode)

        private fun writeDnsResponse(response: DnsInterceptor.DnsResponse) {
            try {
                // F10: 源 IP 跟随响应本身 (查询的目标 DNS), 不再硬编码 TUN_IP
                val packet =
                    packetProcessor.buildUdpResponsePacket(
                        srcIp = response.srcIp.address,
                        dstIp = response.dstIp.address,
                        srcPort = 53,
                        dstPort = response.dstPort,
                        payload = response.data,
                    )
                // 只有真写进 TUN 才算一次"DNS 应答已投递": writeToTun 吞异常返回 false 时
                // 无脑计成功会让分阶段健康把"应答根本没出去"当成健康窗口
                if (writeToTun(packet)) {
                    StageCounters.onDnsDelivered()
                }
            } catch (e: Exception) {
                Log.e("VpnController", "writeDnsResponse failed: ${e.message}", e)
                // src/dst 不进文案 (每条 DNS 应答都不同 → 节流 key 唯一, TUN 持续故障时
                // 会刷穿 replay=500 缓存把真正要看的日志挤掉); 详情只进 logcat
                appLogThrottled(
                    "DNS 响应写入 TUN 失败 · ${e::class.simpleName}: ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "DNS 响应写入 TUN 失败",
                )
            }
        }

        /**
         * 独立 DNS 响应投递协程
         * 修复 REMOTE 模式下 DNS 死锁：DNS 响应不再依赖 processPacket 轮询，
         * 而是由独立协程持续投递到 TUN。
         */
        private suspend fun dnsResponseDeliveryLoop() {
            while (isRunning) {
                try {
                    val dnsResponse = dnsInterceptor.pollResponse()
                    if (dnsResponse != null) {
                        writeDnsResponse(dnsResponse)
                    } else {
                        delay(10)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 协程一抛即死 = 之后所有 DNS 应答都投不出去 (解析全挂却无人知), 必须吞住继续
                    appLogThrottled(
                        "DNS 响应投递协程异常 — ${e.message} (循环继续)",
                        level = LogLevel.ERROR,
                        throttleKey = "DNS 响应投递协程异常",
                    )
                    delay(100)
                }
            }
        }

        /**
         * 建 TUN 写出口 (单写者队列) 并接上 [PacketProcessor]。幂等。
         *
         * 旧实现是"谁产生包谁抢 `@Synchronized` 写" —— packetLoop 的 ACK、DNS 投递协程、每条 SSH
         * 回程线程共用一把 monitor, 一条慢连接就能把其它连接一起拖住。改成 [TunWriter] 后:
         * 控制包 (可丢) 与回程数据 (必须送达) 语义分开, packetLoop 永不阻塞。
         *
         * 因为**同一时刻只有一个线程**在写输出流, 写入本身不再需要互斥 —— 这与 T-20 遗留的
         * "`OutputStream.write(byte[])` 整包原子性未经真机验证"不冲突: 那条遗留针对的是**并发写**
         * 交错, 单写者结构下并发根本不存在 (不是"赌它原子", 而是"没有第二个写者")。
         */
        private fun startTunWriter() {
            closeTunWriter()
            val stream =
                outputStream ?: run {
                    addLog("TUN 写出口未建立: 输出流为空", LogLevel.WARNING)
                    return
                }
            tunWriter =
                TunWriter(
                    capacity = resource.limits.limits.tunQueueMax,
                    onWritten = { size ->
                        bytesDownCounter.addAndGet(size.toLong())
                        packetsSentCounter.incrementAndGet()
                        StageCounters.onTunWrite(success = true)
                    },
                    onWriteFailed = { cause ->
                        StageCounters.onTunWrite(success = false)
                        appLogThrottled(
                            "TUN 写入失败 · " +
                                (cause?.let { "${it::class.simpleName}: ${it.message}" } ?: "输出流未就绪"),
                            level = LogLevel.WARNING,
                            throttleKey = "TUN 写入失败",
                        )
                    },
                    onControlDropped = { size ->
                        droppedTunControlBytes.addAndGet(size.toLong())
                        droppedTunControlPackets.incrementAndGet()
                        appLogThrottled(
                            "TUN 写队列已满 · 丢弃控制包 ${size}B (客户端会重传; 回程数据不丢)",
                            level = LogLevel.WARNING,
                            throttleKey = "TUN 写队列已满",
                        )
                    },
                ).also { it.attach(stream) }
            packetProcessor.setTunSink(tunWriter)
        }

        /** 停 TUN 写出口: 先停写线程 (排空队列 + 释放等待者), 再由调用方关流。幂等。 */
        private fun closeTunWriter() {
            tunWriter?.close()
            tunWriter = null
            packetProcessor.setTunSink(null)
        }

        /**
         * 写 TUN (回程数据 / DNS 应答语义)。
         *
         * **只有真正写成功才累计下行字节/包数** —— 早先计数在 try-catch 之外, 写失败
         * (流为 null / IOException) 也会被算进 "下行 7MB", 数据面快照据此报出根本没送到应用的
         * 流量, 把"隧道在搬数据"和"隧道全死"混成同一副样子。现在计数在 [TunWriter] 的写入线程
         * 回调里完成, 语义不变 (返回 true = 真的进了 TUN)。
         *
         * @return 是否已成功写入 TUN (调用方据此决定要不要计一次分阶段成功信号)
         */
        fun writeToTun(data: ByteArray): Boolean {
            val writer = tunWriter
            if (writer == null) {
                // 与旧行为一致: 没有出口就是一次失败 (分阶段健康的 TUN 段要能看到)
                StageCounters.onTunWrite(success = false)
                return false
            }
            return writer.writeBlocking(data)
        }

        /**
         * 节流发布连接统计: 热点路径只累加原子计数, 每 100ms 汇总一次到 StateFlow,
         * 避免每包触发 MutableStateFlow 发射与 collector 唤醒 (SshVpnService + MainViewModel)。
         */
        private suspend fun statsFlushLoop() {
            // 置为当前时间: 否则首帧就满足 >=60s, 连接后 ~100ms 打一条
            // "数据面快照 … 速率待下一窗口" 的空基线噪声
            lastSnapshotAtMs = System.currentTimeMillis()
            // 基线同时取当前值: 计数器是**跨会话累计**的, 不重置会让首窗口速率
            // 把上个会话已传的字节也摊进来 (首次启动时为 0, 无影响)
            lastSnapshotUp = bytesUpCounter.get()
            lastSnapshotDown = bytesDownCounter.get()
            var slowTicks = 0
            while (isRunning) {
                delay(STATS_FLUSH_INTERVAL_MS)
                slowTicks++
                // 整段必须包 try: 任一快照字段抛异常都会让本协程退出, 流量统计从此冻结在
                // 最后一帧、60s 数据面快照永久消失 —— 而这是无 adb 现场唯一的观测面。
                // delay 留在 try 之外: 取消时必须直接抛出, 不能被下面的 catch 吞掉。
                try {
                    _connectionStats.update {
                        it.copy(
                            bytesSent = bytesDownCounter.get(),
                            bytesReceived = bytesUpCounter.get(),
                        )
                    }
                    emitDataPlaneSnapshot(force = false)
                    if (trimRequested) {
                        trimRequested = false
                        trimCaches()
                    }
                    // 30s: 内存看门狗 (PSS 采样 + 缓存裁剪); 60s: 用量刷盘 (P2)
                    if (slowTicks >= WATCHDOG_TICKS) {
                        slowTicks = 0
                        memoryWatchdog()
                        resource.usage.flush()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("VpnController", "statsFlushLoop failed: ${e.message}", e)
                    appLogThrottled(
                        "统计发布异常 · ${e::class.simpleName}: ${e.message} — 循环继续",
                        level = LogLevel.WARNING,
                        throttleKey = "统计发布异常",
                    )
                }
            }
        }

        /**
         * 打一条**数据面快照** (60s 周期 / 断开前强制)。
         *
         * 两个调用点: [statsFlushLoop] 的 60s 周期, 与 [disconnect] 断开前的强制一条。
         * 后者是必需的 —— 真机试用的会话普遍只有 30~50s (装完就断/来回切服务器),
         * 60s 周期**一次都打不出来**, 于是"无 adb 现场"看不到 资源节 / 回程闸门等待 /
         * 地址惰性失效 / 在途通道 这些计数, 正是本轮真机日志暴露的观测面缺口。
         *
         * `@Synchronized`: `statsFlushLoop` 被 [disconnect] 里的 `cancelChildren()` 取消时可能
         * 正跑到这里 (取消是协作式的), 与强制快照并发写 `lastSnapshotUp/Down` 基线会让速率算错。
         *
         * @param force true = 不看 60s 间隔, 立即输出 (断开前那次)
         */
        @Synchronized
        private fun emitDataPlaneSnapshot(force: Boolean) {
            val now = System.currentTimeMillis()
            if (!force && now - lastSnapshotAtMs < DATA_SNAPSHOT_INTERVAL_MS) return
            val prevAt = lastSnapshotAtMs
            lastSnapshotAtMs = now
            val windowSec = if (prevAt == 0L) 0 else (now - prevAt) / 1000
            val up = bytesUpCounter.get()
            val down = bytesDownCounter.get()
            val rateText = DataPlaneSnapshot.rateText(windowSec, up, down, lastSnapshotUp, lastSnapshotDown)
            lastSnapshotUp = up
            lastSnapshotDown = down
            val tunnelStats = tunnelManager.getActiveOrFallback()?.tunnelDiagnostics() ?: ""
            // 文案拼装与速率算术已抽到 DataPlaneSnapshot (纯函数 + 单测锁死方向语义):
            // up = 读 TUN = 上行, down = 写 TUN = 下行, 别再弄反。
            appLog(
                DataPlaneSnapshot(
                    upBytes = up,
                    downBytes = down,
                    packetsReceived = packetsReceivedCounter.get(),
                    packetsSent = packetsSentCounter.get(),
                    rateText = rateText,
                    tunControlDropped = droppedTunControlPackets.get(),
                    tunControlDroppedBytes = droppedTunControlBytes.get(),
                    tunTrailingDropped = trailingBytesDropped.get(),
                    tunNoInterfaceDropped = droppedNoTun.get(),
                    // 资源占用: 泄漏类问题 (队列堆积 / 映射表打满) 的唯一可见面
                    resourceDiagnostics = resourceDiagnostics(),
                    tcpDiagnostics = packetProcessor.tcpDiagnostics(),
                    udpDiagnostics = packetProcessor.udpDiagnostics(),
                    ipv6Diagnostics = packetProcessor.ipv6Diagnostics(),
                    tunnelDiagnostics = tunnelStats,
                    // 本会话 WARNING/ERROR 归因 (无故障时空串, 该节整省)。
                    // 断开前那条不吃这一节: 紧接着就是完整的 `故障归因` 行, 不重复。
                    failureSummary = if (force) "" else AppMetrics.summary(),
                    // 多出口诊断: 关闭时为空串 → 该节整省 (快照与改造前逐字节一致)
                    exitDiagnostics = exitDiagnostics(),
                ).render(),
            )
        }

        /**
         * 多出口诊断段 (设计 §12.1)。
         *
         * 关闭多出口时返回空串 —— `DataPlaneSnapshot.render()` 只在非空时追加, 于是关闭态的
         * 快照文本与改造前逐字节一致 (这是"零行为变化"的可验证形态)。
         *
         * 每条出口带**活跃连接数**(单一真相源 = 插件) 与健康状态: "规则配了但流量没走对出口"
         * 的第一判据就是这里 —— 目标出口是否真的 Ready、上面有没有连接。
         */
        private fun exitDiagnostics(): String {
            val routing = routingTableStore.current()
            if (!routing.enabled) return ""
            val exits = tunnelManager.exitsSnapshot()
            // 启用但一个出口都没起来 (全部启动失败/尚未重连) 恰恰是最需要诊断的场景:
            // 不能返回空串, 否则日志看起来和"功能没开"一模一样。
            val exitText =
                if (exits.isEmpty()) {
                    "无运行中的出口"
                } else {
                    exits.joinToString(" · ") { exit ->
                        val label = if (exit.id == ExitId.DEFAULT) "主出口" else "出口 ${exit.id}"
                        val extra =
                            buildString {
                                if (exit.failTotal > 0) append(" · 失败 ${exit.failTotal}")
                                if (exit.degradeTotal > 0) append(" · 降级 ${exit.degradeTotal}")
                            }
                        val traffic =
                            exit.plugin.sessionTraffic?.let {
                                val up = DataPlaneSnapshot.bytesText(it.upBytes)
                                val down = DataPlaneSnapshot.bytesText(it.downBytes)
                                " · ↑$up ↓$down"
                            } ?: ""
                        "$label(${exit.serverHost}): ${exit.plugin.activeConnections} 连$traffic · ${exit.health}$extra"
                    }
                }
            // 引用了不存在/未启动出口的规则数是"配了没反应"的另一个直接判据 (UI 有行内提示,
            // 但无 adb 现场只有导出的日志 —— 快照必须带上它)
            val unresolved = routing.table.unresolvedRules.size
            val withUnresolved = if (unresolved == 0) exitText else "$exitText · 未解析规则 $unresolved"
            return "$withUnresolved · ${packetProcessor.routingDiagnostics()}"
        }

        /**
         * ④ uid 归属计数 (域名统计页的可行性探针用): `UID 归属 命中 H/Q 查询 …`; 无平台能力时空串。
         *
         * **探针本身没有判定力**: 它只能拿本进程的一条**回环**连接去查, 而回环不属于任何隧道 →
         * 平台返回 -1 是预期结果 (真机实测 `NO_OWNER`, 同期数据面却有命中)。所以把**数据面命中率**
         * 一起交到用户能看见的那一屏: 命中 > 0 才算 ④ 真的可用。
         */
        fun appUidDiagnostics(): String = packetProcessor.appUidDiagnostics()

        /**
         * 从 DataStore 载入档位并下发 (P0)。
         *
         * 自定义档只覆盖两项 (连接上限 / 后台带宽): 其余参数取 DAY —— 参数越多越难解释,
         * 高级项留给后续版本。分类百分比若不自洽 (和≠100 / 保底超份额) 一律回退档位默认。
         */
        private suspend fun applyResourceProfile() {
            try {
                val tier =
                    settingsDataStore.resourceTierOrNull.first()?.let(ResourceTier::fromName)
                        ?: recommendedTierForDevice()
                val base = tier.preset()
                val limits =
                    if (tier == ResourceTier.CUSTOM) {
                        base.copy(
                            maxConnections =
                                settingsDataStore.customMaxConnections
                                    .first()
                                    ?.coerceIn(CUSTOM_MIN_CONNS, SshIoDispatcher.MAX_THREADS)
                                    ?: base.maxConnections,
                        )
                    } else {
                        base
                    }
                val quotas = parseQuotas(settingsDataStore.categoryPercents.first(), limits, tier)
                resource.limits.apply(tier, limits, quotas)
                resource.limits.setForcedMax(0)
                resource.usage.refreshLimits()
                domainStats.maxDomains = limits.domainStatsMax
                dnsInterceptor.applyMapLimits(limits.fakeIpMapMax, limits.realIpMapMax, limits.dnsCacheMax)
                addLog(
                    "资源档位已生效 · ${resource.limits.summary()}",
                    LogLevel.INFO,
                )
            } catch (e: CancellationException) {
                // DataStore.first() 是挂起点: 建连被取消时不得回退默认档继续往下走
                throw e
            } catch (e: Exception) {
                // 档位读取失败不能阻断连接: 回退默认档 (DAY) 并留一条可判读的日志
                resource.limits.apply(ResourceTier.DAY)
                resource.limits.setForcedMax(0)
                domainStats.maxDomains = ResourceTier.DAY.preset().domainStatsMax
                dnsInterceptor.applyMapLimits(
                    ResourceTier.DAY.preset().fakeIpMapMax,
                    ResourceTier.DAY.preset().realIpMapMax,
                    ResourceTier.DAY.preset().dnsCacheMax,
                )
                appLogThrottled(
                    "资源档位读取失败 · ${e.message} — 已回退默认档",
                    level = LogLevel.WARNING,
                    throttleKey = "资源档位读取失败",
                )
            }
        }

        /** 首次连接 (用户没选过档位): 低内存机型自动用 LITE, 其余 DAY。 */
        private fun recommendedTierForDevice(): ResourceTier =
            try {
                val am = context.getSystemService(ActivityManager::class.java)
                ResourceTier.recommendFor(
                    isLowRamDevice = am?.isLowRamDevice == true,
                    memoryClassMb = am?.largeMemoryClass ?: 512,
                )
            } catch (_: Exception) {
                ResourceTier.DAY
            }

        private fun parseQuotas(
            csv: String,
            limits: ProfileLimits,
            tier: ResourceTier,
        ): Map<AppCategory, CategoryQuota> {
            val defaults = tier.defaultQuotas()
            if (csv.isBlank()) return defaults
            val percents =
                csv.split(',').mapNotNull { it.trim().toIntOrNull() }.takeIf { it.size == AppCategory.entries.size }
                    ?: return defaults
            val quotas =
                AppCategory.entries
                    .mapIndexed { index, category ->
                        category to (defaults[category] ?: CategoryQuota(0, 0)).copy(percent = percents[index])
                    }.toMap()
            return if (limits.validateQuotas(quotas) == null) quotas else defaults
        }

        /**
         * 自动优化 (P0-P3 的智能化层): 连接时按最近 7 天用量调一次,
         * **用户手动设置的值一律不碰** (`source=MANUAL` 的 uid 由 `manualAppUids` 排除)。
         *
         * 做三件事, 全部只在"有统计样本"时发生:
         * 1. 分类配额按实际连接占比重新分配 (70% 观测 + 30% 现状, 变化 <5 个百分点不落库);
         * 2. 峰值 ≥8 的大户自动设单应用上限 (峰值+2); 自动上限长期用不到一半则撤销;
         * 3. 自动分类为 OTHER 但流量形状明显的应用, 自动归到 下载/浏览器/社交通讯。
         *
         * 失败只记日志, 不影响连接 —— 自动优化的定位是"锦上添花", 不能成为新故障源。
         */
        private suspend fun autoOptimize() {
            if (!settingsDataStore.autoOptimize.first()) return
            try {
                val summaries = resource.usage.summaries(AUTO_WINDOW_DAYS)
                if (summaries.isEmpty()) return
                val categoryOf: (Int) -> AppCategory = { uid ->
                    resource.limits.appCategories[uid] ?: resource.classifier.classify(uid)
                }

                val categoryManual = settingsDataStore.categoryPercentsManual.first()
                val conns = summaries.groupingBy { categoryOf(it.uid) }.fold(0L) { acc, item -> acc + item.conns }
                val quotas =
                    if (categoryManual) {
                        null // 用户手动固定了分类配额, 自动优化不再碰
                    } else {
                        AutoTuner.quotasFromUsage(conns, resource.limits.quotas, resource.limits.limits)
                    }
                if (quotas != null) {
                    settingsDataStore.setCategoryPercents(
                        AppCategory.entries.joinToString(",") { quotas[it]?.percent?.toString() ?: "0" },
                    )
                    resource.limits.applyQuotas(quotas)
                }

                val caps =
                    AutoTuner.appCapChanges(
                        summaries = summaries,
                        currentCaps = resource.limits.appCaps,
                        manualUids = resource.limits.manualAppUids,
                        categoryOf = categoryOf,
                        limits = resource.limits.limits,
                        quotas = resource.limits.quotas,
                    )
                caps.forEach { change ->
                    if (change.create) {
                        resource.usage.setAppLimit(
                            uid = change.uid,
                            category = null,
                            maxConns = change.maxConns,
                            source = AppLimitEntity.SOURCE_AUTO,
                        )
                    } else {
                        resource.usage.clearAppCap(change.uid, source = AppLimitEntity.SOURCE_AUTO)
                    }
                }

                var recategorized = 0
                for (summary in summaries) {
                    val unknown =
                        summary.uid !in resource.limits.manualAppUids &&
                            !resource.limits.appCategories.containsKey(summary.uid) &&
                            resource.classifier.classify(summary.uid) == AppCategory.OTHER
                    if (unknown) {
                        val guess = AutoTuner.categoryForUnknown(summary)
                        if (guess != null) {
                            resource.usage.setAppLimit(
                                uid = summary.uid,
                                category = guess,
                                maxConns = -1,
                                source = AppLimitEntity.SOURCE_AUTO,
                            )
                            recategorized++
                        }
                    }
                }

                val summaryText =
                    buildString {
                        if (quotas != null) append("分类配额已按用量更新")
                        if (caps.isNotEmpty()) {
                            if (isNotEmpty()) append(" · ")
                            append("应用上限调整 ${caps.size} 条")
                        }
                        if (recategorized > 0) {
                            if (isNotEmpty()) append(" · ")
                            append("自动归类 $recategorized 个应用")
                        }
                    }
                if (summaryText.isNotEmpty()) {
                    resource.limits.setAutoSummary(summaryText)
                    addLog("自动优化 · $summaryText (${AUTO_WINDOW_DAYS} 天样本)", LogLevel.INFO)
                }
            } catch (e: CancellationException) {
                // 会话取消/重建: 不能被归成一次"自动优化失败"并吞掉取消语义
                throw e
            } catch (e: Exception) {
                appLogThrottled(
                    "自动优化失败 · ${e.message} — 本次沿用现有配置",
                    level = LogLevel.WARNING,
                    throttleKey = "自动优化失败",
                )
            }
        }

        /**
         * 内存看门狗 (P0): 30s 采样一次 PSS。
         *
         * - **只做软动作**: 超 92% 先裁缓存, 再把连接上限压到当前活跃数 (拒新, 不拆老);
         * - 回到 80% 以下恢复档位上限; 带滞回, 避免在阈值附近来回抖;
         * - `Debug.getPss()` 是公开 API (KB), 读 /proc, 30s 一次开销可忽略;
         * - **不调用 System.gc()**: 卡 UI 且不保证回收, 靠结构上限而不是靠 GC 兜底。
         */
        private fun memoryWatchdog() {
            val target = resource.limits.limits.targetPssMb
            val pssMb =
                try {
                    (Debug.getPss() / 1024L).toInt()
                } catch (_: Exception) {
                    return
                }
            lastPssMb = pssMb
            if (connectionBudgetHolder.current == null) return
            when {
                pssMb > target * 92 / 100 -> {
                    if (!watchdogTightened) {
                        watchdogTightened = true
                        trimCaches()
                        // 收紧到"当前活跃数": 现有连接不拆, 只拒新连接 (arbiter 取 min 后生效)
                        resource.limits.setForcedMax(resource.arbiter.activeTotal().coerceAtLeast(1))
                        appLogThrottled(
                            "内存逼近档位上限 · PSS ${pssMb}MB / ${target}MB — 已裁剪缓存并收紧新连接",
                            level = LogLevel.WARNING,
                            throttleKey = "内存逼近档位上限",
                        )
                    }
                }
                pssMb < target * 80 / 100 && watchdogTightened -> {
                    watchdogTightened = false
                    resource.limits.setForcedMax(0)
                    appLogThrottled(
                        "内存已回落 · PSS ${pssMb}MB / ${target}MB — 恢复档位上限",
                        level = LogLevel.INFO,
                        throttleKey = "内存已回落",
                    )
                }
            }
            // 预算每会话固定 (重建会丢失 permit 计数): 档位在会话中改了也只对下次连接生效。
            // 看门狗只负责把 PSS 读数带进快照并裁剪缓存。
        }

        /**
         * 系统内存压力回调 (SshVpnService.onTrimMemory 转发)。
         * 只做"可丢"缓存的裁剪, 不动连接 —— 系统在后台压缩内存时, 拆连接会让下载中断。
         */
        @Suppress("DEPRECATION") // onTrimMemory 的级别常量在 API 34 标记 deprecated, 但仍是最通用的判据
        fun handleMemoryPressure(level: Int) {
            // 只置标志: onTrimMemory 在主线程, 真正的淘汰 (O(n) 扫描 + 排序) 交给 100ms 巡检
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) trimRequested = true
        }

        /** 裁剪可选缓存 (看门狗/onTrimMemory 共用): 只降低"可丢"的数据, 不动连接。 */
        private fun trimCaches() {
            try {
                domainStats.maybeTrim(System.currentTimeMillis(), force = true)
                dnsInterceptor.trimCachesForMemoryPressure()
            } catch (e: Exception) {
                Log.w("VpnController", "trimCaches failed: ${e.message}")
            }
        }

        /**
         * 把 StrictMode 累计违规 drain 成**一行** DEBUG 日志 (仅 debug 有计数)。
         * 固定 throttleKey + 会话边界调用: 不逐条写, 不挤掉 replay=500 里的数据面快照。
         */
        private fun logStrictModeViolations(stage: String) {
            val text = StrictModeReporter.drain() ?: return
            appLog("StrictMode 违规 · $text ($stage)", LogLevel.DEBUG)
        }

        /**
         * 资源节文本: TUN 写队列 / DNS 映射表 / 域名统计 / (有平台能力时) UID 归属命中率。
         *
         * UID 归属段**无能力时整段省略** (不打印空段), 有溢出/停用时才多出对应小节 —— 这样
         * 真机验收清单 S12 里那条"资源节数字与页面一致"的断言在 ④ 上线后仍然成立。
         */
        private fun resourceDiagnostics(): String {
            val base =
                "TUN 写队列 ${tunWriter?.depth() ?: 0} · ${dnsInterceptor.diagnostics()} · " +
                    packetProcessor.domainStatsDiagnostics() +
                    " · 内存 PSS ${lastPssMb}MB/${resource.limits.limits.targetPssMb}MB" +
                    " · ${resource.limits.snapshotText()}"
            val uid = packetProcessor.appUidDiagnostics()
            return if (uid.isEmpty()) base else "$base · $uid"
        }

        /**
         * SYSTEM 模式 DNS 绕过: 通过受保护 socket 转发 DNS 查询到物理网卡
         */
        private fun forwardDnsBypassPacket(
            buffer: ByteBuffer,
            dstIp: InetAddress,
            version: Int,
        ) {
            // 复制必要的数据到新数组，避免与主线程共享 buffer
            val packetData = ByteArray(buffer.remaining())
            buffer.duplicate().get(packetData)
            // 会话代际: 断连/重建后旧会话的 DNS 应答不得写进新 TUN (旧 5-tuple 会错投)
            val sessionGen = tunGeneration

            executor.submit {
                var socket: DatagramSocket? = null
                try {
                    if (IS_DEBUG) {
                        addLog(
                            "DNS 绕过转发 · 发起 dstIp=$dstIp version=$version size=${packetData.size}",
                            LogLevel.DEBUG,
                        )
                    }
                    val datagramSocket = DatagramSocket()
                    socket = datagramSocket
                    val protected = protectDatagramChannel?.invoke(datagramSocket) ?: false
                    if (IS_DEBUG) {
                        addLog(
                            "DNS 绕过转发 · protect()=$protected",
                            LogLevel.DEBUG,
                        )
                    }
                    if (!protected) {
                        appLogThrottled(
                            "DNS 绕过保护失败 · protect() 返回 false — 查询可能被 VPN 回环",
                            level = LogLevel.WARNING,
                            throttleKey = "DNS 绕过保护失败",
                        )
                    }
                    datagramSocket.soTimeout = SOCKET_TIMEOUT_MS

                    // DNS 消息 = IP 载荷 − IP 头 − **8 字节 UDP 头**。
                    // 少减 8 会把 UDP 头一起当 DNS 发出去 (dstPort=0x0035 被对端当成 QDCOUNT
                    // → 丢包 → 5s 超时), 而日志只报 "DNS 响应超时", 排障方向被完全带偏。
                    val ipHeaderLen = IpPacketParser.ipHeaderLength(packetData, version)
                    val payloadStart = IpPacketParser.udpPayloadOffset(packetData, version)
                    if (payloadStart < 0) {
                        appLogThrottled(
                            "DNS 绕过转发失败 · UDP 载荷偏移非法 (ipHeaderLen=$ipHeaderLen)",
                            level = LogLevel.WARNING,
                            throttleKey = "DNS 绕过转发失败",
                        )
                        return@submit
                    }

                    val payload = packetData.copyOfRange(payloadStart, packetData.size)
                    // F8: 请求的 DNS 事务 ID (DNS 报文前 2 字节)。响应必须回同一个 ID ——
                    // 受保护 socket 上可能收到上一次查询的迟到应答/串包, 不校验就会把**别的查询的
                    // 答案**当成这次的结果写回 TUN (客户端看到解析结果错乱且毫无线索)。
                    val queryId = IpPacketParser.readU16(payload, 0)

                    val dnsServer = dstIp.hostAddress
                    val packet =
                        java.net.DatagramPacket(
                            payload,
                            payload.size,
                            java.net.InetAddress.getByName(dnsServer),
                            53,
                        )
                    if (IS_DEBUG) {
                        addLog(
                            "DNS 绕过转发 · 发送查询到 $dnsServer:53 payload=${payload.size}B",
                            LogLevel.DEBUG,
                        )
                    }
                    datagramSocket.send(packet)

                    // 接收响应 (F8: 512 → 4096, 与受保护 socket 的一致 —— 512 会截断带 EDNS/多条
                    // 记录/TXT 的应答, 截断后的报文解析必失败, 而客户端只看到"解析不到")
                    val responseBuf = ByteArray(4096)
                    val responsePacket = java.net.DatagramPacket(responseBuf, responseBuf.size)
                    datagramSocket.receive(responsePacket)
                    val responseData = responseBuf.copyOfRange(0, responsePacket.length)
                    if (IS_DEBUG) {
                        addLog(
                            "DNS 绕过转发 · 收到响应 ${responsePacket.address}:${responsePacket.port} " +
                                "(${responseData.size}B)",
                            LogLevel.DEBUG,
                        )
                    }
                    // F8: 事务 ID 校验 (writeToTun 之前)。queryId < 0 = 请求报文过短/非法, 无从校验, 放行。
                    val responseId = IpPacketParser.readU16(responseData, 0)
                    if (queryId >= 0 && responseId != queryId) {
                        val actual = if (responseId >= 0) "0x%04x".format(responseId) else "报文过短"
                        appLogThrottled(
                            "DNS 旁路响应丢弃 · 响应ID不匹配 — 期望 0x${"%04x".format(queryId)}" +
                                " / 实际 $actual ($dnsServer)",
                            level = LogLevel.WARNING,
                            throttleKey = "DNS 旁路响应ID不匹配",
                        )
                        return@submit
                    }

                    // 从复制的原始包提取源 IP 和源端口
                    var srcIp: InetAddress
                    var srcPort: Int
                    try {
                        val srcIpBytes =
                            if (version == 4) {
                                packetData.copyOfRange(12, 16)
                            } else {
                                packetData.copyOfRange(8, 24)
                            }
                        srcIp = InetAddress.getByAddress(srcIpBytes)
                        // 源端口 = IP 头之后的 UDP 头前 2 字节。用 ipHeaderLen 而非硬编码 20:
                        // IPv4 带选项时 IHL > 20, 硬编码会读到选项字节 → 应答发错端口。
                        srcPort = IpPacketParser.readU16(packetData, ipHeaderLen)
                        if (IS_DEBUG) {
                            addLog(
                                "DNS 绕过转发 · 解析源地址 srcIp=$srcIp srcPort=$srcPort",
                                LogLevel.DEBUG,
                            )
                        }
                    } catch (e: Exception) {
                        appLogThrottled(
                            "DNS 绕过转发失败 · 解析源 IP/端口异常 — ${e.message}",
                            level = LogLevel.ERROR,
                            throttleKey = "DNS 绕过转发失败",
                        )
                        srcIp = InetAddress.getByName(VpnNetwork.TUN_GATEWAY)
                        srcPort = 53
                    }

                    // F10: 源 IP = 被查询的 DNS 服务器 (入参 dstIp), 非 TUN_IP
                    val responsePkt =
                        packetProcessor.buildUdpResponsePacket(
                            srcIp = dstIp.address,
                            dstIp = srcIp.address,
                            srcPort = 53,
                            dstPort = srcPort,
                            payload = responseData,
                        )
                    if (IS_DEBUG) {
                        addLog(
                            "DNS 绕过转发 · 构造响应包 dstPort=$srcPort size=${responsePkt.size}",
                            LogLevel.DEBUG,
                        )
                    }
                    if (sessionGen != tunGeneration) {
                        addLog("DNS 绕过响应丢弃 · 会话已切换", LogLevel.DEBUG)
                        return@submit
                    }
                    // 必须认返回值: 否则 DNS 绕过路径的写失败既不计 onDnsDelivered 也不计
                    // onTunWrite(false), 分阶段健康对它是全盲的。
                    if (writeToTun(responsePkt)) {
                        StageCounters.onDnsDelivered()
                    }
                } catch (e: java.net.SocketTimeoutException) {
                    appLogThrottled(
                        "DNS 绕过响应超时 · 服务器 $dstIp — 客户端将按自身重试退避",
                        level = LogLevel.WARNING,
                        throttleKey = "DNS 绕过响应超时",
                    )
                } catch (e: Exception) {
                    appLogThrottled(
                        "DNS 绕过转发失败 · ${e::class.simpleName}: ${e.message}",
                        level = LogLevel.ERROR,
                        throttleKey = "DNS 绕过转发失败",
                    )
                    Log.e("VpnController", "forwardDnsBypassPacket exception", e)
                } finally {
                    try {
                        socket?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        /**
         * 连接清理循环 - 定期清理过期的 TCP/UDP 连接
         */
        private suspend fun connectionCleanupLoop() {
            while (isRunning) {
                try {
                    kotlinx.coroutines.delay(CONNECTION_CLEANUP_INTERVAL_MS)
                    if (!isRunning) break
                    packetProcessor.cleanupStaleConnections(STALE_CONNECTION_TIMEOUT_MS)
                } catch (e: CancellationException) {
                    // delay 是挂起点: 取消必须退出循环, 否则被 cancel 的清理协程会继续跑
                    throw e
                } catch (e: Exception) {
                    if (isRunning) {
                        Log.e("VpnController", "Connection cleanup error: ${e.message}")
                    }
                }
            }
        }

        /**
         * 获取系统配置的 DNS 服务器 (IPv4 优先), 作为**受保护 socket** 查询的上游。
         *
         * 必须显式跳过 VPN 网络 (2026-10-19 真机定位): 白名单模式 (dnsMode=2) 下 App 自己的流量
         * 也进隧道, `activeNetwork` 就是本 VPN, 而它的 DNS 恒为 [VpnNetwork.TUN_IP]
         * (`SshVpnService.buildVpnBuilder` 的 `addDnsServer(10.0.0.2)`)。受保护 socket 会把查询发到
         * **物理链路**上的 10.0.0.2 —— 那是本机 TUN 地址, 物理网上无人应答 → 3s×2 静默超时。
         * 表现: 「解析真实 IP」永远"解析不到"、MX/TXT 的直查回退同样哑掉 (两者都看不出原因)。
         * 非白名单模式 App 被 `addDisallowedApplication` 排除, 取到的本来就是物理网络 ——
         * 过滤对它是恒等变换, 无行为变化。
         */
        @Suppress("DEPRECATION") // getAllNetworks 在 API 31+ 标记 deprecated, 但 VPN 活动时仍需枚举物理网络
        private fun getSystemDnsServers(): List<String> =
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

                fun candidate(net: Network): SystemDnsNetwork {
                    val caps = cm.getNetworkCapabilities(net)
                    val linkProps = cm.getLinkProperties(net)
                    return SystemDnsNetwork(
                        id = net.networkHandle,
                        isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
                        isValidated =
                            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
                        dnsHosts = linkProps?.dnsServers.orEmpty().mapNotNull { it.hostAddress },
                    )
                }
                orderSystemDnsServers(
                    activeNetwork = cm.activeNetwork?.let { candidate(it) },
                    allNetworks = cm.allNetworks.map { candidate(it) },
                )
            } catch (e: Exception) {
                Log.w("VpnController", "获取系统 DNS 失败: ${e.message}")
                appLogThrottled(
                    "获取系统 DNS 失败 — ${e.message} · DNS 绕过路由将缺失",
                    level = LogLevel.WARNING,
                    throttleKey = "获取系统 DNS 失败",
                )
                emptyList()
            }

        fun isVpnRunning(): Boolean = isRunning

        /**
         * 单测钩子: 直接把控制器置为运行态, 用于只验证断开/强制清理链的用例
         * (生产运行态只由 `connect()` 置位, 走完整建连会引入 Android/TUN 依赖)。
         */
        internal fun markRunningForTest() {
            isRunning = true
        }

        /**
         * 上报端到端健康结果 (SshVpnService 的探测循环驱动)。
         * 相同值重复上报会被 StateFlow 的相等性去重, 无需调用方节流。
         */
        fun reportHealth(
            verified: Boolean,
            failedStep: HealthStep?,
        ) {
            updateState { it.copy(verified = verified, failedStep = failedStep) }
        }

        /**
         * 建连**早期**失败 (发生在 [connect] 之前) 的终态发布。
         *
         * 必须由 SshVpnService 在资源清理**之后**调用: Failed 会触发失败观察者,
         * 先发会让它在旧 TUN 还在时再拆一次。补这一帧是为了让 UI 不再永久停在 Connecting。
         */
        fun reportConnectFailure(step: HealthStep?) {
            updateState { connectFailureState(it, step) }
            AppMetrics.summaryOnce().takeIf { it.isNotEmpty() }?.let { addLog(it, LogLevel.INFO) }
        }

        /**
         * 分阶段健康评估 (与端到端探测同节奏, SshVpnService 驱动): 补探测器探不到的
         * TUN 写回 / DNS 回程 / 本地 SOCKS 转发三段盲区。窗口增量在 [StageHealthEvaluator] 内。
         */
        fun evaluateStageHealth(): HealthStep? =
            stageEvaluator.evaluate(
                StageCounters.snapshot(
                    packetLoopActive = packetLoopJob?.isActive == true,
                    dnsQueries = dnsInterceptor.queriesIntercepted.get(),
                ),
            )

        /**
         * 附加出口健康巡检 (15s 一次, 与 `runHealthProbe` 同节拍)。
         *
         * 只改 `ActiveExit.health` 与日志: 新连接的选择**已经**按 `plugin.isHealthy` 判定
         * (见 `TcpStateMachine.selectExit`), 所以这里不会改变任何连接的走向 —— 它负责的是
         * "让状态可见 + 恢复有节拍", 否则快照里永远只有 `Ready`。
         */
        suspend fun evaluateExitHealth() {
            val routing = routingTableStore.current()
            if (!routing.enabled) return
            val now = System.currentTimeMillis()
            val candidates =
                tunnelManager
                    .exitsSnapshot()
                    .filter { it.id != ExitId.DEFAULT && ExitHealthEvaluator.shouldProbe(it.health) }
            if (candidates.isEmpty()) return
            // 饱和时探测本身会排队/回环失败 → 假降级; 本轮跳过, 保持原状态
            if (sshIoDispatcher.isSaturated()) return
            val endpoint = settingsDataStore.probeUrl.first() ?: ConnectivityProber.DEFAULT_ENDPOINT
            // 同一节拍内并发探测 (设计 §9.3): 串行 4×3s 会把主探活挤出 15s 节拍
            val results =
                coroutineScope {
                    candidates
                        .map { exit ->
                            async {
                                val port = exit.plugin.localSocksPort
                                if (port <= 0) {
                                    null
                                } else {
                                    withTimeoutOrNull(EXIT_PROBE_TIMEOUT_MS) {
                                        ConnectivityProber(port, exit.plugin.socksAuth, endpoint).probe()
                                    }
                                }
                            }
                        }.awaitAll()
                }
            for ((index, exit) in candidates.withIndex()) {
                val probe = results[index] ?: continue // 超时/没有端口: 本轮不判, 保持原状态
                val healthy = probe is ConnectivityProber.Result.Ok && exit.plugin.isHealthy
                val decision =
                    ExitHealthEvaluator.decide(
                        current = exit.health,
                        healthy = healthy,
                        lastProbeOkAt = exit.lastProbeOkAt,
                        now = now,
                    )
                exit.lastProbeOkAt = decision.lastProbeOkAt
                if (decision.health != exit.health) {
                    exit.health = decision.health
                    exit.degradedSince = if (decision.health == ExitHealth.Degraded) now else 0L
                    // A 批的显式发布入口: DEGRADED/RECOVERED 也会经下面的 noteDegraded/
                    // noteRecovered 各发布一次 (幂等, 只是多一次 ≤5 条的快照列表); 这里补的是
                    // "health 变了但 change 仍为 NONE" 的窗口, 否则 chip 停在旧健康态。
                    tunnelManager.publishExitsNow()
                }
                when (decision.change) {
                    ExitHealthChange.DEGRADED -> {
                        val reason = (probe as? ConnectivityProber.Result.Failed)?.reason ?: "SSH 池无活口"
                        tunnelManager.noteDegraded(exit.id, reason)
                        addLog("出口 ${exit.id} 不可用 · 已降级 ($reason), 新连接回退主出口", LogLevel.WARNING)
                    }
                    ExitHealthChange.RECOVERED -> {
                        tunnelManager.noteRecovered(exit.id)
                        addLog("出口 ${exit.id} 已恢复 · 新连接重新按规则派发", LogLevel.SUCCESS)
                    }
                    ExitHealthChange.NONE -> Unit
                }
            }
        }

        /** 上报隧道出口 IP (探测成功后经 IP 回显取回); UI 断开时自行降级为占位符。 */
        fun reportExitIp(exitIp: String?) {
            updateState { it.copy(exitIp = exitIp) }
        }

        /** 上报连接流程阶段 (SshVpnService 在 TUN 建立前调用; connect() 内部步骤自行推进 TUNNEL/CONFIG)。 */
        fun reportConnectStage(stage: ConnectStage) {
            updateState { it.copy(status = VpnState.VpnStatus.Connecting, connectStage = stage) }
        }

        private fun updateState(block: (VpnState) -> VpnState) {
            _vpnState.update(block)
        }
    }
