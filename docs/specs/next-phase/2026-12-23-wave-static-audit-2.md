# 2026-12-23 安全 / 性能波次 · 静态审计 第二轮 (流 81, 只读)

> 审计对象: 当前工作树 (未提交改动 + untracked 文件), 不是 HEAD。
> 快照时间: **2026-12-23 12:26–12:32 (本地)**; `git status` 在 12:31:35 为 **175 条**, 其中 **146 个 Kotlin 文件**
> (第一轮审计 `2026-12-23-wave-static-audit.md` 于 12:09 快照时为 154 条 / 129 个)。
> 纪律: 全程只读 (`git status`、ripgrep、python 内联脚本、结构门脚本、`sed` 查看), **未运行 Gradle, 未做任何 git 写**。
> **本树在审计期间仍在被其它流修改** (本轮新增证据见 §7-R1), 所有计数都是上述时刻的快照。

审计方法:

- 结构门: `scripts/check_file_size.py --strict` / `scripts/check_layering.py --strict` (12:26 与 12:31 各跑一次)。
- 重复声明: 内联 python 扫描器 (剥离注释/字符串, 跟踪 `{}`/`()`/`[]` 深度, 只收 depth-0 声明, 按 `package + kind + name + 参数类型序列` 分组; `private` 顶层按文件作用域单列)。
- 测试卫生: `app/src/test` 全量 ripgrep (裸 `assert(` 用 `--pcre2` 负向后行断言; `runCatching … .isSuccess` 跨行用与 `TestHygieneTest` 相同的 DOTALL 正则复核), `app/src/androidTest` 同样扫一遍。
- 风格漂移: 对 `git status` 里全部 Kotlin 文件逐行检查长度 >120 与行尾空白 (同一脚本对全树 main/test 也跑一遍作对照)。
- 符号交叉引用: 第一轮列出的陈旧符号逐个 grep; 另加 `getStoredFingerprint(` 与改动文件里的 `Thread.sleep`。
- 变异锚点: 只读加载 `scripts/mutation_smoke.py` 的 `MUTATIONS` 表 (不执行脚本、不跑 Gradle), 逐条检查原文片段在当前文件里是否仍**恰好出现一次**。

---

## 1. 结构门禁 (strict)

两次运行 (12:26 / 12:31) 输出完全一致:

```
$ python3 scripts/check_file_size.py --strict
[file-size] OK: no Kotlin file (main sources) exceeds 600 lines
(exit 0)

$ python3 scripts/check_layering.py --strict
[layering] OK: domain/ui import boundaries respected
(exit 0)
```

结论: 0 个 main 源文件超 600 行; 0 条分层违规 (`scripts/file_size_allowlist.json` 仍为空)。

## 2. 同包顶层级重复声明

语料: `app/src/main/java` **288** 个 `.kt`, 解析出 **778 条**顶层级声明
(class 232 / fun 241 / val 215 / object 49 / interface 38 / typealias 2 / var 1)。

结果: **同一 package 内同签名声明共 4 组, 全部是 `private` 顶层声明 (文件作用域), 编译冲突 0 条**。
与第一轮完全相同的 4 组, 新增文件 (`HostKeyTrust*`, `KnownHostsHostKeyRepository`, `HostKeyTrustModule`,
`LogRedaction`, `LastServerBootstrap`, `ProbeUrlValidator`, `SingleFlightLruCache`, `HostKeyTrustDialog`) 没有带来新组:

| package | 名字 | 出现位置 |
|---|---|---|
| `data.remote.ssh` | `TAG` | `JschChannelFactory.kt:10`, `JschPoolHealth.kt:11`, `JschSessionAlgorithms.kt:6`, `RemoteCommandRunner.kt:18`, `SshSessionPool.kt:19` |
| `domain.vpn` | `IS_DEBUG` | `Icmpv6Responder.kt:8`, `TcpDownlink.kt:30`, `TcpHandshake.kt:54`, `TcpPacketBuilder.kt:30`, `TcpStateMachine.kt:19`, `TcpUplink.kt:18`, `UdpRelay.kt:13` |
| `domain.vpn` | `NANOS_PER_MILLI` | `TcpDiagnostics.kt:56`, `TcpDownlink.kt:29` |
| `domain.vpn` | `TAG` | `TcpDownlink.kt:32`, `TcpHandshake.kt:56`, `TcpPacketBuilder.kt:32`, `TcpSocksHandshake.kt:29`, `TcpUplink.kt:20` |

