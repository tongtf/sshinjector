package cn.srv0.sshinjector.domain.usecase

import android.util.Log
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.model.connectFailureState
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.obs.StrictModeReporter
import cn.srv0.sshinjector.domain.vpn.DataPlaneSnapshot
import cn.srv0.sshinjector.domain.vpn.StageCounters
import cn.srv0.sshinjector.domain.vpn.diagnostics
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update

/**
 * 统计发布与数据面快照 (从 [VpnController] 拆出的同包协作者)。
 *
 * 热路径只累加原子计数 (`bytesUp/DownCounter` 等仍由控制器持有), 这里负责 100ms 节流发布到
 * `connectionStats`, 以及 60s 周期 / 断开前强制的**数据面快照**。快照是无 adb 现场的主诊断面,
 * 文案拼装委托纯函数 [DataPlaneSnapshot] (单测 `DataPlaneSnapshotTest` 锁死方向语义:
 * up = 读 TUN = 上行, down = 写 TUN = 下行)。
 *
 * 全部是 [VpnController] 的扩展函数: 不改计数口径/日志文案/锁语义。
 * [emitDataPlaneSnapshot] 原为 `@Synchronized` 成员, 这里用 `synchronized(this)` 保持
 * **锁同一对象 (VpnController 实例)** 的语义。
 */

private const val STATS_FLUSH_INTERVAL_MS = 100L

/** 30s = 300 × 100ms: 看门狗与用量刷盘的节拍。 */
private const val WATCHDOG_TICKS = 300

/** 数据面快照周期: 60s 一条, 让"隧道此刻是否还在搬数据"可见 (应用内日志唯一诊断面)。 */
private const val DATA_SNAPSHOT_INTERVAL_MS = 60_000L

/**
 * 节流发布连接统计: 热点路径只累加原子计数, 每 100ms 汇总一次到 StateFlow,
 * 避免每包触发 MutableStateFlow 发射与 collector 唤醒 (SshVpnService + MainViewModel)。
 */
