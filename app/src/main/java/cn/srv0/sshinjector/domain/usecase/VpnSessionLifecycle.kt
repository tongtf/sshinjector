package cn.srv0.sshinjector.domain.usecase

import android.util.Log
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.GfwListMatcher
import cn.srv0.sshinjector.domain.vpn.SessionTeardown
import cn.srv0.sshinjector.domain.vpn.StageCounters
import cn.srv0.sshinjector.domain.vpn.dnsTransportFor
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.resetSessionState
import cn.srv0.sshinjector.domain.vpn.routing.DomainExitPromotion
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream

/*
 * 会话装配 (connect) 与 TUN 流重建 (从 [VpnController] 拆出的同包协作者)。
 *
 * `connect` 是公开入口 [VpnController.connect] 的实现: 隧道 → DNS → 路由 → TUN 写出口 →
 * 各后台循环 → packetLoop 的固定顺序 (顺序即语义, 改动前先读 AGENTS.md「会话生命周期」)。
 * 另含广告规则三源编译 (`loadAdBlockRules`, 连接时与"应用/撤销"时共用) 与
 * `rebuildTunInterface` (白名单/模式热更新时只换 TUN 流, SSH 隧道不受影响)。
 *
 * 全部是 [VpnController] 的扩展函数: `disconnect()` 清理链、日志文案与阶段推进都保持原样,
 * 只搬位置 (对外方法仍是 [VpnController] 的成员, 签名不变)。
 */

/**
 * 启动 VPN 连接
 * 正确顺序: 隧道连接 → DNS 设置 → 数据包处理
 */
