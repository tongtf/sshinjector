# 纯 JVM 套件验证 · 流 225 (HostKeyTrust 四套件)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream225-hostkey-verify`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (生产 `HostKeyTrustGate`/`HostKeyTrustCoordinator` 需要) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 协程测试 (`runTest`/`UnconfinedTestDispatcher`) | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

协程与 JUnit 版本与 `app/build.gradle.kts` 一致 (`kotlinx-coroutines-android:1.10.1`、`junit:4.13.2`、`kotlinx-coroutines-test:1.10.1`)。

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的 classpath, 因此不可能掩盖被测代码的问题):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.2` (编译器进程用; 测试 Classpath 用的仍是与项目一致的 1.10.1)。

编译参数: `-jvm-target 17`, `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`decideHostKeyTrust` 与 `HostKeyTrustCoordinator.pendingCount()` 都是 `internal`), 只影响可见性检查, 不影响被测代码的生成逻辑。

步骤 (两段编译 + 一次合并运行, 另加四次逐套件运行):
1. 编译生产源子集 → `classes-main` (27 个 class, 无诊断输出);
2. 编译 4 个测试类 → `classes-test` (136 个 class, 无诊断输出);
3. `java -cp <stdlib:coroutines-core:coroutines-test:junit:hamcrest:classes-main:classes-test> org.junit.runner.JUnitCore <4 个测试类>` → `OK (71 tests)`;
4. 逐套件单独跑一遍, 得到下表的每套件数字。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGateTest` | `HostKeyTrustGate.kt` + `HostKeyTrustCoordinator.kt` + `HostKeyTrustAnswer.kt` | 协程 core/test + JUnit; `HostKeyTrustGate` 经 `VpnController.appLog` 静态入口间接依赖 `LogLevel` (见下方 stub 说明) |
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinatorTest` | `HostKeyTrustCoordinator.kt` + `HostKeyTrustAnswer.kt` | 协程 core/test + JUnit |
| `cn.srv0.sshinjector.domain.vpn.HostKeyTrustFlowTest` | `domain/vpn/HostKeyTrustDecision.kt` (`decideHostKeyTrust`/`HostKeyTrust`/`HostKeyConfirmation`/`HostKeyPresentation`) + `HostKeyTrustCoordinator.kt` | 协程 core/test + JUnit |
| `cn.srv0.sshinjector.domain.vpn.HostKeyTrustDecisionTest` | `domain/vpn/HostKeyTrustDecision.kt` | 仅 Kotlin 标准库 + JUnit |

**唯一 stub (最小化, 已记录)**: `HostKeyTrustGate.kt` import 了 `cn.srv0.sshinjector.domain.usecase.VpnController` (真实的 Android/Hilt `@Singleton`) 和 `cn.srv0.sshinjector.domain.obs.LogLevel`。`LogLevel.kt` 是纯领域枚举, 直接编译真实源码; `VpnController` 只用到 companion 的 `appLog(message, level)`, 所以用一个同包同签名的 `object VpnController { fun appLog(message: String, level: LogLevel = LogLevel.INFO) { /* no-op */ } }` 替代 (真实实现只是转发到 `AppLogHub`, 不在本次纯 JVM 验证范围内)。没有其它 stub。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `HostKeyTrustGateTest` | OK | 28 | 0 | 0 | 0 | PASS (`OK (28 tests)`, 0.078s) |
| `HostKeyTrustCoordinatorTest` | OK | 12 | 0 | 0 | 0 | PASS (`OK (12 tests)`, 0.067s) |
| `HostKeyTrustFlowTest` | OK | 10 | 0 | 0 | 0 | PASS (`OK (10 tests)`, 0.053s) |
| `HostKeyTrustDecisionTest` | OK | 21 | 0 | 0 | 0 | PASS (`OK (21 tests)`, 0.014s) |
| 合并一次运行 (`JUnitCore` 同时装载四类) | OK | 71 | 0 | 0 | 0 | `OK (71 tests)`, 用时 0.124s |

用例数按源码 `@Test` 注解清点 (28 + 12 + 10 + 21 = 71) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。

## Failures

无。四个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。四套件只依赖协程与 JVM 常规库 (无 Android API 调用), 所以这一差异的风险很低, 但这仍不等于真机/Instrumentation 结果。
- **`VpnController` 是 stub**: 只保留 `appLog` 的静态签名; 若真实 `appLog` 有副作用 (写日志) 或异常语义, 本验证不覆盖。`HostKeyTrustGate` 的用例不依赖日志内容 (只验证提示/答案/代际状态机)。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 不是真实的 Gradle 模块配置; 若 CI 的编译 Classpath (`android.jar` 等) 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
- 未运行 Gradle 的 `testDebugUnitTest`, 因此 JUnit 报告 XML / `testLogging` 输出形态与 CI 不同 (这里只有控制台汇总)。
- 并发用例全部跑在 `runTest` 虚拟时间 + `CompletableDeferred` 闸门上, 不赌真实线程时序; 因此它们不自带真实多线程压力 (生产代码里的 `synchronized` 竞争不在覆盖内)。

## 结论

- `HostKeyTrustGateTest`: **PASS** (28/28)。
- `HostKeyTrustCoordinatorTest`: **PASS** (12/12)。
- `HostKeyTrustFlowTest`: **PASS** (10/10)。
- `HostKeyTrustDecisionTest`: **PASS** (21/21)。
- 本轮**未发现真实 bug**: 四个套件对当前源码全绿, 无断言失败、无异常。
