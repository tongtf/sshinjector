# 纯 JVM 套件验证 · 流 L111 (RoutingProbe / RoutingApplyFeedback / RoutingSnapshot / LogDomainParser)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-113`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 375 个未提交改动 (仓库被其它流并发修改), 本报告只对下列哈希负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (与 app 依赖 `kotlinx-coroutines-android:1.10.1` 同版本线) |
| 注入注解 | `javax.inject:javax.inject` | 1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`, 以及 `kotlin-stdlib 2.4.20` (编译器启动时自身需要 stdlib)。
**不需要 android.jar**; 没有手写 `Log` / `R` 替身。

**手写 stub (已记录, 仅一个)**: `VpnController` (package `cn.srv0.sshinjector.domain.usecase`)。原因: `RoutingSnapshot` 声明在 `RoutingTableStore.kt` 里, 该文件在读取失败分支调用 `VpnController.appLogThrottled(message, level = …, throttleKey = …)`; 真实 `VpnController` 会拖进整条 TUN/会话/协程图。替身只保留 `companion object` 的 `appLog(message, level)` 与 `appLogThrottled(message, windowMs, level, throttleKey)` 两个 no-op 函数, 形参与默认值和真实签名一致 (调用点用命名参数)。`javax.inject` 注解直接用缓存里的真 jar, 没有替身。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`; 测试编译额外加 `-Xfriend-paths=<out-main>` (等价 Gradle 同模块测试对 `internal` 的可见性; 本套件只用到 `ExitRuleParser` 的 internal 成员, 但四个测试本身只调 public API, 加上只是保持同一口径)。

步骤 (两段编译 + JUnitCore 运行):

1. **生产源编译** → `out-main/`: 17 个真实 `.kt` + 1 个 stub, **50 个 class, 0 error, 0 warning**。
2. **测试源编译** → `out-test/`: 4 个测试 `.kt`, **4 个 class, 0 error, 0 warning**。
3. 每个套件单独运行: `java -cp <out-test:out-main:libs:junit:hamcrest> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.routing.<Suite>`。

编译进 `out-main` 的真实生产源 (按套件需要合并为一次编译):

