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
import java.util.IdentityHashMap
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

    /** 出口 IP 取证 (会话级, 成功一次即停): 闸门核心见 [fetchExitIpGuarded]。 */
    private suspend fun fetchExitIpIfNeeded(prober: ConnectivityProber) {
        fetchExitIpGuarded { prober.fetchExitIp() }
    }

    /**
     * 出口 IP 取证的闸门核心 (internal: 同包测试用假 fetch 确定性覆盖并发不变量)。
     *
     * 1. **单飞** ([exitIpFetchInFlight]): 周期探测与事件触发探测并发时只有一轮真正发请求,
     *    抢占失败的调用直接返回 null (由在途那轮写结果);
     * 2. **配额** ([reserveExitIpFetchAttempt]): 端点全不可达时不无限重试, 每会话最多
     *    [MAX_EXIT_IP_FETCH_ATTEMPTS] 轮; 一次调用最多消耗一轮 (fetch 失败也只一轮);
     * 3. **代际** ([exitIpSessionGeneration]): fetch 前后各复查一次会话是否已切换 —— 旧会话的
     *    在飞请求既不能把出口 IP 写进新会话, 也不能记成新会话的失败。
     *
     * 成功时经 [VpnController.reportExitIp] 写入会话状态; 最后一轮失败写一条 INFO。
     * 调用点已确认探测成功; 本函数自身不抛异常 (fetchExitIp 内部已兜底), 失败只记 INFO。
     *
     * @return fetch 的结果; 被单飞/配额/代际拒绝或结果已过期时为 null。
     */
    internal suspend fun fetchExitIpGuarded(fetch: suspend () -> String?): String? {
        if (vpnController.vpnState.value.exitIp != null) return null
        if (!exitIpFetchInFlight.compareAndSet(0, 1)) return null
        try {
            val generation = exitIpSessionGeneration.get()
            val attempt = reserveExitIpFetchAttempt()
            // 配额可能落在"会话已切换"之后 (否则会白白消耗新会话的一轮): 再复查一次代际
            if (attempt <= 0 || generation != exitIpSessionGeneration.get()) return null
            val exitIp = fetch()
            // 会话已切换 (断开/重连): 结果属于上一个会话, 丢弃 (也不能写失败日志)
            if (generation != exitIpSessionGeneration.get()) return null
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
            return exitIp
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

    /**
     * 连接期失败 → 步骤归因 (spec D4): 按异常消息映射, 与运行期探测共用 HealthStep。
     *
     * 纯函数、大小写不敏感的**子串**匹配 (只看传入的这一条消息; 异常链请用 [Throwable] 重载)。
     * 判定顺序 = 先具体后一般, 先命中先返回:
     *
     * 1. **AUTH** — 认证失败短语 (歧义短语还要认证上下文, 见 [isAuthFailure]);
     * 2. **TUNNEL** — 含 `tunnel`。**必须排在 TUN 之前**: `"tunnel"` 自身含 `"tun"`,
     *    顺序反过来隧道层失败会被永久误归成 TUN;
     * 3. **TUN** — 含 `establish` / `interface` / `tun`;
     * 4. **PROXY** — 本地代理相关 (见 [isLocalProxyFailure]);
     * 5. **DNS** — 含 `dns`;
     * 6. **SSH** 兜底 (未知失败绝不吞掉)。
     *
     * 可达步骤: SSH / AUTH / TUN / TUNNEL / PROXY / DNS。
     * 不可达步骤: REMOTE (远端目标类失败由运行期探测或 RST 归因, 连接期消息没有可靠信号)、
     * FORWARD (只由分阶段健康计数产生)。
     */
    fun mapConnectFailureToStep(message: String?): HealthStep {
        val m = message ?: return HealthStep.SSH
        return when {
            isAuthFailure(m) -> HealthStep.AUTH
            m.contains("tunnel", ignoreCase = true) -> HealthStep.TUNNEL
            m.contains("establish", ignoreCase = true) ||
                m.contains("interface", ignoreCase = true) ||
                m.contains("tun", ignoreCase = true) -> HealthStep.TUN
            isLocalProxyFailure(m) -> HealthStep.PROXY
            m.contains("dns", ignoreCase = true) -> HealthStep.DNS
            else -> HealthStep.SSH
        }
    }

    /**
     * [Throwable] 重载: 先把 cause 链拼成一条消息 ([describeFailureChain]) 再走 [mapConnectFailureToStep]。
     * 包装异常 (如 `RuntimeException("connect failed", JSchException("Auth fail"))`) 的根因文案
     * 因此不会丢; String 重载保持原语义 (只看传入文本)。
     */
    fun mapConnectFailureToStep(error: Throwable?): HealthStep = mapConnectFailureToStep(describeFailureChain(error))

    /**
     * 拼接异常链消息 (自身 → cause → …): 跳过空消息与相邻重复, `" | "` 分隔,
     * 最多 [MAX_CAUSE_DEPTH] 层并按身份去重防环。null = 链上没有任何消息。
     */
    internal fun describeFailureChain(error: Throwable?): String? {
        if (error == null) return null
        val messages = mutableListOf<String>()
        val seen = IdentityHashMap<Throwable, Boolean>()
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (seen.put(current, true) != null) break // cause 环: 重复访问同一异常即停
            val text = current.message
            if (!text.isNullOrBlank() && messages.lastOrNull() != text) messages += text
            current = current.cause
            depth++
        }
        return if (messages.isEmpty()) null else messages.joinToString(CAUSE_CHAIN_SEPARATOR)
    }

    /**
     * AUTH 判定: **歧义短语要认证上下文**。
     *
     * - `auth fail` / `auth cancel` / `authentication failed` / `userauth fail` 只出现在认证路径,
     *   直接归 AUTH (JSch 的固定短语);
     * - `permission denied` 与文件/系统权限错误同形 (`SecurityException: Permission denied`),
     *   只有同一消息里出现认证上下文词 ([hasAuthContext]) 才归 AUTH, 否则交给后续分支
     *   (最终多为 SSH 兜底) —— 这条就是"不把文件权限错误当认证失败"的界线。
     */
    private fun isAuthFailure(message: String): Boolean =
        AUTH_FAILURE_PHRASES.any { message.contains(it, ignoreCase = true) } ||
            (message.contains("permission denied", ignoreCase = true) && hasAuthContext(message))

    /**
     * 认证上下文词 (`ssh` / `auth` / `publickey` / `password`) 按**词边界**匹配:
     * 路径里的 `sshinjector`、`authorized_keys` 不算上下文, 而
     * `Permission denied (publickey,password).` 与 `ssh: Permission denied` 算。
     */
    private fun hasAuthContext(message: String): Boolean = AUTH_CONTEXT_TOKENS.any { containsToken(message, it) }

    /** [token] 是否作为独立词出现 (前后都不是字母/数字, 大小写不敏感)。 */
    private fun containsToken(
        message: String,
        token: String,
    ): Boolean {
        var index = message.indexOf(token, ignoreCase = true)
        while (index >= 0) {
            val before = if (index > 0) message[index - 1] else null
            val afterIndex = index + token.length
            val after = if (afterIndex < message.length) message[afterIndex] else null
            val startOk = before == null || !before.isLetterOrDigit()
            val endOk = after == null || !after.isLetterOrDigit()
            if (startOk && endOk) return true
            index = message.indexOf(token, index + 1, ignoreCase = true)
        }
        return false
    }

    /**
     * PROXY 判定: 本地 SOCKS 代理相关失败。
     *
     * - `proxy` / `socks` / `in use`: 代理启动失败或端口占用 (`Address already in use`);
     * - `connection refused` **且**引用回环/本地代理 ([referencesLocalProxy]): 连不上本地监听
     *   = 代理没起来; 没有回环线索的 `Connection refused` 仍归 SSH 兜底 (远端端口拒绝)。
     */
    private fun isLocalProxyFailure(message: String): Boolean =
        message.contains("proxy", ignoreCase = true) ||
            message.contains("socks", ignoreCase = true) ||
            message.contains("in use", ignoreCase = true) ||
            (message.contains("connection refused", ignoreCase = true) && referencesLocalProxy(message))

    /** 回环 / 本地代理标志 (127.0.0.1 / localhost / socks / proxy)。 */
    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式: 两条规则互斥
    private fun referencesLocalProxy(message: String): Boolean =
        LOCAL_PROXY_MARKERS.any { message.contains(it, ignoreCase = true) }

    private companion object {
        private const val HEALTH_PROBE_INTERVAL_MS = 15_000L
        private const val MAX_EXIT_IP_FETCH_ATTEMPTS = 2

        /** [describeFailureChain] 最多拼接的 cause 层数 (防深链/病态链)。 */
        private const val MAX_CAUSE_DEPTH = 8

        /** 异常链消息分隔符。 */
        private const val CAUSE_CHAIN_SEPARATOR = " | "

        /** 只出现在认证路径的固定短语 (大小写不敏感)。 */
        private val AUTH_FAILURE_PHRASES =
            listOf("auth fail", "auth cancel", "authentication failed", "userauth fail")

        /** `permission denied` 的认证上下文词 (按词边界匹配, 见 [containsToken])。 */
        private val AUTH_CONTEXT_TOKENS = listOf("ssh", "auth", "publickey", "password")

        /** 指代本地 SOCKS 代理/回环地址的标志。 */
        private val LOCAL_PROXY_MARKERS = listOf("127.0.0.1", "localhost", "socks", "proxy")
    }
}