Kotlin 的顶层 `private` 只在本文件可见, 同名不是 redeclaration; `fun` 已按"名字 + 参数类型序列"归一, 无同签名重载。

## 3. 测试卫生 (`app/src/test`)

| 模式 | 命中 |
|---|---|
| `@Ignore` | **0** (仅 `TestHygieneTest.kt` 的说明/扫描正则) |
| `Assume.` | **0** (同上) |
| `assertTrue(true)` | **0** (同上) |
| 裸 `assert(` (PCRE2 负向后行) | **0** (同上) |
| `runCatching { … }.isSuccess` (含跨行) | **0** (仅 `TestHygieneTest.kt:18` 文档) |
| `Thread.sleep` (被改动的测试文件) | **0 处代码调用** (8 处只在 KDoc/注释) |

`app/src/androidTest` 同样: `@Ignore` 0 / `Assume.` 0 / `assertTrue(true)` 0 / 裸 `assert(` 0 (该目录不在
`TestHygieneTest` 的扫描范围, 这里只作补充)。

**无界等待 (只统计本轮新增的 29 个 untracked 测试文件)**, 分三类:

- **显式有界**: `ViewModelTestSupport.kt:57,81,108,131` (`withTimeout`)、`HostKeyTrustWiringTest.kt:111`
  (`withTimeout(AWAIT_MS)` + `Future.get(5s)`)、`SingleFlightLruCacheTest` 的并发用例 (`withTimeout(TEST_TIMEOUT_MS)`)、
  `TcpLockWaitDiagnosticsTest` (闩锁 5s / `join(5s)`)、`FakeTunnelFixturesSelfTest` (5s)、
  `PacketProcessorParseTargetTest` (`ready` 5s / `finished` 10s / `join(1000)`; worker 侧 `start.await()` 本身无超时,
  但主线程在**有界** ready 等待之后无条件 `countDown`, 且 worker 是 daemon —— 不会卡死 JVM)。
- **只靠 `runTest` 默认 60s 兜底**: **4 个文件共 44 个 `runTest` 块, 全部没有 `withTimeout`** ——
  `HostKeyTrustGateTest` (13)、`HostKeyTrustCoordinatorTest` (11)、`HostKeyTrustFlowTest` (12)、
  `VpnHealthProbeRunnerTest` (8)。回归时是 60s 挂起而不是快速失败, 见 §8-R4。
- **`runBlocking` 但无真实挂起等待**: `RemoteCommandRunnerTest` (内存流, `readFramed` 有自己的 budget)、
  `SingleFlightLruCacheTest` 的非并发用例。

结论: **0 条卫生违规**; 无界等待只剩"有界但不显式"的 `runTest` 一类 (与第一轮同性质, 规模更大)。

## 4. 陈旧符号

| 符号 | 命中 (main / 全仓) | 说明 |
|---|---|---|
| `SystemDnsNetwork` | 0 | 已删除 |
| `VpnDnsBypassForwarder` | 0 | 已删除 |
| `_connectionStats` | 0 | 已是 `mutableConnectionStats` 类命名 |
| `_uiState` | 0 | 已是 `mutableUiState` |
| `_state` (DomainStats) | 0 (`DomainStatsViewModel.kt:61` 现为 `mutableState`) | `_state` 只余 `SuggestionReviewViewModel.kt:51` 等既有命名, 不在本波次改动集 |
| `getStoredFingerprint(` (main) | 0 | 现用 `getStoredFingerprintState` (`JschKnownHosts.kt:300`), 无旧名残留 |
| `Thread.sleep` (本波次触及的 Kotlin 文件) | **2 处代码** | `TcpDownlink.kt:384` (回程中继空闲退避, 刻意保留), `RemoteCommandRunner.kt:162` (exec 输出轮询 50ms) |

## 5. 风格漂移

范围: `git status` 里全部 Kotlin 文件 (12:31 快照共 146 个, 排除 `.backup/` 与文档)。

| 检查 | 结果 (12:31) |
|---|---|
| 行长 > 120 (`.editorconfig` `max_line_length=120`) | **0 行** |
| 行尾空白 | **0 行** |

全树对照 (不只看改动集): `app/src/main/java` 288 个文件 **0 / 0**; `app/src/test/java` 234 个文件 **0 / 0**。

**但这是 12:29 之后的状态**: 12:26 的同一检查曾抓到 3 行超长 (随后被并发流修掉) ——
`DomainStatsViewModelTest.kt:597` (121)、`ForcedSnapshotOrderingTest.kt:105` (139) 与 `:178` (125)。
两次结果不同不是脚本差异, 而是**文件在审计期间被改了**, 见 §7-R1。

