# 资源泄漏 Top10 收口波次 (2026-12-23, 10 路并行)

> 前置: 当前树 `assembleDebug`/2342 单测/ktlint/detekt/lint/结构门禁全绿。
> 本波只处理资源生命周期; 每路完成后补下一路, 最后统一跑 Gradle + mutation + coverage。

## 0. 复核 (read-only grep, 2026-12-23)

| # | 问题 | 证据 | 判定 |
|---|---|---|---|
| 1 | `TcpStateMachine.scope` 子协程不随会话取消 | `TcpStateMachine.kt:88` `CoroutineScope(IO+SupervisorJob())`; `reset():582` 无 `scope`/`children` 取消 | **真实泄漏** (每会话可滞留协程与其引用) |
| 2 | `TunWriter` 写线程卡住后无法回收 | `TunWriter.kt:285` `join(joinTimeoutMs)`; `:291-293` 仅 `failRemaining` + WARNING, 线程仍持流/队列 | **真实泄漏** (线程 + 流) |
| 3 | `SshIoDispatcher` overflow 满时丢弃 Runnable | `SshIoDispatcher.kt:121-126` `overflowDropped++` 后返回; 对应协程永不恢复 | **真实泄漏** (挂起协程与连接对象) |
| 4 | `HostKeyTrustCoordinator` 在途提示不可取消 | `cancelAll():187` 完成组; `prompt():203` `withTimeoutOrNull(120s){ confirm }`, 无 prompt Job/取消信号 | **有界滞留** (≤120s, 占 KEX/IO 线程) |
| 5 | `AppUidLabels.cache` 无界 | `AppUidLabels.kt:30` `ConcurrentHashMap<Int,String>()`, 无淘汰 | **无界内存** (随见过的 uid 增长) |
| 6 | 启动失败出口保留已断开插件对象 | `TunnelManager.startExit` 失败分支保留 `Failed` 条目并 `plugin.disconnect()`; `entry.plugin` 仍被表引用 | **保留而非线程泄漏** (对象图直到重建/stopAll) |
| 7 | `KnownHostsMigrator.scope` 从不取消 | `KnownHostsMigrator.kt:67` `CoroutineScope(SupervisorJob()+dispatcher)`; 无 close | **进程级有界** (生产单例; 多实例测试累积) |
| 8 | `DomainStatsStore.trimScope` 从不取消 | `DomainStatsStore.kt:145` 每实例建 scope; 无 close | **进程级有界** (单例; 测试实例多) |
| 9 | `VpnController.reconcilerScope` 不随 disconnect 取消 | `VpnController.kt:181`; `VpnExitCoordinator.kt:30,61` 明确刻意独立于会话 | **刻意长生命周期** (需诊断, 非盲改) |
| 10 | `VpnNetworkMonitor` 保留最后快照 | `VpnNetworkMonitor.kt:152-158` `unregister()` 不清 `physicalNetworkState` (文档化) | **刻意保留小不可变值** (需测试/文档) |

## 1. 十路任务

| 流 | 任务 | Owned files | 验收 |
|---|---|---|---|
| L1 | 会话子协程取消 | `TcpStateMachine.kt`, NEW `TcpSessionScopeTest.kt` | `reset()` 取消全部子协程, scope 本身仍可复用; 测试钉住滞留协程被取消 |
| L2 | 卡住写线程回收 | `TunWriter.kt`, `TunWriterTest.kt` | join 超时后关闭流以解阻塞, 再次有界 join, 计数; 正常排空不变 |
| L3 | overflow 满不得静默挂起 | `SshIoDispatcher.kt`, `SshIoDispatcherTest.kt` | 计数+WARNING 后抛 `RejectedExecutionException` (让协程失败而非永久挂起); 测试锁语义 |
| L4 | 在途提示可取消 | `HostKeyTrustCoordinator.kt`, `HostKeyTrustCoordinatorTest.kt` | `cancelAll()` 让不返回的 UI 提示尽快结束; 组仍 `Cancelled`; 无 Job 泄漏 |
| L5 | 有界图标标签缓存 | `AppUidLabels.kt`, `AppUidLabelsTest.kt` | 有界 LRU (容量固定), 命中率/并发安全测试; 不再无界增长 |
| L6 | 失败出口轻量化 | `TunnelManager.kt`, `TunnelManagerExitTest.kt` | 失败记录仍出现在快照, 但不再持有 `plugin`; 重建/停止/全停语义不变 |
| L7 | 迁移 scope 生命周期 | `KnownHostsMigrator.kt`, `JschKnownHosts.kt`, `KnownHostsManagerTest.kt` | scope 由注入/共享持有或提供 close; 不再每 manager 新建不可关 scope; 测试 |
| L8 | trim scope 生命周期 | `DomainStatsStore.kt`, `DomainStatsStoreTest.kt` | 生产使用进程级共享 scope; 注入 scope 的测试语义不变; 文档化永不取消 |
| L9 | 对账 scope 诊断 | `VpnController.kt`, `VpnStatsPublisher.kt`, `DataPlaneSnapshot.kt`, `DataPlaneSnapshotTest.kt`, `VpnControllerLifecycleTest.kt` | 快照显示 `reconciler 子任务 N`; 断开后不增长; 文档说明刻意不取消 |
| L10 | 网络快照保留契约 | `VpnNetworkMonitor.kt`, `VpnNetworkMonitorStateTest.kt` | 测试钉住 unregister 保留最后值; 提供 `resetForTest()`; KDoc 说明生产保留原因 |

