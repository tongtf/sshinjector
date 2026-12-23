# 流程逻辑 Top10 修复波次 (2026-12-23, 10 路并行)

> 前置: 当前树 `assembleDebug`/2269 单测/ktlint/detekt/lint/结构门禁全绿；mutation 与 coverage 的最终重跑由编排者在波次结束后执行。
> 本波只处理流程/生命周期/并发顺序问题，不做新功能。

## 0. 复核结论 (read-only grep)

| # | 问题 | 证据 | 结论 |
|---|---|---|---|
| 1 | gate `uiAvailable` 默认 true | `HostKeyTrustGate.kt:75`；MainActivity 仅 onStart/onStop 维护 (`:111/:125`) | **确认**: Activity 未启动前的后台/开机连接可等满 120s |
| 2 | DNS 投递“一包”窗口 | `VpnTunIo.kt:328-329`: `acceptForDelivery` 后 `writeDnsResponse` | **确认**: 复查与入队非原子 |
| 3 | `DnsResponse` 构造时取当前代际 | `DnsInterceptor.kt:317` 默认 `dnsSessionGeneration.get()`；`DnsQueryPipeline.kt:232,388` 也直接取当前值 | **确认**: reset 后构造的旧查询应答可带新代际 |
| 4 | SSH IO 饱和退化 CallerRuns | `SshIoDispatcher.kt:68` 语义；只有 `Socks5TargetConnector.kt:44`、`VpnExitCoordinator.kt:208`、`DomainIpResolver.kt:81` 做预检 | **确认机制**: 回程中继等无统一准入 |
| 5 | known_hosts 迁移同步 I/O | `JschKnownHosts.kt:309,353,390,421,468` 调 `migrateIfNeededLocked()` | **确认**: init/读写路径可同步迁移 |
| 6 | `PooledSession` 可变构造字段参与 equals | `SshSessionPool.kt:32-41` (`keepAliveJob/healthy/reconnecting/suspect`)；`indexOf` 在 `JschSshClient.kt:426`、`SshSessionPool.kt:425` | **确认**: 同类身份风险仍在 |
| 7 | `clear()` 与在途 trim | `DomainStatsStore.kt:283-293` 清 gate；`:338` 启动 sweep，完成时不再校验会话 | **确认**: 旧 sweep 可淘汰新条目 |
| 8 | planner 只防回拨 | `ChannelOpenPlanner.kt:45,64` `maxSeenNowMs`；默认时钟仍是墙钟 | **确认**: 前跳会耗尽预算 |
| 9 | 用量淘汰非原子 | `AppUsageStore.kt:225-233` `countAll()`/`deleteOldestDay()` 循环；`trimBacklog` 进程内 | **确认**: 并发下表状态可漂移 |
| 10 | ServerDeleter 悬空 last id | `ServerDeleter.kt:73-77` finally 清理；清理失败/进程死亡仍悬空；`BootReceiver.kt:47` 仅在下次开机兜底 | **确认**: 本会话内仍可能悬空 |

## 1. 十路任务与文件所有权

| 流 | 任务 | Owned files | 验收 |
|---|---|---|---|
| 1 | Gate 可见性 fail-closed | `HostKeyTrustGate.kt`, `MainActivity.kt`, `MainViewModel.kt`, 对应 3 个测试 | 默认不可见；onStart 开、onStop 关 (旋转豁免)；后台/开机请求快速失败，不占 120s |
| 2 | DNS 投递代际设计 (只写文档) | NEW `2026-12-23-dns-delivery-generation-design.md` | 给出无阻塞锁协议/TunWriter API/回退与测试方案；不改源码 |
| 3 | `DnsResponse` 代际显式化 | `DnsInterceptor.kt`, `DnsQueryPipeline.kt`, `DnsSystemResolver.kt`, `DnsResponseQueue.kt`, `DnsResponseQueueTest.kt`, `DnsOnResponseTest.kt` | 删除默认捕获；所有构造点显式传 pending/query 入口代际；测试锁 reset 后旧应答被拒 |
| 5 | known_hosts 迁移后台化 | `JschKnownHosts.kt`, `KnownHostsManagerTest.kt` | 迁移在单线程后台串行；读路径迁移中继续 v1；失败重试；带注入 dispatcher 测试 |
| 6 | `PooledSession` 身份收口 | `SshSessionPool.kt`, `PooledSessionIdentityTest.kt` (+ 必要测试构造点) | 所有可变字段不参与 equals/copy；`indexOf` 在每个字段变化后仍定位正确槽位 |
| 7 | DomainStats clear/sweep 代际 | `DomainStatsStore.kt`, `DomainStatsStoreTest.kt` | clear 递增代际；旧 sweep 不淘汰新条目；门控/计数不污染 |
| 8 | planner 单调默认时钟 | `ChannelOpenPlanner.kt`, `ChannelOpenPlannerTest.kt` | 生产默认用单调时钟；注入时钟测试保持；KDoc 说明 |
| 9 | 用量淘汰事务化 | `AppUsageStore.kt`, `AppUsagePersistence.kt`, `RoomAppUsagePersistence.kt`, `AppUsageDao.kt`, `AppUsageStoreTest.kt`, `RoomAppUsagePersistenceTest.kt` | 单事务返回删除天数/剩余行；失败不半删；`trimBacklog` 语义保留 |
| 10 | ServerDeleter 清理重试与归因 | `ServerDeleter.kt`, `ServerDeleterTest.kt` | clear 失败重试一次；主异常不被清理异常吞 (addSuppressed)；测试覆盖 |
| 4 | SSH IO 饱和准入 | `SshIoDispatcher.kt`, `SshIoDispatcherTest.kt` | 关键调用线程绝不再内联跑阻塞 SSH；有界溢出/拒绝策略 + 计数 + 测试 |

