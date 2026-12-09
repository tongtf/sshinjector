package cn.srv0.sshinjector.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.ServiceCompat
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.ConnectIntent
import cn.srv0.sshinjector.domain.vpn.ConnectivityProber
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.domain.vpn.HealthTracker
import cn.srv0.sshinjector.domain.vpn.NetworkReconnectPolicy
import cn.srv0.sshinjector.domain.vpn.PoolFailReconnectDecision
import cn.srv0.sshinjector.domain.vpn.VpnNetwork
import cn.srv0.sshinjector.domain.vpn.connectIntent
import cn.srv0.sshinjector.domain.vpn.decidePoolFailReconnect
import cn.srv0.sshinjector.domain.vpn.effectiveWhitelist
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.ui.StatusDisplay
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import cn.srv0.sshinjector.domain.model.VpnState as DomainVpnState

@AndroidEntryPoint
@Suppress("TooManyFunctions") // 连接/断开/重连/重建/健康/通知/白名单观察各一组, 拆走是独立重构
class SshVpnService : VpnService() {
    @Inject lateinit var vpnController: VpnController

    @Inject lateinit var serverRepository: ServerRepository

    @Inject lateinit var settingsDataStore: SettingsDataStore

    @Inject lateinit var jschSshClient: cn.srv0.sshinjector.data.remote.ssh.JschSshClient

    @Inject lateinit var tunnelManager: TunnelManager

    @Volatile private var vpnInterface: ParcelFileDescriptor? = null

    // SupervisorJob: 某个 launch 逃逸异常只取消该协程, 不连坐健康监测/状态镜像/池失败重连
    // (普通 Job 下兄弟协程全部被取消, 且 UI 仍显示已连接, 无任何可见迹象)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var currentServer: ServerConfig? = null
    private var notificationManager: NotificationManager? = null
    private var whitelistObserverJob: kotlinx.coroutines.Job? = null
    private var connectivityManager: ConnectivityManager? = null

    /**
     * 重连在途时到达的"切换服务器"请求: 由 [autoReconnect] 收尾时消费, 避免静默丢弃。
     * **生产者 ([switchServer]) 与消费者 ([autoReconnect] 的 finally) 都必须在
     * [reconnectLock] 内读写** —— 否则"读到 reconnecting=true → 收尾置 false 并排空 →
     * 生产者随后才入队"会让切换请求永久滞留 (旧实现的 TOCTOU)。
     */
    @Volatile private var pendingSwitch: ServerConfig? = null

    private var reconnectJob: Job? = null

    private val reconnectLock = Any()

    /** 已排定的重连时刻 (0 = 无); 用于"只提前不推后"的去抖合并。 */
    @Volatile private var reconnectDeadline = 0L

    // 重连互斥标志: compareAndSet 原子占位 (旧版 @Volatile check-then-set 有竞态,
    // 池失败/网络切换/解锁三个触发源可同时通过检查), 读取仍走 isReconnecting 属性
    private val reconnecting = AtomicBoolean(false)
    private val isReconnecting: Boolean get() = reconnecting.get()

    // 池失败触发的重连已排队/进行中: 该失败的收尾由重连负责, vpnState=Failed 的
    // 观察者据此跳过 disconnect — 否则两个协程竞态, disconnect 拆掉刚重建的会话
    @Volatile private var poolFailReconnectPending = false

    // 物理网络切换判定 (纯逻辑, 可单测): 顺序语义 = 闸门 → 去重 → 延迟,
    // **闸门必须在去重之前**, 被闸掉的事件不消费去重状态 (审计 P1-6 / Failed 恢复)。
    // **不要**再用 activeNetwork 过滤 —— VPN 起来后它就是本 VPN 的 TUN, 会把
    // "打开 Wi-Fi (新增默认, 蜂窝仍在)" 这类只有新增的切换全部丢掉 (真机回归)。
    private val networkReconnect = NetworkReconnectPolicy()

    @Volatile private var lastPoolFailReconnectAt = 0L

    // 退避窗口内被挡下的池失败重连补跑任务 (去重: 只允许一个在排)
    private var poolFailRetryJob: Job? = null

    private val cleanupScope = CoroutineScope(Dispatchers.IO)

