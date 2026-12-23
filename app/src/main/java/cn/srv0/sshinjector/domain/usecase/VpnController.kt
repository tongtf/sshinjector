package cn.srv0.sshinjector.domain.usecase

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGate
import cn.srv0.sshinjector.data.remote.ssh.PendingHostKeyTrust
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.ConnectionStats
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.obs.LogLine
import cn.srv0.sshinjector.domain.vpn.AdBlocker
import cn.srv0.sshinjector.domain.vpn.AppIdentity
import cn.srv0.sshinjector.domain.vpn.CidrRoute
import cn.srv0.sshinjector.domain.vpn.ConnectionBudgetHolder
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.GfwListMatcher
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.ResourceContext
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.StageHealthEvaluator
import cn.srv0.sshinjector.domain.vpn.TunWriter
import cn.srv0.sshinjector.domain.vpn.VpnNetwork
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** 每包级 DEBUG 日志门: 开启后才进应用内日志, 否则只走 logcat (防刷穿 replay 缓存)。 */
internal val IS_DEBUG = Log.isLoggable("VpnController", Log.DEBUG)

/**
 * VPN 控制器 - 管理 VPN 连接的完整生命周期
 * 协调隧道插件、DNS 拦截、数据包处理
 *
 * 2026-12-22 拆分后本文件只保留生命周期/状态门面、日志转发壳与会话清理核心段;
 * 应用内日志的真实出口已下沉到 [AppLogHub] (本类只保留同名转发, 调用点不变)。
 * 同包协作者: `VpnTunIo` (TUN 读写/包循环) / `VpnStatsPublisher` (统计与快照) /
 * `VpnResourceController` (资源档位/看门狗) / `VpnExitCoordinator` (附加出口) /
 * `VpnRoutePlanner` (路由/系统 DNS) / `VpnPacketRouting` (旁路判定/DNS 绕过转发) /
 * `VpnSessionLifecycle` (connect 装配)。
 */
