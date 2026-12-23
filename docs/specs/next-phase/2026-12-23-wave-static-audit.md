# 2026-12-23 安全 / 性能波次 · 静态审计 (流 29, 只读)

> 审计对象: 当前工作树 (未提交改动 + untracked 文件), 不是 HEAD `57701cf`。
> 快照时间: **2026-12-23 12:09 (本地)**; 工作树共 154 条 `git status` 条目, 其中 129 个 Kotlin 文件。
> 纪律: 全程只读 (仅 `git status/diff`、ripgrep、python 脚本与两次结构门脚本), **未运行 Gradle, 未做任何 git 写**。
> **本树在审计期间仍在被其它流修改** (见 §7-R1), 所有计数都是上述时刻的快照。

审计方法:

- 结构门: `scripts/check_file_size.py --strict` / `scripts/check_layering.py --strict` (开始与结束各跑一次)。
- 重复声明: 自写 python 扫描器 (剥离字符串/注释, 跟踪花括号与圆括号深度, 只认 depth-0 声明, 按 `package + kind + name(+参数)` 分组, `private` 顶层声明按文件作用域排除)。
- 测试卫生: `app/src/test` 全量 ripgrep (裸 `assert(` 用 `--pcre2` 负向后行断言)。
- 风格漂移: 对 `git status` 里全部 Kotlin 文件逐行检查长度 >120 与行尾空白。
- 符号交叉引用: 对全部 `cn.srv0.sshinjector.*` import (1351 条) 做声明存在性解析; 对 diff 中被删除的声明名做全仓悬空引用检查。

---

## 1. 结构门禁 (strict)

在审计开始和结束各跑一次, 两次输出完全一致:

```
$ python3 scripts/check_file_size.py --strict
[file-size] OK: no Kotlin file (main sources) exceeds 600 lines
(exit 0)

$ python3 scripts/check_layering.py --strict
[layering] OK: domain/ui import boundaries respected
(exit 0)
```

结论: 0 个 main 源文件超 600 行; 0 条分层违规 (`file_size_allowlist.json` 仍为空)。

## 2. 同包顶层级重复声明

语料: `app/src/main/java` 286 个 `.kt`, 解析出 632 条顶层级声明。

结果: **同一 package 内同名声明共 4 组, 全部是 `private` 顶层声明 (文件作用域), 编译冲突 0 条**。

| package | 名字 | 出现位置 |
|---|---|---|
| `data.remote.ssh` | `TAG` | `JschChannelFactory.kt:10`, `JschPoolHealth.kt:11`, `JschSessionAlgorithms.kt:6`, `RemoteCommandRunner.kt:18`, `SshSessionPool.kt:19` |
| `domain.vpn` | `IS_DEBUG` | `Icmpv6Responder.kt:8`, `TcpDownlink.kt:30`, `TcpHandshake.kt:54`, `TcpPacketBuilder.kt:30`, `TcpStateMachine.kt:19`, `TcpUplink.kt:18`, `UdpRelay.kt:13` |
| `domain.vpn` | `NANOS_PER_MILLI` | `TcpDiagnostics.kt:56`, `TcpDownlink.kt:29` |
| `domain.vpn` | `TAG` | `TcpDownlink.kt:32`, `TcpHandshake.kt:56`, `TcpPacketBuilder.kt:32`, `TcpSocksHandshake.kt:29`, `TcpUplink.kt:20` |

补充说明 (为什么这些不是冲突):

- Kotlin 的顶层 `private` 声明只在本文件可见, 同名不会 redeclaration。
- `HostKeyPresentation` 同时存在于 `domain.vpn` (`HostKeyTrustDecision.kt:41`) 并被 `data.remote.ssh` 引用 (`HostKeyTrustCoordinator.kt:3`) —— 不同 package, 不是重复。
- `IS_DEBUG` 还有一个 `internal` 版本在 `domain.usecase` (`VpnController.kt:54`) —— 不同 package。
- `fun` 按"名字 + 参数类型序列"归一后再比, 无同签名重载冲突; 全仓无 `expect/actual` 声明。

## 3. 测试卫生 (`app/src/test`)

| 模式 | 命中 |
|---|---|
| `@Ignore` | 0 (仅 `TestHygieneTest.kt:17,45,70` 的说明/扫描正则) |
| `Assume.` | 0 (同上) |
| `assertTrue(true)` | 0 (仅 `TestHygieneTest.kt:14` 文档) |
| 裸 `assert(` (PCRE2 负向后行) | 0 (仅 `TestHygieneTest.kt:16` 文档) |
| `runCatching { ... }.isSuccess` (跨行) | 0 (仅 `TestHygieneTest.kt:18` 文档) |

**无界等待**: 新增文件中没有真正无界的 `.await()`/`.first()`/`.receive()`。分层情况:

- 一切 `withTimeout` 包裹的: `ViewModelTestSupport.kt:81,108,131`、`SingleFlightLruCacheTest` 的并发用例 (如 `:129`, `:250`, `:289`)。
- 只靠 `runTest` 默认 60s 超时兜底的: `HostKeyTrustGateTest` (全部用例)、`HostKeyTrustFlowTest.kt:115,139,144`、`HostKeyTrustCoordinatorTest.kt:97,127,156`、`VpnHealthProbeRunnerTest.kt:75,80,87,163,168`。这是"有界但不显式", 见 §7-R4。
- 在 `runBlocking` 里但**不含挂起等待**的: `SingleFlightLruCacheTest.kt:112`、`RemoteCommandRunnerTest` 各用例 (`readFramed` 的等待受它自己的 budget 约束)。

**`Thread.sleep`**: 被改动的测试文件里 0 处代码调用 (8 处只出现在 KDoc/注释: `Wait.kt`, `WaitNegativeTest`, `FakeTunnelChannel`, `TestHygieneTest`, `VpnTunWriterWiringTest`, `VpnSnapshotForceEmitTest`)。

结论: **0 条卫生违规**。

## 4. 陈旧符号引用

| 符号 | 命中数 | 说明 |
|---|---|---|
| `SystemDnsNetwork` | 0 | 已删除 (与 handoff §2.3 一致) |
| `VpnDnsBypassForwarder` | 0 | 已删除 |
| `_connectionStats` | 0 | 已改为 `mutableConnectionStats` 类命名 |
| `_uiState` | 0 | 已改为 `mutableUiState` |
| `_state` (DomainStats) | 0 | `DomainStats*.kt` 现用 `mutableState` (`DomainStatsViewModel.kt:61`) |
| `Thread.sleep` (本波次触及的文件) | **2 处代码** | `TcpDownlink.kt:384` (回程中继空闲退避, 刻意保留), `RemoteCommandRunner.kt:161` (exec 输出轮询 50ms) |

备注: `_state` 仍存在于 `ResourceProfileViewModel.kt:99` 等, 但该文件不在本波次改动集里, 属既有命名; `VpnTunIo.kt:125` 的 `Thread.sleep(100)` 同样在触及集之外。

## 5. 风格漂移

范围: `git status` 里全部 Kotlin 文件 (modified + untracked, 129 个; 排除 `.backup/` 与文档)。

| 检查 | 结果 |
|---|---|
| 行长 > 120 (`.editorconfig` `max_line_length=120`) | **0 行** |
| 行尾空白 | **0 行** |

即 129 个被改动/新增的 Kotlin 文件全部满足行宽与行尾空白要求 (ktlint 其余规则仍以最终 Gradle 轮为准)。

## 6. Hilt 绑定唯一性 (`di/`)

9 个模块, 20 个绑定方法, 按返回类型去重后 **0 个重复**:

- `AppModule` (`@Provides`): `AppDatabase`, `ServerDao`, `WhitelistDao`, `ProxyExitDao`, `ServerStore`, `ProxyExitStore`, `AppUsageDao`, `AppIdentity`, `RemoteCommandExecutor`, `RemoteDomainResolver`, `AppUidResolver`, `ServerProvisionerContract`
- `@Binds`: `LastServerStore` (`LastServerModule`), `RoutingTextStore` (`RoutingModule`), `RoutingTableSource` (`RoutingTableModule`), `StatsListStore` (`StatsModule`), `TunnelPluginProvider` + `TunnelPluginFactory` (`TunnelFactoryModule`/`TunnelModule`, 各自 `@IntoMap @StringKey("socks5")` 但 map value 类型不同), `AppUsagePersistence` (`UsageModule`), `VpnSettingsStore` (`VpnSettingsModule`)

外加检查:

- 被绑定的 10 个实现类全部有 `@Inject` 构造器 (Hilt 不会在装配期报 missing binding)。
- 新增 `@EntryPoint BootAutoConnectEntryPoint` (`BootReceiver.kt:118-121`) 的 `serverStore(): ServerStore` 有对应绑定。
- 两个 `@IntoMap @StringKey("socks5")` 分属不同 Map (`TunnelPluginProvider` / `TunnelPluginFactory`), 不冲突。

## 7. 最终 Gradle 轮前的 Top 8 风险