    val serviceVpnState = MutableStateFlow<DomainVpnState>(DomainVpnState())

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
        observeVpnControllerState()
        observeJschConnectionState()
        registerNetworkCallback()
        registerUnlockReconnectReceiver()
    }

    /**
     * 监听系统解锁广播:用户通过生物识别/锁屏密码鉴权后,若 SSH 连接已断
     * (hasUnhealthySession),立即触发一次重连。
     * 解决『锁屏期 Keystore 拒签导致重连失败』后的即时恢复 —— 无需等待 keepAlive 周期，
     * 也绕过 isConnectedFlag 在假连接状态下不会置 false、UI 一直显示已连接的问题。
     */
    private val unlockReconnectReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                try {
                    // 解锁后先补一次端到端探测 (锁屏期隧道可能已死但未被 keepAlive 发现)
                    triggerHealthProbeNow()
                    if (jschSshClient.hasUnhealthySession()) {
                        Log.d("SshVpnService", "ACTION_USER_PRESENT: ssh unhealthy, reconnecting")
                        // 与网络切换同一套闸门: 连接中/已在重连时不再叠一次重连 (会拆掉刚建好的会话)
                        scope.launch {
                            if (canReconnectOnNetworkChange()) autoReconnect()
                        }
                    }
                } catch (e: Exception) {
                    Log.e("SshVpnService", "ACTION_USER_PRESENT handler failed", e)
                    VpnController.appLogThrottled(
                        "解锁重连处理失败 — ${e::class.simpleName}:${e.message}",
                        level = LogLevel.WARNING,
                        throttleKey = "解锁重连处理失败",
                    )
                }
            }
        }

    private fun registerUnlockReconnectReceiver() {
        try {
            // RECEIVER_NOT_EXPORTED: 只收系统广播 (ACTION_USER_PRESENT), 防同设备其他应用伪造解锁事件触发重连
            registerReceiver(
                unlockReconnectReceiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                Context.RECEIVER_NOT_EXPORTED,
            )
        } catch (e: Exception) {
            Log.e("SshVpnService", "Failed to register ACTION_USER_PRESENT receiver", e)
            VpnController.appLogThrottled(
                "解锁重连接收器注册失败 — ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "解锁接收器注册失败",
            )
        }
    }

    // ---- 连通性健康监测 (spec: 2026-09-30-connectivity-health) ----

    private var healthJob: Job? = null

    // 事件触发 (网络切换/解锁) 的在飞探测任务: stopHealthMonitor 必须一并取消
    private var eventProbeJob: Job? = null
    private val healthTracker = HealthTracker()

    /** 上次上报的故障步骤; 变化时写入应用内日志 (每 15s 评估, 不刷屏)。只在 this 监视器内读写。 */
    private var lastReportedStep: HealthStep? = null

    /**
     * 出口 IP 每会话已尝试轮数。候选端点全不可达时不每 15s 重试 (每次都要开 SSH 通道,
     * 且纯展示项): 试满 [MAX_EXIT_IP_FETCH_ATTEMPTS] 轮就放弃并写一条 INFO。
     * 周期探测与事件触发探测可能并发, 必须原子占配额 (旧的非原子读改写会越过上限)。
     */
    private val exitIpFetchAttempts = AtomicInteger(0)

    /**
     * 出口 IP 取证的**在途单飞**标记 (0 = 空闲, 1 = 取证中)。
     *
     * 配额 CAS 只封顶轮数, 不阻止两轮并发发起: 周期探测与事件触发探测同一时刻都看到
     * `exitIp == null` 时会各开一次 `fetchExitIp` (多轮 SSH 通道 + 重复回显请求)。
     * 抢占失败的这一轮直接跳过, 由在途的那次写结果。
     */
    private val exitIpFetchInFlight = AtomicInteger(0)

    /**
     * 健康监测会话代际: 每次 [stopHealthMonitor] 自增 (断开/重连/新会话开始都会经过它),
     * 因此一定**先于** [startHealthMonitor] 里的 [exitIpFetchAttempts] 清零。
     *
     * 场景: 上个会话的取证在飞 → 断开/重连 → 新会话把 attempts 归零 → 旧请求此时才返回,
     * 把上一个会话的出口 IP 写进新会话 (UI 显示错误出口, 且新会话因 `exitIp != null` 不再取证)。
     * 取证开始时捕获代际, 回写前复查 —— 不匹配即丢弃结果。
     */
    private val exitIpSessionGeneration = AtomicInteger(0)

    /**
     * 连接刚建立 → 未验证 (UI 显示"网络验证中"): 立即探测 + 15s 周期循环。
     * 探测失败只降级显示 (spec D3), 自动重连仍走解锁/网络切换/keepAlive 既有钩子。
     */
    private fun startHealthMonitor(config: ServerConfig) {
        stopHealthMonitor()
        healthTracker.reset()
        resetReportedHealthStep()
        exitIpFetchAttempts.set(0)
        vpnController.reportHealth(verified = false, failedStep = null)
        healthJob =
            scope.launch {
                while (true) {
                    runHealthProbe(config)
                    delay(HEALTH_PROBE_INTERVAL_MS)
                }
            }
    }

    private fun stopHealthMonitor() {
        // 作废所有在飞的出口 IP 取证: 断开/重连/新会话开始时旧请求必须丢弃 (见 exitIpSessionGeneration)
        exitIpSessionGeneration.incrementAndGet()
        healthJob?.cancel()
        healthJob = null
        // 事件触发 (网络切换/解锁) 的在飞探测也必须一并取消: 断开/重连瞬间残留的探测
        // 会在新会话上写 healthTracker/reportMergedHealth, 带来陈旧 failedStep
        eventProbeJob?.cancel()
        eventProbeJob = null
    }

    /** 事件触发 (网络切换/解锁): 立即补一次探测, 不打断周期循环、不重置计数。 */
    private fun triggerHealthProbeNow() {
        val config = currentServer ?: return
        if (healthJob?.isActive != true) return
        eventProbeJob?.cancel()
        eventProbeJob = scope.launch { runHealthProbe(config) }
    }

    private suspend fun runHealthProbe(config: ServerConfig) {
        var stageStep: HealthStep? = null
        try {
            val endpoint = settingsDataStore.probeUrl.first() ?: ConnectivityProber.DEFAULT_ENDPOINT
            // 插件由工厂按出口创建, 不再有"DI 里的未连接实例"兜底 → 可能为 null。
            // 探活只在连接成功后启动, 正常不会走到这里; 跳过本轮而不是拿空凭据去探测 (那会误判 PROXY 失败)。
            val plugin = tunnelManager.getActiveOrFallback()
            if (plugin == null) {
                Log.d("SshVpnService", "health probe skipped: no active tunnel plugin")
                return
            }
            val prober =
                ConnectivityProber(
                    // 用插件**实际监听**的端口: 多出口时每条出口的端口可能不同,
                    // 拿配置里的端口去探测会打到别的出口 (或没人监听) → 假 PROXY 失败。
                    // 插件尚未绑定 (0) 时回退配置值, 与改造前逐字一致。
                    socksPort = plugin.localSocksPort.takeIf { it > 0 } ?: config.socksPort,
                    socksAuth = plugin.socksAuth,
                    endpointUrl = endpoint,
                )
            // 切换窗口内不探测: 此刻本地代理/隧道正在拆除重建, 探测必然失败且**不是故障**。
            // 旧实现把这条失败记成 WARNING + failedStep, 于是每次网络切换后 UI 都闪一次
            // "连接异常 · 服务器连接", 故障归因里也多一类 (2026-12-09 真机日志 18:03:41)。
            // 切换窗口内不探测 (此刻本地代理/隧道正在拆除重建, 探测必然失败且**不是故障**),
            // 但只等到窗口结束就补探一次: 直接 return 会让下一次探测再等满一个 15s 周期,
            // 首次真实探测被推到切网后 ~30s, UI 一直停在"网络验证中"(OCR 2026-12-09)。
            val switchRemainingMs = VpnController.networkSwitchWindowRemainingMs()
            if (switchRemainingMs > 0) {
                Log.d("SshVpnService", "health probe deferred ${switchRemainingMs}ms: network switch")
                delay(switchRemainingMs.coerceAtMost(HEALTH_PROBE_INTERVAL_MS))
            }
            val result = prober.probe()
            // 探测期间刚好发生切换 (in-flight): 结果不可信, 丢弃而不是记成故障
            if (VpnController.isNetworkSwitchWindow()) {
                Log.d("SshVpnService", "health probe discarded: network switch started mid-probe")
                return
            }
            // 分阶段健康在探测**之后**取样: 先取会让结论恒滞后一个周期 (探测耗时数秒,
            // 期间的 TUN/DNS/转发故障要等下个 15s 才反映; 降级又要求连续 2 窗口 = 体感 30s+)
            stageStep = vpnController.evaluateStageHealth()
            // 附加出口健康 (只改状态/日志, 不影响已建立的连接)
            vpnController.evaluateExitHealth()
            // SSH 池已知不健康是直接事实: 首败即降级并归因到 SSH, 不必等探测连败凑次数
            val sshOk = jschSshClient.isConnected() && !jschSshClient.hasUnhealthySession()
            when (result) {
                is ConnectivityProber.Result.Ok -> {
                    healthTracker.onSuccess()
                    // 出口 IP: 探测成功说明通道可用, 未取回时顺带回显取一次 (会话级, 成功后不再发请求)。
                    // 单飞 + 原子配额 + 会话代际三重保护, 避免并发重复取证或把旧会话结果写进新会话。
                    fetchExitIpIfNeeded(prober)
                    Log.d("SshVpnService", "health probe ok (verified)")
                }
                is ConnectivityProber.Result.Failed -> {
                    val step = if (!sshOk) HealthStep.SSH else result.step
                    healthTracker.onFailure(step, immediate = !sshOk)
                    Log.w("SshVpnService", "health probe failed: step=$step reason=${result.reason}")
                    VpnController.appLogThrottled(
                        "网络探测失败 · ${getString(step.labelRes)} — reason: ${result.reason}",
                        level = LogLevel.WARNING,
                        throttleKey = "网络探测失败",
                    )
                }
            }
            reportMergedHealth(stageStep)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // 探测自身异常 (如读配置失败) 不影响连接, 只记日志; 分阶段归因仍上报
            Log.e("SshVpnService", "health probe error: ${e.message}")
            VpnController.appLogThrottled(
                "健康探测自身异常 — ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "健康探测自身异常",
            )
            if (stageStep != null) reportMergedHealth(stageStep)
        }
    }

    /**
     * 合并上报: 分阶段故障优先于探测归因 (两者都无则健康)。
     * verified 只有在探测通过且分阶段无故障时才为 true — 状态卡以此区分
     * 「已连接 / 网络验证中 / 连接异常 · <步骤>」。步骤变化时同步写应用内日志
     * (logcat 之外用户唯一可见的诊断面), 便于无 adb 现场归因。
     *
     * 周期探测与事件触发探测可能并发调用: @Synchronized 修 lastReportedStep 的读改写竞态。
     */
    @Synchronized
    private fun reportMergedHealth(stageStep: HealthStep?) {
        val failedStep = stageStep ?: healthTracker.failedStep
        val verified = healthTracker.verified && stageStep == null
        if (failedStep != lastReportedStep) {
            if (failedStep == null) {
                vpnController.addLog("网络健康已恢复", LogLevel.SUCCESS)
            } else {
                val source = if (stageStep != null) "分阶段" else "端到端探测"
                vpnController.addLog(
                    "连接异常 · ${getString(failedStep.labelRes)} (来源: $source)",
                    LogLevel.WARNING,
                )
            }
            lastReportedStep = failedStep
        }
        vpnController.reportHealth(verified, failedStep)
    }

    /** [lastReportedStep] 的复位与 [reportMergedHealth] 共用同一把 (this) 监视器。 */
    @Synchronized
    private fun resetReportedHealthStep() {
        lastReportedStep = null
    }

    /**
     * 出口 IP 取证 (会话级, 成功一次即停): 单飞 + 配额 + 代际三重闸门。
     *
     * 1. **单飞** ([exitIpFetchInFlight]): 周期探测与事件触发探测并发时只有一轮真正发请求;
     * 2. **配额** ([reserveExitIpFetchAttempt]): 端点全不可达时不无限重试, 最多
     *    [MAX_EXIT_IP_FETCH_ATTEMPTS] 轮;
     * 3. **代际** ([exitIpSessionGeneration]): 回写结果前复查会话是否已切换 —— 旧会话的
     *    在飞请求不能把出口 IP 写进新会话。
     *
     * 调用点已确认探测成功; 本函数自身不抛异常 (fetchExitIp 内部已兜底), 失败只记 INFO。
     */
    private suspend fun fetchExitIpIfNeeded(prober: ConnectivityProber) {
        if (vpnController.vpnState.value.exitIp != null) return
        if (!exitIpFetchInFlight.compareAndSet(0, 1)) return
        try {
            val generation = exitIpSessionGeneration.get()
            val attempt = reserveExitIpFetchAttempt()
            // 配额可能落在"会话已切换"之后 (否则会白白消耗新会话的一轮): 再复查一次代际
            if (attempt <= 0 || generation != exitIpSessionGeneration.get()) return
            val exitIp = prober.fetchExitIp()
            // 会话已切换 (断开/重连): 结果属于上一个会话, 丢弃 (也不能写失败日志)
            if (generation != exitIpSessionGeneration.get()) return
            if (exitIp != null) {
                // 单飞保证这里通常仍为 null; 复查一次防"事件探测刚落库"的竞态覆盖
                if (vpnController.vpnState.value.exitIp == null) {
                    vpnController.reportExitIp(exitIp)
                    Log.d("SshVpnService", "exit ip: $exitIp")
                }
            } else if (attempt >= MAX_EXIT_IP_FETCH_ATTEMPTS) {
                // 只有最后一轮失败才写一条 INFO (并发探测不会重复打印)
                vpnController.addLog(
                    "出口 IP 获取失败 · 回显端点均不可达 — 不影响隧道",
                    LogLevel.INFO,
                )
            }
        } finally {
            exitIpFetchInFlight.set(0)
        }
    }

    /**
     * 原子占用一次出口 IP 取证配额: 返回本次轮次 (1-based), 已满返回 0 (不再递增)。
     * 周期探测与事件触发探测跑在不同协程, 非原子读改写会让轮数越过上限并多发请求。
     */
    private fun reserveExitIpFetchAttempt(): Int {
        while (true) {
            val current = exitIpFetchAttempts.get()
            if (current >= MAX_EXIT_IP_FETCH_ATTEMPTS) return 0
            if (exitIpFetchAttempts.compareAndSet(current, current + 1)) return current + 1
        }
    }

    /** 连接期失败 → 步骤归因 (spec D4): 按异常消息映射, 与运行期探测共用 HealthStep。 */
    private fun mapConnectFailureToStep(message: String?): HealthStep {
        val m = message ?: return HealthStep.SSH
        return when {
            m.contains("Auth fail", ignoreCase = true) -> HealthStep.AUTH
            m.contains("establish", ignoreCase = true) ||
                m.contains("interface", ignoreCase = true) ||
                m.contains("tun", ignoreCase = true) -> HealthStep.TUN
            m.contains("proxy", ignoreCase = true) ||
                m.contains("socks", ignoreCase = true) ||
                m.contains("in use", ignoreCase = true) ->
                HealthStep.PROXY
            m.contains("dns", ignoreCase = true) -> HealthStep.DNS
            else -> HealthStep.SSH
        }
    }

    /**
     * 系统内存压力: 只裁缓存 (DNS 应答缓存/映射表 LRU/域名统计), 不拆连接。
     * 后台下载时被拆连接 = 用户可见中断, 而缓存本就可以重建。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        try {
            vpnController.handleMemoryPressure(level)
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            null -> {
                // F12-f: 系统回收后 START_STICKY 重启传 null intent —— 无 action 不做事,
                // 立即 stopSelf 防止空转重启 (也避免未 startForeground 的 5s 超时)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                // 必须立即启动前台服务，否则会崩溃
                val notification =
                    buildNotification(
                        ServerConfig(
                            name = "SSHInjector",
                            host = "",
                            username = "",
                            keyAlias = "",
                        ),
                        connectingLabel(),
                    )
                startForegroundCompat(notification)

                val serverId = intent.getLongExtra(EXTRA_SERVER_ID, -1)
                scope.launch { connect(serverId) }
            }
            ACTION_DISCONNECT -> {
                scope.launch { disconnect() }
            }
            ACTION_FORCE_DISCONNECT -> {
                // UI 兜底 (断开卡 Disconnecting 超时): 与 connect/autoReconnect 同持
                // connectMutex 串行执行 — 旧实现从 UI 直调 forceReset 绕过本锁,
                // 会与持锁的重连半途交错 (刚建好的新会话被拆掉一半)
                scope.launch { forceDisconnect() }
            }
            ACTION_REBUILD -> {
                scope.launch { rebuildVpnInterface() }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        Log.d("SshVpnService", "onRevoke called")
        // 系统回收 VPN (非用户意图): 保留 lastServerId, 重启后仍可续连
        scope.launch { disconnect(userInitiated = false) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d("SshVpnService", "onTaskRemoved called")
        scope.launch { disconnect() }
    }

    override fun onDestroy() {
        // 每个 unregister 单独 try: 任一抛异常 (如注册阶段失败后 unregister) 不得
        // 跳过后面的取消/清理 (scope.cancel 与 cleanupScope 里的会话拆除)
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(unlockReconnectReceiver)
        } catch (_: Exception) {
        }
        whitelistObserverJob?.cancel()
        cancelPendingReconnect()
        poolFailRetryJob?.cancel()
        scope.cancel()
        // 系统销毁服务时（非用户主动断开）仍持有 VPN/SSH 会话,
        // 用独立 scope 完成清理, 避免会话泄漏与服务重建后状态卡死
        cleanupScope.launch {
            try {
                vpnController.disconnect()
            } catch (e: Exception) {
                Log.e("SshVpnService", "cleanup on destroy failed", e)
            }
            try {
                vpnInterface?.close()
            } catch (_: Exception) {
            }
            vpnInterface = null
            cleanupScope.cancel()
        }
        super.onDestroy()
    }

    // F12-g: 所有会话变更入口 (connect/disconnect/autoReconnect/rebuild) 串行化。
    // 死锁纪律: 已持锁的路径只能调 *Internal 变体 (connect 的 catch → disconnectInternal,
    // autoReconnect 的 catch → disconnectInternal) — Mutex 不可重入, 锁内再拿锁必死锁。
    private val connectMutex = Mutex()

    @Suppress("ThrowsCount") // 配置/establish/controller 三层各有自己的失败原因, 统一抛出后由 catch 收敛
    private suspend fun connect(serverId: Long) {
        // 已连接时点另一台服务器 = 切换, 不是静默 no-op。
        // 注意: switchServer → autoReconnect 自己会取 connectMutex, 这条快速路径必须在锁外。
        if (vpnController.isVpnRunning()) {
            when (connectIntent(true, currentServer?.id, serverId)) {
                ConnectIntent.ALREADY_CONNECTED -> {
                    vpnController.addLog("已连接该服务器 · 无需重复连接", LogLevel.INFO)
                    // onStartCommand 刚用占位文案覆盖过通知; 同值 StateFlow 不会再发事件,
                    // 必须在这里用当前真实状态恢复, 否则通知一直停在"正在连接"。
                    currentServer?.let { cfg ->
                        updateNotification(cfg, StatusDisplay.build(serviceVpnState.value, this::getString))
                    }
                    return
                }
                ConnectIntent.SWITCH -> {
                    switchServer(serverId)
                    return
                }
                ConnectIntent.CONNECT -> Unit
            }
        }
        // 进锁后必须复查: 双击 / BootReceiver 与手动点击并发时, 第二次若直接往下走,
        // 会先关掉第一次刚建好的 TUN, 再被 "VPN already running" 拒绝 → 连上又断。
        // 不同服务器的请求不能在锁内调 autoReconnect (Mutex 不可重入), 先记下、出锁后再切。
        var switchAfterUnlock: Long? = null
        connectMutex.withLock {
            if (vpnController.isVpnRunning()) {
                if (currentServer?.id == serverId) {
                    vpnController.addLog("已连接该服务器 · 无需重复连接", LogLevel.INFO)
                } else {
                    switchAfterUnlock = serverId
                }
                return@withLock
            }
            Log.d("SshVpnService", "Connecting to server $serverId")
            serviceVpnState.value = DomainVpnState(status = DomainVpnState.VpnStatus.Connecting)

            try {
                // 配置加载段: getServerById/merge/白名单查询都在此阶段 (通知由 currentServer 门保护, 状态卡直接显示)
                vpnController.reportConnectStage(ConnectStage.LOAD)
                val config: ServerConfig =
                    serverRepository.getServerById(serverId)
                        ?: throw IllegalArgumentException("Server not found")
                // 合并全局设置 (mtu/keepAlive/enableIPv6 全局优先) — 初次连接也必须用合并后的配置,
                // 否则全局覆盖只在重建/重连路径生效 (S5 的 IPv6 路由依赖它)
                val merged = mergeGlobalSettings(config)
                currentServer = merged

                val (dnsMode, allowedPackages) = whitelistSelection()
                // 供 VpnController 决定 DNS 传输策略 (空名单 → 不劫持 DNS, 见 dnsTransportFor)
                vpnController.setWhitelistPackages(allowedPackages, whitelistEnabled = dnsMode == DNS_MODE_WHITELIST)

                // 启动前台服务
                startForegroundWithNotification(merged)

                // 建立 VPN 接口 (先报阶段: 状态卡/通知从 TUN 建立起显示细分流程)
                vpnController.reportConnectStage(ConnectStage.TUN)
                val fd = establishVpnInterface(merged, allowedPackages, dnsMode)
                vpnController.setVpnInterface(fd)

                // 设置 VPN 保护函数 (用于 SYSTEM 模式 DNS 绕过)
                vpnController.setProtectFunction { socket ->
                    this.protect(socket)
                }
                // F1: TCP 用户态直连的 protect (必须在 connect 前注入, 否则直连流量回环进 TUN)
                vpnController.setProtectTcpFunction { socket -> this.protect(socket) }
                // 连接 VPN 控制器
                val result = vpnController.connect(merged, merged.password)
                if (result.isFailure) {
                    throw result.exceptionOrNull() ?: Exception("Connection failed")
                }

                serviceVpnState.value = DomainVpnState(status = DomainVpnState.VpnStatus.Connected, server = merged)
                serverRepository.setActiveServer(serverId)
                // 记录最后连接的服务器, 供开机自启 (BootReceiver) 使用
                settingsDataStore.setLastServerId(serverId)
                startHealthMonitor(merged)
                updateNotification(merged, StatusDisplay.build(serviceVpnState.value, this::getString))
                startWhitelistObserver()
            } catch (e: CancellationException) {
                // 服务销毁/协程取消: 不是"连接失败", 不能记 ERROR; 但资源仍要清理
                withContext(NonCancellable) { disconnectInternal(userInitiated = false) }
                throw e
            } catch (e: Exception) {
                // 顺序: 先清理、后置终态 — 反过来会让 vpnState 观察者看见中间 Failed 帧
                // 再触发第二次 disconnect (此时 vpnInterface 还在)。清理后再发终态,
                // 资源已空, 兜底分支自动跳过。
                disconnectInternal(userInitiated = false)
                // 早期失败 (server 不存在 / establish 失败) 时 controller 仍停在 Connecting,
                // 必须补一帧终态, 否则 UI 永久转圈; 汇总也在这里补一次 (幂等)。
                vpnController.reportConnectFailure(mapConnectFailureToStep(e.message))
            }
        }
        switchAfterUnlock?.let { switchServer(it) }
    }

    /**
     * 已连接时切到另一台服务器: 拆旧建新, 复用 [autoReconnect] 那条成熟路径
     * (自带 connectMutex / 拆接口 / 重建 / 健康监控重启 / 通知刷新)。
     */
    private suspend fun switchServer(serverId: Long) {
        val target =
            try {
                serverRepository.getServerById(serverId)
            } catch (e: Exception) {
                vpnController.addLog("切换服务器失败 · 读取服务器异常 (${e.message})", LogLevel.WARNING)
                return
            }
        if (target == null) {
            vpnController.addLog("切换服务器失败 · 服务器不存在 (id=$serverId)", LogLevel.WARNING)
            return
        }
        val from = currentServer?.name ?: "当前会话"
        vpnController.addLog("切换服务器 · $from → ${target.name}", LogLevel.INFO)
        val merged = mergeGlobalSettings(target)
        // 与 autoReconnect 的收尾 (置 reconnecting=false + 排空 pendingSwitch) 同锁:
        // 旧实现先查 isReconnecting 再赋值, 若重连恰好在这两步之间收尾, 请求会永远滞留。
        val queued =
            synchronized(reconnectLock) {
                if (isReconnecting) {
                    // 重连在途 (网络切换/池失败) 时 CAS 会静默失败; 排队等它收尾, 不丢用户操作
                    pendingSwitch = merged
                    true
                } else {
                    false
                }
            }
        if (queued) {
            vpnController.addLog("切换服务器已排队 · 等待当前重连完成 (${target.name})", LogLevel.INFO)
            return
        }
        performSwitch(merged)
    }

    private suspend fun performSwitch(target: ServerConfig) {
        val from = currentServer?.name ?: "当前会话"
        // autoReconnect 的返回值为 false = CAS 没抢到, 已有一个重连在跑 (它在 switchServer
        // 释放 reconnectLock 之后才抢占 —— 预览态检查通过也不代表能立刻执行)。
        // 此时**不能**直接报"未完成": 先同锁复查, 仍在重连就排队等它收尾;
        // 若复查时已收尾 (中间窗口), 重试一次即可正常切换。
        if (!autoReconnect(target)) {
            val queued =
                synchronized(reconnectLock) {
                    if (isReconnecting) {
                        pendingSwitch = target
                        true
                    } else {
                        false
                    }
                }
            if (queued) {
                vpnController.addLog("切换服务器已排队 · 等待当前重连完成 (${target.name})", LogLevel.INFO)
                return
            }
            if (!autoReconnect(target)) {
                vpnController.addLog(
                    "切换服务器未完成 · 保持原会话 ($from)",
                    LogLevel.WARNING,
                )
                return
            }
        }
        // 只有真的切过去了才写持久化: 否则会出现"DB 指向新服务器、隧道还在旧服务器"
        if (vpnController.isVpnRunning() && currentServer?.id == target.id) {
            serverRepository.setActiveServer(target.id)
            settingsDataStore.setLastServerId(target.id)
        } else {
            vpnController.addLog(
                "切换服务器未完成 · 保持原会话 ($from)",
                LogLevel.WARNING,
            )
        }
    }

    /**
     * 合并全局网络设置 (全局优先, 未设置回退 per-server 字段)。
     * mtu/keepAlive 以 0/null 表示未设置, enableIPv6 以 null 表示未设置。
     */
    private suspend fun mergeGlobalSettings(config: ServerConfig): ServerConfig {
        val gMtu = settingsDataStore.mtu.first()
        val gKeepAlive = settingsDataStore.keepAlive.first()
        val gIpv6 = settingsDataStore.enableIPv6.first()
        return config.copy(
            mtu = gMtu ?: config.mtu,
            keepAliveInterval = gKeepAlive ?: config.keepAliveInterval,
            enableIPv6 = gIpv6 ?: config.enableIPv6,
        )
    }

    /**
     * 当前 dnsMode + 启用白名单应用 (WHITELIST 模式外恒为空)。
     * connect / rebuild / autoReconnect 三处共用; 调用方自行决定与 establish 的先后顺序
     * (rebuild 必须先 establish 再 setWhitelistPackages, 见 rebuildVpnInterfaceInternal 注释)。
     *
     * **F2**: 白名单在这里就过滤掉"自身包名 + 不可见/已卸载包"。不能留到 `buildVpnBuilder`
     * 逐条 catch —— 那边过滤时 `allowedPackages.isNotEmpty()` 已经为真, 全量路由照加,
     * 实际却一个应用都没放行 (整机断网)。过滤后为空 = 按"全部直连"退化, TUN 与 DNS 策略一致 (R4)。
     */
    private suspend fun whitelistSelection(): Pair<Int, List<String>> {
        val dnsMode = settingsDataStore.dnsMode.first()
        if (dnsMode != DNS_MODE_WHITELIST) return dnsMode to emptyList()
        val configured = serverRepository.getEnabledPackageNames()
        val packages =
            effectiveWhitelist(configured, packageName) { pkg ->
                try {
                    packageManager.getApplicationInfo(pkg, 0)
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                }
            }
        if (packages.isEmpty() && configured.isNotEmpty()) {
            vpnController.addLog(
                "白名单应用均不可见 · 已按全部直连处理",
                LogLevel.WARNING,
            )
        }
        return dnsMode to packages
    }

    private fun establishVpnInterface(
        config: ServerConfig,
        allowedPackages: List<String>,
        dnsMode: Int,
    ): java.io.FileDescriptor {
        val builder = buildVpnBuilder(config, allowedPackages, dnsMode)
        // F12-i: 先判 establish 结果再换 — 失败时旧 TUN 必须保留,
        // 否则 VpnController 的 inputStream 指向已关闭 fd → packetLoop 忙循环
        val newVpnInterface =
            builder.establish() ?: throw RuntimeException("Failed to establish VPN interface")
        val newFd =
            newVpnInterface.fileDescriptor
                ?: run {
                    try {
                        newVpnInterface.close()
                    } catch (_: Exception) {
                    }
                    throw RuntimeException("Failed to establish VPN interface")
                }
        // 成功才关闭旧接口 (重建场景), 避免 fd 泄漏
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = newVpnInterface
        return newFd
    }

    /**
     * 重建 VPN 接口 (白名单/连接模式热更新)
     * 重新读取白名单并重建 Builder, 仅替换 TUN 接口, SSH 隧道连接保持不断。
     */
    fun rebuildVpnInterface() {
        scope.launch {
            connectMutex.withLock { rebuildVpnInterfaceInternal() }
        }
    }

    private suspend fun rebuildVpnInterfaceInternal() {
        val config =
            currentServer ?: run {
                return
            }
        try {
            val (dnsMode, allowedPackages) = whitelistSelection()
            // 先建新接口、成功后再套用 DNS 策略: 顺序反过来时若 establish 抛异常,
            // 策略已切到新状态而 TUN 还是旧的 —— 空名单翻成非空的瞬间假 IP 没有路由,
            // 正是 DnsTransportPolicy 注释里那个 "DNS_PROBE_FINISHED_NO_INTERNET" 黑洞。
            // establishVpnInterface 只依赖入参 (allowedPackages/dnsMode), 不读 controller 状态。
            val fd = establishVpnInterface(config, allowedPackages, dnsMode)
            // 旧 fd 已关闭: 从这一刻起安装新 fd 的流程不可被取消, 否则控制器会继续读已关闭的
            // descriptor (packetLoop 忙循环)。updateDnsMode() 是可挂起点, 必须 NonCancellable。
            withContext(NonCancellable) {
                vpnController.setWhitelistPackages(allowedPackages, whitelistEnabled = dnsMode == DNS_MODE_WHITELIST)
                vpnController.updateDnsMode()
                vpnController.rebuildTunInterface(fd)
            }
        } catch (e: CancellationException) {
            // 取消 ≠ 重建失败: 原样上抛, 不能误报 WARNING 或吞掉 collectLatest 的取消
            throw e
        } catch (e: Exception) {
            Log.e("SshVpnService", "rebuildVpnInterfaceInternal failed", e)
            // 只写 logcat 等于没报: 设备上没有 adb, 半应用状态必须进应用内日志
            VpnController.appLogThrottled(
                "VPN 接口重建失败 · ${e::class.simpleName}: ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "VPN 接口重建失败",
            )
        }
    }

    private var whitelistObserverInitial = false
    private var rebuildInProgress = false

    /**
     * 监听白名单变化, VPN 运行中且在 WHITELIST 模式时热更新 VPN 接口。
     */
    private fun startWhitelistObserver() {
        whitelistObserverJob?.cancel()
        whitelistObserverInitial = false
        rebuildInProgress = false
        whitelistObserverJob =
            scope.launch {
                serverRepository.enabledWhitelistFlow
                    .map { list -> list.map { it.packageName }.toSet() }
                    .distinctUntilChanged()
                    .collectLatest { packages ->
                        // 跳过首次发射 (连接时已按当前白名单建立接口)
                        if (!whitelistObserverInitial) {
                            whitelistObserverInitial = true
                            return@collectLatest
                        }
                        val mode = settingsDataStore.dnsMode.first()
                        if (mode == DNS_MODE_WHITELIST && vpnController.isVpnRunning() && !rebuildInProgress) {
                            rebuildInProgress = true
                            try {
                                // 与 connect/disconnect/autoReconnect 串行: 热重建 TUN
                                // 不能与断开/重连并发 (会把新 fd 装进已拆掉的会话)
                                connectMutex.withLock { rebuildVpnInterfaceInternal() }
                            } finally {
                                rebuildInProgress = false
                            }
                        }
                    }
            }
    }

    private fun buildVpnBuilder(
        config: ServerConfig,
        allowedPackages: List<String>,
        dnsMode: Int,
    ): Builder {
        val builder =
            Builder()
                .setSession("SSHInjector VPN")
                .addAddress(VpnNetwork.TUN_GATEWAY, VpnNetwork.TUN_PREFIX_LEN)
                .addDnsServer(VpnNetwork.TUN_IP)
                .setMtu(config.mtu)
                .setBlocking(true)

        if (config.enableIPv6) {
            builder.addAddress(VpnNetwork.IPV6_GATEWAY, VpnNetwork.IPV6_PREFIX_LEN)
        }

        // 白名单模式使用 addAllowedApplication 限定允许应用, 与 addDisallowedApplication 互斥,
        // 因此该模式下不排除自身 (自身不在白名单内时自然走直连, 不进 TUN)。
        val isWhitelistMode = dnsMode == DNS_MODE_WHITELIST && allowedPackages.isNotEmpty()
        if (!isWhitelistMode) {
            builder.addDisallowedApplication(packageName)
        }

        Log.d("SshVpnService", "buildVpnBuilder: dnsMode=$dnsMode allowedPackages=${allowedPackages.size}")
        when (dnsMode) {
            DNS_MODE_REMOTE -> {
                // REMOTE 模式: 全部流量走 VPN 隧道
                builder.addRoute("0.0.0.0", 0)
                // S5: IPv6 关闭也捕获 ::/0 后在 TUN 内丢弃 —— 关闭 = 不用 IPv6, 而非逃逸物理网卡
                builder.addRoute("::", 0)
            }
            DNS_MODE_SYSTEM -> {
                // SYSTEM 模式: 不添加路由，所有流量走物理网卡
            }
            DNS_MODE_WHITELIST -> {
                // WHITELIST 模式: 白名单应用走 VPN，其余透传
                // 空名单时 VpnService 未设置 allowed list 会放行全部应用进 TUN,
                // 因此只有白名单非空时才添加全量路由。
                if (allowedPackages.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                    builder.addRoute("::", 0)
                }
            }
            DNS_MODE_DOMAIN_SPLIT -> {
                // DOMAIN_SPLIT 模式: 只捕获假 IP 段与 DNS, 真实 IP 流量直接走物理网卡, 避免 TUN 循环
                builder.addRoute(VpnNetwork.FAKE_V4_ROUTE, VpnNetwork.FAKE_V4_PREFIX_LEN)
                if (config.enableIPv6) {
                    builder.addRoute(VpnNetwork.FAKE_V6_ROUTE, VpnNetwork.FAKE_V6_PREFIX_LEN)
                } else {
                    // S5: 关闭 IPv6 → 捕获全部 v6 后丢弃 (无 fd00 假 IP 时真实 v6 不得逃逸)
                    builder.addRoute("::", 0)
                }
                builder.addRoute(VpnNetwork.TUN_IP, 32)
            }
        }

        if (dnsMode == DNS_MODE_WHITELIST && allowedPackages.isNotEmpty()) {
            for (pkg in allowedPackages) {
                // 自身应用加入白名单会走 TUN 形成回路, 跳过
                if (pkg == packageName) {
                    continue
                }
                try {
                    builder.addAllowedApplication(pkg)
                } catch (ignored: android.content.pm.PackageManager.NameNotFoundException) {
                    VpnController.appLogThrottled(
                        "白名单应用添加失败 · $pkg — 未安装或对 VPN 不可见, 该应用将直连",
                        level = LogLevel.WARNING,
                        throttleKey = "白名单应用添加失败",
                    )
                } catch (ignored: UnsupportedOperationException) {
                    VpnController.appLogThrottled(
                        "白名单应用添加失败 · $pkg — 设备不支持, 该应用将直连",
                        level = LogLevel.WARNING,
                        throttleKey = "白名单应用添加失败",
                    )
                }
            }
        }

        return builder
    }

    private fun createNotificationChannel() {
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "VPN Service",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
        notificationManager?.createNotificationChannel(channel)
    }

    private fun startForegroundWithNotification(config: ServerConfig) {
        val notification = buildNotification(config, connectingLabel())
        startForegroundCompat(notification)
    }

    /**
     * 前台服务类型按版本收敛 (minSdk 33 起必须):
     * - API 34+ (`UPSIDE_DOWN_CAKE`): `specialUse` 是**显式**类型, 与 manifest 的
     *   `android:foregroundServiceType="specialUse"` + `FOREGROUND_SERVICE_SPECIAL_USE` 权限配套;
     * - API 29..33: 没有 `specialUse` 这个取值。不显式给 type 时系统会去解析 manifest 里的
     *   未知位 (0x40000000), 在 13 上属于未定义行为; 显式传 0 (`TYPE_NONE`) 是旧平台上的
     *   "无类型前台服务", 完全合法, 也避开 "type 不在 manifest 声明集合内" 的校验。
     *
     * 走 [ServiceCompat] 而不是直接 `startForeground`, 由 androidx 处理 34 的分支差异。
     */
    private fun startForegroundCompat(notification: Notification) {
        val type =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    /**
     * 通知栏文案一律经 [StatusDisplay] (与状态卡同源): 这里曾各写各的 `status_connecting`/
     * `status_verifying`/`status_connected`, 连接阶段一变 (LOAD/TUN/TUNNEL/DNS/ROUTES)
     * 通知栏就停在"正在连接"与状态卡对不上。[connectingLabel] 只用于**尚无任何状态**的
     * 前台启动瞬间 (此时没有 state 可渲染), 语义 = StatusDisplay 的 Connecting 分支。
     */
    private fun connectingLabel(): String =
        StatusDisplay.build(
            DomainVpnState(status = DomainVpnState.VpnStatus.Connecting),
            this::getString,
        )

    private fun updateNotification(
        config: ServerConfig,
        status: String,
    ) {
        val notification = buildNotification(config, status)
        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    /** 状态变化 → 通知栏文案跟随 (连接阶段 / 已连接 / 网络验证中 / 连接异常 · <步骤>)。 */
    private fun updateHealthNotification(state: DomainVpnState) {
        // 门基于状态而非 isVpnRunning: TUN 阶段 (reportConnectStage) 发生在 isRunning=true 之前
        if (state.status == DomainVpnState.VpnStatus.Disconnected ||
            state.status == DomainVpnState.VpnStatus.Failed ||
            state.status == DomainVpnState.VpnStatus.Disconnecting
        ) {
            return
        }
        val config = currentServer ?: return
        val label = StatusDisplay.build(state, this::getString)
        updateNotification(config, label)
    }

    private fun buildNotification(
        config: ServerConfig,
        status: String,
    ): Notification {
        val intent =
            Intent(this, cn.srv0.sshinjector.ui.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        val pendingIntent =
            PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE,
            )

        val disconnectIntent =
            Intent(this, SshVpnService::class.java).apply {
                action = ACTION_DISCONNECT
            }
        val disconnectPendingIntent =
            PendingIntent.getService(
                this,
                1,
                disconnectIntent,
                PendingIntent.FLAG_IMMUTABLE,
            )

        return Notification
            .Builder(this, CHANNEL_ID)
            .setContentTitle("SSHInjector")
            .setContentText("${config.name} - $status")
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentIntent(pendingIntent)
            // 锁屏隐藏内容: 服务器名/状态属用户配置信息, 不在公共预览里展示
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(
                Notification.Action
                    .Builder(
                        null,
                        getString(R.string.notification_action_disconnect),
                        disconnectPendingIntent,
                    ).build(),
            ).setOngoing(true)
            .build()
    }

    /** 会话断开入口 (事件源: ACTION_DISCONNECT/onRevoke/onTaskRemoved/失败观察者): 持锁串行。 */
    private suspend fun disconnect(userInitiated: Boolean = true) {
        connectMutex.withLock { disconnectInternal(userInitiated) }
    }

    /**
     * 断开实现。**只允许已持 connectMutex 的路径调用** (connect/autoReconnect 的 catch,
     * 或 disconnect 持锁包装器内部) — 自己再拿锁会自死锁 (Mutex 不可重入)。
     *
     * @param userInitiated true = 用户主动断开 (ACTION_DISCONNECT/onTaskRemoved):
     *   清除激活状态与 lastServerId, 开机自启不再触发。false = 连接失败/系统回收等
     *   非用户意图的清理, 保留 lastServerId 供重启后 BootReceiver 续连。
     */
    private suspend fun disconnectInternal(userInitiated: Boolean = true) {
        Log.d("SshVpnService", "Starting disconnect... userInitiated=$userInitiated")

        // 0. 停止白名单观察者与健康监测; 用户主动断开时清除健康归因
        //    (失败路径的归因由调用方在 disconnect 返回后补写, 不在此抹掉)
        whitelistObserverJob?.cancel()
        whitelistObserverJob = null
        // 断开后池失败补跑已无意义: 执行前重查条件会短路, 这里直接取消不留悬空任务
        poolFailRetryJob?.cancel()
        poolFailRetryJob = null
        stopHealthMonitor()
        // 残留的 2s 去抖重连会把刚建好的新会话拆掉; 池失败标志残留在补跑任务被取消时
        // 会让 Failed 观察者永远跳过清理 → isRunning 卡住, 下次 connect 被拒。
        cancelPendingReconnect()
        poolFailReconnectPending = false

        if (userInitiated) {
            // 用户主动断开 = 会话不再续: 排队中的切换请求作废 (与 switchServer 的入队 /
            // autoReconnect 的排空同锁)。**非用户路径不能清**: 重连失败时清掉会把
            // "重连期间排队的切换请求"丢弃, 而 autoReconnect 的 finally 正要排空它。
            synchronized(reconnectLock) { pendingSwitch = null }
            vpnController.reportHealth(verified = false, failedStep = null)
            // 0. 清除所有服务器的激活状态
            serverRepository.deactivateAllServers()
            // 用户主动断开: 清除最后连接记录, 开机自启不再触发
            settingsDataStore.clearLastServerId()
        }

        // 1. 断开 VPN 控制器 (如果正在运行)
        if (vpnController.isVpnRunning()) {
            Log.d("SshVpnService", "Disconnecting VPN controller...")
            vpnController.disconnect()
        }

        // 2. 关闭 VPN 接口
        Log.d("SshVpnService", "Closing VPN interface...")
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null

        // 3. 清理状态
        currentServer = null
        serviceVpnState.value = DomainVpnState()

        // 4. 取消通知
        Log.d("SshVpnService", "Cancelling notification...")
        notificationManager?.cancel(NOTIFICATION_ID)

        // 5. 停止前台服务
        Log.d("SshVpnService", "Stopping foreground service...")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()

        Log.d("SshVpnService", "Disconnect completed")
    }

    /**
     * 强制断开 (UI 兜底: 断开卡 Disconnecting 超时): **优先持 connectMutex 串行** —
     * 旧实现从 UI 直调 VpnController.forceReset 绕过本锁, 会与持锁的
     * connect/autoReconnect 半途交错 (刚重建的会话被拆一半)。
     * 若锁被卡住的 disconnect 长期占用, 限时后放弃串行化直接强拆 (最后手段, 与旧行为一致)。
     * vpnController.forceReset 覆盖 isRunning=false 时 disconnect 早退跳过的清理段;
     * 服务层状态/通知/前台与 disconnectInternal 对齐, 之后 stopSelf。
     *
     * 抢锁走 [acquireLockBounded] (tryLock 轮询): 返回 true 才算持有、返回 false 一定未持有。
     * 曾有 `withTimeoutOrNull { lock() }` 在"已获得锁"与"超时返回 null"的边界上把锁永久占住,
     * 之后所有 connect/disconnect/rebuild 死锁 (T-06)。
     */
    private suspend fun forceDisconnect() {
        val lockAcquired = acquireLockBounded(connectMutex, FORCE_DISCONNECT_LOCK_WAIT_MS)
        if (!lockAcquired) {
            Log.w("SshVpnService", "Force disconnect: mutex busy, tearing down without lock (last resort)")
            VpnController.appLogThrottled(
                "强制断开 · 会话锁被占用, 直接强拆 (最后手段)",
                level = LogLevel.WARNING,
                throttleKey = "强制断开",
            )
            teardownSession()
            return
        }
        try {
            Log.w("SshVpnService", "Force disconnect requested (stuck in Disconnecting)")
            teardownSession()
        } finally {
            connectMutex.unlock()
        }
        Log.d("SshVpnService", "Force disconnect completed")
    }

    /** 强制断开的清理段: 服务层状态/通知/前台与 disconnectInternal 对齐。调用方负责锁。 */
    private suspend fun teardownSession() {
        whitelistObserverJob?.cancel()
        whitelistObserverJob = null
        poolFailRetryJob?.cancel()
        poolFailRetryJob = null
        cancelPendingReconnect()
        // I-4: 与 disconnectInternal 对齐 —— 残留的池失败标志会让 Failed 观察者永远跳过清理
        // (`shouldCleanupFailureSession` 见 pending=true 就认为"收尾由重连负责"), 而重连任务
        // 已被上面取消 → isRunning 卡住, 下次 connect 被拒。
        poolFailReconnectPending = false
        stopHealthMonitor()
        vpnController.forceReset()
        serverRepository.deactivateAllServers()
        settingsDataStore.clearLastServerId()
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
        currentServer = null
        serviceVpnState.value = DomainVpnState()
        notificationManager?.cancel(NOTIFICATION_ID)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Failed 观察者的"是否清理"判定与清理执行 **必须在同一个 connectMutex 临界区内** (T-07)。
     *
     * 旧实现: `shouldCleanupOnFailure()` 在锁外判定, 之后 `disconnect(false)` 才拿锁 —
     * 判定与执行之间 `autoReconnect` 可能已持锁完成重建, 观察者随后把**新会话**拆掉。
     * 现在重查与 [disconnectInternal] 共享一次加锁, 窗口内的重建要么在判定前完成
     * (见下面的域状态复查), 要么排在本次清理之后 (重连自己会重建)。
     *
     * **不可嵌套 connectMutex** (Mutex 不可重入): 本函数是锁内入口, 只调 [disconnectInternal]。
     */
    private suspend fun disconnectIfIdleOnFailure() {
        connectMutex.withLock {
            val hasLiveSession = vpnController.isVpnRunning() || vpnInterface != null
            val shouldCleanup =
                shouldCleanupFailureSession(
                    poolFailReconnectPending = poolFailReconnectPending,
                    isReconnecting = isReconnecting,
                    hasLiveSession = hasLiveSession,
                )
            // 锁内重查仍拦不住"重建已在本协程等锁期间完成"（两个标志那时都已复位、新会话是活的）:
            // 只有**当前**域状态仍是 Failed 才拆 —— 重连成功已把它翻成 Connecting/Connected,
            // 这时拆掉的就是刚重建的新会话 (F-07 的 TOCTOU 本体)。
            if (!shouldCleanup || vpnController.vpnState.value.status != DomainVpnState.VpnStatus.Failed) {
                return@withLock
            }
            VpnController.appLog("连接失败 · 已清理会话 (空闲态)")
            disconnectInternal(userInitiated = false)
        }
    }

    private fun observeVpnControllerState() {
        scope.launch {
            vpnController.vpnState.collect { state ->
                // collect 体里任何一处抛异常都会取消本协程 → 状态镜像与 Failed 兜底**永久失联**
                // (UI 卡在最后一帧、连接失败不再自动清理)。单帧失败只记日志, 下一帧继续收。
                try {
                    serviceVpnState.value = state
                    updateHealthNotification(state)
                    // F12-i 兜底: packetLoop 连续读失败已退出 (状态 Failed) → 完整清理资源;
                    // disconnectInternal(false) 保留 lastServerId 供重连。幂等, 与 connect catch 不冲突。
                    if (state.status == DomainVpnState.VpnStatus.Failed) {
                        disconnectIfIdleOnFailure()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reportObserverFailure("vpnState", e)
                }
            }
        }
    }

    /**
     * SSH 会话池全部失败时联动: 置 Failed 后触发整体自动重连 (复用网络切换的 autoReconnect)。
     * 避免 UI 停留在 Connected 而隧道实际已死。
     */
    private fun observeJschConnectionState() {
        scope.launch {
            jschSshClient.connectionState.collect { state ->
                val poolFailed = state == cn.srv0.sshinjector.data.remote.ssh.JschSshClient.ConnectionState.Failed
                val canReconnect = vpnController.isVpnRunning() && !isReconnecting && currentServer != null
                val now = System.currentTimeMillis()
                // SSH 池失败重连带退避窗口: 服务器持续不可达时避免无限快速重连风暴。
                // 判定是纯函数 (decidePoolFailReconnect, 有 JVM 单测), 这里只执行副作用。
                try {
                    when (
                        val decision =
                            decidePoolFailReconnect(
                                poolFailed = poolFailed,
                                canReconnect = canReconnect,
                                nowMs = now,
                                lastReconnectAtMs = lastPoolFailReconnectAt,
                            )
                    ) {
                        PoolFailReconnectDecision.NotApplicable -> Unit
                        is PoolFailReconnectDecision.RetryIn -> {
                            VpnController.appLog(
                                "SSH 池失败 · 退避窗口内 — ${decision.delayMs}ms 后补跑重连",
                                LogLevel.INFO,
                            )
                            // connectionState 是 StateFlow: 池持续 Failed 时不会重发该值, 退避窗口内
                            // 被挡下的失败若不补跑就永久丢失 → 会话停在 "UI 已连接、隧道已死"。
                            // 排一次延迟补跑 (以窗口结束时刻为准), 执行前重查条件。
                            schedulePoolFailReconnectRetry(decision.delayMs)
                        }
                        PoolFailReconnectDecision.ReconnectNow -> {
                            lastPoolFailReconnectAt = now
                            Log.w("SshVpnService", "SSH session pool failed, auto reconnecting")
                            // 无 adb 现场: 池失败重连是网络切换之外的第二条自愈路径, 必须有可见日志
                            VpnController.appLog("SSH 池失败 · 立即自动重连", LogLevel.INFO)
                            // 标记本次失败的收尾由重连负责 + 捕获配置: vpnState=Failed 的观察者
                            // (与本观察者触发顺序不确定) 据此跳过 disconnect, 不拆刚重建的会话
                            poolFailReconnectPending = true
                            // 不阻塞 collect: 重连要持锁数秒, 期间 StateFlow 的其它状态会被合并且丢失
                            scope.launch { autoReconnect(currentServer) }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 这里一抛, 以后 SSH 池再失败就没有任何东西去触发重连了
                    reportObserverFailure("jschConnectionState", e)
                }
            }
        }
    }

    /**
     * 退避窗口内被挡下的池失败重连, 排一次窗口结束时刻的补跑。已有补跑在排时跳过
     * (StateFlow 不会重发 Failed, 无需为同一失败多次排队); 执行前重查 canReconnect,
     * 条件已失效 (已断开/已在重连) 则静默退出。
     */
    private fun schedulePoolFailReconnectRetry(delayMs: Long) {
        if (poolFailRetryJob?.isActive == true) return
        poolFailRetryJob =
            scope.launch {
                delay(delayMs)
                val server = currentServer ?: return@launch
                if (!vpnController.isVpnRunning() || isReconnecting) return@launch
                lastPoolFailReconnectAt = System.currentTimeMillis()
                Log.w("SshVpnService", "SSH session pool failed (backoff deferred), retrying now")
                poolFailReconnectPending = true
                autoReconnect(server)
            }
    }

    /**
     * 观察协程单帧失败的统一出口: 记 logcat + 应用内日志, **只吞不抛**。
     * 抛出会取消整条 collector —— 状态镜像/池失败重连从此再也不触发, 且没有任何可见迹象。
     * [CancellationException] 不走这里 (由调用方 rethrow, 否则连协程取消都会被吞)。
     */
    private fun reportObserverFailure(
        source: String,
        e: Exception,
    ) {
        Log.e("SshVpnService", "$source observer failed: ${e.message}", e)
        VpnController.appLogThrottled(
            "状态观察异常 · $source — ${e::class.simpleName}: ${e.message} (循环继续)",
            level = LogLevel.WARNING,
            throttleKey = "状态观察异常",
        )
    }

    /**
     * 监听底层物理网络的变化 (如 WiFi ↔ 5G 切换)。
     * 底层网络切换会中断 SSH TCP 连接, 需要自动重连。
     * 使用显式 NetworkRequest 且排除 VPN 网络 (NOT_VPN), 确保监听到物理网络切换
     * 而非 VPN 自身建立的 TUN 网络。
     *
     * 注意: 只监听 onLost/onAvailable (网络真正消失或新网络出现) 来判定切换,
     * 不监听 onCapabilitiesChanged, 因为同一网络的能力变化 (信号/带宽抖动) 会
     * 频繁回调, 导致无谓的反复重连, 严重拖慢网速。
     */
    private fun registerNetworkCallback() {
        try {
            connectivityManager = getSystemService(ConnectivityManager::class.java)
            val request =
                NetworkRequest
                    .Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    // 只看物理网络: VPN 起来后系统默认网络是 TUN, 用 NOT_VPN 让回调跟踪
                    // "承载 VPN 的那条物理网络" (VPN 应用跟踪 underlay 的标准做法)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .build()
            // 注意: 该 SDK 的 registerDefaultNetworkCallback **没有** request 重载, 用
            // registerNetworkCallback(NOT_VPN) + "VALIDATED 才算数"来近似"物理网络切换":
            // 打开 Wi-Fi 时蜂窝仍在, 旧实现只按 activeNetwork 过滤会把这条事件整条丢掉。
            connectivityManager?.registerNetworkCallback(request, networkCallback)
            // 注册瞬间会对当前网络回调一次 onAvailable — 预置去重键抑制自触发。
            // 同时把**当前承载 VPN 的物理网络**预置进 validatedNetworks: 注册时该网络可能还没
            // VALIDATED (系统校验/门户探测晚于 SSH 建连), 之后校验完成会再回调一次
            // onCapabilitiesChanged(VALIDATED) —— 旧实现把它当成"物理网络可用"触发整会话重连,
            // 现场表现为连上 10s 后无故自断重连 (真机 2026-12-06 07:40:02)。
            // 仅加当前物理网络 id: 新网络 (Wi-Fi/蜂窝切换) id 不同, 仍会正常触发。
            val initialPhysical = currentPhysicalNetworkId()
            networkReconnect.reset(initialPhysical)
            if (initialPhysical > 0) validatedNetworks.add(initialPhysical)
        } catch (e: Exception) {
            Log.e("SshVpnService", "Failed to register network callback: ${e.message}")
            VpnController.appLogThrottled(
                "网络切换监听注册失败 — 网络切换将不会触发重连 (${e.message})",
                level = LogLevel.WARNING,
                throttleKey = "网络回调注册失败",
            )
        }
    }

    /**
     * 当前承载 VPN 的物理网络 id。
     *
     * VPN 起来后 `activeNetwork` 就是本 VPN 的 TUN, 不能直接拿它当"物理网络"；此时从
     * `allNetworks` 里选一条非 VPN、具备 INTERNET 的 Wi-Fi/蜂窝 (VALIDATED 优先)。
     * 找不到返回 -1。
     */
    @Suppress("DEPRECATION") // getAllNetworks 在 API 31+ 标记 deprecated, 但仍是在 VPN 活动时枚举物理网络的唯一途径
    private fun currentPhysicalNetworkId(): Long =
        try {
            val cm = connectivityManager ?: return -1L
            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            if (active != null && activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
                return active.networkHandle
            }
            cm.allNetworks
                .asSequence()
                .filter { it.networkHandle > 0 }
                .mapNotNull { network ->
                    val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    ) {
                        return@mapNotNull null
                    }
                    network.networkHandle to caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }.sortedByDescending { it.second }
                .firstOrNull()
                ?.first
                ?: -1L
        } catch (_: Exception) {
            -1L
        }

    /** 已经上过一次事件 (VALIDATED) 的物理网络 id —— 能力变化会反复回调, 只认第一次。 */
    private val validatedNetworks = ConcurrentHashMap.newKeySet<Long>()

    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = handleNetworkBecameUsable(network, null)

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) = handleNetworkBecameUsable(network, networkCapabilities)

            override fun onLost(network: Network) {
                val id = networkIdOf(network)
                val known = validatedNetworks.remove(id)
                // 生命周期 INFO 用默认 key (= 整条 message): 静态 key 会让 onLost 与
                // onAvailable 在 10s 节流窗口内互相吞掉, 正好盖住要诊断的那次切换 (OCR 2026-12-09)
                VpnController.appLog(
                    "网络回调 · 物理网络断开 id=$id — validatedBefore=$known",
                    LogLevel.INFO,
                )
                // 从未 VALIDATED 过的网络掉了不算切换 (打开又关掉的 Wi-Fi 不该触发重连)
                if (known) handleNetworkEvent(network, isLost = true)
            }
        }

    private fun networkIdOf(network: Network?): Long =
        try {
            network?.networkHandle ?: -1L
        } catch (_: Exception) {
            -1L
        }

    /**
     * 网络可用/能力变化: 只有拿到 VALIDATED 且首次出现才视为"切换"。
     *
     * `onCapabilitiesChanged` 自带当前 [NetworkCapabilities], 必须优先用它 —— 再查一次
     * `getNetworkCapabilities()` 在部分 ROM 上会拿到**未更新**的对象, 导致 5G→Wi-Fi 时
     * Wi-Fi 已 VALIDATED 却被判成未校验, 整条事件被丢掉 (现场: 不自动重连)。
     */
    private fun handleNetworkBecameUsable(
        network: Network,
        suppliedCaps: NetworkCapabilities?,
    ) {
        val id = networkIdOf(network)
        if (id <= 0) return
        val caps =
            suppliedCaps ?: try {
                connectivityManager?.getNetworkCapabilities(network)
            } catch (_: Exception) {
                null
            }
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        VpnController.appLog(
            "网络回调 · 物理网络可用 id=$id — validated=$validated 已记录=${validatedNetworks.contains(id)}",
            LogLevel.INFO,
        )
        if (!validated) return
        if (validatedNetworks.add(id)) handleNetworkEvent(network, isLost = false)
    }

    /**
     * 处理网络事件。去重以 (网络id, 事件类型) 为键:
     * 同一网络的 onAvailable/onLost 是不同事件, 必须都放行;
     * 仅对同一网络的相同类型重复事件去重 (如注册时对已存在网络的 onAvailable)。
     */
    private fun handleNetworkEvent(
        network: Network?,
        isLost: Boolean,
    ) {
        val id = networkIdOf(network)
        // 防御: 个别 ROM 的回调仍会带出 VPN 网络
        val caps =
            try {
                connectivityManager?.getNetworkCapabilities(network)
            } catch (_: Exception) {
                null
            }
        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return

        // **闸门在去重之前**: 被闸掉的事件不消费去重状态, 否则"这次切换"被记成已处理,
        // 之后同一网络不再上报 → 卡在 Failed 时等不到恢复 (审计 P1-6)。
        // 顺序语义全部收敛在 NetworkReconnectPolicy (纯类, 单测 NetworkReconnectPolicyTest)。
        val decision =
            networkReconnect.onEvent(
                canReconnect = canReconnectOnNetworkChange(allowFailed = true),
                isLost = isLost,
                hasOtherValidated = validatedNetworks.isNotEmpty(),
                id = id,
            )
        VpnController.appLog(
            "网络事件判定 · id=$id ${if (isLost) "断开" else "可用"} — $decision " +
                "(running=${vpnController.isVpnRunning()} reconnecting=$isReconnecting " +
                "status=${serviceVpnState.value.status})",
            LogLevel.INFO,
        )
        if (decision !is NetworkReconnectPolicy.Decision.Schedule) return

        Log.d(
            "SshVpnService",
            "Network event: id=$id lost=$isLost running=${vpnController.isVpnRunning()}, " +
                "reconnecting=$isReconnecting",
        )
        VpnController.appLog(
            "网络切换 · 物理网络${if (isLost) "断开" else "可用"} — ${decision.delayMs}ms 后自动重连",
            LogLevel.INFO,
        )

        // 切换窗口内降噪: 旧会话必然死, "SSH 会话未连接" 不应当成故障计入归因
        VpnController.noteNetworkSwitch()
        scheduleReconnect(decision.delayMs)
    }

    /**
     * 调度一次去抖重连。**只允许把计划提前, 不允许推后**:
     * "Wi-Fi 掉线(onLost, 0.5s) + 蜂窝可用(onAvailable, 2s)" 接连到达时,
     * 后者不能把已经排好的快速重连推到 2s 之后。
     */
    private fun scheduleReconnect(delayMs: Long) {
        val deadline = System.currentTimeMillis() + delayMs
        synchronized(reconnectLock) {
            val current = reconnectDeadline
            if (current > 0 && current <= deadline) return
            reconnectDeadline = deadline
            reconnectJob?.cancel()
            reconnectJob =
                scope.launch {
                    val wait = deadline - System.currentTimeMillis()
                    if (wait > 0) delay(wait)
                    synchronized(reconnectLock) {
                        if (reconnectDeadline == deadline) reconnectDeadline = 0
                    }
                    if (canReconnectOnNetworkChange(allowFailed = true)) {
                        Log.d("SshVpnService", "Triggering auto reconnect after debounce")
                        autoReconnect()
                    }
                }
        }
    }

    /** 取消未执行的重连并把截止时间清零 (断开/重建/服务销毁必须调用, 否则会把新会话拆掉)。 */
    private fun cancelPendingReconnect() {
        synchronized(reconnectLock) {
            reconnectDeadline = 0
            reconnectJob?.cancel()
            reconnectJob = null
        }
    }

    /**
     * 网络切换能否触发重连。
     *
     * @param allowFailed true = Failed 也允许 (新网络出现是"失败后唯一的自动恢复机会";
     *   否则快速重连失败一次就永久停在 Failed, 审计 P1)
     */
    private fun canReconnectOnNetworkChange(allowFailed: Boolean = false): Boolean {
        if (isReconnecting) return false
        if (currentServer == null) return false
        val status = serviceVpnState.value.status
        return when {
            vpnController.isVpnRunning() && status == DomainVpnState.VpnStatus.Connected -> true
            allowFailed && status == DomainVpnState.VpnStatus.Failed -> true
            else -> false
        }
    }

    /**
     * 自动重连 (网络切换去抖 / SSH 池失败 / 解锁): 断旧 + 重建是一个原子临界区,
     * 与 connect/disconnect 共用 connectMutex 串行。调用发生在锁外、函数内部自己拿锁,
     * 所以 catch 里只能调 disconnectInternal (锁内再拿锁自死锁)。
     *
     * @param config 检测时点捕获的会话配置 — 池失败场景下 vpnState=Failed 的观察者可能
     *   先行 disconnect 把 currentServer 置空, 显式传入仍能完成重建。
     * @return true = 本次调用抢到了重连 CAS 并执行完毕; false = 已有重连在途, 本次未执行。
     *   调用方 (切换服务器) 据此决定排队还是重试, 不能把"CAS 失败"当成"切换失败"。
     */
    private suspend fun autoReconnect(config: ServerConfig? = null): Boolean {
        if (!reconnecting.compareAndSet(false, true)) return false // 已有重连在排队/进行, 复用它
        try {
            connectMutex.withLock {
                // 用户主动断开 (lastServerId 清零) → 不再重建; 失败/系统清理路径保留该值,
                // 因此连接失败重试与开机续连不受影响
                if ((settingsDataStore.lastServerId.first() ?: 0L) == 0L) {
                    Log.d("SshVpnService", "Auto reconnect skipped: user disconnected")
                    return@withLock
                }
                val base = config ?: currentServer ?: return@withLock
                // 重连时重新合并全局设置: 连接后改过全局 MTU/keepAlive/IPv6 的, 下一次重连即生效
                val cfg = mergeGlobalSettings(base)
                currentServer = cfg
                Log.d("SshVpnService", "Auto reconnecting to ${cfg.name}")
                // 拆旧/建新窗口内探测打的是已经关掉的本地代理, 结果只会把 healthTracker
                // 打成 PROXY 败; 隧道未就绪时 packetLoopActive=false 又会把 tunVerdict
                // 记成连续失败窗口 → 降级状态被带进新会话。新会话 startHealthMonitor 重开。
                // 失败分支走 disconnectInternal (本身会 stop), 幂等。
                stopHealthMonitor()
                serviceVpnState.value =
                    DomainVpnState(status = DomainVpnState.VpnStatus.Connecting, server = cfg)

                try {
                    // 1. 关闭旧隧道与接口 (forReconnect: 不落 Disconnected、不打"完全断开"与故障归因)
                    if (vpnController.isVpnRunning()) {
                        vpnController.disconnect(forReconnect = true)
                    }
                    try {
                        vpnInterface?.close()
                    } catch (_: Exception) {
                    }
                    vpnInterface = null

                    // 2. 重建接口并重连
                    val (dnsMode, allowedPackages) = whitelistSelection()
                    vpnController.reportConnectStage(ConnectStage.TUN)
                    vpnController.setWhitelistPackages(
                        allowedPackages,
                        whitelistEnabled = dnsMode == DNS_MODE_WHITELIST,
                    )
                    val fd = establishVpnInterface(cfg, allowedPackages, dnsMode)
                    vpnController.setVpnInterface(fd)
                    vpnController.setProtectFunction { socket -> this.protect(socket) }
                    vpnController.setProtectTcpFunction { socket -> this.protect(socket) }
                    val result = vpnController.connect(cfg, cfg.password)
                    if (result.isFailure) {
                        throw result.exceptionOrNull() ?: Exception("Reconnect failed")
                    }
                    serviceVpnState.value = DomainVpnState(status = DomainVpnState.VpnStatus.Connected, server = cfg)
                    startHealthMonitor(cfg)
                    updateNotification(cfg, StatusDisplay.build(serviceVpnState.value, this::getString))
                    startWhitelistObserver()
                    Log.d("SshVpnService", "Auto reconnect succeeded to ${cfg.name}")
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { disconnectInternal(userInitiated = false) }
                    throw e
                } catch (e: Exception) {
                    // 同 connect catch: 先清理、后置终态, 避免观察者看见中间 Failed 帧二次 disconnect
                    disconnectInternal(userInitiated = false)
                    vpnController.reportConnectFailure(mapConnectFailureToStep(e.message))
                }
            }
        } finally {
            // 置位与排空必须与 switchServer 的入队同持 reconnectLock (同一临界区):
            // 否则排在"置 false 之后、入队之前"的切换请求永远没人消费 (TOCTOU)。
            val queued =
                synchronized(reconnectLock) {
                    reconnecting.set(false)
                    poolFailReconnectPending = false
                    val pending = pendingSwitch
                    pendingSwitch = null
                    pending
                }
            // 重连在途期间排队的切换请求: 出锁后立即补跑 (不丢用户操作)
            queued?.let { scope.launch { performSwitch(it) } }
        }
        return true
    }

    companion object {
        const val ACTION_CONNECT = "cn.srv0.sshinjector.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "cn.srv0.sshinjector.ACTION_DISCONNECT"
        const val ACTION_FORCE_DISCONNECT = "cn.srv0.sshinjector.ACTION_FORCE_DISCONNECT"
        const val ACTION_REBUILD = "cn.srv0.sshinjector.ACTION_REBUILD"
        const val EXTRA_SERVER_ID = "server_id"
        private const val CHANNEL_ID = "vpn_service_channel"
        private const val NOTIFICATION_ID = 1
        private const val HEALTH_PROBE_INTERVAL_MS = 15_000L
        private const val MAX_EXIT_IP_FETCH_ATTEMPTS = 2
        private const val FORCE_DISCONNECT_LOCK_WAIT_MS = 3_000L // 强制断开抢锁限时, 超时降级为无锁强拆
    }
}
