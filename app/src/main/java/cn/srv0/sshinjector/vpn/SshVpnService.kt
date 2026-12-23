package cn.srv0.sshinjector.vpn

import android.content.Intent
import android.net.VpnService
import android.util.Log
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.repository.LastServerStore
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.ConnectIntent
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.domain.vpn.connectIntent
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.ui.StatusDisplay
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import cn.srv0.sshinjector.domain.model.VpnState as DomainVpnState

/**
 * VPN 前台服务壳: 生命周期 + 动作分发 + **连接会话编排** (connect/switch/disconnect/autoReconnect)。
 *
 * 其余职责已按变化原因拆到同包协作者 (各自持有原实现的状态字段与注释):
 * - [VpnNotificationController] 通知 channel / startForeground / 文案
 * - [VpnNetworkMonitor] 物理网络切换监听 (NOT_VPN + VALIDATED 首次才算)
 * - [VpnHealthProbeRunner] 健康探测 + 分阶段归因 + 出口 IP 取证
 * - [VpnInterfaceFactory] TUN 构建/重建 + 全局设置/白名单装配
 * - [VpnReconnectScheduler] 重连 CAS / 去抖 / 池失败退避 / 排队切换
 * - [VpnObservers] vpnState 镜像、池失败重连、解锁广播、白名单观察者
 *
 * 串行纪律不变: 所有会话变更入口持 [connectMutex]; 已持锁路径只调 `*Internal` 变体
 * (Mutex 不可重入, 锁内再拿锁必死锁)。
 */
@AndroidEntryPoint
class SshVpnService : VpnService() {
    @Inject lateinit var vpnController: VpnController

    @Inject lateinit var serverRepository: ServerRepository

    @Inject lateinit var settingsDataStore: SettingsDataStore

    @Inject lateinit var lastServerStore: LastServerStore

    @Inject lateinit var jschSshClient: cn.srv0.sshinjector.data.remote.ssh.JschSshClient

    @Inject lateinit var tunnelManager: TunnelManager

    // SupervisorJob: 逃逸异常不连坐健康监测/状态镜像/池失败重连 (普通 Job 会全部取消)
    internal val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    internal var currentServer: ServerConfig? = null

    // F12-g: 所有会话变更入口 (connect/disconnect/autoReconnect/rebuild) 串行化。
    // 死锁纪律: 已持锁的路径只能调 *Internal 变体 (connect 的 catch → disconnectInternal,
    // autoReconnect 的 catch → disconnectInternal) — Mutex 不可重入, 锁内再拿锁必死锁。
    internal val connectMutex = Mutex()

    private val cleanupScope = CoroutineScope(Dispatchers.IO)

    val serviceVpnState = MutableStateFlow<DomainVpnState>(DomainVpnState())

    // 协作者: 惰性创建 (onCreate 之前不触碰), 状态全部随代码迁到各自文件。
    internal val notifications by lazy { VpnNotificationController(this) { currentServer } }

    internal val interfaces by lazy {
        VpnInterfaceFactory(this, vpnController, serverRepository, settingsDataStore) { currentServer }
    }

    internal val healthProbe by lazy {
        VpnHealthProbeRunner(this, scope, vpnController, settingsDataStore, jschSshClient, tunnelManager) {
            currentServer
        }
    }

    internal val reconnectScheduler by lazy {
        VpnReconnectScheduler(
            scope = scope,
            canReconnect = { allowFailed -> canReconnectOnNetworkChange(allowFailed) },
            autoReconnect = { config -> autoReconnect(config) },
            currentConfig = { currentServer },
            isVpnRunning = { vpnController.isVpnRunning() },
        )
    }

    private val networkMonitor by lazy {
        VpnNetworkMonitor(
            service = this,
            vpnController = vpnController,
            serviceState = { serviceVpnState.value },
            canReconnect = { allowFailed -> canReconnectOnNetworkChange(allowFailed) },
            isReconnecting = { reconnectScheduler.isReconnecting },
            onScheduleReconnect = { delayMs -> reconnectScheduler.scheduleReconnect(delayMs) },
        )
    }

