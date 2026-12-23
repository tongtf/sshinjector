# 2026-12-23 安全 / 性能波次 · 静态审计 第三轮 (流 141, 只读)

> 审计对象: 当前工作树 (未提交改动 + untracked 文件), 不是 HEAD。
> 快照时间: **2026-12-23 12:59–13:10 (本地)**。`git status` 在 12:59 为 **197 条** (166 个 Kotlin 文件),
> 13:09 为 **200 条** (168 个 Kotlin 文件); main 源 289 → **290** 个 `.kt`, test 源 243 → **244** 个 (13:11 复查已到 245)。
> 上一轮 `2026-12-23-wave-static-audit-2.md` 的快照是 12:26–12:32 (175 条 / 146 个 Kotlin)。
> 纪律: 全程只读 (`git status`/`git show`/`git diff`、ripgrep、python 内联脚本、结构门脚本、`wc`/`sed`/`stat`),
> **未运行 Gradle, 未做任何 git 写, 除本文件外未写任何文件**。
> **本树在审计期间仍在被其它流修改, 所有计数都是上述时刻的快照** (本轮最具决定性的证据见 §1 与 §7-R1:
> `JschKnownHosts.kt` 在 12:59→13:09 之间从 598 涨到 601、又回到 599, 结构门在同一分钟内红过一次)。

审计方法:

- 结构门: `python3 scripts/check_file_size.py --strict` / `python3 scripts/check_layering.py --strict`
  (12:59 与 13:09 各跑一次; 13:09 那次正好撞上并发编辑, 见 §1)。
- 重复声明: 内联 python 扫描器 (剥离注释/字符串, 同时跟踪 `{}` 与 `()`/`[]` 深度, 只收两个深度都为 0 的
  声明; extension 按 `接收者.名字` 归一, `fun` 再按参数类型序列归一; `private` 顶层是文件作用域, 单列)。
- 测试卫生: `app/src/test` 与 `app/src/androidTest` 全量 ripgrep (裸 `assert(` 用 `--pcre2` 负向后行断言;
  `runCatching … .isSuccess` 用 DOTALL 跨行正则; `Thread.sleep` 逐条看是否只是 KDoc)。
- 风格漂移: 对 `git status` 里全部 Kotlin 文件逐行检查 >120 与行尾空白, 并对 main/test/androidTest 全树对照。
- 符号交叉引用: `SystemDnsNetwork`、`VpnDnsBypassForwarder`、`_connectionStats`、`_uiState`、DomainStats 的 `_state`、
  main 里的 `getStoredFingerprint(`、改动测试里的 `Thread.sleep`; 残留的 `_state` 用 `git show HEAD:` 判定是否本波次引入。
- 变异锚点: 只读加载 `scripts/mutation_smoke.py` 的 `MUTATIONS` 表 (不执行脚本、不跑 Gradle), 逐条检查
  原文片段在当前文件里是否仍**恰好出现一次**。
- 旁证: `app/build/reports/{ktlint,detekt}/` 里上一次 Gradle 运行的报告 (只读) 用来判断质量门禁的最新可信状态。

---

## 1. 结构门禁 (strict)

三次运行, 输出**不一致**:

```
# 12:59:24
$ python3 scripts/check_file_size.py --strict
[file-size] OK: no Kotlin file (main sources) exceeds 600 lines
(exit 0)

# 13:09:17
$ python3 scripts/check_file_size.py --strict
[file-size] 1 file(s) exceed 600 lines:
    601 lines  app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/JschKnownHosts.kt
[file-size] strict mode: failing
(exit 1)

# 13:09:22 (同一文件刚被并发流改回 599 行)
$ python3 scripts/check_file_size.py --strict
[file-size] OK: no Kotlin file (main sources) exceeds 600 lines
(exit 0)

$ python3 scripts/check_layering.py --strict
[layering] OK: domain/ui import boundaries respected
(exit 0)   # 12:59 与 13:09 两次一致
```

结论: **分层 0 违规**; 文件行数门在最终快照是绿的, 但它**在审计期间红过一次** ——
`JschKnownHosts.kt` (mtime 13:09:22) 正贴着 600 行上限来回震荡 (598 → 601 → 599)。
当前离上限最近的 main 文件 (13:10 快照):

