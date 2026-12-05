package cn.srv0.sshinjector.ui.viewmodel

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.BuildConfig
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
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
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class MainViewModel
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val vpnController: VpnController,
        private val serverRepository: ServerRepository,
        private val serverDeleter: ServerDeleter,
        private val settingsDataStore: SettingsDataStore,
    ) : ViewModel() {
        enum class RatioLevel {
            OK,
            WARNING,
            BAD,
        }

        private val _uiState = MutableStateFlow(UiState())
        val uiState = _uiState.asStateFlow()

        // 峰值速率采样 (仅主线程访问): 计数器是进程累计的, 会话开始时清空样本/峰值,
        // delta 只含本会话字节。滑动 1s 窗口取平均值 —— 单看 100ms 单帧会把突发放大 10 倍,
        // 而空闲后只重设基线又会丢掉突发, 所以保留最近 1s 的 (t, up, down) 采样。
        // 样本时间戳用 elapsedRealtime (单调时钟): 用 currentTimeMillis 时, 系统时间回拨会让
        // span 变负/停滞, 窗口修剪失效且速率被算成 0 或负数。
        private val peakSamples = ArrayDeque<LongArray>()
        private var peakUpBps = 0L
        private var peakDownBps = 0L

        // connectedDuration 的单调基线: startTime 是 wall clock (Date), 一旦系统时间被回拨,
        // "now - startTime" 会变负或停滞。首次观测到某会话时用一次 wall 差值把已连接时长对齐,
        // 之后只累加 elapsedRealtime 的差值, 系统时间跳变不再影响计时。
        // 只在 connectedDuration 协程里访问, 不需要同步。
        private var durationSessionStartWall = 0L
        private var durationAnchorElapsedMs = 0L

        private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        /**
         * 服务器列表的读-改-写串行锁: `toggleDefaultServer` 会先读 `isActive` 再写,
         * 连点两次会都读到同一个旧值 (两次都走"激活"分支), 而`deleteServer`
         * 与它并发时可能删掉刚被设为默认的那一行。
         */
        private val serverMutationMutex = Mutex()

        private val networkCallback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.d("MainViewModel", "Network available: ${network?.networkHandle}")
                    onNetworkChanged()
                }

                override fun onLost(network: Network) {
                    Log.d("MainViewModel", "Network lost: ${network?.networkHandle}")
                    onNetworkChanged()
                }
            }

        private fun onNetworkChanged() {
            viewModelScope.launch {
                kotlinx.coroutines.delay(500)
                Log.d("MainViewModel", "Refreshing network info")
                loadNetworkInfo()
            }
        }

        private fun registerNetworkCallback() {
            try {
                val request =
                    NetworkRequest
                        .Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                        .build()
                connectivityManager.registerNetworkCallback(request, networkCallback)
                Log.d("MainViewModel", "Network callback registered")
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to register network callback: ${e.message}")
            }
        }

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
            _uiState.update {
                it.copy(
                    statusDisplay = context.getString(R.string.status_disconnected),
                    currentServer = context.getString(R.string.server_none),
                )
            }
            observeVpnState()
            loadDefaultServer()
            loadNetworkInfo()
            observeDnsModeChanges()
            registerNetworkCallback()
            startResourceMonitoring()
            observeSessionStats()
        }

        private fun observeDnsModeChanges() {
            viewModelScope.launch {
                settingsDataStore.dnsMode.collect { dnsModeValue ->
                    _uiState.update {
                        it.copy(dnsMode = dnsModeLabel(dnsModeValue, context), dnsModeValue = dnsModeValue)
                    }
                }
            }
        }

        private fun loadDefaultServer() {
            viewModelScope.launch {
                serverRepository.activeServerFlow.collect { server ->
                    _uiState.update {
                        it.copy(
                            hasDefaultServer = server != null,
                            defaultServerId = server?.id ?: 0,
                        )
                    }
                }
            }
        }

        private fun loadNetworkInfo() {
            viewModelScope.launch {
                // F12-k: NetworkInterface/系统服务查询不进 Main
                val (ipv4, ipv6, networkDetailText) =
                    withContext(Dispatchers.IO) {
                        Triple(getDeviceIpv4(), getDeviceIpv6(), getNetworkDetail())
                    }
                val dnsModeValue = settingsDataStore.dnsMode.first()
                val dnsModeText = dnsModeLabel(dnsModeValue, context)

                _uiState.update {
                    it.copy(
                        deviceIpv4 = ipv4,
                        deviceIpv6 = ipv6,
                        dnsMode = dnsModeText,
                        dnsModeValue = dnsModeValue,
                        networkDetail = networkDetailText,
                    )
                }
            }
        }

        private fun getNetworkDetail(): String {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val activeNetwork = cm.activeNetwork ?: return "-"
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return "-"

            return when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                    try {
                        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

                        @Suppress("DEPRECATION")
                        val info = wm.connectionInfo
                        val ssid = info.ssid?.replace("\"", "") ?: "-"
                        val speed = info.linkSpeed
                        val freq = info.frequency
                        val standard =
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                when (info.wifiStandard) {
                                    1 -> "Wi-Fi 4"
                                    2 -> "Wi-Fi 5"
                                    3 -> "Wi-Fi 6"
                                    4 -> "Wi-Fi 7"
                                    else -> "Wi-Fi"
                                }
                            } else {
                                "Wi-Fi"
                            }
                        val parts = mutableListOf(standard)
                        if (ssid != "-" && !ssid.contains("unknown")) parts.add(0, ssid)
                        if (speed > 0) parts.add("${speed}Mbps")
                        parts.add("${freq}MHz")
                        parts.joinToString(" · ")
                    } catch (_: Exception) {
                        "Wi-Fi"
                    }
                }
                // T-23: 不再申请 READ_PHONE_STATE 读 4G/5G —— 蜂窝网络统一显示粗粒度标签
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                    context.getString(R.string.network_type_mobile)
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                else -> "-"
            }
        }

        private fun getDeviceIpv4(): String {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val networkInterface = interfaces.nextElement()
                    val name = networkInterface.name
                    // 与 getDeviceIpv6 同口径: 排除本 VPN 的 tun/vpn 接口, 否则会回显
                    // TUN 的 10.x 地址而不是物理网卡地址
                    val virtual = name.startsWith("tun") || name.startsWith("vpn")
                    if (networkInterface.isLoopback || !networkInterface.isUp || virtual) continue
                    val addresses = networkInterface.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val address = addresses.nextElement()
                        if (address is Inet4Address && !address.isLoopbackAddress) {
                            return address.hostAddress ?: "---"
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("MainViewModel", "Failed to get IPv4: ${e.message}")
            }
            return "---"
        }

        private fun getDeviceIpv6(): String {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val networkInterface = interfaces.nextElement()
                    val usable =
                        !networkInterface.isLoopback &&
                            networkInterface.isUp &&
                            !networkInterface.name.startsWith("tun") &&
                            !networkInterface.name.startsWith("vpn")
                    if (!usable) continue
                    val addresses = networkInterface.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val address = addresses.nextElement()
                        if (address is Inet6Address && !address.isLoopbackAddress) {
                            val hostAddr = address.hostAddress ?: continue
                            // 取掉 scope id (如 %wlan0)
                            val cleanAddr = hostAddr.substringBefore('%')
                            if (!cleanAddr.startsWith("fe80") && !cleanAddr.startsWith("::")) {
                                return cleanAddr
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("MainViewModel", "Failed to get IPv6: ${e.message}")
            }
            return "---"
        }

        private fun observeVpnState() {
            viewModelScope.launch {
                launch {
                    vpnController.vpnState.collect { state ->
                        val isConnected = state.status == VpnState.VpnStatus.Connected
                        // 会话边界: 非 Connected 一律清零峰值, 下次连接重新记录。
                        if (!isConnected) resetPeakRate()

                        applyVpnStateToUi(state)

                        if (isConnected) {
                            loadNetworkInfo()
                        }
                    }
                }
            }
        }

        /**
         * 把 [VpnState] 映射进 [UiState] (连接态 / 状态文案 / 当前服务器 / 服务器行状态)。
         *
         * `observeVpnState` (实时订阅) 与 `refreshNetworkInfo` (主动刷新) 共用这一份实现 ——
         * 两处各写一遍时 refreshNetworkInfo 会用陈旧状态覆盖状态卡, 且新增字段只能记住改一边。
         */
        private fun applyVpnStateToUi(state: VpnState) {
            val isConnected = state.status == VpnState.VpnStatus.Connected
            val isHealthy = isConnected && state.verified && state.failedStep == null
            val serverId = state.server?.id ?: 0
            val status = state.status.name

            val newServerStatus =
                if (serverId > 0) {
                    _uiState.value.serverConnectionStatus.toMutableMap().apply {
                        keys.filter { it != serverId }.forEach { remove(it) }
                        put(
                            serverId,
                            when {
                                isHealthy -> "Connected"
                                isConnected -> "Degraded"
                                else -> status
                            },
                        )
                    }
                } else {
                    emptyMap()
                }

            _uiState.update {
                it.copy(
                    isConnected = isConnected,
                    statusDisplay = buildStatusDisplay(state, context::getString),
                    currentServer = state.server?.name ?: context.getString(R.string.server_none),
                    currentServerId = serverId,
                    connectionStatus = status,
                    exitIp = if (isConnected) state.exitIp ?: "-" else "-",
                    serverConnectionStatus = newServerStatus,
                )
            }
        }

        private fun resetPeakRate() {
            peakSamples.clear()
            peakUpBps = 0L
            peakDownBps = 0L
            _uiState.update { it.copy(peakUpBps = 0, peakDownBps = 0) }
        }

        /**
         * 已连接时长 (monotonic)。
         *
         * [startTimeMs] 是 wall clock 的会话起点; 首次观测到该会话时用一次 wall 差值对齐
         * `elapsedRealtime` 基线, 之后只用单调时钟做增量 —— 系统时间被回拨/向前跳时,
         * 展示的时长既不倒退也不停滞。
         */
        private fun connectedDurationMs(startTimeMs: Long): Long {
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (durationSessionStartWall != startTimeMs) {
                durationSessionStartWall = startTimeMs
                val alreadyElapsed = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
                durationAnchorElapsedMs = nowElapsed - alreadyElapsed
            }
            return (nowElapsed - durationAnchorElapsedMs).coerceAtLeast(0L)
        }

        private fun resetConnectedDuration() {
            durationSessionStartWall = 0L
            durationAnchorElapsedMs = 0L
        }

        private fun observeSessionStats() {
            viewModelScope.launch {
                vpnController.connectionStats.collect { stats ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    val up = stats.bytesReceived
                    val down = stats.bytesSent
                    val previous = peakSamples.lastOrNull()
                    if (previous != null && (up < previous[1] || down < previous[2])) peakSamples.clear()
                    peakSamples.addLast(longArrayOf(now, up, down))
                    while (peakSamples.size > 1 && now - peakSamples.first()[0] > PEAK_RATE_WINDOW_MS) {
                        peakSamples.removeFirst()
                    }
                    val oldest = peakSamples.first()
                    val span = now - oldest[0]
                    if (span >= PEAK_RATE_MIN_SPAN_MS) {
                        peakUpBps = maxOf(peakUpBps, (up - oldest[1]) * 1000L / span)
                        peakDownBps = maxOf(peakDownBps, (down - oldest[2]) * 1000L / span)
                    }
                    _uiState.update {
                        it.copy(
                            bytesUp = up,
                            bytesDown = down,
                            peakUpBps = peakUpBps,
                            peakDownBps = peakDownBps,
                        )
                    }
                }
            }
            viewModelScope.launch {
                while (true) {
                    kotlinx.coroutines.delay(CONNECTED_DURATION_TICK_MS)
                    val vpn = vpnController.vpnState.value
                    val connected =
                        vpn.status == VpnState.VpnStatus.Connected
                    val durationMs =
                        if (connected) {
                            connectedDurationMs(vpn.stats.startTime.time)
                        } else {
                            resetConnectedDuration()
                            0L
                        }
                    _uiState.update { it.copy(connectedDurationMs = durationMs) }
                }
            }
        }

        private fun startResourceMonitoring() {
            viewModelScope.launch {
                if (BuildConfig.DEBUG) Log.d("MainViewModel", "startResourceMonitoring started")
                while (true) {
                    kotlinx.coroutines.delay(RESOURCE_MONITOR_TICK_MS)
                    withContext(Dispatchers.IO) {
                        val cpu = readProcessCpuUsage()
                        readProcessMemory()
                        if (BuildConfig.DEBUG) {
                            Log.d(
                                "MainViewModel",
                                "Resource monitoring: cpu=$cpu javaHeap=${_uiState.value.javaHeapUsage} " +
                                    "nativeHeap=${_uiState.value.nativeHeapUsage}",
                            )
                        }
                        _uiState.update { it.copy(cpuUsage = cpu) }
                    }
                }
            }
        }

        private var lastCpuTime = 0L
        private var lastCpuTimeRead = 0L
        private val cpuCoreCount = Runtime.getRuntime().availableProcessors()

        /**
         * CPU 采样 (每 5s 一次, 但由两处不同线程轮换调用: 连接期协程与刷新路径)。
         *
         * `@Synchronized`: `lastCpuTime/lastCpuTimeRead` 是裸 `Long`, 在 32 位 ABI 上跨线程
         * 读-改-写会撕裂 (读到半个旧值 + 半个新值 → 百分比出现荒谬值), 且两次读之间会被
         * 另一条线程插进来把基线改掉。
         */
        @Synchronized
        private fun readProcessCpuUsage(): String {
            try {
                val cpuTime = android.os.Process.getElapsedCpuTime()
                val now = android.os.SystemClock.elapsedRealtime()
                if (lastCpuTimeRead > 0) {
                    val wallDeltaMs = now - lastCpuTimeRead
                    // 同一毫秒内的两次采样 (wallDelta == 0) 会让百分比变成 NaN/"NaN%";
                    // 且此时不能推进基线, 否则下一次真实间隔被吃掉, 保留旧基线等下一次。
                    if (wallDeltaMs <= 0) return "-"
                    val processDeltaMs = cpuTime - lastCpuTime
                    var percent = (processDeltaMs.toFloat() / wallDeltaMs.toFloat()) * 100f / cpuCoreCount
                    if (percent > CPU_PERCENT_CAP) percent = CPU_PERCENT_CAP
                    lastCpuTime = cpuTime
                    lastCpuTimeRead = now
                    return String.format(Locale.ROOT, "%4.1f%%", percent)
                }
                lastCpuTime = cpuTime
                lastCpuTimeRead = now
            } catch (e: Exception) {
                Log.w("MainViewModel", "CPU read failed: ${e.message}")
            }
            return "-"
        }

        private fun readProcessMemory() {
            try {
                val rt = Runtime.getRuntime()
                val javaHeap = rt.totalMemory() - rt.freeMemory()
                val nativeHeap = Debug.getNativeHeapAllocatedSize()
                val javaHeapFormatted = formatMemorySize(javaHeap)
                val nativeHeapFormatted = formatMemorySize(nativeHeap)
                _uiState.update {
                    it.copy(javaHeapUsage = javaHeapFormatted, nativeHeapUsage = nativeHeapFormatted)
                }
            } catch (e: Exception) {
                Log.w("MainViewModel", "Memory read failed: ${e.message}")
                _uiState.update {
                    it.copy(javaHeapUsage = "-", nativeHeapUsage = "-")
                }
            }
        }

        companion object {
            private const val CPU_PERCENT_CAP = 99.9f
            private const val RATIO_LOW = 0.5f
            private const val RATIO_HIGH = 1.0f

            // L1: 刷屏节奏 — connectedDuration 与资源监控均降频到 5s
            private const val CONNECTED_DURATION_TICK_MS = 5000L
            private const val RESOURCE_MONITOR_TICK_MS = 5000L
            private const val PEAK_RATE_WINDOW_MS = 1000L
            private const val PEAK_RATE_MIN_SPAN_MS = 500L

            @JvmStatic
            fun formatMemorySize(bytes: Long): String =
                when {
                    bytes < 0 -> "-"
                    bytes < 1024L * 1024 * 1024 ->
                        String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
                    else -> String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
                }

            @JvmStatic
            fun formatBytes(bytes: Long): String =
                when {
                    bytes < 0 -> "-"
                    bytes < 1024 -> String.format(Locale.ROOT, "%d B", bytes)
                    bytes < 1024L * 1024 ->
                        String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
                    bytes < 1024L * 1024 * 1024 ->
                        String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
                    else -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
                }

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
            if (_uiState.value.isConnected) {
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
            val current = _uiState.value
            if (current.isConnected && current.currentServerId == serverId) return

            // 先检查权限: 只有真的要去连接时才置乐观状态。否则用户拒绝/取消授权后
            // 没有任何 vpnState 事件能把这一行改回来 → 永久转圈。
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null) {
                _uiState.update { it.copy(vpnPermissionIntent = prepareIntent, pendingConnectServerId = serverId) }
                return
            }
            markConnecting(serverId)
            startVpnService(serverId)
        }

        fun onVpnPermissionGranted(serverId: Long) {
            _uiState.update { it.copy(vpnPermissionIntent = null, pendingConnectServerId = null) }
            markConnecting(serverId)
            startVpnService(serverId)
        }

        // F12-h: 授权被拒/取消 — 清除 intent 防止 LaunchedEffect 反复重弹,
        // 并收回乐观的 Connecting (否则该服务器行永久转圈)。
        fun clearVpnPermissionRequest() {
            val pending = _uiState.value.pendingConnectServerId
            _uiState.update {
                it.copy(
                    vpnPermissionIntent = null,
                    pendingConnectServerId = null,
                    serverConnectionStatus = clearConnectingStatus(it.serverConnectionStatus, pending),
                )
            }
        }

        private fun markConnecting(serverId: Long) {
            _uiState.update {
                it.copy(serverConnectionStatus = it.serverConnectionStatus + (serverId to "Connecting"))
            }
        }

        private fun startVpnService(serverId: Long) {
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
                _uiState.update {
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
            val previousStatus = _uiState.value.connectionStatus
            _uiState.update { it.copy(connectionStatus = "Disconnecting") }
            val intent =
                Intent(context, SshVpnService::class.java).apply {
                    action = SshVpnService.ACTION_DISCONNECT
                }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                // A10: 请求没送出去就必须回滚 —— 否则 UI 卡在 Disconnecting, 3s 后的兜底
                // 仍会走同一条 startService 再失败一次, 用户没有任何可见原因。
                val pending = _uiState.value.pendingConnectServerId
                _uiState.update {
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
                kotlinx.coroutines.delay(3000)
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

        fun refreshNetworkInfo() {
            viewModelScope.launch {
                // F12-k: NetworkInterface 查询不进 Main
                val (ipv4, ipv6, networkDetailText) =
                    withContext(Dispatchers.IO) {
                        Triple(getDeviceIpv4(), getDeviceIpv6(), getNetworkDetail())
                    }
                val dnsModeValue = settingsDataStore.dnsMode.first()
                val dnsModeText = dnsModeLabel(dnsModeValue, context)

                _uiState.update {
                    it.copy(
                        deviceIpv4 = ipv4,
                        deviceIpv6 = ipv6,
                        dnsMode = dnsModeText,
                        dnsModeValue = dnsModeValue,
                        networkDetail = networkDetailText,
                    )
                }
                // 同时触发资源监控和 VPN 状态刷新
                val cpuUsage = readProcessCpuUsage()
                _uiState.update { it.copy(cpuUsage = cpuUsage) }
                readProcessMemory()
                // 与 observeVpnState 共用同一份映射, 两条路径不许各写一遍。
                applyVpnStateToUi(vpnController.vpnState.first())
            }
        }

        override fun onCleared() {
            super.onCleared()
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
                Log.d("MainViewModel", "Network callback unregistered")
            } catch (e: Exception) {
                Log.w("MainViewModel", "Failed to unregister network callback: ${e.message}")
            }
        }
    }

/** 应用日志条目: 时间戳在 VpnController.addLog 写入时生成 (回放/打开界面不再改写历史时间)。 */
data class LogLine(
    val timestamp: Long,
    val level: LogLevel,
    val message: String,
)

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
