package cn.srv0.sshinjector.vpn

import android.content.Context
import android.util.Log
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.JschSshClient
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.ConnectivityProber
import cn.srv0.sshinjector.domain.vpn.HealthTracker
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 连通性健康监测 (spec: 2026-09-30-connectivity-health): 15s 周期端到端探测 + 分阶段健康合并上报
 * + 出口 IP 回显取证 + 连接期失败归因。全部状态 (周期/事件任务、HealthTracker、出口 IP 配额与
 * 代际) 从 `SshVpnService` 原样迁来, 行为零变化。
 */
internal class VpnHealthProbeRunner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val vpnController: VpnController,
    private val settingsDataStore: SettingsDataStore,
    private val jschSshClient: JschSshClient,
    private val tunnelManager: TunnelManager,
    private val currentConfig: () -> ServerConfig?,
) {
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
    fun startHealthMonitor(config: ServerConfig) {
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

    fun stopHealthMonitor() {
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
    fun triggerHealthProbeNow() {
        val config = currentConfig() ?: return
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
                        "网络探测失败 · ${context.getString(step.labelRes)} — reason: ${result.reason}",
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
                    "连接异常 · ${context.getString(failedStep.labelRes)} (来源: $source)",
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
    fun mapConnectFailureToStep(message: String?): HealthStep {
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

    private companion object {
        private const val HEALTH_PROBE_INTERVAL_MS = 15_000L
        private const val MAX_EXIT_IP_FETCH_ATTEMPTS = 2
    }
}