| 文件 | 行数 | 余额 |
|---|---|---|
| `domain/usecase/VpnController.kt` | 599 | 1 |
| `data/remote/ssh/JschKnownHosts.kt` | 599 | 1 |
| `domain/vpn/TcpStateMachine.kt` | 590 | 10 |
| `vpn/SshVpnService.kt` | 587 | 13 |
| `domain/vpn/IpPacketParser.kt` | 580 | 20 |

## 2. 同包顶层级重复声明

语料: `app/src/main/java` **290** 个 `.kt`, 解析出 **1076 条**顶层声明 (12:59 的 289 文件快照为 1073 条,
种类: class 241 / fun 521 / val 216 / object 50 / interface 42 / var 1 / typealias 2)。

结果: **同一 package 内同签名声明共 4 组, 全部是 `private` 顶层声明 (文件作用域), 编译冲突 0 条**。
与第一、二轮完全相同的 4 组 (三轮之间没有新增组; 本波次新增的 `HostKeyTrust*`、`KnownHosts*`、
`HostKeyTrustModule`、`ProbeUrlValidator`、`SingleFlightLruCache`、`LogRedaction`、`LastServerBootstrap` 都没有贡献新组):

| package | 名字 | 出现位置 |
|---|---|---|
| `data.remote.ssh` | `TAG` | `JschChannelFactory.kt:10`, `JschPoolHealth.kt:11`, `JschSessionAlgorithms.kt:6`, `RemoteCommandRunner.kt:21`, `SshSessionPool.kt:19` |
| `domain.vpn` | `IS_DEBUG` | `Icmpv6Responder.kt:8`, `TcpDownlink.kt:30`, `TcpHandshake.kt:54`, `TcpPacketBuilder.kt:30`, `TcpStateMachine.kt:19`, `TcpUplink.kt:18`, `UdpRelay.kt:13` |
| `domain.vpn` | `NANOS_PER_MILLI` | `TcpDiagnostics.kt:56`, `TcpDownlink.kt:29` |
| `domain.vpn` | `TAG` | `TcpDownlink.kt:32`, `TcpHandshake.kt:56`, `TcpPacketBuilder.kt:32`, `TcpSocksHandshake.kt:29`, `TcpUplink.kt:20` |

Kotlin 的顶层 `private` 只在本文件可见, 同名不是 redeclaration。扫描器第一版把 extension 接收者和构造器
属性误判成重复 (97 组假阳性), 修正深度跟踪与接收者归一后收敛到上表 —— 4 组在三次运行中稳定。

## 3. 测试卫生 (`app/src/test`)

| 模式 | 命中 (13:00 快照) |
|---|---|
| `@Ignore` | **0** (仅 `TestHygieneTest.kt` 的说明/扫描正则) |
| `Assume.` | **0** (同上) |
| `assertTrue(true)` | **0** (同上) |
| 裸 `assert(` (PCRE2 负向后行) | **0** (同上) |
| `runCatching { … }.isSuccess` (含跨行) | **0** |
| `Thread.sleep` | **0 处代码调用** (10 处全部在 KDoc/注释: `VpnSnapshotForceEmitTest`、`VpnTunWriterWiringTest`、`Wait.kt`、`FakeTunnelChannel`、`WaitNegativeTest`、`TestHygieneTest`) |

`app/src/androidTest` 同样: `@Ignore` 0 / `Assume.` 0 / `assertTrue(true)` 0 / 裸 `assert(` 0
(该目录不在 `TestHygieneTest` 的扫描范围, 这里只作补充)。

**无界等待 (启发式: 文件里有 `runTest` 但没有任何 `withTimeout`)** 这一类比上轮更大:
`DomainStatsViewModelTest` (24 个 `runTest`)、`AdBlockSettingsViewModelTest` (24)、`HostKeyTrustGateTest` (21)、
`MainViewModelActionsTest` (12)、`ServerWizardViewModelTest` (12)、`SettingsViewModelTest` (11)、
`ServerEditViewModelTest` (11)、`HostKeyTrustFlowTest` (9)、`HostKeyTrustCoordinatorTest` (9) 等。
它们都只靠 `runTest` 默认 60s 兜底, 回归时是 60s 挂起而不是快速失败, 见 §8-R8。

