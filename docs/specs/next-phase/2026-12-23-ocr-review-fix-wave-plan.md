# OCR 评审 33 条修复波次 (2026-12-23, 并行滚动)

> 来源: `ocr review` 对提交 `24d0287` 的并行评审 (94 文件, 33 findings: 14 medium / 19 low, 0 high)。
> 前置: `assembleDebug`/2450 单测/ktlint/detekt/lint/结构门禁/覆盖率 46.82%/mutation 31/31 全绿。
> 纪律: 每路先**复核**再修; 复核不成立就只写报告不改代码。行为变化必须 old→new 说明并同步 KDoc/AGENTS。

## 0. 逐条处置

| # | 位置 | 处置 | 流 |
|---|---|---|---|
| 1 | ServerProvisioner.kt:287 `hostKeys` 可空默认 | FIX: 改必填 | S6 |
| 2 | ci.yml:253 去掉 PR 期 R8 冒烟 | FIX: 加无签名 `minifyReleaseWithR8`/`shrinkReleaseRes` | S22 |
| 3 | KnownHostsMigrator.kt:142 `skipped` 恒 0 | FIX: 删死分支或改真实口径 | S5 |
| 4 | VpnStatsPublisher.kt:244-247 失败原因未去换行 | FIX: 去 `\r`/`\n` 再截断 | S12 |
| 5 | VpnStatsPublisher.kt:208 活动+失败两次读可能同 id 双现 | FIX: 合并后按 id 去重(活动优先) | S12 |
| 6 | DataPlaneSnapshot.kt:64-65 默认值 0 与 KDoc 矛盾 | FIX: 去默认值, 编译器强制采样 | S13 |
| 7 | VpnPacketRouting.kt:238 排队过久仍发注定失败的查询 | FIX: 任务开头复查代际提前返回 | S21 |
| 8 | DnsSystemResolver.kt:263-264 setID/toWire 在 sessionLock 内 | FIX: 锁外准备字节, 锁内只投递 | S20 |
| 9 | ProbeUrlValidator.kt:29-30 端口越界被 SOCKS 截断 | FIX: 限 0..65535 并改测试 | S14 |
| 10 | SingleFlightLruCache.kt:115-117 队长后未复查缓存 | FIX: 成为队长后补一次 get | S11 |
| 11 | TunnelManager.kt:117 失败记录对对账/禁用处不可见 | FIX: 对账与禁用回收也按失败 id 收口 | S2 |
| 12 | ServerEditSections.kt:367 PRESENT+空指纹无主行 | FIX: 归一化, 空则渲染错误行 | S9 |
| 13 | SingleFlightLruCache.kt:71 0 权重条目无界 | FIX: `require(entryWeight >= 1)` | S11 |
| 14 | TcpHandshake.kt:226 已 launch 未启动的握手可能不关连接 | FIX: `invokeOnCompletion` 兜底关闭 | S19 |
| 15 | AdBlockSettingsViewModel.kt:191-192 `_saveFailed` 按完成序 | FIX: 启动序票据 | S16 |
| 16 | LogScreen.kt:259-260 标签缺 `weight(1f)` | FIX | S17 |
| 17 | MainViewModel.kt:438 绕过 `VpnController` 信任门面 | FIX: 委托门面, 同步守卫测试 | S18 |
| 18 | ServerEditViewModel.kt:273-274 `load()` 覆盖已被 reset 的快照 | FIX: 不覆盖已加载结论(共享代际) | S9 |
| 19 | LogRedaction.kt:273 IPv6 误伤 `std::map` | FIX: 收紧边界, 保留正例 | S15 |
| 20 | ServerProvisioner.kt:356-358 两类告警共用节流键 | FIX: 冲突告警用自己的静态前缀 | S6 |
| 21 | JschKnownHosts.kt:387-388 issue 归属按字面前缀 | FIX: 按解析后的首字段匹配 | S5 |
| 22 | app/build.gradle.kts:167-175 硬编码任务名白名单 | FIX: 按 `it.project == project` 过滤 | S22 |
| 23 | SshKeyManager.kt:244 临时文件成幽灵别名 | FIX: `listKeyAliases` 过滤 `.tmp` | S7 |
| 24 | KnownHostsMigrator.kt:97-104 `scheduled` 复位在协程体内 | FIX: `invokeOnCompletion` + 协程内 catch | S5 |
| 25 | DnsSystemResolver.kt:218 重复 `commitDnsResponseAtomically` 序列 | FIX: 收敛到同一 helper | S20 |
| 26 | DomainStatsStore.kt:334 `map.clear()` 在 gate 外 | FIX: 与代际推进同一临界区 | S3 |
| 27 | DnsInterceptor.kt:263-265 拒绝时结算全部在途查询 | FIX: 任务带 queryId, 只中止被拒者 | S4 |
| 28 | IpPacketParser.kt:553-557 `invalidate()` 未毒化可读状态 | FIX: 清 buffer/offset/version 等 | S8 |
| 29 | SshIoDispatcher.kt:282-283 overflow `core=0` 实际单线程 | FIX: `core = OVERFLOW_THREADS` | S1 |
| 30 | TunnelManager.kt:376-380 `stopAll` 取消即中断剩余断开 | FIX: 断完再抛首个取消 | S2 |
| 31 | ServerEditViewModel.kt:156 读失败重置含 DB 快照的 UI 状态 | FIX: 保留 DB 钉, 用 fail-closed 状态 | S9 |
| 32 | BootReceiver.kt:79-84 开机全量解密只为判 id | FIX: `getServerById(storedId)` | S10 |
| 33 | SshVpnService.kt:154-156 断开晚到的主机密钥确认仍会弹 | FIX: 会话级断开闩锁/取消 connect job | S10 |

