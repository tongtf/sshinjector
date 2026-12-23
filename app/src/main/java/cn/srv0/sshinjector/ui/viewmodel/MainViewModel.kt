package cn.srv0.sshinjector.ui.viewmodel

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.PendingHostKeyTrust
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_COUNT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.ui.StatusDisplay
import cn.srv0.sshinjector.vpn.SshVpnService
import cn.srv0.sshinjector.vpn.VpnNetworkMonitor
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import javax.inject.Inject
import cn.srv0.sshinjector.ui.component.formatBytes as sharedFormatBytes
import cn.srv0.sshinjector.ui.component.formatMemorySize as sharedFormatMemorySize

@HiltViewModel
class MainViewModel
    @Inject
    constructor(
        @ApplicationContext internal val context: Context,
        internal val vpnController: VpnController,
        internal val serverRepository: ServerRepository,
        internal val serverDeleter: ServerDeleter,
        internal val settingsDataStore: SettingsDataStore,
    ) : ViewModel() {
        enum class RatioLevel {
            OK,
            WARNING,
            BAD,
        }

        internal val mutableUiState = MutableStateFlow(UiState())
        val uiState = mutableUiState.asStateFlow()

        // 峰值速率采样 (仅主线程访问): 计数器是进程累计的, 会话开始时清空样本/峰值,
        // delta 只含本会话字节。滑动 1s 窗口取平均值 —— 单看 100ms 单帧会把突发放大 10 倍,
        // 而空闲后只重设基线又会丢掉突发, 所以保留最近 1s 的 (t, up, down) 采样。
        // 样本时间戳用 elapsedRealtime (单调时钟): 用 currentTimeMillis 时, 系统时间回拨会让
        // span 变负/停滞, 窗口修剪失效且速率被算成 0 或负数。
        internal val peakSamples = ArrayDeque<LongArray>()
        internal var peakUpBps = 0L
        internal var peakDownBps = 0L

        // connectedDuration 的单调基线: startTime 是 wall clock (Date), 一旦系统时间被回拨,
        // "now - startTime" 会变负或停滞。首次观测到某会话时用一次 wall 差值把已连接时长对齐,
        // 之后只累加 elapsedRealtime 的差值, 系统时间跳变不再影响计时。
        // 只在 connectedDuration 协程里访问, 不需要同步。
        internal var durationSessionStartWall = 0L
        internal var durationAnchorElapsedMs = 0L

        /**
         * 服务器列表的读-改-写串行锁: `toggleDefaultServer` 会先读 `isActive` 再写,
         * 连点两次会都读到同一个旧值 (两次都走"激活"分支), 而`deleteServer`
         * 与它并发时可能删掉刚被设为默认的那一行。
         */
        internal val serverMutationMutex = Mutex()

        data class UiState(
            val isConnected: Boolean = false,
            val hasDefaultServer: Boolean = false,
            val defaultServerId: Long = 0,
            val currentServer: String = "",
            val currentServerId: Long = 0,
            // 机器名 (state.status.name), 供逻辑判断; 用户可见文案走 statusDisplay
            val connectionStatus: String = "Disconnected",
            /** 状态展示文案 (含验证/降级/失败步骤, spec connectivity-health), 多语言由 StatusDisplay 渲染。 */
            val statusDisplay: String = "",
            // 网络信息
            val deviceIpv4: String = "-",
            val deviceIpv6: String = "-",
            /** 隧道出口 IP (IP 回显, 会话级); "-" = 未取回/未连接。 */
            val exitIp: String = "-",
            val dnsMode: String = "",
            /** 机器可读的 DNS 模式 (0..3, 见 DnsTransportPolicy), 供配色等逻辑判断; 文本仍用 [dnsMode]。 */
            val dnsModeValue: Int = 0,
            val networkDetail: String = "-",
            // VPN 权限
            val vpnPermissionIntent: Intent? = null,
            val pendingConnectServerId: Long? = null,
            // 服务器连接状态: serverId -> status
            val serverConnectionStatus: Map<Long, String?> = emptyMap(),
            // 资源监控
            val cpuUsage: String = "-",
            val javaHeapUsage: String = "-",
            val nativeHeapUsage: String = "-",
            // 会话统计 (进程生命周期累计)
            val bytesUp: Long = 0,
            val bytesDown: Long = 0,
            /** 本会话峰值速率 (1s 窗口内最大平均速率, 字节/秒)。 */
            val peakUpBps: Long = 0,
            val peakDownBps: Long = 0,
            val connectedDurationMs: Long = 0,
        )

        init {
            // 多语言默认值 (data class 默认字段拿不到 Context): 首帧不显示硬编码占位
            mutableUiState.update {
                it.copy(
                    statusDisplay = context.getString(R.string.status_disconnected),
                    currentServer = context.getString(R.string.server_none),
                )
            }
            observeVpnState()
            loadDefaultServer()
            loadNetworkInfo()
            observeDnsModeChanges()
            observeNetworkChanges()
            observeVpnStateNetworkFallback()
            startResourceMonitoring()
            observeSessionStats()
        }

        internal fun loadDefaultServer() {
            viewModelScope.launch {
                serverRepository.activeServerFlow.collect { server ->
                    mutableUiState.update {
                        it.copy(
                            hasDefaultServer = server != null,
                            defaultServerId = server?.id ?: 0,
                        )
                    }
                }
            }
        }

        /**
         * 物理网络变化 → 刷新首页网络信息 (IPv4/IPv6/网络详情)。
         *
         * 监听全进程只保留一份: [VpnNetworkMonitor] (服务侧, NOT_VPN + VALIDATED 语义) 把
         * onAvailable/onLost/onCapabilitiesChanged 发布成只读 [VpnNetworkMonitor.physicalNetworkState],
         * 这里只消费。旧实现在 ViewModel 里另注册一个缺 NOT_VPN 语义的回调, 两份回调两套语义。
         *
         * 500ms 去抖与原 `onNetworkChanged` 的延迟刷新一致 (切换瞬间接口地址/能力仍在变,
         * 立刻读会拿到半更新状态): `collectLatest` 在新事件到来时取消上一段延迟 = 真去抖。
         * `drop(1)`: StateFlow 会向新订阅者重放最后一条, 而 init 已主动 [loadNetworkInfo] 一次。
         *
         * VPN 未运行时服务不存在 → 该流不更新; 由 [observeVpnStateNetworkFallback] + init 兜底。
         */
        internal fun observeNetworkChanges() {
            viewModelScope.launch {
                VpnNetworkMonitor.physicalNetworkState
                    .drop(1)
                    .collectLatest {
                        delay(NETWORK_INFO_REFRESH_DEBOUNCE_MS)
                        Log.d("MainViewModel", "Refreshing network info")
                        loadNetworkInfo()
                    }
            }
        }

        /**
         * VPN/服务未运行时的刷新兜底 (与旧回调的等价面)。
         *
         * [VpnNetworkMonitor] 只在 SshVpnService 存活时注册回调, VPN 关闭时上面的流不会更新。
         * 旧回调同样只在进程存活时有效, 所以这里用 [VpnController.vpnState] 的状态迁移 +
         * init 的一次刷新覆盖这一阶段 (任务允许的等价方案)。已 Connected 的刷新由
         * `observeVpnState` 负责, 这里跳过以免同一事件刷新两次。
         */
        internal fun observeVpnStateNetworkFallback() {
            viewModelScope.launch {
                vpnController.vpnState
                    .map { it.status }
                    .distinctUntilChanged()
                    .drop(1)
                    .collectLatest { status ->
                        if (status != VpnState.VpnStatus.Connected) {
                            delay(NETWORK_INFO_REFRESH_DEBOUNCE_MS)
                            loadNetworkInfo()
                        }
                    }
            }
        }

        internal var lastCpuTime = 0L
        internal var lastCpuTimeRead = 0L
        internal val cpuCoreCount = Runtime.getRuntime().availableProcessors()

        companion object {
            internal const val CPU_PERCENT_CAP = 99.9f
            internal const val RATIO_LOW = 0.5f
            internal const val RATIO_HIGH = 1.0f

            // L1: 刷屏节奏 — connectedDuration 与资源监控均降频到 5s
            internal const val CONNECTED_DURATION_TICK_MS = 5000L
            internal const val RESOURCE_MONITOR_TICK_MS = 5000L
            internal const val PEAK_RATE_WINDOW_MS = 1000L
            internal const val PEAK_RATE_MIN_SPAN_MS = 500L

            /** 网络变化 → 重新读取网络信息的去抖窗口 (沿用旧 `onNetworkChanged` 的 500ms 延迟)。 */
            internal const val NETWORK_INFO_REFRESH_DEBOUNCE_MS = 500L

            /** 内存档位文本, 实现唯一在 [cn.srv0.sshinjector.ui.component.formatMemorySize]。 */
            @JvmStatic
            fun formatMemorySize(bytes: Long): String = sharedFormatMemorySize(bytes)

            /** 流量文本, 实现唯一在 [cn.srv0.sshinjector.ui.component.formatBytes]。 */
            @JvmStatic
            fun formatBytes(bytes: Long): String = sharedFormatBytes(bytes)

            @JvmStatic
            fun formatDuration(durationMs: Long): String {
                if (durationMs < 0) return "-"
                val totalSeconds = durationMs / 1000
                val days = totalSeconds / 86400
                val hours = (totalSeconds % 86400) / 3600
                val minutes = (totalSeconds % 3600) / 60
                val seconds = totalSeconds % 60
                return if (days > 0) {
                    String.format(
                        Locale.ROOT,
                        "%dd %02d:%02d:%02d",
                        days,
                        hours,
                        minutes,
                        seconds,
                    )
                } else {
                    String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
                }
            }

            /**
             * 状态展示文案 (状态卡 + 通知栏统一入口, 实现见 [cn.srv0.sshinjector.ui.StatusDisplay])。
             */
            fun buildStatusDisplay(
                state: VpnState,
                resolve: (Int) -> String,
            ): String = StatusDisplay.build(state, resolve)

            @JvmStatic
            fun ratioLevel(ratio: Float): RatioLevel =
                when {
                    ratio < RATIO_LOW -> RatioLevel.OK
                    ratio < RATIO_HIGH -> RatioLevel.WARNING
                    else -> RatioLevel.BAD
                }
        }

        fun switchDnsMode() {
            viewModelScope.launch {
                applyDnsMode(nextDnsMode(settingsDataStore.dnsMode.first()))
            }
        }

        /** 首页模式 chip / 选择对话框: 直接指定模式，而不是循环切换。 */
        fun setDnsMode(mode: Int) {
            viewModelScope.launch { applyDnsMode(mode) }
        }

        private suspend fun applyDnsMode(mode: Int) {
            settingsDataStore.setDnsMode(mode)
            if (mutableUiState.value.isConnected) {
                vpnController.updateDnsMode()
                try {
                    val intent =
                        Intent(context, SshVpnService::class.java).apply {
                            action = SshVpnService.ACTION_REBUILD
                        }
                    context.startService(intent)
                } catch (e: Exception) {
                    // 后台 startService 可能被系统限制 → 设置改了却没重建, 零信号
                    VpnController.appLogThrottled(
                        "重建 VPN 触发失败 · ${e.message} — 设置改动需重连后生效",
                        level = LogLevel.WARNING,
                        throttleKey = "重建 VPN 触发失败",
                    )
                }
            }
        }

        fun connect(serverId: Long) {
            // 已经连着这台: 不要把它乐观置成 Connecting —— 服务端会按"无需重复连接"直接返回,
            // 不会再有 vpnState 事件把它改回来, 那一行就会永远转圈。
            val current = mutableUiState.value
            if (current.isConnected && current.currentServerId == serverId) return

            // 先检查权限: 只有真的要去连接时才置乐观状态。否则用户拒绝/取消授权后
            // 没有任何 vpnState 事件能把这一行改回来 → 永久转圈。
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null) {
                mutableUiState.update {
                    it.copy(vpnPermissionIntent = prepareIntent, pendingConnectServerId = serverId)
                }
                return
            }
            markConnecting(serverId)
            startVpnService(serverId)
        }

        fun onVpnPermissionGranted(serverId: Long) {
            mutableUiState.update { it.copy(vpnPermissionIntent = null, pendingConnectServerId = null) }
            markConnecting(serverId)
            startVpnService(serverId)
        }

        // F12-h: 授权被拒/取消 — 清除 intent 防止 LaunchedEffect 反复重弹,
        // 并收回乐观的 Connecting (否则该服务器行永久转圈)。
        fun clearVpnPermissionRequest() {
            val pending = mutableUiState.value.pendingConnectServerId
            mutableUiState.update {
                it.copy(
                    vpnPermissionIntent = null,
                    pendingConnectServerId = null,
                    serverConnectionStatus = clearConnectingStatus(it.serverConnectionStatus, pending),
                )
            }
        }

        internal fun markConnecting(serverId: Long) {
            mutableUiState.update {
                it.copy(serverConnectionStatus = it.serverConnectionStatus + (serverId to "Connecting"))
            }
        }

        internal fun startVpnService(serverId: Long) {
            val intent =
                Intent(context, SshVpnService::class.java).apply {
                    action = SshVpnService.ACTION_CONNECT
                    putExtra(SshVpnService.EXTRA_SERVER_ID, serverId)
                }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                // A10: 后台启动被系统限制 (FGS 配额/厂商省电) 时不能把异常抛到 UI 线程 ——
                // 更糟的是乐观的 Connecting 已经写了, 不收回该服务器行会永久转圈。
                mutableUiState.update {
                    it.copy(
                        serverConnectionStatus = clearConnectingStatus(it.serverConnectionStatus, serverId),
                    )
                }
                VpnController.appLogThrottled(
                    "启动 VPN 服务失败 · ${e.message} — 连接请求未送达",
                    level = LogLevel.WARNING,
                    throttleKey = "启动 VPN 服务失败",
                )
            }
        }

        fun disconnect() {
            val previousStatus = mutableUiState.value.connectionStatus
            mutableUiState.update { it.copy(connectionStatus = "Disconnecting") }
            val intent =
                Intent(context, SshVpnService::class.java).apply {
                    action = SshVpnService.ACTION_DISCONNECT
                }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                // A10: 请求没送出去就必须回滚 —— 否则 UI 卡在 Disconnecting, 3s 后的兜底
                // 仍会走同一条 startService 再失败一次, 用户没有任何可见原因。
                val pending = mutableUiState.value.pendingConnectServerId
                mutableUiState.update {
                    it.copy(
                        connectionStatus = previousStatus,
                        pendingConnectServerId = null,
                        serverConnectionStatus = clearConnectingStatus(it.serverConnectionStatus, pending),
                    )
                }
                VpnController.appLogThrottled(
                    "发送断开请求失败 · ${e.message} — VPN 状态未变更",
                    level = LogLevel.WARNING,
                    throttleKey = "发送断开请求失败",
                )
                return
            }
            viewModelScope.launch {
                delay(3000)
                // 以 VpnState 为准: connectionStatus 是展示字符串, 会被 refreshNetworkInfo/
                // observeVpnState 用陈旧状态覆盖, 拿它做判断会漏掉兜底。
                if (vpnController.vpnState.value.status == VpnState.VpnStatus.Disconnecting) {
                    // 兜底: 走 Service 层的 ACTION_FORCE_DISCONNECT (优先持会话锁串行),
                    // 不再 stopService + 直调 forceReset — 后者绕过锁, 会与持锁的
                    // 重连半途交错拆掉新会话
                    val forceIntent =
                        Intent(context, SshVpnService::class.java).apply {
                            action = SshVpnService.ACTION_FORCE_DISCONNECT
                        }
                    try {
                        context.startService(forceIntent)
                    } catch (e: Exception) {
                        VpnController.appLogThrottled(
                            "发送强制断开请求失败 · ${e.message}",
                            level = LogLevel.WARNING,
                            throttleKey = "发送强制断开请求失败",
                        )
                    }
                }
            }
        }

        /**
         * 等待用户确认的主机密钥 (首次信任); 没有请求时为 null。
         *
         * 直接委托 [VpnController.pendingHostKeyTrust]: 状态活在进程级单例闸门里,
         * Activity 重建后对话框仍能拿到同一个请求 (requestId 不变, 迟到答案由闸门丢弃)。
         * 用 getter 而不是构造期快照, 保证始终读到控制器当前的那条流。
         */
        val pendingHostKeyTrust: StateFlow<PendingHostKeyTrust?>
            get() = vpnController.pendingHostKeyTrust

        /**
         * 「信任并连接」: 只接受当前请求 id, 迟到/重复答案返回 false。
         *
         * 委托 [VpnController.approveHostKeyTrust] (控制器门面, 闸门访问只留在那里):
         * 闸门为 null (未接线 / 单测装配) 时是安全 no-op 并返回 false: 未知主机本来就会
         * fail closed, UI 不需要为此加分支。
         */
        fun approveHostKey(requestId: Long): Boolean = vpnController.approveHostKeyTrust(requestId)

        /** 「取消连接」: 语义同 [approveHostKey], 结果反向。 */
        fun rejectHostKey(requestId: Long): Boolean = vpnController.rejectHostKeyTrust(requestId)

        /**
         * 断开/销毁路径的取消: 清空待确认请求并让等待组失败。
         *
         * 委托 [VpnController.cancelPendingHostKeyTrust]: 闸门为 null 时同样是安全 no-op。
         */
        fun cancelHostKeyTrust() {
            vpnController.cancelPendingHostKeyTrust()
        }

        /**
         * 根级确认框的可见性开关 (由 MainActivity 的 onStart/onStop 维护)。
         *
         * 闸门默认**不可见** (fail closed): onStart 之前 (后台/开机自连) 的请求立即失败。
         * false: 闸门拒绝当前请求, 并让新请求立即失败而不是把 KEX 线程挂到 120s 超时
         * (后台/开机自连不占线程); true 只恢复后续请求的提示, 不复活已拒绝的请求。
         * [VpnController.hostKeyTrustGate] 为 null (未接线 / 单测装配) 时是安全 no-op。
         */
        fun setHostKeyTrustUiAvailable(available: Boolean) {
            vpnController.hostKeyTrustGate?.setUiAvailable(available)
        }

        val allServers =
            serverRepository.allServersFlow.map { servers ->
                servers.sortedWith(
                    compareByDescending<ServerConfig> { it.isActive }.thenBy { it.id },
                )
            }

        fun toggleDefaultServer(id: Long) {
            viewModelScope.launch {
                try {
                    // 串行化读-改-写: 连点两次都会走同一个分支, 而不是各自读到旧 isActive。
                    serverMutationMutex.withLock {
                        val server = serverRepository.getServerById(id)
                        if (server?.isActive == true) {
                            serverRepository.deactivateAllServers()
                        } else {
                            serverRepository.setActiveServer(id)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VpnController.appLogThrottled(
                        "切换默认服务器失败 · ${e.message} — 服务器设置未变更",
                        level = LogLevel.WARNING,
                        throttleKey = "切换默认服务器失败",
                    )
                }
            }
        }

        fun deleteServer(id: Long) {
            viewModelScope.launch {
                try {
                    serverMutationMutex.withLock { serverDeleter.delete(id) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VpnController.appLogThrottled(
                        "删除服务器失败 · ${e.message} — 服务器配置未删除",
                        level = LogLevel.WARNING,
                        throttleKey = "删除服务器失败",
                    )
                }
            }
        }
    }

internal fun nextDnsMode(current: Int): Int = (current + 1) % DNS_MODE_COUNT

internal fun dnsModeLabel(
    mode: Int,
    context: Context,
): String {
    val resId =
        when (mode) {
            DNS_MODE_REMOTE -> R.string.dashboard_dns_remote
            DNS_MODE_SYSTEM -> R.string.dashboard_dns_direct
            DNS_MODE_WHITELIST -> R.string.dashboard_dns_whitelist
            DNS_MODE_DOMAIN_SPLIT -> R.string.dashboard_dns_domain
            else -> R.string.dashboard_dns_remote
        }
    return context.getString(resId)
}