| # | 风险 | 证据 |
|---|---|---|
| **R1** | **工作树仍在被并发修改** → 任何静态结论都可能过期; Gradle 轮必须在全部流冻结后跑 | 审计期间 `ProbeUrlValidator.kt` 从区分大小写变为 `ignoreCase`; `HostKeyTrustGate.kt` / `HostKeyTrustGateTest.kt` / `HostKeyTrustFlowTest.kt` / `ProbeUrlValidatorTest.kt` / `PacketProcessorParseTargetTest.kt` 在 11:55 之后才出现; 被改动 `.kt` 从 120 → 127 → 129; `AGENTS.md` 在本会话中被更新 3 次 |
| **R2** | **主机密钥信任仍处接线中** → 若现在收尾, TOFU 依旧自动信任, 安全目标未达成 (非编译错误) | `HostKeyTrustGate` 在自身文件之外 0 引用; `JschKnownHosts.kt:365-369` 对 `StoredFingerprint.Absent` 仍 `saveTofu(key, fingerprint)` 并返回 OK |
| **R3** | **反射耦合的测试**: 字段/函数一改名就是运行时 `NoSuchField/NoSuchMethod`, 编译期完全无感 | `RemoteCommandRunnerTest.kt:218-226` (依赖 private `readFramed(InputStream,long,Continuation)` 与门面名 `RemoteCommandRunnerKt`), `VpnNetworkMonitorStateTest.kt:58-66` (`VpnController` companion 字段 `networkSwitchAtMs`), `PacketProcessorParseTargetTest.kt:123-128` (`parseTarget` 字段名) |
| **R4** | **只靠 `runTest` 60s 默认超时兜底的 await**: 回归时是 60s 挂起而非快速失败; coordinator 自身默认提示超时是 **120s**, 比 `runTest` 还长 → 可能先报 UncompletedCoroutines 而不是预期的 TIMEOUT 断言 | `HostKeyTrustCoordinator.kt:9` (120s), `HostKeyTrustGateTest` 全部 await, `HostKeyTrustFlowTest.kt:115,139,144`, `HostKeyTrustCoordinatorTest.kt:97,127,156`, `VpnHealthProbeRunnerTest.kt:75,80,87` |
| **R5** | **隐式依赖 Mockito inline mock maker + 进程级静态状态**: 一旦 mock maker 被换成 subclass 或别的测试改了这些静态量, 用例随机红 | `VpnNetworkMonitorStateTest.kt:196` `mockConstruction(NetworkRequest.Builder::class.java)`; 无 `mockito-extensions` 配置 (靠 Mockito 5 默认); 用例读写 `VpnNetworkMonitor.physicalNetworkState`、`VpnController.networkSwitchAtMs`、`AppLogHub`/`AppMetrics` (`:39-66`) |
| **R6** | **真线程竞争 / 文案耦合的计时测试**: 负载高的 CI 上可能翻红 | `TcpLockWaitDiagnosticsTest.kt:58-91` (等 `Thread.State.BLOCKED`, 5s 上限), `:137` 断言 `批量峰值 3 段` 依赖默认 MTU 1500 → 1460 (`TcpStateMachine.kt:83-86`), `:86-91,135-145` 断言诊断串子串 (来自 `LockWaits.text()`, `TcpDiagnostics.kt:132-141`) |
| **R7** | **release 签名门是"任务名白名单 + whenReady"**: 不在名单里的 release 产物任务会被漏掉; `gradle.taskGraph.whenReady` 与 configuration cache 不兼容 (当前未开启, 开启即全员失败) | `app/build.gradle.kts:160-190` (7 个任务名), `gradle.properties` 无 `org.gradle.configuration-cache`; CI 的 apksigner 指纹断言是最后兜底 |
| **R8** | **域名统计淘汰移到后台作用域后的并发边界**: 数据安全 (CHM + 逐条目锁 + 身份删除), 但 `trimPending = false` 可能清掉并发写入刚置的标志 → 下一轮常规淘汰要再等 30s; 注入的 `trimScope` 若测试不推进就永远不淘汰 | `DomainStatsStore.kt:296-350` (`maybeTrim` 排队/合并/退还门控), `:368-388` (`sweepAndTrim`, `trimPending = false` 在排序后), `DomainStatsStoreTest` 用 `StandardTestDispatcher(testScheduler)` + `advanceUntilIdle()` |

---

## 审计小结

- **审计文件**: `docs/specs/next-phase/2026-12-23-wave-static-audit.md` (本文件)
- **结构门输出**: `[file-size] OK: no Kotlin file (main sources) exceeds 600 lines` / `[layering] OK: domain/ui import boundaries respected` (均 exit 0)
- **重复声明**: 0 条编译冲突 (4 组同包同名全部是 `private` 顶层声明)
- **卫生违规**: 0 条 (含 0 处无界等待代码、0 处 `Thread.sleep` 代码调用在测试里)
- **Top 风险**: R1 工作树并发修改 (结论会过期) · R2 主机密钥信任未接线 · R3 反射耦合测试 · R4 runTest 超时依赖 · R5 Mockito inline/静态状态 · R6 竞争计时测试 · R7 release 签名任务名白名单 · R8 后台淘汰的并发边界