## 6. Hilt 绑定唯一性 (`di/`)

**10 个模块, 22 个绑定方法, 按返回类型 (map 绑定带 key) 去重后 0 个重复** (第一轮: 9 / 20):

- `@Provides`: `AppDatabase`、4 个 DAO (`ServerDao`/`WhitelistDao`/`ProxyExitDao`/`AppUsageDao`)、`ServerStore`、
  `ProxyExitStore`、`AppIdentity`、`RemoteCommandExecutor`、`RemoteDomainResolver`、`AppUidResolver`、
  `ServerProvisionerContract` (`AppModule`); **新增** `HostKeyTrustGate` + `HostKeyTrustCoordinator`
  (`HostKeyTrustModule.kt:26-33`, 用 `Provider` 打破构造环)。
- `@Binds`: `AppUsagePersistence` (`UsageModule`)、`TunnelPluginProvider` + `TunnelPluginFactory`
  (`TunnelFactoryModule`/`TunnelModule`, 都是 `@IntoMap @StringKey("socks5")` 但 map value 类型不同)、
  `VpnSettingsStore`、`RoutingTextStore`、`StatsListStore`、`RoutingTableSource`、`LastServerStore`。
- 外加: 7 个 `@Binds` 实现类全部有 `@Inject` 构造器; 两个 `@EntryPoint`
  (`BootReceiver.kt:118-122` 的 `serverStore(): ServerStore`、`BiometricAuth.kt:173` 的 `biometricAuth()`)
  的返回类型都有绑定或可注入构造器。

## 7. 与第一轮审计的差异

### 7.1 收敛 / 已解决

| 项 | 第一轮 (12:09) | 本轮 (12:31) |
|---|---|---|
| 主机密钥信任 (R2 的**安全核心**) | `HostKeyTrustGate` 在自身文件之外 0 引用; `Absent` 仍静默 TOFU | **已接线**: `KnownHostsHostKeyRepository.check` 调纯判定 `decideHostKeyTrust` (`KnownHostsHostKeyRepository.kt:68-87`), coordinator 由 Hilt 提供 (`HostKeyTrustModule.kt`), `JschSshClient.kt:59` / `SshSessionPool.kt:218` / `RemoteCommandRunner.kt:105` 传入, `VpnController.kt:218-234` 暴露 pending/approve/reject/cancelAll; 新增 4 个测试文件 |
| Hilt 绑定 | 9 模块 / 20 绑定 / 0 重复 | 10 模块 / 22 绑定 / 0 重复 |
| 结构门 | OK | OK (两次一致) |
| 重复声明 | 4 组全 private | 同一 4 组, 无新增 |
| 卫生违规 | 0 | 0 |
| 陈旧符号 | Thread.sleep 2 处 | 同一结论, 另 5 个符号全 0 |
| 变异锚点 | (未查) | **23/23 原文片段仍恰好出现一次** (只读比对, 未跑脚本) |
| 测试数量基线 | (未查) | `scripts/test-baseline.json` `min_tests=1668`; 静态 `@Test` 行数 1952 (含 KDoc 提及, 仅上界参考) |

### 7.2 新增 / 加重

- **R2 只解决了一半: 信任 UI 没有挂载点。** `HostKeyTrustDialog` (`ui/component/HostKeyTrustDialog.kt:34`) 在
  main 里**没有任何调用点**; `MainActivity` 只在 FLAG_SECURE 的注释里提到它 (`MainActivity.kt:57`);
  `pendingHostKeyTrust` 除 `VpnController` 自身定义外无消费者; gate 也没有 plan §3 要求的
  `setUiAvailable` (onStart/onStop 维护), 也没有 pending 时的通知栏文案。
  同时 `KnownHostsHostKeyRepository.kt:70` 把 `uiAvailable` 定为 `hostKeyTrust != null` (Hilt 注入后恒为 true),
  于是未知主机会走 `NEEDS_CONFIRMATION` → 等 120s (`HostKeyTrustCoordinator.kt:9`) → 超时拒绝,
  而 KEX 线程在此期间被 `runBlocking` 占住 (`KnownHostsHostKeyRepository.kt:180`)。
  **净效果: 若现在收尾, 首次连接任何未知主机最多等 120s 后失败 (fail closed)**, 而不是第一轮说的"静默自动信任"。