结论: **0 条卫生违规**。

## 4. 陈旧符号

| 符号 | 命中 (main) | 说明 |
|---|---|---|
| `SystemDnsNetwork` | 0 | 已删除 |
| `VpnDnsBypassForwarder` | 0 | 已删除 |
| `_connectionStats` | 0 | 已改为类 `mutableConnectionStats` 命名 |
| `_uiState` | 0 | 已改为 `mutableUiState` |
| `_state` (DomainStats) | 0 (0 处) | `DomainStatsViewModel.kt:61` 现为 `internal val mutableState`; 全仓残留 `_state` 只在 `StatsSuggestionStore.kt:78`、`DomainListManager.kt:59`、`ResourceProfileViewModel.kt:99` —— 三者 `git show HEAD:` 里本来就有 (10/9/23 行), 不是本波次引入 |
| `getStoredFingerprint(` | 0 | 现用 `getStoredFingerprintState` (`JschKnownHosts.kt:440`, v2 入口在 `KnownHostsV2Codec`/`KnownHostsHostKeyRepository.kt:60,100`), 无旧名残留 |
| `Thread.sleep` (main) | **3 处代码** | `TcpDownlink.kt:384` (回程中继空闲退避, 刻意保留)、`RemoteCommandRunner.kt:192` (exec 输出轮询 50ms; HEAD 在 :161)、`VpnTunIo.kt:125` (packetLoop 非致命读失败后的 100ms 退避; HEAD 同处, 非本波次新增) |

## 5. 风格漂移

范围: `git status` 里全部 Kotlin 文件 (13:09 快照共 168 个, 排除 `.backup/` 与文档)。

| 检查 | 结果 (13:09) |
|---|---|
| 行长 > 120 (`.editorconfig` `max_line_length=120`) | **0 行** |
| 行尾空白 | **0 行** |

全树对照 (13:05–13:11): `app/src/main/java` 290 个文件 **0 / 0**; `app/src/test/java` 245 个文件 **0 / 0**;
`app/src/androidTest` 5 个文件 1 行超长 (`ImportedKeyEncryptionTest.kt:45`, 129 字符) —— 该文件自 10 月 5 日未改,
且 00:12 的 ktlint androidTest 报告为空, 经验上 ktlint 容忍它。

**但这是 13:08 之后的状态**: 13:02 的同一检查抓到 1 行超长 `KnownHostsManagerTest.kt:616` (123 字符, 新加的 v2 用例),
13:08 该文件被改掉。与上一轮"审计期间 3 行超长被并发修掉"是同一现象, 见 §7-R1。

## 6. Hilt 绑定唯一性 (`di/`)

**10 个模块, 22 个绑定方法 (14 `@Provides` + 8 `@Binds`), 按返回类型 (map 绑定带 key) 去重后 0 个重复**
(与上一轮相同的 10 / 22 / 0):

- `@Provides` (14): `AppDatabase`、`ServerDao`/`WhitelistDao`/`ProxyExitDao`/`AppUsageDao` 4 个 DAO、
  `ServerStore`、`ProxyExitStore`、`AppIdentity`、`RemoteCommandExecutor`、`RemoteDomainResolver`、
  `AppUidResolver`、`ServerProvisionerContract` (`AppModule`); `HostKeyTrustGate` + `HostKeyTrustCoordinator`
  (`HostKeyTrustModule.kt:29-34`, 用 `Provider` 打破构造环)。
- `@Binds` (8): `AppUsagePersistence` (`UsageModule`)、`TunnelPluginProvider` (`TunnelFactoryModule`) 与
  `TunnelPluginFactory` (`TunnelModule`) —— 两者都是 `@IntoMap @StringKey("socks5")` 但 map value 类型不同,
  不冲突; `VpnSettingsStore`、`RoutingTextStore`、`StatsListStore`、`RoutingTableSource`、`LastServerStore`。
