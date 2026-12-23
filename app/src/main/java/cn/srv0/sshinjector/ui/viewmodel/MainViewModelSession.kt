package cn.srv0.sshinjector.ui.viewmodel

import android.os.Debug
import android.util.Log
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.BuildConfig
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun MainViewModel.observeDnsModeChanges() {
    viewModelScope.launch {
        settingsDataStore.dnsMode.collect { dnsModeValue ->
            mutableUiState.update {
                it.copy(dnsMode = dnsModeLabel(dnsModeValue, context), dnsModeValue = dnsModeValue)
            }
        }
    }
}

internal fun MainViewModel.observeVpnState() {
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
internal fun MainViewModel.applyVpnStateToUi(state: VpnState) {
    val isConnected = state.status == VpnState.VpnStatus.Connected
    val isHealthy = isConnected && state.verified && state.failedStep == null
    val serverId = state.server?.id ?: 0
    val status = state.status.name

    val newServerStatus =
        if (serverId > 0) {
            mutableUiState.value.serverConnectionStatus.toMutableMap().apply {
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

    mutableUiState.update {
        it.copy(
            isConnected = isConnected,
            statusDisplay = MainViewModel.buildStatusDisplay(state, context::getString),
            currentServer = state.server?.name ?: context.getString(R.string.server_none),
            currentServerId = serverId,
            connectionStatus = status,
            exitIp = if (isConnected) state.exitIp ?: "-" else "-",
            serverConnectionStatus = newServerStatus,
        )
    }
}

internal fun MainViewModel.resetPeakRate() {
    val cleared = resetPeakRateWindow(peakSamples)
    peakUpBps = cleared.peakUpBps
    peakDownBps = cleared.peakDownBps
    mutableUiState.update { it.copy(peakUpBps = cleared.peakUpBps, peakDownBps = cleared.peakDownBps) }
}

/**
 * 1s 峰值窗口的归约结果 (也是下一次归约的累计输入)。
 *
 * [peakUpBps]/[peakDownBps] 是**会话级**峰值: 只增不减, 窗口滑走旧样本也不回落,
 * 只有 [MainViewModel.resetPeakRate] (会话边界) 才清零。
 */
internal data class PeakRateResult(
    val peakUpBps: Long,
    val peakDownBps: Long,
) {
    companion object {
        val ZERO = PeakRateResult(peakUpBps = 0L, peakDownBps = 0L)
    }
}

/**
 * 1s 滑动窗口峰值速率的唯一实现 (纯函数: 不读时钟、不碰 Android 状态, 由调用方喂 now 与计数器)。
 *
 * [samples] 就是窗口本身 (`longArrayOf(t, up, down)`; t 为 elapsedRealtime 单调毫秒), 与生产
 * 字段是同一个 ArrayDeque, 就地追加/裁剪/清空; [previous] 是已累计的会话峰值。
 *
 * 语义 (逐条与抽取前完全一致, 改动即行为变更):
 * - **计数器回退** (`up`/`down` 小于上一采样) = 累计值被重置: 旧样本基线全部作废, 整窗清空;
 *   峰值不清 (会话边界的清零由 [MainViewModel.resetPeakRate] 负责)。
 * - **窗口裁剪**: 只保留 `now - 最早样本 <= [MainViewModel.PEAK_RATE_WINDOW_MS]` 的样本, 且至少
 *   保留刚加入的那个。
 * - **最短跨度**: `span < [MainViewModel.PEAK_RATE_MIN_SPAN_MS]` 不出峰值 (100ms 级单帧会把
 *   突发放大 10 倍), 原样返回 [previous]。
 * - **速率**: 以窗口最早样本为基线 `(bytes - oldest) * 1000 / span` (整数除法, 字节/秒)。
 */
internal fun reducePeakRate(
    samples: ArrayDeque<LongArray>,
    nowMs: Long,
    upBytes: Long,
    downBytes: Long,
    previous: PeakRateResult,
): PeakRateResult {
    val last = samples.lastOrNull()
    if (last != null && (upBytes < last[1] || downBytes < last[2])) samples.clear()
    samples.addLast(longArrayOf(nowMs, upBytes, downBytes))
    while (samples.size > 1 && nowMs - samples.first()[0] > MainViewModel.PEAK_RATE_WINDOW_MS) {
        samples.removeFirst()
    }
    val oldest = samples.first()
    val span = nowMs - oldest[0]
    if (span < MainViewModel.PEAK_RATE_MIN_SPAN_MS) return previous
    return PeakRateResult(
        peakUpBps = maxOf(previous.peakUpBps, (upBytes - oldest[1]) * 1000L / span),
        peakDownBps = maxOf(previous.peakDownBps, (downBytes - oldest[2]) * 1000L / span),
    )
}

/** [MainViewModel.resetPeakRate] 的纯状态部分: 清空窗口样本并返回归零的峰值。 */
internal fun resetPeakRateWindow(samples: ArrayDeque<LongArray>): PeakRateResult {
    samples.clear()
    return PeakRateResult.ZERO
}

/**
 * [connectedDuration] 的单调锚点: 已对齐的会话 wall 起点 + elapsedRealtime 基线。
 *
 * 默认值 (0, 0) 就是"尚未观测到任何会话"的初始状态, 与 ViewModel 两个字段的初值一致。
 */
internal data class DurationAnchor(
    val sessionStartWallMs: Long = 0L,
    val anchorElapsedMs: Long = 0L,
)

/** 一轮 [connectedDuration] 归约的结果: 新锚点 + 本次应发布给 UI 的时长。 */
internal data class ConnectedDurationResult(
    val anchor: DurationAnchor,
    val durationMs: Long,
)

/**
 * 已连接时长 (monotonic) 的唯一实现 (纯函数: 不读时钟、不碰 Android 状态, 由调用方喂两个时钟)。
 *
 * - **首次观测到某会话** ([anchor] 的会话起点与 [sessionStartWallMs] 不同): 用一次 wall 差值
 *   `(nowWallMs - sessionStartWallMs).coerceAtLeast(0)` 对齐 elapsed 基线;
 * - **之后**只累加 elapsedRealtime 的差值: 系统时间被回拨/向前跳时, 展示的时长既不倒退也不停滞;
 * - 结果夹到 `>= 0`。
 */
internal fun connectedDuration(
    sessionStartWallMs: Long,
    nowWallMs: Long,
    nowElapsedMs: Long,
    anchor: DurationAnchor,
): ConnectedDurationResult {
    val aligned =
        if (anchor.sessionStartWallMs != sessionStartWallMs) {
            val alreadyElapsed = (nowWallMs - sessionStartWallMs).coerceAtLeast(0L)
            DurationAnchor(sessionStartWallMs, nowElapsedMs - alreadyElapsed)
        } else {
            anchor
        }
    return ConnectedDurationResult(aligned, (nowElapsedMs - aligned.anchorElapsedMs).coerceAtLeast(0L))
}

/** 取一次真实时钟并归约; 锚点仍是 ViewModel 上的两个可变字段 (只在计时协程里访问)。 */
internal fun MainViewModel.connectedDurationMs(startTimeMs: Long): Long {
    val nowElapsed = android.os.SystemClock.elapsedRealtime()
    val result =
        connectedDuration(
            sessionStartWallMs = startTimeMs,
            nowWallMs = System.currentTimeMillis(),
            nowElapsedMs = nowElapsed,
            anchor = DurationAnchor(durationSessionStartWall, durationAnchorElapsedMs),
        )
    durationSessionStartWall = result.anchor.sessionStartWallMs
    durationAnchorElapsedMs = result.anchor.anchorElapsedMs
    return result.durationMs
}

internal fun MainViewModel.resetConnectedDuration() {
    durationSessionStartWall = 0L
    durationAnchorElapsedMs = 0L
}

internal fun MainViewModel.observeSessionStats() {
    viewModelScope.launch {
        vpnController.connectionStats.collect { stats ->
            val now = android.os.SystemClock.elapsedRealtime()
            val up = stats.bytesReceived
            val down = stats.bytesSent
            val peaks = reducePeakRate(peakSamples, now, up, down, PeakRateResult(peakUpBps, peakDownBps))
            peakUpBps = peaks.peakUpBps
            peakDownBps = peaks.peakDownBps
            mutableUiState.update {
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
            kotlinx.coroutines.delay(MainViewModel.CONNECTED_DURATION_TICK_MS)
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
            mutableUiState.update { it.copy(connectedDurationMs = durationMs) }
        }
    }
}

internal fun MainViewModel.startResourceMonitoring() {
    viewModelScope.launch {
        if (BuildConfig.DEBUG) Log.d("MainViewModel", "startResourceMonitoring started")
        while (true) {
            kotlinx.coroutines.delay(MainViewModel.RESOURCE_MONITOR_TICK_MS)
            withContext(Dispatchers.IO) {
                val cpu = readProcessCpuUsage()
                readProcessMemory()
                if (BuildConfig.DEBUG) {
                    Log.d(
                        "MainViewModel",
                        "Resource monitoring: cpu=$cpu javaHeap=${mutableUiState.value.javaHeapUsage} " +
                            "nativeHeap=${mutableUiState.value.nativeHeapUsage}",
                    )
                }
                mutableUiState.update { it.copy(cpuUsage = cpu) }
            }
        }
    }
}

/**
 * CPU 采样 (每 5s 一次, 但由两处不同线程轮换调用: 连接期协程与刷新路径)。
 *
 * `@Synchronized`: `lastCpuTime/lastCpuTimeRead` 是裸 `Long`, 在 32 位 ABI 上跨线程
 * 读-改-写会撕裂 (读到半个旧值 + 半个新值 → 百分比出现荒谬值), 且两次读之间会被
 * 另一条线程插进来把基线改掉。
 */
@Synchronized
internal fun MainViewModel.readProcessCpuUsage(): String {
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
            if (percent > MainViewModel.CPU_PERCENT_CAP) percent = MainViewModel.CPU_PERCENT_CAP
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

internal fun MainViewModel.readProcessMemory() {
    try {
        val rt = Runtime.getRuntime()
        val javaHeap = rt.totalMemory() - rt.freeMemory()
        val nativeHeap = Debug.getNativeHeapAllocatedSize()
        val javaHeapFormatted = MainViewModel.formatMemorySize(javaHeap)
        val nativeHeapFormatted = MainViewModel.formatMemorySize(nativeHeap)
        mutableUiState.update {
            it.copy(javaHeapUsage = javaHeapFormatted, nativeHeapUsage = nativeHeapFormatted)
        }
    } catch (e: Exception) {
        Log.w("MainViewModel", "Memory read failed: ${e.message}")
        mutableUiState.update {
            it.copy(javaHeapUsage = "-", nativeHeapUsage = "-")
        }
    }
}
