package cn.srv0.sshinjector.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import cn.srv0.sshinjector.data.remote.ssh.JschSshClient
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.domain.vpn.PoolFailReconnectDecision
import cn.srv0.sshinjector.domain.vpn.decidePoolFailReconnect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * 服务对外的观察者接线: `vpnState` 镜像 + Failed 兜底清理、SSH 池失败自动重连、解锁重连广播、
 * 白名单热重建观察者。全部逻辑从 `SshVpnService` 原样迁出 (文案/级别/节流 key 不变), 只把
 * 会话编排的回调改为经 [service] 的 `internal` 入口 —— 串行语义仍由服务侧的 `connectMutex` 保证。
 */
internal class VpnObservers(
    private val service: SshVpnService,
) {
    private var whitelistObserverJob: Job? = null
    private var whitelistObserverInitial = false
    private var rebuildInProgress = false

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
                    service.healthProbe.triggerHealthProbeNow()
                    if (service.jschSshClient.hasUnhealthySession()) {
                        Log.d("SshVpnService", "ACTION_USER_PRESENT: ssh unhealthy, reconnecting")
                        // 与网络切换同一套闸门: 连接中/已在重连时不再叠一次重连 (会拆掉刚建好的会话)
                        service.scope.launch {
                            if (service.canReconnectOnNetworkChange()) service.autoReconnect()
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

    fun registerUnlockReconnectReceiver() {
        try {
            // RECEIVER_NOT_EXPORTED: 只收系统广播 (ACTION_USER_PRESENT), 防同设备其他应用伪造解锁事件触发重连
            service.registerReceiver(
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

    /** 服务销毁: 注销解锁广播 (注册阶段失败后注销会抛, 单独吞掉不影响后续清理)。 */
    fun unregisterUnlockReconnectReceiver() {
        try {
            service.unregisterReceiver(unlockReconnectReceiver)
        } catch (_: Exception) {
        }
    }

    fun observeVpnControllerState() {
        service.scope.launch {
            service.vpnController.vpnState.collect { state ->
                // collect 体里任何一处抛异常都会取消本协程 → 状态镜像与 Failed 兜底**永久失联**
                // (UI 卡在最后一帧、连接失败不再自动清理)。单帧失败只记日志, 下一帧继续收。
                try {
                    service.serviceVpnState.value = state
                    service.notifications.updateHealthNotification(state)
                    // F12-i 兜底: packetLoop 连续读失败已退出 (状态 Failed) → 完整清理资源;
                    // disconnectInternal(false) 保留 lastServerId 供重连。幂等, 与 connect catch 不冲突。
                    if (state.status == VpnState.VpnStatus.Failed) {
                        disconnectIfIdleOnFailure()
                    }
                } catch (e: CancellationException) {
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
    fun observeJschConnectionState() {
        service.scope.launch {
            service.jschSshClient.connectionState.collect { state ->
                val poolFailed = state == JschSshClient.ConnectionState.Failed
                val canReconnect =
                    service.vpnController.isVpnRunning() &&
                        !service.reconnectScheduler.isReconnecting &&
                        service.currentServer != null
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
                                lastReconnectAtMs = service.reconnectScheduler.lastPoolFailReconnectAt,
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
                            service.reconnectScheduler.schedulePoolFailReconnectRetry(decision.delayMs)
                        }
                        PoolFailReconnectDecision.ReconnectNow -> {
                            service.reconnectScheduler.lastPoolFailReconnectAt = now
                            Log.w("SshVpnService", "SSH session pool failed, auto reconnecting")
                            // 无 adb 现场: 池失败重连是网络切换之外的第二条自愈路径, 必须有可见日志
                            VpnController.appLog("SSH 池失败 · 立即自动重连", LogLevel.INFO)
                            // 标记本次失败的收尾由重连负责 + 捕获配置: vpnState=Failed 的观察者
                            // (与本观察者触发顺序不确定) 据此跳过 disconnect, 不拆刚重建的会话
                            service.reconnectScheduler.poolFailReconnectPending = true
                            // 不阻塞 collect: 重连要持锁数秒, 期间 StateFlow 的其它状态会被合并且丢失
                            service.scope.launch { service.autoReconnect(service.currentServer) }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 这里一抛, 以后 SSH 池再失败就没有任何东西去触发重连了
                    reportObserverFailure("jschConnectionState", e)
                }
            }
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
     * Failed 观察者的"是否清理"判定与清理执行 **必须在同一个 connectMutex 临界区内** (T-07)。
     *
     * 旧实现: `shouldCleanupOnFailure()` 在锁外判定, 之后 `disconnect(false)` 才拿锁 —
     * 判定与执行之间 `autoReconnect` 可能已持锁完成重建, 观察者随后把**新会话**拆掉。
     * 现在重查与 [SshVpnService.disconnectInternal] 共享一次加锁, 窗口内的重建要么在判定前完成
     * (见下面的域状态复查), 要么排在本次清理之后 (重连自己会重建)。
     *
     * **不可嵌套 connectMutex** (Mutex 不可重入): 本函数是锁内入口, 只调 `disconnectInternal`。
     */
    private suspend fun disconnectIfIdleOnFailure() {
        service.connectMutex.withLock {
            val hasLiveSession = service.vpnController.isVpnRunning() || service.interfaces.isEstablished
            val shouldCleanup =
                shouldCleanupFailureSession(
                    poolFailReconnectPending = service.reconnectScheduler.poolFailReconnectPending,
                    isReconnecting = service.reconnectScheduler.isReconnecting,
                    hasLiveSession = hasLiveSession,
                )
            // 锁内重查仍拦不住"重建已在本协程等锁期间完成"（两个标志那时都已复位、新会话是活的）:
            // 只有**当前**域状态仍是 Failed 才拆 —— 重连成功已把它翻成 Connecting/Connected,
            // 这时拆掉的就是刚重建的新会话 (F-07 的 TOCTOU 本体)。
            if (!shouldCleanup || service.vpnController.vpnState.value.status != VpnState.VpnStatus.Failed) {
                return@withLock
            }
            VpnController.appLog("连接失败 · 已清理会话 (空闲态)")
            service.disconnectInternal(userInitiated = false)
        }
    }

    /**
     * 监听白名单变化, VPN 运行中且在 WHITELIST 模式时热更新 VPN 接口。
     */
    fun startWhitelistObserver() {
        whitelistObserverJob?.cancel()
        whitelistObserverInitial = false
        rebuildInProgress = false
        whitelistObserverJob =
            service.scope.launch {
                service.serverRepository.enabledWhitelistFlow
                    .map { list -> list.map { it.packageName }.toSet() }
                    .distinctUntilChanged()
                    .collectLatest { packages ->
                        // 跳过首次发射 (连接时已按当前白名单建立接口)
                        if (!whitelistObserverInitial) {
                            whitelistObserverInitial = true
                            return@collectLatest
                        }
                        val mode = service.settingsDataStore.dnsMode.first()
                        if (mode == DNS_MODE_WHITELIST && service.vpnController.isVpnRunning() && !rebuildInProgress) {
                            rebuildInProgress = true
                            try {
                                // 与 connect/disconnect/autoReconnect 串行: 热重建 TUN
                                // 不能与断开/重连并发 (会把新 fd 装进已拆掉的会话)
                                service.connectMutex.withLock { service.interfaces.rebuildVpnInterfaceInternal() }
                            } finally {
                                rebuildInProgress = false
                            }
                        }
                    }
            }
    }

    /** 断开/销毁: 停止白名单观察者 (下一次连接由 startWhitelistObserver 重开)。 */
    fun stopWhitelistObserver() {
        whitelistObserverJob?.cancel()
        whitelistObserverJob = null
    }
}

/**
 * 网络切换能否触发重连。
 *
 * @param allowFailed true = Failed 也允许 (新网络出现是"失败后唯一的自动恢复机会";
 *   否则快速重连失败一次就永久停在 Failed, 审计 P1)
 */
internal fun SshVpnService.canReconnectOnNetworkChange(allowFailed: Boolean = false): Boolean {
    if (reconnectScheduler.isReconnecting) return false
    if (currentServer == null) return false
    val status = serviceVpnState.value.status
    return when {
        vpnController.isVpnRunning() && status == VpnState.VpnStatus.Connected -> true
        allowFailed && status == VpnState.VpnStatus.Failed -> true
        else -> false
    }
}