## 1. 流与文件所有权 (互斥)

| 流 | 内容 (#) | Owned files |
|---|---|---|
| S1 | 29 | `SshIoDispatcher.kt`, `SshIoDispatcherTest.kt` |
| S2 | 11, 30 | `TunnelManager.kt`, `VpnExitCoordinator.kt`, `TunnelManagerExitTest.kt` |
| S3 | 26 | `DomainStatsStore.kt`, `DomainStatsStoreTest.kt` |
| S4 | 27 | `DnsInterceptor.kt`, `DnsProbeExecutorTest.kt` |
| S5 | 3, 21, 24 | `KnownHostsMigrator.kt`, `JschKnownHosts.kt`, `KnownHostsManagerTest.kt`, `KnownHostsHostKeyRepositoryTest.kt` |
| S6 | 1, 20 | `ServerProvisioner.kt`, `ServerProvisionerTest.kt` |
| S7 | 23 | `SshKeyAuth.kt` (或 `listKeyAliases` 所在文件), `SshKeyManagerTest.kt` |
| S8 | 28 | `IpPacketParser.kt`, `IpPacketParserTest.kt` |
| S9 | 12, 18, 31 | `ServerEditViewModel.kt`, `ServerEditSections.kt`, `ServerEditViewModelTest.kt` |
| S10 | 32, 33 | `BootReceiver.kt`, `SshVpnService.kt`, `LastServerBootstrapTest.kt`, `SshVpnServiceLockTest.kt` |
| S11 | 10, 13 | `SingleFlightLruCache.kt`, `SingleFlightLruCacheTest.kt` |
| S12 | 4, 5 | `VpnStatsPublisher.kt`, NEW `ExitDiagnosticsRenderTest.kt` |
| S13 | 6 | `DataPlaneSnapshot.kt`, `DataPlaneSnapshotTest.kt` |
| S14 | 9 | `ProbeUrlValidator.kt`, `ProbeUrlValidatorTest.kt` |
| S15 | 19 | `LogRedaction.kt`, `LogRedactionTest.kt` |
| S16 | 15 | `AdBlockSettingsViewModel.kt`, `AdBlockSettingsViewModelTest.kt` |
| S17 | 16 | `LogScreen.kt` |
| S18 | 17 | `MainViewModel.kt`, `MainViewModelHostKeyTrustTest.kt`, `ui/HostKeyTrustWiringSourceGuardTest.kt` |
| S19 | 14 | `TcpHandshake.kt`, `TcpSessionScopeTest.kt` |
| S20 | 8, 25 | `DnsSystemResolver.kt`, `DnsQueryPipeline.kt`, `DnsOnResponseTest.kt` |
| S21 | 7 | `VpnPacketRouting.kt`, `DnsDeliveryGenerationTest.kt` |
| S22 | 2, 22 | `.github/workflows/ci.yml`, `app/build.gradle.kts` |

## 2. 统一约束

- 先复核后改: 每条在报告里写“复核结论 (成立/不成立) + 证据 (file:line)”。
- 行为变化写 old→new; 日志文案/级别/节流键、计数器、锁序尽量不变。
- COPY-FIRST 备份; 流内禁止 Gradle/git 写; 确定性测试, 有界等待, 无 sleep。
- 报告: 文件+行数、复核证据、diff、测试 (子集实跑)、残余风险。
- 最终由编排者统一跑 Gradle 全套门禁、mutation 与覆盖率。