> 流 4 只在 dispatcher 内部解决，不改调用点；若必须改调用点，停止并报告。

## 2. 冲突矩阵

- 流 3 独占全部 DNS 源/测试；流 2 只写文档，不碰它们。
- 流 5 独占 `JschKnownHosts.kt`；流 10 独占 `ServerDeleter*`。
- 流 6 独占 `SshSessionPool.kt`；流 4 独占 `SshIoDispatcher.kt`。
- 流 1 独占 `MainActivity/MainViewModel/HostKeyTrustGate` 及其测试。
- 流 7 独占 `DomainStatsStore*`；流 8 独占 `ChannelOpenPlanner*`；流 9 独占 `AppUsage*`。

## 3. 统一约束

- 行为零变化优先；任何有意变更都要在报告里写 old→new。
- 修改既有文件 COPY-FIRST 备份到 `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/backups/`。
- 流内禁止 `gradle/gradlew` 与 git 写；可用只读脚本和缓存 Kotlin 编译器做子集验证。
- 测试确定性: fake/latch/虚拟时间, 有界等待, 无 sleep。
- 报告: 文件+行数、行为变化、测试、grep 调用点、残余风险。

## 执行状态 (rolling)

- DONE · 源码标记 (树内核实): F1 gate 默认 false (`HostKeyTrustGate.kt:80`; `MainActivity.kt:110,124` onStart 开 / onStop 关 + 旋转豁免; `MainActivityHostKeyTrustLifecycleTest.kt`); F2 设计文档 (`2026-12-23-dns-delivery-generation-design.md`, 166 行); F3 `DnsResponse.generation` 无默认值 (`DnsInterceptor.kt:409`); F4 overflow 策略 (`SshIoDispatcher.kt:117,120`; `SshIoDispatcherTest.kt` 饱和准入/溢出有界/拒绝不内联); F5 `KnownHostsMigrator.kt:79` (`JschKnownHosts.kt` 506 行); F6 `PooledSession` 身份 = `session`+`scope`, 可变状态全为 body 属性 (`SshSessionPool.kt:40-77`); F7 `sessionEpoch` (`DomainStatsStore.kt:192,321`); F8/F11 `DEFAULT_PLANNER_CLOCK` = `monotonicNowMs` (`ChannelOpenPlanner.kt:121,135`); F9 `trimToMaxRows` (`AppUsageDao.kt:70`); F10/F22 清理重试 + `addSuppressed` (`ServerDeleter.kt:104,131`); F13 测试 `DnsResponse(` 全显式 generation (`DnsInterceptorTest.kt:395`)。
- DONE · 报告标记 (报告头声明流号 = F 号且 PASS): F12→r24 · F15→r25 · F18→r26 · F21→r28 · F24→r30 · F25→r31 · F27→r32 · F30→r33 · F33→r35 · F36→r37 · F40→r39 · F44→r42 · F45→r43 · F48→r44 · F49→r45 · F50→r46 · F52→r48 · F54→r49。
- 未认领 (有 flow-logic 报告但不在本轮候选清单, 待编排者裁定): r27 (流20) · r29 (流23) · r47 (流51) · r52 (流52, 未标波次) · r55 (流55, 未标波次) · r64 (流64)。
- IN FLIGHT (无结果声明): F14 · F19 · F26 · F28 · F29; 其余候选 F 无 flow-logic 报告; F32 仅有 r34 (真源编译失败, 0 执行) → 不认 DONE。
- 最终 Gradle/mutation/coverage 待波次结束后由编排者统一重跑。