| 文件 | SHA-256 |
|---|---|
| `domain/vpn/routing/RoutingProbe.kt` | `c5c838b857851552f7a582755051d3f7ee52292686c2f0224697cf2b4b3ea5ff` |
| `domain/vpn/routing/RoutingTable.kt` | `77600d101b1bd3f7352ad5e176ce673320f793d1acd6b1dca963a609669c380c` |
| `domain/vpn/routing/RouteTarget.kt` | `1d33ec57fdceaa7fca588553f743d5a1a2cb3bc7532c01b5a138bd4fef4f2c95` |
| `domain/vpn/routing/ExitRule.kt` | `4ca8d90ee77def9478d3c86a4e437bf6b319138809bbe92a7ce8055947c6b79e` |
| `domain/vpn/routing/ExitRuleParser.kt` | `afae0f6718c91e3e01a44565053f9efa3664b9b28618cb0e217e365fbb457ff1` |
| `domain/vpn/routing/RoutingApplyFeedback.kt` | `a65ab7e9ef1c79b25aa5944a39c41f9cfa61c95680f80a16ef6b65eeae22f95d` |
| `domain/vpn/routing/LogDomainParser.kt` | `f72bea5e1abe6ea8b3f6ae9644f99da791a1d656c264a54d4e2341255dae2f80` |
| `domain/vpn/routing/RoutingTableSource.kt` | `63dc0d138e019b8c173640ca1e0f846d60931dd671804e6e90e91d50c3518ee4` |
| `domain/vpn/routing/RoutingSnapshotSource.kt` | `3bae611a8a0b7c6f3afb7066306c55401309366e74ac9b483b093d9857112b18` |
| `domain/vpn/routing/RoutingTableStore.kt` | `7e8d7814f366066abbc51a5dbb2b4a60263fd1014152fbb7d639a66881e9660f` |
| `domain/vpn/CidrRoute.kt` | `27cadd183b2439d2c0e1f05cdec1a9b02749abd29052be64beecf6297ea5e96a` |
| `domain/vpn/AppUidResolver.kt` | `31c00a303169610672a1b3e5a81b251afbb0ff3c4e6883af7a4cef30012b0ebf` |
| `domain/vpn/exit/ExitId.kt` | `1c4abf3f6529f95d5bb90bbb1bf21aefd1053826c48615cc3f3ea3b95e85ebe3` |
| `domain/vpn/exit/ProxyExit.kt` | `cf62b4795ba6e92d49c1c48bb85322f5acf8e9b191f212aa8dc9e484f6079690` |
| `domain/obs/LogLevel.kt` | `ff86c1f65030f9492a7609d9bca3e9ac09a7d94878e83afd5c43c812dc25071a` |
| `domain/repository/ProxyExitStore.kt` | `87fc120689639b8c98f11b7b655791e61991388652a11848c440cb9587494604` |
| `domain/usecase/ProxyExitRepository.kt` | `e7447f079c8565a03d761a72365b31d4981d85ed82f14736b497643c6c703e29` |
| `domain/vpn/routing/RoutingProbeTest.kt` (测试) | `7973da5be8b918aa0b876b09afb40117c60417e93125f61ed354561a1ec5ccc0` |
| `domain/vpn/routing/RoutingApplyFeedbackTest.kt` (测试) | `65c6785304657589804a87c77157a001948b4db847f69298897b95bba06ccacf` |
| `domain/vpn/routing/RoutingSnapshotTest.kt` (测试) | `7238fd9af1c17d19bcc34a37ad532f5c44b4273055c6ab6e1556f10c9354125a` |
| `domain/vpn/routing/LogDomainParserTest.kt` (测试) | `cdee5a4b276e676b98794e9813aa160afeba358c5253a6d615dcc99fc809462d` |

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingProbeTest` | 10 (`@Test` 清点 = JUnit 执行数) | `RoutingProbe.kt`、`RoutingTable.kt`、`ExitRuleParser.kt`、`ExitRule.kt`、`RouteTarget.kt`、`CidrRoute.kt`、`ExitId.kt`、`AppUidResolver.kt` | JUnit 4, 纯 JDK |
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingApplyFeedbackTest` | 4 | `RoutingApplyFeedback.kt` | JUnit 4, 纯 JDK |
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshotTest` | 4 | `RoutingTableStore.kt` (含 `RoutingSnapshot`)、`RoutingTable.kt`、`ExitRuleParser.kt` 等 | JUnit 4, `kotlinx-coroutines-core-jvm 1.10.1`, `javax.inject 1`, `VpnController` 替身 |
| `cn.srv0.sshinjector.domain.vpn.routing.LogDomainParserTest` | 9 | `LogDomainParser.kt`、`ExitRuleParser.kt`、`CidrRoute.kt`、`ExitId.kt` | JUnit 4, 纯 JDK |

四个文件里都没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `RoutingProbeTest` | OK | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)`, JUnit 计时 0.051s |
| `RoutingApplyFeedbackTest` | OK | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, JUnit 计时 0.004s |
| `RoutingSnapshotTest` | OK | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, JUnit 计时 0.037s |
| `LogDomainParserTest` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, JUnit 计时 0.028s |

合计 **27 个用例**。每个套件各运行 4 次 (首轮 + 3 次重复), 12 次运行全部 `OK`, 套件纯内存、单线程、无随机量, 结果确定可复现。

## Failures

无。27 个用例全绿, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 本闭包不含真实的 Android 框架调用。
- **`VpnController` 是 no-op 替身**: 只覆盖 `RoutingTableStore.refresh()` 失败分支的日志调用, 日志不产生真实输出; 本套件不断言日志内容。
- **`RoutingSnapshot` 与 `RoutingTableStore` 同文件**: 为了编译 `RoutingSnapshotTest`, 不得不把整个 `RoutingTableStore.kt` 编译进来 (连带 DataStore/Room 端口与协程库)。测试只触 `RoutingSnapshot.build`/`knownExitNames`, 不触 `refresh()`/`reset()` 的 IO 路径。
- **工作树是并发修改中的状态**: 仓库当时有 375 个未提交改动, 结果只对表中哈希负责; 之后的改动可能改变结论。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 只影响可见性检查。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总, 不代表全仓其余用例。
- 四个套件都不触资源 (无线程池/文件/socket), 不是资源泄漏矩阵的替代品。

## 结论

- **`RoutingProbeTest`: PASS (10/10)**。
- **`RoutingApplyFeedbackTest`: PASS (4/4)**。
- **`RoutingSnapshotTest`: PASS (4/4)**。
- **`LogDomainParserTest`: PASS (9/9)**。
- **未发现真实 bug**: 规则测试框 (URL/端口/IPv6/any-local 拒绝、default 语义)、应用反馈决策 (未变化不可撤销)、快照构造 (关闭态规范对象、未启动出口 unresolved、failover 标志) 与日志域名解析 (IPv4/IPv6 字面量、单标签、占位符排除) 在 27 条用例下全部通过。
