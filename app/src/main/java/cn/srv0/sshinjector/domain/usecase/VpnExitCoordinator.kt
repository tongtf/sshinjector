package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.ConnectivityProber
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealthChange
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealthEvaluator
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.staleExitIds
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/*
 * 附加出口的启动、回收、健康巡检与出口对账 (从 [VpnController] 拆出的同包协作者)。
 *
 * 纪律 (详见 AGENTS.md「多出口」):
 * - 附加出口启动**不阻塞** `connect()`; 300ms 错峰防撞 sshd `MaxStartups`; 单出口失败只降级;
 * - 出口状态只影响**新连接** (I-1): 禁用后要等连接排空才回收资源, 不能中途 `stopExit` 把连接 RST;
 * - 对账 collector 跑在控制器之外的 `reconcilerScope` 上, 不随会话 `cancelChildren()` 取消。
 *
 * 全部是 [VpnController] 的扩展函数: 状态/scope 仍由控制器持有, 这里只搬编排, 不改文案/节拍。
 */

/** 附加出口启动错峰 (设计 §9.3): 避免多个 SSH 握手同时撞服务器 MaxStartups。 */
private const val ADDITIONAL_EXIT_STAGGER_MS = 300L

/** 出口表变化后的合并窗口: rename 是 delete+insert, 不合并会误停一次。 */
private const val EXIT_RECONCILE_DEBOUNCE_MS = 200L

/** 附加出口单次探测预算: 4 条并发, 最坏只把 15s 节拍拉长 3s。 */
private const val EXIT_PROBE_TIMEOUT_MS = 3_000L

/** 禁用出口后等待连接排空的窗口 (空闲即回收 SSH 池 + 本地监听)。 */
private const val EXIT_RECLAIM_TIMEOUT_MS = 120_000L
private const val EXIT_RECLAIM_POLL_MS = 2_000L

/**
 * 出口对账 collector (P0-1)。
 *
 * 必须**独立于本类的 CoroutineScope**: `disconnect()`/`forceReset()` 会
 * `coroutineContext.cancelChildren()`, 把 init 里的 collector 一起干掉 —— 那之后
 * "服务器被删除 → 运行中的出口回收" 这条对账在**本进程剩余生命周期内永久失效**,
 * 泄漏的端口 + 3 条 SSH 会话再也没人收 (且没有任何可见迹象)。
 * 它只观察出口表并调用幂等的 `stopExit`, 与连接会话无关, 因此不随会话取消。
 * SupervisorJob: 单次 collect 抛异常不会终止整个对账。
 */
internal fun VpnController.startExitReconciliation() {
    // 出口对账: 服务器删除会由外键级联删掉 proxy_exits, 但运行中的隧道对象不会自己消失。
    // 不回收就是"端口 + 3 条 SSH 会话"跨会话泄漏, 而且新连接仍可能被派发到它。
    // P0-1: 跑在 reconcilerScope 上 —— 不能被 disconnect() 的 cancelChildren() 取消。
    reconcilerScope.launch {
        proxyExitRepository.allExitsFlow
            // 注意: 这里用**全部**出口行 (含 disabled)。禁用出口由 onExitDisabled
            // 等空闲后回收, 不能在这里直接 stopExit —— 那会把已有连接全部 RST,
            // 违反"出口状态只影响新连接" (I-1)。
            .map { list -> list.mapTo(HashSet()) { it.name } }
            .distinctUntilChanged()
            .collect { desired ->
                delay(EXIT_RECONCILE_DEBOUNCE_MS)
                if (!isRunning) return@collect
                val running =
                    tunnelManager
                        .exitsSnapshot()
                        .filter { it.id != ExitId.DEFAULT }
                        .map { it.id } +
                        // 失败记录不持插件, 不在 exitsSnapshot 里, 但同样占着一条 Failed 快照:
                        // 不并进来, 已删除服务器/出口的失败记录会一直挂到会话结束。
                        // DEFAULT 必须排除: 主出口不在 proxy_exits 行里, 并进来会被每轮对账误收。
                        tunnelManager
                            .failedExitsSnapshot()
                            .filter { it.id != ExitId.DEFAULT }
                            .map { it.id }
                val stale = staleExitIds(running, desired)
                if (stale.isEmpty()) return@collect
                stale.forEach { tunnelManager.stopExit(it) }
                routingTableStore.refresh()
                addLog("出口对账 · 已回收 ${stale.size} 个 (服务器/出口已删除)", LogLevel.INFO)
            }
    }
}