- **R1 更有把握了**: `AGENTS.md` 在本审计进行中 (12:27) 又被更新; `git status` 条目 172 (12:26) → 175 (12:31);
  Kotlin 文件 145 → 146; §5 那 3 行超长在 3 分钟内被改掉; `MainActivity.kt` 12:15 仍有改动。

## 8. 最终 Gradle 轮前的 Top 8 风险

| # | 风险 | 证据 |
|---|---|---|
| **R1** | **工作树仍在被并发修改** → 所有静态结论都可能过期; Gradle 轮必须在全部流冻结后跑 | `AGENTS.md` mtime 12:27; `git status` 172→175 条 (12:26→12:31), Kotlin 145→146; `ForcedSnapshotOrderingTest.kt` 的超长行 12:26 存在、12:29 已消失; `ci.yml` / `detekt.yml` / `scripts/*.py` / 两个基线 json 都还在改动集里 |
| **R2** | **主机密钥信任 UI 未挂载** → 未知主机连接等满 120s 后失败; 后台/开机自启也会挂住 KEX 线程 (安全核心已修, 这是新形态) | `HostKeyTrustDialog.kt:34` 无调用点; `MainActivity.kt:57` 只有注释; `KnownHostsHostKeyRepository.kt:70,180`; `HostKeyTrustCoordinator.kt:9` (120s); `VpnController.kt:218-234` 无消费者 |
| **R3** | **反射耦合的测试**: 字段/函数一改名就是运行时 `NoSuchField/NoSuchMethod`, 编译期无感 | `RemoteCommandRunnerTest.kt:215-226` (门面名 `RemoteCommandRunnerKt` + private `readFramed`), `VpnNetworkMonitorStateTest.kt:61` (`networkSwitchAtMs`), `PacketProcessorParseTargetTest.kt:123-128` (`parseTarget` 字段名) |
| **R4** | **只靠 `runTest` 60s 默认超时兜底的 await** (44 个 `runTest` 块 / 4 文件无 `withTimeout`); coordinator 的 120s 提示超时比 `runTest` 还长 → 回归时可能先报 UncompletedCoroutines 而不是预期的 TIMEOUT 断言 | `HostKeyTrustGateTest` (13)、`HostKeyTrustCoordinatorTest` (11)、`HostKeyTrustFlowTest` (12)、`VpnHealthProbeRunnerTest` (8); `HostKeyTrustCoordinator.kt:9` |
| **R5** | **隐式依赖 Mockito inline mock maker + 进程级静态状态**: mock maker 一变或别的测试改了静态量, 用例随机红 | `VpnNetworkMonitorStateTest.kt:196` `mockConstruction(NetworkRequest.Builder::class.java)`; 无 `mockito-extensions` 配置 (靠 Mockito 5 默认); 用例读写 `VpnNetworkMonitor.physicalNetworkState`、`VpnController.networkSwitchAtMs`、`AppLogHub`/`AppMetrics` |
| **R6** | **真线程竞争 / 文案耦合的计时测试**: 负载高的 CI 上可能翻红 | `TcpLockWaitDiagnosticsTest.kt` (等 `Thread.State.BLOCKED`, 5s 上限; `:88`、`:139-147`、`:230-231` 断言诊断串子串, 如 `批量峰值 3 段` / `回程排队峰值 700B`, 依赖默认 MTU 1500 → 1460) |
| **R7** | **release 签名门是"任务名白名单 + whenReady"**: 不在名单里的 release 产物任务会被漏掉; `gradle.taskGraph.whenReady` 与 configuration cache 不兼容 | `app/build.gradle.kts:166-190` (7 个任务名); `gradle.properties` 无 `org.gradle.configuration-cache`; CI 的 apksigner 指纹断言是最后兜底 |
| **R8** | **域名统计淘汰移到后台作用域后的并发边界**: 数据安全 (CHM + 逐条目锁 + 身份删除), 但 `trimPending = false` 可能清掉并发写入刚置的标志 → 下一轮常规淘汰再等 30s; 注入的 `trimScope` 不推进就永远不淘汰 | `DomainStatsStore.kt:313-380` (`maybeTrim` 排队/合并/退还, `:369` 补排判定), `:403-420` (`sweepAndTrim`, `trimPending = false` 在排序之后); `DomainStatsStoreTest` 用 `StandardTestDispatcher` + `advanceUntilIdle()` |