    private val observers by lazy { VpnObservers(this) }

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel()
        observers.observeVpnControllerState()
        observers.observeJschConnectionState()
        networkMonitor.register()
        observers.registerUnlockReconnectReceiver()
    }

    /** 内存压力只裁缓存 (DNS 应答/映射表/域名统计), 不拆连接: 拆 = 用户可见中断。 */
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
                notifications.startForegroundConnecting()

                val serverId = intent.getLongExtra(EXTRA_SERVER_ID, -1)
                scope.launch { connect(serverId) }
            }
            ACTION_DISCONNECT -> {
                // 先取消等待中的主机密钥确认: 等确认的 connect 正持有 connectMutex,
                // 先排队等锁再取消就是互相等待 (最长 120s 超时才解开)。
                vpnController.cancelPendingHostKeyTrust()
                scope.launch { disconnect() }
            }
            ACTION_FORCE_DISCONNECT -> {
                // UI 兜底 (断开卡 Disconnecting 超时): 与 connect/autoReconnect 同持
                // connectMutex 串行执行 — 旧实现从 UI 直调 forceReset 绕过本锁,
                // 会与持锁的重连半途交错 (刚建好的新会话被拆掉一半)。
                // 取消确认必须在抢锁之前 (connect 可能正阻塞在签名确认上)。
                vpnController.cancelPendingHostKeyTrust()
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
        vpnController.cancelPendingHostKeyTrust()
        scope.launch { disconnect(userInitiated = false) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d("SshVpnService", "onTaskRemoved called")
        vpnController.cancelPendingHostKeyTrust()
        scope.launch { disconnect() }
    }

    override fun onDestroy() {
        // 每个 unregister 单独 try: 任一抛出都不得跳过后面的取消/清理 (scope.cancel 与
        // cleanupScope 的会话拆除); 主机密钥确认先取消, 否则 disconnect 卡在 120s 等待上。
        vpnController.cancelPendingHostKeyTrust()
        networkMonitor.unregister()
        observers.unregisterUnlockReconnectReceiver()
        observers.stopWhitelistObserver()
        reconnectScheduler.cancelPendingReconnect()
        reconnectScheduler.cancelPoolFailRetry()
        scope.cancel()
        // 系统销毁服务时 (非用户主动断开) 仍持有会话: 独立 scope 清理, 避免泄漏与重建卡死
        cleanupScope.launch {
            try {
                vpnController.disconnect()
            } catch (e: Exception) {
                Log.e("SshVpnService", "cleanup on destroy failed", e)
            }
            interfaces.closeInterface()
            cleanupScope.cancel()
        }
        super.onDestroy()
    }

    @Suppress("ThrowsCount") // 配置/establish/controller 三层各有自己的失败原因, 统一抛出后由 catch 收敛
    private suspend fun connect(serverId: Long) {
        // 已连接时点另一台服务器 = 切换, 不是静默 no-op; switchServer → autoReconnect 自己会取
        // connectMutex, 所以这条快速路径必须在锁外。
        if (vpnController.isVpnRunning()) {
            when (connectIntent(true, currentServer?.id, serverId)) {
                ConnectIntent.ALREADY_CONNECTED -> {
                    vpnController.addLog("已连接该服务器 · 无需重复连接", LogLevel.INFO)
                    // onStartCommand 刚用占位文案覆盖过通知; 同值 StateFlow 不会再发事件,
                    // 必须在这里用当前真实状态恢复, 否则通知一直停在"正在连接"。
                    currentServer?.let { cfg ->
                        notifications.updateNotification(
                            cfg,
                            StatusDisplay.build(serviceVpnState.value, this::getString),
                        )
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
        // 进锁后必须复查: 并发双击 / 开机自启与手动点击时, 第二次直接往下走会先关掉第一次
        // 刚建好的 TUN 再被拒绝 → 连上又断; 锁内不能调 autoReconnect, 先记下出锁后再切。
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
                val merged = interfaces.mergeGlobalSettings(config)
                currentServer = merged

                val (dnsMode, allowedPackages) = interfaces.whitelistSelection()
                // 供 VpnController 决定 DNS 传输策略 (空名单 → 不劫持 DNS, 见 dnsTransportFor)
                vpnController.setWhitelistPackages(allowedPackages, whitelistEnabled = dnsMode == DNS_MODE_WHITELIST)

                // 启动前台服务
                notifications.startForegroundWithNotification(merged)

                // 建立 VPN 接口 (先报阶段: 状态卡/通知从 TUN 建立起显示细分流程)
                vpnController.reportConnectStage(ConnectStage.TUN)
                val fd = interfaces.establishVpnInterface(merged, allowedPackages, dnsMode)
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
                lastServerStore.setLastServerId(serverId)
                healthProbe.startHealthMonitor(merged)
                notifications.updateNotification(merged, StatusDisplay.build(serviceVpnState.value, this::getString))
                observers.startWhitelistObserver()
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
                vpnController.reportConnectFailure(healthProbe.mapConnectFailureToStep(e))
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
        val merged = interfaces.mergeGlobalSettings(target)
        // 与 autoReconnect 的收尾 (置 reconnecting=false + 排空 pendingSwitch) 同锁:
        // 旧实现先查 isReconnecting 再赋值, 若重连恰好在这两步之间收尾, 请求会永远滞留。
        val queued = reconnectScheduler.queuePendingSwitch(merged)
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
            val queued = reconnectScheduler.queuePendingSwitch(target)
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
            lastServerStore.setLastServerId(target.id)
        } else {
            vpnController.addLog(
                "切换服务器未完成 · 保持原会话 ($from)",
                LogLevel.WARNING,
            )
        }
    }

    /** 重建 VPN 接口 (白名单/连接模式热更新): 与 connect/disconnect/autoReconnect 串行。 */
    fun rebuildVpnInterface() {
        scope.launch {
            connectMutex.withLock { interfaces.rebuildVpnInterfaceInternal() }
        }
    }

    /** 会话断开入口 (事件源: ACTION_DISCONNECT/onRevoke/onTaskRemoved/失败观察者): 持锁串行。 */
    private suspend fun disconnect(userInitiated: Boolean = true) {
        // 单次 cancelPendingHostKeyTrust 有窗口: confirm 在入口才快照取消代际, 取消之后才进入
        // 的确认仍会发布新提示, connect 最长挂满 120s; 等锁期间按窗口反复取消。
        lockCancellingPrompts(connectMutex, vpnController::cancelPendingHostKeyTrust)
        try {
            disconnectInternal(userInitiated)
        } finally {
            connectMutex.unlock()
        }
    }

    /**
     * 断开实现。**只允许已持 connectMutex 的路径调用** (connect/autoReconnect 的 catch 或
     * disconnect 包装器内部) — 自己再拿锁会自死锁 (Mutex 不可重入)。
     *
     * @param userInitiated true = 用户主动断开 (ACTION_DISCONNECT/onTaskRemoved): 清除激活状态
     * 与 lastServerId, 开机自启不再触发; false = 失败/回收清理, 保留 lastServerId 供开机续连。
     */
    internal suspend fun disconnectInternal(userInitiated: Boolean = true) {
        Log.d("SshVpnService", "Starting disconnect... userInitiated=$userInitiated")

        // 0. 停止白名单观察者与健康监测; 用户主动断开时清除健康归因
        //    (失败路径的归因由调用方在 disconnect 返回后补写, 不在此抹掉)
        observers.stopWhitelistObserver()
        // 断开后池失败补跑已无意义: 执行前重查条件会短路, 这里直接取消不留悬空任务
        reconnectScheduler.cancelPoolFailRetry()
        healthProbe.stopHealthMonitor()
        // 残留的 2s 去抖重连会把刚建好的新会话拆掉; 池失败标志残留在补跑任务被取消时
        // 会让 Failed 观察者永远跳过清理 → isRunning 卡住, 下次 connect 被拒。
        reconnectScheduler.cancelPendingReconnect()
        reconnectScheduler.poolFailReconnectPending = false

        if (userInitiated) {
            // 用户主动断开 = 会话不再续: 排队中的切换请求作废 (与 switchServer 的入队 /
            // autoReconnect 的排空同锁)。**非用户路径不能清**: 重连失败时清掉会把
            // "重连期间排队的切换请求"丢弃, 而 autoReconnect 的 finally 正要排空它。
            reconnectScheduler.clearPendingSwitch()
            vpnController.reportHealth(verified = false, failedStep = null)
            // 0. 清除所有服务器的激活状态
            serverRepository.deactivateAllServers()
            // 用户主动断开: 清除最后连接记录, 开机自启不再触发
            lastServerStore.clearLastServerId()
        }

        // 1. 断开 VPN 控制器 (如果正在运行)
        if (vpnController.isVpnRunning()) {
            Log.d("SshVpnService", "Disconnecting VPN controller...")
            vpnController.disconnect()
        }

        // 2. 关闭 VPN 接口
        Log.d("SshVpnService", "Closing VPN interface...")
        interfaces.closeInterface()

        // 3. 清理状态
        currentServer = null
        serviceVpnState.value = DomainVpnState()

        // 4. 取消通知
        Log.d("SshVpnService", "Cancelling notification...")
        notifications.cancelNotification()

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
     * 抢锁走 [acquireLockBounded] (tryLock 轮询: true 才算持有, false 一定未持有): 曾有
     * `withTimeoutOrNull { lock() }` 在获得锁与超时的边界把锁永久占住, 之后全部死锁 (T-06)。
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
        observers.stopWhitelistObserver()
        reconnectScheduler.cancelPoolFailRetry()
        reconnectScheduler.cancelPendingReconnect()
        // I-4: 与 disconnectInternal 对齐 —— 残留的池失败标志会让 Failed 观察者永远跳过清理
        // (`shouldCleanupFailureSession` 见 pending=true 就认为"收尾由重连负责"), 而重连任务
        // 已被上面取消 → isRunning 卡住, 下次 connect 被拒。
        reconnectScheduler.poolFailReconnectPending = false
        healthProbe.stopHealthMonitor()
        vpnController.forceReset()
        serverRepository.deactivateAllServers()
        lastServerStore.clearLastServerId()
        interfaces.closeInterface()
        currentServer = null
        serviceVpnState.value = DomainVpnState()
        notifications.cancelNotification()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
    internal suspend fun autoReconnect(config: ServerConfig? = null): Boolean {
        if (!reconnectScheduler.tryBeginReconnect()) return false // 已有重连在排队/进行, 复用它
        try {
            connectMutex.withLock {
                // 用户主动断开 (lastServerId 清零) → 不再重建; 失败/系统清理路径保留该值,
                // 因此连接失败重试与开机续连不受影响
                if ((lastServerStore.lastServerId.first() ?: 0L) == 0L) {
                    Log.d("SshVpnService", "Auto reconnect skipped: user disconnected")
                    return@withLock
                }
                val base = config ?: currentServer ?: return@withLock
                // 重连时重新合并全局设置: 连接后改过全局 MTU/keepAlive/IPv6 的, 下一次重连即生效
                val cfg = interfaces.mergeGlobalSettings(base)
                currentServer = cfg
                Log.d("SshVpnService", "Auto reconnecting to ${cfg.name}")
                // 拆旧/建新窗口内探测打的是已经关掉的本地代理, 结果只会把 healthTracker
                // 打成 PROXY 败; 隧道未就绪时 packetLoopActive=false 又会把 tunVerdict
                // 记成连续失败窗口 → 降级状态被带进新会话。新会话 startHealthMonitor 重开。
                // 失败分支走 disconnectInternal (本身会 stop), 幂等。
                healthProbe.stopHealthMonitor()
                serviceVpnState.value =
                    DomainVpnState(status = DomainVpnState.VpnStatus.Connecting, server = cfg)

                try {
                    // 1. 关闭旧隧道与接口 (forReconnect: 不落 Disconnected、不打"完全断开"与故障归因)
                    if (vpnController.isVpnRunning()) {
                        vpnController.disconnect(forReconnect = true)
                    }
                    interfaces.closeInterface()

                    // 2. 重建接口并重连
                    val (dnsMode, allowedPackages) = interfaces.whitelistSelection()
                    vpnController.reportConnectStage(ConnectStage.TUN)
                    vpnController.setWhitelistPackages(
                        allowedPackages,
                        whitelistEnabled = dnsMode == DNS_MODE_WHITELIST,
                    )
                    val fd = interfaces.establishVpnInterface(cfg, allowedPackages, dnsMode)
                    vpnController.setVpnInterface(fd)
                    vpnController.setProtectFunction { socket -> this.protect(socket) }
                    vpnController.setProtectTcpFunction { socket -> this.protect(socket) }
                    val result = vpnController.connect(cfg, cfg.password)
                    if (result.isFailure) {
                        throw result.exceptionOrNull() ?: Exception("Reconnect failed")
                    }
                    serviceVpnState.value = DomainVpnState(status = DomainVpnState.VpnStatus.Connected, server = cfg)
                    healthProbe.startHealthMonitor(cfg)
                    notifications.updateNotification(cfg, StatusDisplay.build(serviceVpnState.value, this::getString))
                    observers.startWhitelistObserver()
                    Log.d("SshVpnService", "Auto reconnect succeeded to ${cfg.name}")
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { disconnectInternal(userInitiated = false) }
                    throw e
                } catch (e: Exception) {
                    // 同 connect catch: 先清理、后置终态, 避免观察者看见中间 Failed 帧二次 disconnect
                    disconnectInternal(userInitiated = false)
                    vpnController.reportConnectFailure(healthProbe.mapConnectFailureToStep(e))
                }
            }
        } finally {
            // 置位与排空必须与 switchServer 的入队同持 reconnectLock (同一临界区):
            // 否则排在"置 false 之后、入队之前"的切换请求永远没人消费 (TOCTOU)。
            val queued = reconnectScheduler.finishReconnect()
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
        private const val FORCE_DISCONNECT_LOCK_WAIT_MS = 3_000L // 强制断开抢锁限时, 超时降级为无锁强拆
    }
}

/** 等 [mutex] 时反复取消主机密钥确认: confirm 在入口快照代际, 单次取消盖不住晚到的确认。 */
internal suspend fun lockCancellingPrompts(
    mutex: Mutex,
    cancelPrompts: () -> Unit,
) {
    while (!mutex.tryLock()) {
        cancelPrompts()
        delay(PROMPT_CANCEL_RETRY_MS)
    }
}

private const val PROMPT_CANCEL_RETRY_MS = 500L