@Suppress("LongMethod", "ThrowsCount") // 会话装配单链路; 每条失败分支都必须原样抛出给服务层归因
internal suspend fun VpnController.connectSession(
    server: ServerConfig,
    password: String?,
): Result<Unit> {
    if (isRunning) {
        addLog("VPN 已在运行中", LogLevel.WARNING)
        return Result.failure(IllegalStateException("VPN already running"))
    }

    currentServer = server
    isRunning = true
    // 新一轮连接: 分阶段计数与评估窗口清零, 避免上一会话的增量污染本轮归因
    StageCounters.reset()
    stageEvaluator.reset()
    // I-6: TUN 丢弃计数是**进程级** AtomicLong, 不清零会让新会话的快照带着上一会话的
    // 累计值 (无 adb 现场判读"刚连上就丢了 5MB"会被严重带偏)。清零发生在会话开始,
    // 而快照取样在 disconnect 之前 (R8), 两者无交叉。
    droppedTunControlPackets.set(0)
    droppedTunControlBytes.set(0)
    trailingBytesDropped.set(0)
    droppedNoTun.set(0)
    // 故障归因按会话清零: "本会话 N 类 M 次" 必须名副其实
    AppMetrics.resetSession()
    // 进程级只读计数/滞回状态: 不清零会让上一会话的 TUN 死流计数/内存收紧状态
    // 带进新会话 (第一包失败就判死 / 92% 内存看门狗被静默跳过)
    consecutiveReadFailures = 0
    watchdogTightened = false
    // 新一轮连接: 清掉上一次的健康归因/出口 IP/流程阶段, 重新从"未验证"开始
    updateState {
        it.copy(
            status = VpnState.VpnStatus.Connecting,
            server = server,
            verified = false,
            failedStep = null,
            exitIp = null,
            connectStage = null,
        )
    }

    return try {
        // 0. 载入资源档位 (P0) 并按档位建立全出口共享连接预算。
        //    档位参数在**连接时**一次性下发: 连接级参数只对新连接生效, 全局上限立即生效。
        applyResourceProfile()
        connectionBudgetHolder.startSession(resource.limits.limits.maxConnections)
        // 自动优化要读 Room/写 DataStore, **不能**挡在建连之前 (会拖慢建连/重连);
        // 它只影响新连接, 放在会话启动后异步跑即可。
        launch {
            try {
                autoOptimize()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        // DNS 会话边界: 清空在途查询/缓存/待投递应答 (跨会话投递会污染新 TUN)
        dnsInterceptor.resetSessionState()
        // 域名统计是**会话级**: 新会话从零开始; 断开后数据保留供页面/导出查看
        // (下次连接才清, 不是断开就清)
        domainStats.clear()

        // 1. 启动隧道插件 (内含 SSH TCP+握手, 连接流程中最慢阶段)
        val tunnelConfig = TunnelConfig.forSocks5(server, password)
        updateState { it.copy(connectStage = ConnectStage.TUNNEL) }
        addLog("正在连接隧道 (socks5)...", LogLevel.INFO)
        val tunnelResult =
            tunnelManager.startExit(
                id = ExitId.DEFAULT,
                protocolId = "socks5",
                label = "",
                serverHost = server.host,
                config = tunnelConfig,
            )
        if (tunnelResult.isFailure) {
            val errorMsg = tunnelResult.exceptionOrNull()?.message ?: "Tunnel connection failed"
            addLog("隧道连接失败: $errorMsg", LogLevel.ERROR)
            throw Exception(errorMsg)
        }
        addLog("隧道连接成功: socks5", LogLevel.SUCCESS)

        // 多出口: 会话开始解析规则快照 (关闭时 snapshot = DISABLED, 连规则文本都不解析),
        // 再按快照启动附加出口。启动失败只降级该出口 (规则在匹配时跳过), 绝不阻断主出口。
        appIdentity.clear()
        val routing = routingTableStore.refresh()
        // D-5 (2026-11-25 决策): 只判规则文本, 不看出口可用性。出口没起来时也要提升成假 IP
        // 把连接拉进隧道, 由 TCP 阶段的 selectExit 回退主出口; 否则真实 IP 不进 TUN, 规则静默失效。
        // 会话级开关: 中途打开多出口时不改变 DNS 提升 (附加出口要等下次连接才启动,
        // 否则规则命中的域名被拉进 TUN 却找不到出口 → failover=off 时直接 RST)
        VpnController.sessionMultiExitEnabled = routing.enabled
        val promotesDomain: (String) -> Boolean = { domain ->
            DomainExitPromotion.shouldPromoteInSession(
                sessionMultiExitEnabled = VpnController.sessionMultiExitEnabled,
                snapshot = routingTableStore.current(),
                domain = domain,
            )
        }
        dnsInterceptor.setExitDomainRulePredicate(promotesDomain)
        if (routing.enabled) startAdditionalExits(routing)

        // 3. 设置 DNS 拦截器
        updateState { it.copy(connectStage = ConnectStage.DNS) }
        packetProcessor.setDnsInterceptor(dnsInterceptor)
        // S5: IPv6 开关联动 — TUN 侧丢弃 v6 包 + DNS AAAA 回空应答
        packetProcessor.setEnableIPv6(server.enableIPv6)
        packetProcessor.setMtu(server.mtu)
        dnsInterceptor.setEnableIPv6(server.enableIPv6)
        val dnsModeValue = settingsDataStore.dnsMode.first()
        transportMode = dnsTransportFor(dnsModeValue, whitelistPackages)
        dnsInterceptor.setTransportMode(transportMode)
        if (dnsModeValue == DNS_MODE_WHITELIST && whitelistPackages.isEmpty()) {
            addLog(
                "白名单为空: 全部流量不走隧道, DNS 按本地直连解析 (避免假 IP 无路由)",
                LogLevel.INFO,
            )
        }
        dnsInterceptor.setDomainListManager(domainListManager)

        // 广告过滤: 连接时配置, 对所有 DNS 传输模式统一生效 (命中即回 0.0.0.0,
        //   不解析 / 不进缓存 / 不消耗隧道或系统 DNS); 规则 = 内置清单 + 用户自定义域名
        val adEnabled = settingsDataStore.adBlockEnabled.first()
        // 必须先接线再设开关: DnsInterceptor.adBlocker 不注入就是死代码
        // (isBlocked 恒 null 放行, 开关/规则全是摆设), 与本控制器持有同一 @Singleton 实例
        dnsInterceptor.setAdBlocker(adBlocker)
        dnsInterceptor.setEnabledAdBlock(adEnabled)
        if (adEnabled) {
            launch {
                try {
                    adBlocker.setMatcher(loadAdBlockRules())
                    addLog("广告过滤规则已加载", LogLevel.INFO)
                } catch (e: CancellationException) {
                    // 会话被取消/重建时 loadAdBlockRules 会抛出取消, 不能降级成"加载失败"
                    throw e
                } catch (e: Exception) {
                    addLog(
                        "广告规则加载失败, 将仅使用可用清单: ${e.message}",
                        LogLevel.WARNING,
                    )
                }
            }
        }

        // 传递系统 DNS 服务器到 DnsInterceptor (SYSTEM/DOMAIN_SPLIT 模式需要)
        val systemDns = getSystemDnsServers()
        dnsInterceptor.setSystemDnsServers(systemDns)

        // 设置 socket 保护函数: SYSTEM/DOMAIN_SPLIT 用于 DNS 绕过 VPN 直查;
        // REMOTE/WHITELIST 用于非 A/AAAA 查询 (MX/TXT/PTR) 走系统 DNS 直查, 避免被吞
        dnsInterceptor.setProtectFunction { socket ->
            protectDatagramChannel?.invoke(socket) ?: false
        }

        // 域名分流模式: 启动时检查并后台刷新域名列表 (24h 间隔)
        if (transportMode == DnsInterceptor.DnsTransport.DOMAIN_SPLIT) {
            launch {
                val needRefresh = domainListManager.shouldRefresh()
                addLog(
                    "域名列表刷新检查: ${if (needRefresh) "需要" else "无需"}",
                    LogLevel.DEBUG,
                )
                if (needRefresh) {
                    addLog("正在更新域名列表...", LogLevel.INFO)
                    domainListManager.update()
                }
            }
        }

        addLog("DNS 拦截器已配置 (模式: $transportMode)", LogLevel.INFO)

        // 4. 解析排除路由 (CIDR)
        updateState { it.copy(connectStage = ConnectStage.ROUTES) }
        excludedRoutes = baseExcludedRoutes()

        // SYSTEM 模式: DNS 服务器必须走 protected socket, 不能被本 VPN 路由吞掉
        addSystemDnsBypassRoutes(systemDns)

        if (excludedRoutes.isNotEmpty()) {
            addLog("排除路由: ${excludedRoutes.size} 条规则", LogLevel.INFO)
        }

        // 5. 建 TUN 写出口 (单写者队列) 并接上 PacketProcessor
        startTunWriter()
        addLog("TUN 写回通道已就绪", LogLevel.DEBUG)

        // 6. 启动连接清理定时任务
        launch { connectionCleanupLoop() }
        addLog("连接清理任务已启动", LogLevel.DEBUG)

        // 6.1 启动独立 DNS 响应投递协程 (修复 DNS 死锁)
        launch { dnsResponseDeliveryLoop() }
        addLog("DNS 响应投递协程已启动", LogLevel.DEBUG)

        // 6.2 启动统计节流发布协程
        launch { statsFlushLoop() }
        addLog("统计发布协程已启动", LogLevel.DEBUG)
        // 冷启动阶段 (Application/首个 Activity) 的违规在这里落一行
        logStrictModeViolations("connect")

        updateState {
            it.copy(
                status = VpnState.VpnStatus.Connected,
                stats = it.stats.copy(startTime = java.util.Date()),
            )
        }

        addLog("VPN 连接已建立，开始处理数据包", LogLevel.SUCCESS)

        // 7. 启动数据包处理循环
        // 代际必须在 launch 之外同步递增: rebuildTunInterface 会同步 ++, 若这里在
        // 协程体内才求值, 新旧两个 loop 可能拿到同一代际而并发读同一个 readBuffer。
        packetLoopJob?.cancel()
        val generation = ++tunGeneration
        packetLoopJob = launch { packetLoop(generation) }

        Result.success(Unit)
    } catch (e: CancellationException) {
        // I-5: 取消 ≠ 连接失败。必须走完整清理并原样上抛 —— 折进下面的 catch (Exception)
        // 会被记成 ERROR「连接失败」并吞掉取消语义 (调用方以为会话仍在建)。
        // NonCancellable: 清理链本身不能再被同一个取消打断 (stopAll 是 suspend)。
        withContext(NonCancellable) { disconnect() }
        throw e
    } catch (e: Exception) {
        addLog("连接失败: ${e.message}", LogLevel.ERROR)
        disconnect()
        Result.failure(e)
    }
}

/**
 * 编译广告过滤规则, 优先级从高到低:
 * 1) 基础规则取 [cn.srv0.sshinjector.data.local.AdBlockManager] 缓存内的远程清单(已内含内置规则)优先,
 *    未配置远程 URL / 缓存过期(≥3 天未更新) / 首次启动时回退内置 assets/adblock.txt;
 * 2) 用户手写规则 (设置页可编辑) —— 仅用于查漏补缺(增/减), 叠加其上, 不整体替换;
 * 3) 统计生成规则 (`ad_block_rules_from_stats`, P1 建议→应用) —— **独立键**,
 *    这样"移出"永远是精确删行, 绝不会误删用户手写规则 (设计 §8.0 纪律 ①)。
 * 连接时与"应用/撤销"时调用; 任一来源读取失败都不影响其它来源, 仅降级。
 *
 * 挂在 [Dispatchers.Default] 上执行: 解析可能上千行 + 读 assets, 而调用点之一是
 * "应用建议"的 UI 路径 (`StatsListApplier`), 放主线程会卡顿。
 */
internal suspend fun VpnController.loadAdBlockRules(): GfwListMatcher =
    withContext(Dispatchers.Default) {
        val localEdit = readRules { settingsDataStore.adBlockRules.first() }
        val fromStats = readRules { settingsDataStore.adBlockRulesFromStats.first() }
        // 基础规则: 优先用缓存内的远程清单(已内含内置), 否则回退内置 assets/adblock.txt。
        val base = remoteOrBuiltIn()
        val overlays = listOfNotNull(localEdit, fromStats).filter { it.isNotBlank() }
        GfwListMatcher.parse(if (overlays.isEmpty()) base else base + "\n" + overlays.joinToString("\n"))
    }

/** 读一条规则来源; 异常/空白 → null (不影响其它来源)。 */
private suspend fun VpnController.readRules(reader: suspend () -> String): String? =
    try {
        reader().takeIf { it.isNotBlank() }
    } catch (e: CancellationException) {
        // Flow.first() 是挂起点: 取消必须原样上抛, 不能被当成"读取失败"吞掉
        throw e
    } catch (e: Exception) {
        Log.w("VpnController", "读取广告规则失败: ${e.message}")
        null
    }

/** 基础规则源: 缓存内的远程清单(已内含内置规则)优先, 未配置/首次则回退内置清单。 */
private suspend fun VpnController.remoteOrBuiltIn(): String {
    val remote = runCatching { adBlockManager.currentRules() }.getOrNull().orEmpty()
    return if (remote.isNotBlank()) remote else readBuiltinAsset()
}

/** 读取编译期内置广告清单 assets/adblock.txt, 失败返回空串。 */
private fun VpnController.readBuiltinAsset(): String =
    try {
        context.assets.open("adblock.txt").use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (e: Exception) {
        Log.w("VpnController", "load adblock.txt failed: ${e.message}")
        VpnController.appLogThrottled(
            "广告清单加载失败 — ${e.message} · 内置规则未生效",
            level = LogLevel.WARNING,
            throttleKey = "广告清单加载失败",
        )
        ""
    }

/**
 * 重建 TUN 接口 (白名单/模式热更新时由 VpnService 调用)
 * 关闭旧 TUN 流, 替换为新的 fd, 并重启数据包循环。SSH 隧道不受影响。
 */
internal fun VpnController.rebuildTunInterfaceInternal(fd: FileDescriptor) {
    if (!isRunning) {
        // 未运行时不换流, 关闭传入 fd 防止泄漏
        try {
            java.io.FileInputStream(fd).close()
        } catch (_: Exception) {
        }
        return
    }
    val generation = ++tunGeneration
    try {
        inputStream?.close()
    } catch (_: Exception) {
    }
    try {
        closeTunWriter()
    } catch (_: Exception) {
    }
    try {
        outputStream?.close()
    } catch (_: Exception) {
    }
    vpnInterface = fd
    inputStream = FileInputStream(fd)
    outputStream = FileOutputStream(fd)
    startTunWriter()
    packetLoopJob?.cancel()
    packetLoopJob = launch { packetLoop(generation) }
    addLog("TUN 接口已重建", LogLevel.INFO)
}

/**
 * 设置 VPN 接口 (由 VpnService 调用)。
 */
internal fun VpnController.installVpnInterface(fd: FileDescriptor) {
    vpnInterface = fd
    inputStream = FileInputStream(fd)
    outputStream = FileOutputStream(fd)
}

/**
 * 按当前三源编译一份广告规则匹配器 (P1 UI 查询"某域名是否在名单里")。
 * 只读: 不动运行中的 [adBlocker] matcher, 也不看总开关 (名单成员 ≠ 是否正在拦截)。
 */
internal suspend fun VpnController.adBlockMatcherSnapshotFromSources(): GfwListMatcher = loadAdBlockRules()

/**
 * 会话清理核心段 —— `disconnect()` 与 `forceReset()` 共用。
 *
 * 顺序与"单步失败不跳过后续步骤"的语义收敛在 [SessionTeardown]; 这里只负责把各步骤
 * 接到真实协作者上。任何一步失败都只记日志, 不能让断开链卡在中途 (否则后续的
 * `stopAll` / 关流 / 状态复位全部跳过, 从"断开慢"变成"断不开")。
 */
internal suspend fun VpnController.runSessionTeardown() {
    SessionTeardown(
        emitSnapshot = { emitDataPlaneSnapshot(force = true) },
        resetDnsSession = { dnsInterceptor.resetSessionState() },
        resetTcpState = { packetProcessor.resetTcpState() },
        flushUsage = { withContext(NonCancellable) { resource.usage.flush() } },
        stopTunnels = {
            addLog("正在断开隧道连接...", LogLevel.INFO)
            tunnelManager.stopAll()
            addLog("隧道连接已断开", LogLevel.INFO)
        },
        clearBudgetAndRouting = {
            connectionBudgetHolder.clearSession()
            routingTableStore.reset()
        },
        closeStreams = {
            closeAllStreamsSafely()
            addLog("TUN 数据流已关闭", LogLevel.DEBUG)
        },
        onStepError = { step, e ->
            if (step == SessionTeardown.STEP_STOP_TUNNELS) {
                addLog("隧道断开错误: ${e.message}", LogLevel.ERROR)
            } else {
                Log.w("VpnController", "会话清理步骤失败 · $step — ${e.message}")
            }
        },
    ).run()
}

/** 三个 close 各自兜底: 第一个抛异常不能跳过后面两个。 */
private fun VpnController.closeAllStreamsSafely() {
    try {
        inputStream?.close()
    } catch (_: Exception) {
    }
    try {
        closeTunWriter()
    } catch (_: Exception) {
    }
    try {
        outputStream?.close()
    } catch (_: Exception) {
    }
}

/**
 * 名单改变后重编译广告 matcher, 让规则**无需重连**即时生效 (设计 §8.2)。
 *
 * 未连接时只落库 (DataStore 已写) 并记 INFO —— 不是错误: 下次连接 [loadAdBlockRules] 自然带上。
 */
internal suspend fun VpnController.reloadAdBlockRulesInternal() {
    if (!isRunning) {
        addLog("广告名单已保存 · 未连接 — 下次连接生效", LogLevel.INFO)
        return
    }
    try {
        adBlocker.setMatcher(loadAdBlockRules())
        addLog("广告名单已重载 — 命中规则即时生效 (无需重连)", LogLevel.INFO)
    } catch (e: CancellationException) {
        // loadAdBlockRules 会在挂起点读取 DataStore: 取消不能被记成"重载失败"
        throw e
    } catch (e: Exception) {
        addLog("广告名单重载失败 — ${e.message}", LogLevel.WARNING)
    }
}
