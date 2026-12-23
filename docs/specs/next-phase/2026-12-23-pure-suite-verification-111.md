# 纯 JVM 套件验证 · 流 109 (路由表 / 出口提升 / 路由建议)

> 2026-12-23 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-109`。
> 源码快照取自工作树 (repo: `/Users/tongtengfei/workspace/sshinjector`, HEAD `391efd8`; 验证期间仓库仍被其它流并发修改, 本报告只对下面列出的哈希负责)。

被测的四个测试文件 (快照 SHA-256, 前 8 位):

| 文件 | 快照 SHA-256 |
|---|---|
| `domain/vpn/routing/RoutingTableTest.kt` | `d46a265f…a3287` |
| `domain/vpn/routing/DomainExitPromotionTest.kt` | `553fc372…3c39b6` |
| `domain/vpn/routing/ExitPromotionSessionGateTest.kt` | `89d80ada…c30858` |
| `domain/vpn/routing/RoutingSuggestionsTest.kt` | `05a206ed…915213` |

一起编译的生产源 (快照 SHA-256 前 8 位):

| 生产源 | SHA-256 (前 8 位) | git 状态 |
|---|---|---|
| `domain/vpn/routing/RoutingTable.kt` | `77600d10` | 干净 |
| `domain/vpn/routing/ExitRule.kt` | `4ca8d90e` | 干净 |
| `domain/vpn/routing/ExitRuleParser.kt` | `afae0f67` | 干净 |
| `domain/vpn/routing/RouteTarget.kt` | `1d33ec57` | 干净 |
| `domain/vpn/routing/DomainExitPromotion.kt` | `a14431ab` | 干净 |
| `domain/vpn/routing/RoutingSuggestions.kt` | `618dd851` | 干净 |
| `domain/vpn/routing/RoutingTableSource.kt` | `63dc0d13` | 干净 |
| `domain/vpn/routing/RoutingTableStore.kt` (`RoutingSnapshot`) | `7e8d7814` | 干净 |
| `domain/vpn/routing/RoutingSnapshotSource.kt` | `3bae611a` | 干净 |
| `domain/vpn/DomainStatsStore.kt` (`DomainStatSnapshot`) | `5aeb80d2` | `M` (其它流并发修改) |
| `domain/vpn/CidrRoute.kt` | `27cadd18` | 干净 |
| `domain/vpn/AppUidResolver.kt` | `31c00a30` | 干净 |
| `domain/vpn/exit/ExitId.kt` | `1c4abf3f` | 干净 |
| `domain/vpn/exit/ProxyExit.kt` | `cf62b479` | 干净 |
| `domain/repository/ProxyExitStore.kt` | `87fc1206` | 干净 |
| `domain/usecase/ProxyExitRepository.kt` | `e7447f07` | 干净 |
| `domain/obs/LogLevel.kt` | `ff86c1f6` | 干净 |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 (生产源使用) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (与 `app/build.gradle.kts` 一致) |
| 注解 (Hilt 注入点) | `javax.inject:javax.inject` | 1 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest:coroutines:javax.inject> -d classes <22 个源>`。

**唯一 stub** (`stubs/VpnController.kt`, SHA-256 `2ef8b922…`): `RoutingTableStore.kt` 的日志出口 `VpnController.appLogThrottled(...)`。真实 `VpnController` 是依赖 Android/Hilt/Room 的上帝对象, 与本流被测逻辑无关, 因此只提供同签名 (`message`, `windowMs`, `level`, `throttleKey`) 的空实现。其余全部是真实生产源, 没有第二个替身 (无 `Log`/`R` 替身, 也没有替身生产逻辑)。

步骤:

1. 快照 17 个生产源 + 4 个测试源到 `src/` / `test/`, 记录哈希 (上表)。
2. **单段编译**: 生产源 + stub + 4 个测试源一起编译进 `classes/` (61 个 `.class`), 退出码 0, 无警告 (compile.log 为 0 字节)。
3. 逐套件运行 `org.junit.runner.JUnitCore <测试类>`, 每个套件跑 2 轮; 另做一次 4 套件合并运行。

## Suites

| 测试类 (快照 SHA-256 前 8 位) | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingTableTest` (`d46a265f`) | **28** | `RoutingTable.kt`、`ExitRule.kt`、`ExitRuleParser.kt`、`RouteTarget.kt` (+ `CidrRoute.kt`、`ExitId.kt`、`AppUidResolver.kt`) | JUnit、`java.net.InetAddress` |
| `cn.srv0.sshinjector.domain.vpn.routing.DomainExitPromotionTest` (`553fc372`) | **5** | `DomainExitPromotion.kt`、`RoutingTableStore.kt` (`RoutingSnapshot`)、`RoutingTable.kt` (+ `ProxyExit.kt`) | JUnit |
| `cn.srv0.sshinjector.domain.vpn.routing.ExitPromotionSessionGateTest` (`89d80ada`) | **3** | `DomainExitPromotion.shouldPromoteInSession`、`RoutingSnapshot` | JUnit |
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingSuggestionsTest` (`05a206ed`) | **7** | `RoutingSuggestions.kt`、`DomainStatsStore.kt` (`DomainStatSnapshot`) | JUnit、协程 (仅编译 `DomainStatsStore`) |

用例数按 `@Test` 注解清点 (28 / 5 / 3 / 7 = **43**), 与 JUnit 实际执行数逐一相符; 四个文件里都没有 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `RoutingTableTest` | OK (22 源, 61 class, 0 error, 0 warning) | 28 | 0 | 0 | 0 | PASS — `OK (28 tests)`, 0.075s / 0.082s (两轮), 退出码 0 |
| `DomainExitPromotionTest` | OK (同上) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.053s / 0.044s, 退出码 0 |
| `ExitPromotionSessionGateTest` | OK (同上) | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, 0.029s / 0.050s, 退出码 0 |
| `RoutingSuggestionsTest` | OK (同上) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 0.061s / 0.041s, 退出码 0 |
| 四套件合并 | OK | 43 | 0 | 0 | 0 | PASS — `OK (43 tests)`, 0.091s, 退出码 0 |

四个套件各跑 2 轮, 结果一致, 均为全绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 这四个套件是纯逻辑用例, 不依赖 Android 类。
- **不是全量主源编译**: 只编译了被测逻辑闭包里的 17 个生产源 + 1 个 stub, 没有 Hilt/KSP/Room 代码生成, 也不代表全仓其它用例。
- **`VpnController` 是最小 stub** (仅日志出口签名), 它的任何行为都不是本验证的一部分。
- **`DomainStatsStore.kt` 在验证时是 `M`** (其它流并发修改): 结果只对哈希 `5aeb80d2` 的快照负责, 该文件再变化需要重跑。`DomainStatSnapshot` 的构造面 (用例里传的 11 个参数) 与当前快照一致。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。

## 结论

- `RoutingTableTest`: **PASS** (28/28)。
- `DomainExitPromotionTest`: **PASS** (5/5)。
- `ExitPromotionSessionGateTest`: **PASS** (3/3)。
- `RoutingSuggestionsTest`: **PASS** (7/7)。
- **未发现真实 bug**: 43/43 全绿, 无断言失败、无异常、无跳过。