- 7 个 `@Binds` 实现类 (`RoomAppUsagePersistence`、`SettingsVpnSettingsStore`、`SettingsRoutingTextStore`、
  `Socks5TunnelPluginFactory`、`SettingsStatsListStore`、`SettingsLastServerStore`、`SettingsRoutingTableSource`)
  都确认带 `@Inject`。
- 两个 `@EntryPoint` 的返回类型都有绑定或可注入构造器: `BootReceiver.kt:118-121` `serverStore(): ServerStore`,
  `BiometricAuth.kt:173-176` `biometricAuth(): BiometricAuth` (`BiometricAuth` 有 `@Inject` 构造器)。

## 7. 与第二轮审计的差异

### 7.1 收敛 / 已解决

| 项 | 第二轮 (12:31) | 本轮 (13:10) |
|---|---|---|
| **R2 主机密钥信任 UI 未挂载** | `HostKeyTrustDialog` 无调用点, gate 无 `setUiAvailable` | **已接线**: 对话框挂在 `MainActivity.kt:208` (根级, 覆盖全部导航), `pendingHostKeyTrust` 由 `MainActivity.kt:135` 消费; `onStart`/`onStop` 经 `MainViewModel.kt:462` 调 `setUiAvailable(true/false)` (`MainActivity.kt:109-127`, 配置变更时跳过), gate 在不可见时**入口即拒**不占 KEX 线程 (`HostKeyTrustGate.kt:85-92,135-160`)。新增 `MainActivityHostKeyTrustLifecycleTest` / `HostKeyTrustWiringSourceGuardTest` 等守卫。4 个语言的 `host_key_trust_*` 字符串齐全 (各 7 条) |
| **R3 反射耦合测试** | `RemoteCommandRunnerTest`、`VpnNetworkMonitorStateTest`、`PacketProcessorParseTargetTest` | **大致解决**: 三者已无 `getDeclared*`/`mockConstruction` (前者改用真实 API, 中者改构造参数注入, 后者改 ThreadLocal 访问器)。残留反射: `JschAlgorithmWhitelistTest.kt:213` (`JSch.config`)、`AppUsageStoreTest.kt:197,206,214` (`lastRetentionDay`/`trimBacklog`) |
| **R5 mockConstruction** | `VpnNetworkMonitorStateTest.kt:196` | 已无 `mockConstruction`; 仍有 `Mockito.mockStatic(VpnService)` (`MainViewModelActionsTest.kt:155`) 与进程级静态状态 |
| **JschKnownHosts 超 600** | 曾超限 | 现在 **599** 行 (已拆出 `KnownHostsV2Codec.kt` 344 + `KnownHostsHostKeyRepository.kt` 227); 但审计期间 601 过一次, 见 §8-R2 |
| 超长行 | 12:26 有 3 行 | 已全部修掉; 期间新出现 1 行 (123 字符) 也已在 13:08 修掉 |
| 测试数量 | 基线 `min_tests=1668`, 静态 `@Test` 上界 1952 | 基线未变, 静态 `@Test` **2130** (13:10; 12:59 时 2098, 期间又 +32), 测试文件 234 → 244 (13:11 为 245) |
| 覆盖率基线 | `overall_line 0.4112` 只写不读 | `overall_line 0.4219` + 新增硬下限 `overall_minimum 0.4219`, 且 CI 现在真的跑 `createDebugUnitTestCoverageReport -Pcoverage` + `check_coverage.py` (`ci.yml:138-141`) |
| 变异锚点 | 23/23 | **23/23 原文片段仍恰好出现一次** (只读比对, 未跑脚本) |

### 7.2 新增 / 加重

- **R1 仍未解决, 并且本轮拿到了最硬的证据**: 审计的 11 分钟里 `git status` 197 → 200 条, Kotlin 166 → 168,
  main 源 +1 / test 源 +1; `JschKnownHosts.kt` 在 13:09:17 让结构门**红了一次** (601 行), 5 秒后又绿 (599 行);
  `KnownHostsManagerTest.kt` 13:08 被改、`JschKnownHosts.kt` 13:09 被改、`AGENTS.md` 12:27 被改。