@Singleton
class VpnController
    @Inject
    @Suppress("LongParameterList") // 会话装配点: 各协作者都是单例, 拆 holder 只会把参数换个地方堆
    constructor(
        internal val tunnelManager: TunnelManager,
        internal val packetProcessor: PacketProcessor,
        internal val dnsInterceptor: DnsInterceptor,
        internal val adBlocker: AdBlocker,
        internal val settingsDataStore: VpnSettingsStore,
        internal val domainListManager: DomainListManager,
        internal val adBlockManager: AdBlockManager,
        internal val connectionBudgetHolder: ConnectionBudgetHolder,
        internal val serverRepository: ServerRepository,
        internal val routingTableStore: RoutingTableStore,
        internal val proxyExitRepository: ProxyExitRepository,
        internal val domainStats: DomainStatsStore,
        internal val sshIoDispatcher: SshIoDispatcher,
        internal val appIdentity: AppIdentity,
        @ApplicationContext internal val context: Context,
        internal val resource: ResourceContext,
        /**
         * 首次信任确认闸门 (UI 端口)。null 只出现在单测/未接线装配里: 此时未知主机 fail closed。
         * 默认值让测试夹具无需改动即可构造 (生产由 Hilt 注入 `HostKeyTrustModule` 的单例)。
         */
        internal val hostKeyTrustGate: HostKeyTrustGate? = null,
    ) : CoroutineScope by CoroutineScope(Dispatchers.IO + SupervisorJob()) {
        @Volatile internal var vpnInterface: FileDescriptor? = null

        /** 最近一次 PSS 采样 (MB), 进快照资源节。 */
        @Volatile internal var lastPssMb: Int = 0

        /** 看门狗是否处于"已收紧"状态 (滞回用: 92% 收紧 / 80% 恢复)。 */
        @Volatile internal var watchdogTightened = false

        @Volatile internal var inputStream: FileInputStream? = null

        @Volatile internal var outputStream: FileOutputStream? = null

        // 健康线程在 stats/健康环里读它算 packetLoopActive, 不加 @Volatile 会读到陈旧 Job
        // → 虚假 TUN FAIL (需连续 2 窗才降级, 影响小但不该有)
        @Volatile internal var packetLoopJob: Job? = null

        // @Volatile: 旁路 DNS 线程要读它判会话代际; 64KB 读缓冲来自 main 的 2.5G 优化
        @Volatile internal var tunGeneration = 0L
        internal val readBuffer: ByteBuffer = ByteBuffer.allocate(65536).order(ByteOrder.BIG_ENDIAN)

        // 分阶段健康 (TUN/DNS/转发三段): 端到端探测探不到的盲区由它补
        internal val stageEvaluator = StageHealthEvaluator()

        // F12-i: TUN 读连续失败计数 (成功读取即清零), 防止死流 fd 的无退避忙循环
        @Volatile internal var consecutiveReadFailures = 0

        // 热点路径只累加原子计数, 由 statsFlushLoop 节流发布到 connectionStats。
        // 方向语义 (勿再弄反 —— 弄反过一次, 导致"上行是下行 12 倍"的误判):
        //   bytesDownCounter = 写 TUN = 隧道下行 (远端 → 应用), 在 writeToTun 累加;
        //   bytesUpCounter   = 读 TUN = 隧道上行 (应用 → 远端), 在 packetLoop 累加。
        internal val bytesDownCounter: AtomicLong = AtomicLong(0)
        internal val bytesUpCounter: AtomicLong = AtomicLong(0)
        internal val packetsSentCounter: AtomicLong = AtomicLong(0)
        internal val packetsReceivedCounter: AtomicLong = AtomicLong(0)

        // 数据面快照的上一窗口基线 (用于算速率)
        internal var lastSnapshotUp = 0L
        internal var lastSnapshotDown = 0L
        internal var lastSnapshotAtMs = 0L

        /** TUN 写出口 (单写者)。null = 当前无出口 (未连接/正在重建)。 */
        @Volatile internal var tunWriter: TunWriter? = null

        /** 因写队列满被丢弃的**控制包** (SYN-ACK/ACK/关闭包); 客户端会重传, 但连续增长说明 TUN 写跟不上。 */
        internal val droppedTunControlPackets: AtomicLong = AtomicLong(0)
        internal val droppedTunControlBytes: AtomicLong = AtomicLong(0)

        /** 一次 TUN 读取里没能解析成包的残留字节 (批量读取路径的监控点)。 */
        internal val trailingBytesDropped: AtomicLong = AtomicLong(0)

        /** TUN 接口为空时被整包跳过的计数 —— 隧道看似在线但流量全被吞, 必须进快照可见。 */
        internal val droppedNoTun: AtomicLong = AtomicLong(0)

        // 用于 SYSTEM 模式 DNS 绕过的 socket 保护函数。
        // @Volatile (I-2): 由 SshVpnService 在 connect 前注入, 而 DNS bypass 线程在 executor 上读它
        // —— 不加 @Volatile 时那条线程可能永远看不到注入值, 查询落回 VPN 回环 (静默 5s 超时)。
        @Volatile internal var protectDatagramChannel: ((DatagramSocket) -> Boolean)? = null

        // F1: TCP 用户态直连的 protect (必须在 connect 前调用, 由 SshVpnService 注入)
        @Volatile private var protectTcpSocket: ((java.net.Socket) -> Boolean)? = null

        /** SYSTEM 模式 DNS 绕过转发器 (转发逻辑与线程池见 [VpnPacketRouting])。 */
        internal val dnsBypassForwarder =
            VpnPacketRouting(
                packetProcessor = packetProcessor,
                writeToTun = { data -> writeToTun(data) },
                currentGeneration = { tunGeneration },
                protectDatagramChannel = { protectDatagramChannel },
                log = { message, level -> addLog(message, level) },
            )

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
        internal val reconcilerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            // TCP bypass 策略实时读 excludedRoutes/transportMode (无需随配置变化重挂)
            packetProcessor.setTcpBypass(::shouldBypassTcp) { socket -> protectTcpSocket?.invoke(socket) ?: false }
            // 出口对账: 服务器删除会由外键级联删掉 proxy_exits, 但运行中的隧道对象不会自己消失。
            // 不回收就是"端口 + 3 条 SSH 会话"跨会话泄漏, 而且新连接仍可能被派发到它。
            startExitReconciliation()
        }

        suspend fun adBlockMatcherSnapshot(): GfwListMatcher = adBlockMatcherSnapshotFromSources()

        /**
         * 名单改变后重编译广告 matcher, 让规则**无需重连**即时生效 (设计 §8.2)。
         *
         * 未连接时只落库 (DataStore 已写) 并记 INFO —— 不是错误: 下次连接 [loadAdBlockRules] 自然带上。
         */
        suspend fun reloadAdBlockRules() {
            reloadAdBlockRulesInternal()
        }

        fun setProtectTcpFunction(protectSocket: ((java.net.Socket) -> Boolean)?) {
            addLog(">>> [VpnController] setProtectTcpFunction 被调用", LogLevel.DEBUG)
            protectTcpSocket = protectSocket
        }

        // 只读暴露: 注入者 (ViewModel/Service) 只允许 collect/读 value, 状态真相只由本类更新
        private val _vpnState = MutableStateFlow<VpnState>(VpnState())
        val vpnState: StateFlow<VpnState> = _vpnState.asStateFlow()
        internal val mutableConnectionStats = MutableStateFlow<ConnectionStats>(ConnectionStats())
        val connectionStats: StateFlow<ConnectionStats> = mutableConnectionStats.asStateFlow()

        /**
         * 等待用户确认的主机密钥 (首次信任); 没有请求时为 null。
         *
         * 直接委托 [HostKeyTrustGate.pending]: 状态活在进程级单例里, Activity 重建后对话框
         * 仍然能拿到同一个请求 (requestId 不变, 迟到答案由闸门丢弃)。
         */
        val pendingHostKeyTrust: StateFlow<PendingHostKeyTrust?> =
            hostKeyTrustGate?.pending ?: MutableStateFlow<PendingHostKeyTrust?>(null).asStateFlow()

        /** 「信任并连接」: 只接受当前请求 id, 迟到/重复答案返回 false。 */
        fun approveHostKeyTrust(requestId: Long): Boolean = hostKeyTrustGate?.approve(requestId) == true

        /** 「取消连接」: 语义同 [approveHostKeyTrust], 结果反向。 */
        fun rejectHostKeyTrust(requestId: Long): Boolean = hostKeyTrustGate?.reject(requestId) == true

        /**
         * 取消所有等待中的主机密钥确认 (断开 / 强制断开 / 服务销毁路径)。
         *
         * **必须在等 `connectMutex` 之前调用**: 正在等确认的 connect 正持有那把锁, 先等锁
         * 再取消就是互相等待 (只能等 120s 超时)。取消后 `check()` 立即返回非 OK, KEX 中止。
         */
        fun cancelPendingHostKeyTrust() {
            hostKeyTrustGate?.cancelAll()
        }

        /**
         * 应用内日志流 (replay=500: 日志界面未打开时保留最近 500 条, 打开即回放)。
         *
         * 唯一出口是 [AppLogHub] —— 本属性只是给 `LogViewModel` 的转发壳, 与静态
         * [VpnController.appLog] / [VpnController.appLogThrottled] 共用同一条流。
         */
        val logFlow: SharedFlow<LogLine> = AppLogHub.logFlow

        internal var currentServer: ServerConfig? = null

        @Volatile internal var isRunning = false

        // I-2: packetLoop (读) 与 connect/updateDnsMode (写) 在不同线程, 不加 @Volatile 时
        // 数据包循环可能长期读到空的排除路由/旧的传输模式 → 该直连的被塞进隧道 (或反之)。
        @Volatile internal var excludedRoutes: List<CidrRoute> = emptyList()

        /** 只经本字段读写 (I-2); 外部消费者一律走 [dnsInterceptor.setTransportMode]。 */
        @Volatile internal var transportMode: DnsInterceptor.DnsTransport = DnsInterceptor.DnsTransport.REMOTE

        // 白名单模式 (dnsMode=2) 的启用应用; 空名单 → DNS 退化为本地直连解析 (见 dnsTransportFor)
        @Volatile internal var whitelistPackages: List<String> = emptyList()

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
            applyWhitelistPackages(packages, whitelistEnabled)
        }

        /** 转发到 [AppLogHub.addLog] (全仓唯一落盘出口: AppMetrics 归因与写入侧时间戳都在 Hub 内完成)。 */
        fun addLog(
            message: String,
            level: LogLevel,
        ) {
            AppLogHub.addLog(message, level)
        }

        /** 清空日志 (转发到 [AppLogHub.clearLogs]; 订阅方各自的列表由 LogViewModel 同步清理)。 */
        fun clearLogs() {
            AppLogHub.clearLogs()
        }

        companion object {
            /**
             * 应用内日志 (转发到 [AppLogHub.appLog], 调用点保持不变)。
             *
             * 冷启动语义 (与旧实现的唯一差异, 已评估): 旧 sink 在 [VpnController.init] 注册,
             * 所以构造之前的静态调用是 no-op; [AppLogHub] 是进程级单例, 现在从一开始就能记。
             * 实际能触达的调用方只有 `BootReceiver` 的开机失败路径 (它不依赖本类), 差别仅是那些
             * 以前被丢弃的诊断行现在留在 replay 缓存里: 已有日志的文案/级别/节流 key/顺序全不变,
             * 节流记账仍在输出之前 (窗口语义逐字一致), 也没有任何决策面读取日志; AppMetrics 多记
             * 的冷启动失败会被 connect 的 `resetSession` 清零。
             */
            fun appLog(
                message: String,
                level: LogLevel = LogLevel.INFO,
            ) {
                AppLogHub.appLog(message, level)
            }

            /**
             * 同 [appLog], 同文案节流窗口内只记一次 (转发到 [AppLogHub.appLogThrottled])。
             *
             * 节流 key 的纪律 (动态文案必须传静态前缀) 见 [AppLogHub.appLogThrottled] 的 KDoc。
             */
            fun appLogThrottled(
                message: String,
                windowMs: Long = AppLogHub.APP_LOG_THROTTLE_MS,
                level: LogLevel = LogLevel.INFO,
                throttleKey: String = message,
            ) {
                AppLogHub.appLogThrottled(message, windowMs, level, throttleKey)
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

            /** 多出口是否在**本会话**启用 (会话级开关: 中途打开不影响 DNS 提升, 见 connect)。 */
            @Volatile internal var sessionMultiExitEnabled = false

            /** 最近一次网络切换的时间戳 (0 = 本进程还没切换过)。 */
            @Volatile private var networkSwitchAtMs: Long = 0

            /** onTrimMemory 请求的缓存裁剪 (主线程只置位, 巡检线程执行)。 */
            @Volatile internal var trimRequested = false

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

            /** 仅供单测: 清空切换窗口 (复位 [networkSwitchAtMs]; 生产代码绝不调用)。 */
            @VisibleForTesting
            internal fun resetNetworkSwitchWindowForTest() {
                networkSwitchAtMs = 0
            }

            /** 假 IP 的字符串形式 (是假 IP 才返回, 否则 null); 供引用计数表做 key。 */
            internal fun fakeIpOrNull(ip: InetAddress): String? = ip.hostAddress?.takeIf { isFakeIp(ip) }
        }

        /**
         * 启动 VPN 连接
         * 正确顺序: 隧道连接 → DNS 设置 → 数据包处理
         */
        suspend fun connect(
            server: ServerConfig,
            password: String? = null,
        ): Result<Unit> = connectSession(server, password)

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
            // 兜底断开绕过 connectMutex: 等待中的主机密钥确认必须在这里一并取消,
            // 否则被拆掉的 connect 仍会挂在确认上直到 120s 超时。
            hostKeyTrustGate?.cancelAll()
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
        fun setVpnInterface(fd: FileDescriptor) = installVpnInterface(fd)

        /**
         * 重建 TUN 接口 (白名单/模式热更新时由 VpnService 调用)
         * 关闭旧 TUN 流, 替换为新的 fd, 并重启数据包循环。SSH 隧道不受影响。
         */
        fun rebuildTunInterface(fd: FileDescriptor) {
            rebuildTunInterfaceInternal(fd)
        }

        fun isVpnRunning(): Boolean = isRunning

        /**
         * 单测钩子: 直接把控制器置为运行态, 用于只验证断开/强制清理链的用例
         * (生产运行态只由 `connect()` 置位, 走完整建连会引入 Android/TUN 依赖)。
         */
        internal fun markRunningForTest() {
            isRunning = true
        }

        fun reportHealth(
            verified: Boolean,
            failedStep: HealthStep?,
        ) {
            publishHealth(verified, failedStep)
        }

        fun reportConnectFailure(step: HealthStep?) {
            publishConnectFailure(step)
        }

        fun evaluateStageHealth(): HealthStep? = evaluateStageHealthNow()

        fun reportExitIp(exitIp: String?) {
            publishExitIp(exitIp)
        }

        fun reportConnectStage(stage: ConnectStage) {
            publishConnectStage(stage)
        }

        /** 实时更新 DNS 传输模式。 */
        suspend fun updateDnsMode() {
            updateDnsTransportMode()
        }

        /** 会话中途禁用附加出口 (UI 开关); 有活跃连接时等排空再回收, 见 [reclaimDisabledExit]。 */
        fun onExitDisabled(exitId: String) {
            reclaimDisabledExit(exitId)
        }

        /** 附加出口健康巡检 (15s 一次, 与 `runHealthProbe` 同节拍); 细节见 [evaluateExitHealthNow]。 */
        suspend fun evaluateExitHealth() {
            evaluateExitHealthNow()
        }

        /**
         * 系统内存压力回调 (SshVpnService.onTrimMemory 转发)。
         * 只做"可丢"缓存的裁剪, 不动连接 —— 系统在后台压缩内存时, 拆连接会让下载中断。
         */
        fun handleMemoryPressure(level: Int) {
            requestCacheTrim(level)
        }

        fun appUidDiagnostics(): String = appUidDiagnosticsText()

        /**
         * 把 StrictMode 累计违规 drain 成**一行** DEBUG 日志 (仅 debug 有计数)。
         * 固定 throttleKey + 会话边界调用: 不逐条写, 不挤掉 replay=500 里的数据面快照。
         */
        internal fun logStrictModeViolations(stage: String) {
            logStrictModeViolationsToLog(stage)
        }

        /**
         * F1: TCP 是否走用户态直连 (不经隧道)。
         * 排除路由命中, 或 DOMAIN_SPLIT 模式下未命中域名列表 (拿到真实 IP 而非假 IP)。
         */
        fun shouldBypassTcp(
            dstIp: InetAddress,
            @Suppress("UNUSED_PARAMETER") dstPort: Int,
        ): Boolean = computeShouldBypassTcp(dstIp, excludedRoutes, transportMode)

        fun writeToTun(data: ByteArray): Boolean = writePacketToTun(data)

        internal fun updateState(block: (VpnState) -> VpnState) {
            _vpnState.update(block)
        }
    }