/**
 * 启动快照里的附加出口 (设计 §8.4 / §9.1)。
 *
 * 两条纪律:
 * - **本地 SOCKS 端口用 0 (ephemeral)**: 每个出口一个 `Socks5ProxyServer`, 都绑配置里的
 *   `socksPort` (默认 1080) 会互相冲突, 第二个出口必然 bind 失败;
 * - 单出口失败只记 WARNING 并继续: 该出口的路由在匹配时因插件不存在被跳过 (回主出口),
 *   不能让一个坏出口把整个会话拖死。
 */
internal fun VpnController.startAdditionalExits(snapshot: RoutingSnapshot) {
    if (snapshot.exits.isEmpty()) return
    // 设计 §5.4 / I-13: **不阻塞 connect() 返回**。每个出口都是一次完整 SSH 建池 (可达数秒),
    // awaitAll 会让 UI 一直停在 Connecting —— 用户看到的就是"点连接没反应"。
    // 300ms 错峰: N 个出口同时 handshake 容易撞 sshd 的 MaxStartups (默认 10:30:100),
    // 随机 reset 表现为"某个出口莫名其妙启动失败"。
    snapshot.exits.forEachIndexed { index, exit ->
        launch {
            delay(ADDITIONAL_EXIT_STAGGER_MS * (index + 1))
            // 错峰窗口内可能已断开, 或用户在 UI 上禁用了该出口 —— 别再把它拉起来
            if (!isRunning) return@launch
            if (routingTableStore.current().exits.none { it.name == exit.name }) return@launch
            // 单出口异常不能取消兄弟任务 (SupervisorJob 下各自独立), 更不能冒泡到 connect()
            try {
                startAdditionalExit(exit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                addLog("出口 ${exit.name} 启动异常 · ${e.message}", LogLevel.WARNING)
            }
        }
    }
}

private suspend fun VpnController.startAdditionalExit(exit: ProxyExit) {
    val server =
        try {
            serverRepository.getServerById(exit.serverId)
        } catch (e: CancellationException) {
            // Room 挂起查询: 会话取消不能被当成"读取服务器失败"而继续建出口
            throw e
        } catch (e: Exception) {
            addLog("出口 ${exit.name} 跳过 · 读取服务器失败 (${e.message})", LogLevel.WARNING)
            null
        }
    if (server == null) {
        addLog("出口 ${exit.name} 跳过 · 服务器不存在 (id=${exit.serverId})", LogLevel.WARNING)
        return
    }
    // 本地 SOCKS 端口必须 ephemeral: 每个出口一个监听, 都绑配置里的 socksPort 会互相冲突
    val config = TunnelConfig.forSocks5(server).copy(socksPort = 0)
    val startedAt = System.currentTimeMillis()
    val result =
        tunnelManager.startExit(
            id = exit.name,
            protocolId = "socks5",
            label = exit.name,
            serverHost = server.host,
            config = config,
        )
    if (result.isFailure) {
        addLog(
            "出口 ${exit.name} 启动失败 · ${result.exceptionOrNull()?.message}",
            LogLevel.WARNING,
        )
    } else {
        addLog(
            "出口 ${exit.name} 已就绪 (${server.host}) · 建连耗时 ${System.currentTimeMillis() - startedAt}ms",
            LogLevel.INFO,
        )
    }
}

/**
 * 会话中途**禁用**某个附加出口 (UI 开关)。
 *
 * 两条纪律:
 * - 已经建立的连接不受影响 (设计 I-1: 出口状态只影响新连接), 所以**有活跃连接时不能立刻
 *   `stopExit`** —— 那会把正在下载的连接全部 RST;
 * - 空闲后回收资源 (SSH 会话池 3 条 + 本地监听), 否则"禁用"只是把规则停掉而资源一直占着。
 *
 * 最多等 [EXIT_RECLAIM_TIMEOUT_MS]: 超时只记 INFO 留给下次断开, 不在会话中途强杀。
 */
internal fun VpnController.reclaimDisabledExit(exitId: String) {
    if (!isRunning) return
    launch {
        val deadline = System.currentTimeMillis() + EXIT_RECLAIM_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val exit = tunnelManager.exit(exitId)
            if (exit == null) {
                // 失败记录没有插件: exit() 看不到它。不在这里收口, 一条 Failed 会挂到会话结束。
                if (tunnelManager.failedExitsSnapshot().none { it.id == exitId }) return@launch
                if (routingTableStore.current().exits.any { it.name == exitId }) {
                    addLog("出口 $exitId 已重新启用 · 取消回收", LogLevel.INFO)
                    return@launch
                }
                // stopExit 对只有失败记录的 id 只摘记录、不碰插件 (插件在失败时已断开)
                tunnelManager.stopExit(exitId)
                addLog("出口 $exitId 失败记录已清理 (规则在下次连接生效)", LogLevel.INFO)
                return@launch
            }
            // 等待窗口内用户又启用了它 → 立刻放弃回收 (否则"启用"2s 后又被停掉,
            // 而且本会话不会再拉起, 用户看到的是"开关自己弹回去了")
            if (routingTableStore.current().exits.any { it.name == exitId }) {
                addLog("出口 $exitId 已重新启用 · 取消回收", LogLevel.INFO)
                return@launch
            }
            if (exit.plugin.activeConnections == 0) {
                tunnelManager.stopExit(exitId)
                addLog("出口 $exitId 已停止 (规则在下次连接生效)", LogLevel.INFO)
                return@launch
            }
            delay(EXIT_RECLAIM_POLL_MS)
        }
        addLog("出口 $exitId 仍有活跃连接 · 保留到断开 (规则已停止派发)", LogLevel.INFO)
    }
}