- **新的语义风险: 主机密钥闸门的 `uiAvailable` 默认值是 `true`** (`HostKeyTrustGate.kt:72`)。
  `setUiAvailable(false)` 只来自 Activity 的 `onStop`; 开机自连 (`BootReceiver` → `SshVpnService`) 或任何
  "进程里从未启动过 Activity" 的连接, 闸门会认为 UI 可见 → 遇到未知主机就发布 pending 并挂到 120s 超时
  (`HostKeyTrustCoordinator.kt:9`), KEX 线程被 `runBlocking` 占住 (`KnownHostsHostKeyRepository.kt:178`)。
  交互式连接 (先 onStart) 不受影响, 但"后台/开机"这条正是设计要快速失败的路径。
- **CI 不再在 PR/push 上编译 release**: `ci.yml:253-258` 删掉了 R8 smoke 的 `assembleRelease`,
  理由是 release 签名 fail-closed 后没有 keystore 的 job 必然失败。代价是 R8/资源压缩/仅 release 的编译错误
  只在打 tag 时才暴露 (见 §8-R5)。
- **更多源码文本守卫测试**: 新增 `*SourceGuardTest` 一类 (7 个), 直接读 main 源码文本断言结构, 例如
  `TcpStateMachineSourceGuardTest.kt:152-166`、`AppLogHubSourceGuardTest.kt:168-177`、
  `ServerDeleterSourceGuardTest.kt:115-124`、`AdBlockSettingsScreenSourceGuardTest.kt:72,122-137`、
  `HostKeyTrustDialogSourceGuardTest.kt:160-168`、`HostKeyTrustWiringSourceGuardTest.kt:231-240`、
  `MainActivityHostKeyTrustLifecycleTest` —— 被守卫的文件再被改 (而它们几乎全在改动集里) 就会红。
- **`.backup/` (144K, 每个流的备份) 是 untracked 且不在 `.gitignore`** (`git check-ignore` 无输出) ——
  收尾提交时可能被误加。

## 8. 最终 Gradle 轮前的 Top 8 风险

| # | 风险 | 证据 |
|---|---|---|
| **R1** | **工作树仍在被并发修改** → 本轮所有静态结论都可能过期; Gradle 轮必须在全部流冻结后跑 | `git status` 197 条 (12:59) → 200 条 (13:09); Kotlin 166 → 168; `JschKnownHosts.kt` mtime 13:09:22、`KnownHostsManagerTest.kt` 13:08、`AGENTS.md` 12:27; 结构门 13:09:17 红、13:09:22 绿 |
| **R2** | **600 行预算贴边**: 两个文件只剩 1 行余额, 再多一行就红 | `VpnController.kt` 599、`JschKnownHosts.kt` 599 (审计中曾 601); 另有 `TcpStateMachine.kt` 590、`SshVpnService.kt` 587、`IpPacketParser.kt` 580; `scripts/check_file_size.py --strict` 13:09:17 实际输出 |
| **R3** | **质量门禁的最新报告早于最新改动**: ktlint/detekt/lint 的结论不对应现在的工作树 | `app/build/reports/ktlint/…MainSourceSetCheck.txt` 10:58、`…TestSourceSetCheck.txt` 11:15、androidTest 00:12; 而 `JschKnownHosts.kt` 13:09、`KnownHostsManagerTest.kt` 13:08 还在改; 13:02 曾出现 1 行 >120 |
| **R4** | **覆盖率下限正好等于上次实测值**: 新代码没被测到就直接红 | `scripts/coverage-baseline.json` `overall_minimum: 0.4219` 与 `overall_line: 0.4219` 相同; `scripts/check_coverage.py:77-83` 硬判; CI `ci.yml:138-141` 现在真的执行; 本波次 main 侧 +2223 行 (48 files, `git diff --stat`) |
| **R5** | **release 路径在 PR CI 里不再被编译**: R8/shrink/仅 release 的错误只在打 tag 时暴露 | `.github/workflows/ci.yml:253-258` (删除 `assembleRelease` 的说明), 只剩 `ci.yml:359` (tag 触发的 build-release); `app/build.gradle.kts` 的 `isMinifyEnabled` release 分支 |
| **R6** | **release 签名门是"任务名白名单 + whenReady"**: 漏列任务即可绕过, 且与 configuration cache 不兼容 | `app/build.gradle.kts:160-190` (7 个任务名, `gradle.taskGraph.whenReady` 在 :174); `gradle.properties` 无 configuration-cache 属性; CI 的 apksigner 指纹断言是最后兜底 |
| **R7** | **源码文本守卫测试与被守卫文件强耦合**: 再重构就会红 (不是产品 bug, 但要改测试) | 7 个 `*SourceGuardTest` 读 `File("src/main/java/...")` / `strings.xml`: `TcpStateMachineSourceGuardTest.kt:152-166`、`AppLogHubSourceGuardTest.kt:168-177`、`ServerDeleterSourceGuardTest.kt:115-124`、`AdBlockSettingsScreenSourceGuardTest.kt:72,122-137`、`HostKeyTrustDialogSourceGuardTest.kt:160-168`、`HostKeyTrustWiringSourceGuardTest.kt:231-240`、`MainActivityHostKeyTrustLifecycleTest` |
| **R8** | **只靠 `runTest` 60s 默认超时兜底的 await**, 且 coordinator 的 120s 提示超时比它还长 → 可能先报 UncompletedCoroutines 而不是预期的 TIMEOUT 断言 | 无 `withTimeout` 的 `runTest` 文件: `DomainStatsViewModelTest` (24)、`AdBlockSettingsViewModelTest` (24)、`HostKeyTrustGateTest` (21)、`MainViewModelActionsTest` (12) 等; `HostKeyTrustCoordinator.kt:9` (120s), `:106` |