## 2. 冲突矩阵

- L1 独占 `Tcp*`; L2 独占 `TunWriter*`; L3 独占 `SshIoDispatcher*`.
- L4 独占 `HostKeyTrustCoordinator*`; L5 独占 `AppUidLabels*`.
- L6 独占 `TunnelManager*`; L7 独占 `KnownHosts*`; L8 独占 `DomainStatsStore*`.
- L9 独占 `VpnController/VpnStatsPublisher/DataPlaneSnapshot`; L10 独占 `VpnNetworkMonitor*`.
- 每路只改 own files; 需要越界时停下报告。

## 3. 统一约束

- 行为零变化优先; 有意的语义变化 (L3 抛拒绝) 必须写 old→new 并在 AGENTS/KDoc 说明。
- COPY-FIRST 备份到 `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/backups/`。
- 流内禁止 Gradle/git 写; 可用缓存 Kotlin 编译器做子集验证。
- 测试确定性: 虚拟时间/闩锁, 有界等待, 无 sleep。
- 报告: 文件+行数、行为变化、测试、grep 调用点、残余风险。

## 执行状态 (rolling, 2026-12-23 17:45)

> 只认树内标记 (file:line 或报告号): 有标记才 DONE。整树未提交, git 脏状态不用于判在途。

- DONE L1–L5: L1 `TcpHandshake.kt:79,111` + `TcpStateMachine.kt:597` · L2 `TunWriter.kt:387` · L3 `SshIoDispatcher.kt:249,366` · L4 `HostKeyTrustCoordinator.kt:139,229,257` · L5 `AppUidLabels.kt:35,97`
- DONE L6–L10: L6 `TunnelManager.kt:85` · L7 `KnownHostsMigrator.kt:34,54` · L8 `DomainStatsStore.kt:88,161` · L9 `VpnStatsPublisher.kt:110` · L10 `VpnNetworkMonitor.kt:161,349`
- DONE L38/L72 通道归属: `TcpHandshake.kt:238,329` + `TcpSessionScopeTest.kt:453,514` (标记写 L38/L18; L72 无独立标记)
- DONE L45 DNS 调度生命周期: `DnsInterceptorSchedulerTest.kt:20`
- DONE L64/3.2 markSynSent: `TcpSynState.kt:16` + `TcpStateMachine.kt:250-254`; report #99; L64 归属待复核 (wave summary 指 L91)
- DONE L77 信任协调器 5.4/5.6: r102 (+2 用例) + `HostKeyTrustCoordinator.kt:187,291,305`; reports #52/#102/#120/#36
- DONE L85/L121 结算上界/中断关闭: `TunWriter.kt:316,337,359` + `TunWriterSettlementBoundTest.kt:15` (评审 1.3); `TunWriter.kt:410,426` + `TunWriterTest.kt:367` (评审 1.5); reports #108/#53
- DONE L67/L88 onClosed/闸内计数: `Socks5Connection.kt:372,420` + `Socks5CloseRobustnessTest.kt:38` (评审 2.4); `DomainStatsStore.kt:334` + `DomainStatsStoreTest.kt:616` (评审 4.3)
- DONE L93 会话代际 (3.1): `TcpHandshake.kt:66-120` (`rotate`) + `TcpSessionScopeTest.kt` (mockito audit 归属)
- DONE L21/L29/L150 (功能标记, L 号不在树内): `VpnStatsPublisher.kt:195-208` + `TunnelManagerExitTest.kt:1206+` · `VpnTunIo.kt:444-467` · `DomainListManagerTest.kt:37-46`
- 在途 (无结果): `SingleFlightLruCacheTest.kt` 17:41 (无 L 号) 与 `TcpSessionScopeTest.kt` 17:36 (L93/L1) 仍在写; `DomainListManagerTest.kt` 17:28 是 L150 的落点; 文档 verification-index / wave-summary / final-gate-runbook / test-compile-probe-3 仍在写
- final Gradle/mutation/coverage gates: pending; 验证报告见 `2026-12-23-verification-index.md`