internal suspend fun VpnController.statsFlushLoop() {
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
            mutableConnectionStats.update {
                it.copy(
                    bytesSent = bytesDownCounter.get(),
                    bytesReceived = bytesUpCounter.get(),
                )
            }
            emitDataPlaneSnapshot(force = false)
            if (VpnController.trimRequested) {
                VpnController.trimRequested = false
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
            VpnController.appLogThrottled(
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
 * 两个调用点: [statsFlushLoop] 的 60s 周期, 与 `disconnect` 断开前的强制一条。
 * 后者是必需的 —— 真机试用的会话普遍只有 30~50s (装完就断/来回切服务器),
 * 60s 周期**一次都打不出来**, 于是"无 adb 现场"看不到 资源节 / 回程闸门等待 /
 * 地址惰性失效 / 在途通道 这些计数, 正是本轮真机日志暴露的观测面缺口。
 *
 * 锁: 拆分前是 `@Synchronized` 成员 (锁 VpnController 实例)。`statsFlushLoop` 被
 * `disconnect` 里的 `cancelChildren()` 取消时可能正跑到这里 (取消是协作式的),
 * 与强制快照并发写 `lastSnapshotUp/Down` 基线会让速率算错 —— 所以这里保持
 * `synchronized(this)`, 锁的仍是同一个实例。
 *
 * @param force true = 不看 60s 间隔, 立即输出 (断开前那次)
 */
internal fun VpnController.emitDataPlaneSnapshot(force: Boolean) {
    synchronized(this) {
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
        VpnController.appLog(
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
private fun VpnController.exitDiagnostics(): String {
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
 * 资源节文本: TUN 写队列 / DNS 映射表 / 域名统计 / (有平台能力时) UID 归属命中率。
 *
 * UID 归属段**无能力时整段省略** (不打印空段), 有溢出/停用时才多出对应小节 —— 这样
 * 真机验收清单 S12 里那条"资源节数字与页面一致"的断言在 ④ 上线后仍然成立。
 */
private fun VpnController.resourceDiagnostics(): String {
    val base =
        "TUN 写队列 ${tunWriter?.depth() ?: 0} · ${dnsInterceptor.diagnostics()} · " +
            packetProcessor.domainStatsDiagnostics() +
            " · 内存 PSS ${lastPssMb}MB/${resource.limits.limits.targetPssMb}MB" +
            " · ${resource.limits.snapshotText()}"
    val uid = packetProcessor.appUidDiagnostics()
    return if (uid.isEmpty()) base else "$base · $uid"
}

/**
 * 上报端到端健康结果 (SshVpnService 的探测循环驱动)。
 * 相同值重复上报会被 StateFlow 的相等性去重, 无需调用方节流。
 */
internal fun VpnController.publishHealth(
    verified: Boolean,
    failedStep: HealthStep?,
) {
    updateState { it.copy(verified = verified, failedStep = failedStep) }
}

/**
 * 建连**早期**失败 (发生在 `connect()` 之前) 的终态发布。
 *
 * 必须由 SshVpnService 在资源清理**之后**调用: Failed 会触发失败观察者,
 * 先发会让它在旧 TUN 还在时再拆一次。补这一帧是为了让 UI 不再永久停在 Connecting。
 */
internal fun VpnController.publishConnectFailure(step: HealthStep?) {
    updateState { connectFailureState(it, step) }
    AppMetrics.summaryOnce().takeIf { it.isNotEmpty() }?.let { addLog(it, LogLevel.INFO) }
}

/**
 * 分阶段健康评估 (与端到端探测同节奏, SshVpnService 驱动): 补探测器探不到的
 * TUN 写回 / DNS 回程 / 本地 SOCKS 转发三段盲区。窗口增量在 [cn.srv0.sshinjector.domain.vpn.StageHealthEvaluator] 内。
 */
internal fun VpnController.evaluateStageHealthNow(): HealthStep? =
    stageEvaluator.evaluate(
        StageCounters.snapshot(
            packetLoopActive = packetLoopJob?.isActive == true,
            dnsQueries = dnsInterceptor.queriesIntercepted.get(),
        ),
    )

/** 上报隧道出口 IP (探测成功后经 IP 回显取回); UI 断开时自行降级为占位符。 */
internal fun VpnController.publishExitIp(exitIp: String?) {
    updateState { it.copy(exitIp = exitIp) }
}

/** 上报连接流程阶段 (SshVpnService 在 TUN 建立前调用; connect() 内部步骤自行推进 TUNNEL/CONFIG)。 */
internal fun VpnController.publishConnectStage(stage: ConnectStage) {
    updateState { it.copy(status = VpnState.VpnStatus.Connecting, connectStage = stage) }
}

/**
 * ④ uid 归属计数 (域名统计页的可行性探针用): `UID 归属 命中 H/Q 查询 …`; 无平台能力时空串。
 *
 * **探针本身没有判定力**: 它只能拿本进程的一条**回环**连接去查, 而回环不属于任何隧道 →
 * 平台返回 -1 是预期结果 (真机实测 `NO_OWNER`, 同期数据面却有命中)。所以把**数据面命中率**
 * 一起交到用户能看见的那一屏: 命中 > 0 才算 ④ 真的可用。
 */
internal fun VpnController.appUidDiagnosticsText(): String = packetProcessor.appUidDiagnostics()

/**
 * 把 StrictMode 累计违规 drain 成**一行** DEBUG 日志 (仅 debug 有计数)。
 * 固定 throttleKey + 会话边界调用: 不逐条写, 不挤掉 replay=500 里的数据面快照。
 */
internal fun VpnController.logStrictModeViolationsToLog(stage: String) {
    val text = StrictModeReporter.drain() ?: return
    VpnController.appLog("StrictMode 违规 · $text ($stage)", LogLevel.DEBUG)
}