不列入 Top 8 但仍在册:

- **主机密钥闸门 `uiAvailable` 默认 true** (`HostKeyTrustGate.kt:72`): 从未启动过 Activity 的进程 (开机自连) 仍会等 120s。
- **域名统计淘汰的并发边界** (`DomainStatsStore.kt:193,369,420`): `sweepAndTrim` 末尾的 `trimPending = false` 仍可能清掉并发 `recordClose` 刚置的标志; 完成回调的补排判定 (`:369`) 覆盖了"表仍超限"的情形, 损失仅限于"表已回到容量内、下一轮再清"。
- **Mockito 静态 mock / 进程级静态状态**: `MainViewModelActionsTest.kt:155` (`mockStatic(VpnService)`), `VpnNetworkMonitorStateTest` 读写 `VpnNetworkMonitor.physicalNetworkState`、`AppLogHub`/`AppMetrics`。
- **`.backup/` untracked 且未 ignore**: 提交时误加 144K 备份文件。
- 变异锚点 23/23 仍在 (后续流若再改这些文件需重查); 静态 `@Test` 2130 远高于基线 1668, 当前看不出改基线的必要。

---

## 审计小结

- **审计文件**: `docs/specs/next-phase/2026-12-23-wave-static-audit-3.md` (本文件)
- **结构门输出**: 分层恒 OK (`[layering] OK: domain/ui import boundaries respected`); 文件行数门 12:59 与 13:09:22 为
  `[file-size] OK: no Kotlin file (main sources) exceeds 600 lines`, 但 **13:09:17 红过一次**
  (`601 lines … JschKnownHosts.kt`, strict failing)。最终快照: 0 超标、0 分层违规。
- **重复声明**: 1076 条顶层声明, **0 条编译冲突** (4 组同 package 同名全部是 `private` 顶层声明, 三轮相同)
- **卫生违规**: **0 条** (test/androidTest 的 `@Ignore`/`Assume.`/恒真断言/裸断言/吞异常全为 0; 测试里 `Thread.sleep` 仅注释)
- **陈旧符号**: 6 个目标符号全 0; DomainStats 的 `_state` 已经不存在, 残留命名都是 HEAD 已有的
- **风格漂移**: 最终快照 0 行超长 / 0 行行尾空白 (审计中曾有 1 行 123 字符, 已被并发流修掉)
- **Hilt**: 10 模块 / 22 绑定 / 0 重复
- **Top 风险**: R1 工作树并发修改 · R2 600 行贴边 · R3 质量报告早于改动 · R4 覆盖率下限等于实测值 ·
  R5 release 不再在 PR CI 编译 · R6 签名任务名白名单 · R7 源码文本守卫 · R8 runTest 超时依赖