/**
 * 附加出口健康巡检 (15s 一次, 与 `runHealthProbe` 同节拍)。
 *
 * 只改 `ActiveExit.health` 与日志: 新连接的选择**已经**按 `plugin.isHealthy` 判定
 * (见 `TcpStateMachine.selectExit`), 所以这里不会改变任何连接的走向 —— 它负责的是
 * "让状态可见 + 恢复有节拍", 否则快照里永远只有 `Ready`。
 */
internal suspend fun VpnController.evaluateExitHealthNow() {
    val routing = routingTableStore.current()
    if (!routing.enabled) return
    val now = System.currentTimeMillis()
    val candidates =
        tunnelManager
            .exitsSnapshot()
            .filter { it.id != ExitId.DEFAULT && ExitHealthEvaluator.shouldProbe(it.health) }
    if (candidates.isEmpty()) return
    // 饱和时探测本身会排队/回环失败 → 假降级; 本轮跳过, 保持原状态
    if (sshIoDispatcher.isSaturated()) return
    val endpoint = settingsDataStore.probeUrl.first() ?: ConnectivityProber.DEFAULT_ENDPOINT
    // 同一节拍内并发探测 (设计 §9.3): 串行 4×3s 会把主探活挤出 15s 节拍
    val results =
        coroutineScope {
            candidates
                .map { exit ->
                    async {
                        val port = exit.plugin.localSocksPort
                        if (port <= 0) {
                            null
                        } else {
                            withTimeoutOrNull(EXIT_PROBE_TIMEOUT_MS) {
                                ConnectivityProber(port, exit.plugin.socksAuth, endpoint).probe()
                            }
                        }
                    }
                }.awaitAll()
        }
    for ((index, exit) in candidates.withIndex()) {
        val probe = results[index] ?: continue // 超时/没有端口: 本轮不判, 保持原状态
        val healthy = probe is ConnectivityProber.Result.Ok && exit.plugin.isHealthy
        val decision =
            ExitHealthEvaluator.decide(
                current = exit.health,
                healthy = healthy,
                lastProbeOkAt = exit.lastProbeOkAt,
                now = now,
            )
        exit.lastProbeOkAt = decision.lastProbeOkAt
        if (decision.health != exit.health) {
            exit.health = decision.health
            exit.degradedSince = if (decision.health == ExitHealth.Degraded) now else 0L
            // A 批的显式发布入口: DEGRADED/RECOVERED 也会经下面的 noteDegraded/
            // noteRecovered 各发布一次 (幂等, 只是多一次 ≤5 条的快照列表); 这里补的是
            // "health 变了但 change 仍为 NONE" 的窗口, 否则 chip 停在旧健康态。
            tunnelManager.publishExitsNow()
        }
        when (decision.change) {
            ExitHealthChange.DEGRADED -> {
                val reason = (probe as? ConnectivityProber.Result.Failed)?.reason ?: "SSH 池无活口"
                tunnelManager.noteDegraded(exit.id, reason)
                addLog("出口 ${exit.id} 不可用 · 已降级 ($reason), 新连接回退主出口", LogLevel.WARNING)
            }
            ExitHealthChange.RECOVERED -> {
                tunnelManager.noteRecovered(exit.id)
                addLog("出口 ${exit.id} 已恢复 · 新连接重新按规则派发", LogLevel.SUCCESS)
            }
            ExitHealthChange.NONE -> Unit
        }
    }
}