不列入但有数据的项: 变异锚点 23/23 仍在 (若后续流再改这些文件需重查); 测试数量基线 1668 远低于静态 `@Test` 计数上界 1952, 当前看不出改基线的必要。

---

## 审计小结

- **审计文件**: `docs/specs/next-phase/2026-12-23-wave-static-audit-2.md` (本文件)
- **结构门输出**: `[file-size] OK: no Kotlin file (main sources) exceeds 600 lines` / `[layering] OK: domain/ui import boundaries respected` (均 exit 0, 12:26 与 12:31 两次一致)
- **重复声明**: 0 条编译冲突 (4 组同包同名全部是 `private` 顶层声明, 与第一轮相同)
- **卫生违规**: 0 条; 无界等待只剩 4 个文件 44 个 `runTest` 块依赖默认 60s 超时
- **风格漂移**: 0 行超长 / 0 行行尾空白 (快照; 审计期间曾出现 3 行超长并被并发修掉)
- **Top 风险**: R1 工作树并发修改 · R2 主机密钥信任 UI 未挂载 (120s 挂起后失败) · R3 反射耦合测试 · R4 runTest 超时依赖 · R5 Mockito inline/静态状态 · R6 竞争计时测试 · R7 release 签名任务名白名单 · R8 后台淘汰的并发边界

---

## Correction (2026-12-23)

> 快照之后追加: §7.2 / §8 的 **R2、R3 已被后续流修掉**, 上面的历史描述保留不改, 判读以本节为准。

- **R2 (主机密钥信任 UI 未挂载) → 已挂载**:
  - `HostKeyTrustDialog` 有生产调用点: `MainActivity.kt:208` (根级 `MainScreen` 的 Box 内, 由 `:135` 的 `pendingHostKeyTrust.collectAsState()` 驱动; approve/reject, `onDismiss` = reject)。§7.2 的「main 里没有任何调用点」与 §8 R2 的「无调用点」不再成立。
  - `setUiAvailable` 生命周期已接: `MainActivity.onStart` (`:109-112`) 置 true; `onStop` (`:123-128`) 仅在 `!isChangingConfigurations` 时置 false (旋转重建不关闸, 待确认请求在重建后重现) → `MainViewModel.kt:462` → `HostKeyTrustGate.setUiAvailable` (行号随并发流变动, 13:06 快照为 `:142`)。守卫用例: `MainActivityHostKeyTrustLifecycleTest` (8)、`MainViewModelHostKeyTrustTest` (7)、`HostKeyTrustWiringSourceGuardTest` (9)、`HostKeyTrustGateTest` (22)。
  - 附加出口的 coordinator 也已接线: `TunnelPluginFactory.kt:60` 构造参数 `HostKeyTrustCoordinator?`, `clientFor` (`:87-96`) 在 `:94` 透传给附加出口的 `JschSshClient`; `TunnelManagerExitTest.kt` 的 `Socks5TunnelPluginFactoryHostKeyTrustTest` 3 例 (同实例 / 缺省 null 保持 fail-closed / 主出口复用 primary client)。
  - 仍然成立的部分: `KnownHostsHostKeyRepository.kt:70` 的 `uiAvailable = hostKeyTrust != null` 仍是 decide 层的近似 (真实可见性由闸门内部执行); `HostKeyTrustCoordinator` 的 120s 提示超时未变; **真机矩阵 (首连/拒绝/断开/确认期间旋转) 仍未执行**。
- **R3 (反射耦合测试) → 三处均已改为可见测试缝隙, 不再反射**:
  - `RemoteCommandRunnerTest` 改用 `@VisibleForTesting internal readFramedForTest`, 不再反射 `RemoteCommandRunnerKt` 门面类与 private `readFramed`。
  - `VpnNetworkMonitorStateTest` (现位于 `vpn/`) 改用 `VpnController.resetNetworkSwitchWindowForTest()`, 不再反射 `networkSwitchAtMs`; 同文件也不再 `mockConstruction(NetworkRequest.Builder)` (改构造参数注入, 对应 R5 的一部分)。
  - `PacketProcessorParseTargetTest` 改用 `processor.parseTargetThreadLocalForTest()`, 不再反射 `parseTarget` 字段名。
  - 仍存在的测试反射 (不在 R3 列表内, 未变): `AppUsageStoreTest` (`lastRetentionDay`/`trimBacklog`)、`JschAlgorithmWhitelistTest` (`JSch.config`)、`MainViewModelFormatTest` / `LogLevelLabelsTest` (`R.string` 字段枚举)。
