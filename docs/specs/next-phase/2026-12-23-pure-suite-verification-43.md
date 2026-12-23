# 纯 JVM 套件验证 · 流 45 (HarnessSelfTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-45`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 (与 `app/build.gradle.kts` 一致) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| AndroidX 注解 | `androidx.annotation:annotation-jvm` (仅因 `DomainModels.kt` 的 `@StringRes`) | 1.9.1 |
| AndroidX Lifecycle | `lifecycle-common-jvm` + 从 `lifecycle-viewmodel-android` AAR 里取出的 `classes.jar` (只服务 `ViewModelTestSupport`) | 2.9.4 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程): `kotlin-script-runtime 2.4.20`,
`kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, 以及 `kotlin-stdlib 2.4.20`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:coroutines:coroutines-test:junit:hamcrest:androidx.annotation:lifecycle> -d <out>`。
生产源与测试源放在**同一次编译调用**里。没有使用 `-opt-in` (模块只配了 `-opt-in=kotlin.RequiresOptIn`),
因此 `HarnessSelfTest.kt` 出现 **8 条 warning、0 条 error**: 7 条是 `testScheduler.currentTime` /
`scheduler.currentTime` 未标 `@OptIn(ExperimentalCoroutinesApi::class)` 的提示, 1 条是第 376 行的 unused expression
(`awaitValue(...)` 的返回值没被使用, 谓词抛异常的用例里本就有意忽略)。真实 Gradle 构建同样只会是 warning。

**Stub (唯一一处)**: `cn.srv0.sshinjector.R` 的最小替身 (13 个被 `DomainModels.kt` 引用的 `R.string` 常量)。
`ServerConfig` 只被 `TunnelChannel.kt` 里的 `SshChannelFactory` 接口签名引用, 本套件不读这些资源值。
`lifecycle-viewmodel` 的 `classes.jar` 是从 AAR 解出的 (Gradle 缓存里 lifecycle 产物是 AAR), 不算 source stub。

## Suite

| 测试类 | 依赖的 harness 源 (真实文件) | 生产源最小闭包 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.testing.HarnessSelfTest` | `MainDispatcherRule.kt`, `Wait.kt`, `FakeTunSink.kt`, `FakeTunnelChannel.kt` (同一次编译里还带上了 `TestScopeWait.kt` 与 `ViewModelTestSupport.kt`, 但本套件不引用它们) | `domain/vpn/TunSink.kt`, `domain/vpn/TunnelChannel.kt` (+ `domain/model/DomainModels.kt`, 因为 `TunnelChannel.kt` 的 `SshChannelFactory` 签名引用 `ServerConfig`) | JDK + kotlin-stdlib + coroutines-core/test + JUnit |

用例数按 `@Test` 注解清点为 **30**, 与 JUnit 实际执行数一致; 没有 `@Ignore`、没有 `Assume.`、没有动态过滤。
其中一条用例**刻意压 100ms 墙钟超时**: `runRuleTest timeout fails a body that never completes` 用
`runRuleTest(timeout = 100.milliseconds) { awaitCancellation() }`, 并放在 daemon 线程 + 5s 有界闩锁里收口
(看门狗失效时不会挂死整套)。相邻的 `runRuleTest timeout is wall clock, not a virtual time budget` 则用
50ms 墙钟预算跑 10s 虚拟延迟, 证明 timeout 不是虚拟时间预算。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `HarnessSelfTest` | OK (8 warnings, 0 errors) | 30 | 0 | 0 | 0 | PASS — `OK (30 tests)`, 0.741s |

共运行 4 次 (两次独立编译产物 `out/` 与 `out-all/` 各一次, 随后重复 3 次), 每次都 `OK (30 tests)`;
带计时输出的两次均为 `Time: 0.741`。

## Failures

无。30/30 通过, 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 上运行, 不是 Android 运行时。本套件只碰协程/调度器与 JUnit, 这层差别很小,
  但真实时间断言 (`awaitValue` 的 20ms/60ms 真实等待、100ms 墙钟看门狗) 依赖机器速度; 它们用的是下界断言 + 有界闩锁,
  慢 CI 上理论上仍可能抖动 (本机 4 次运行无抖动)。
- **最小闭包, 不是完整模块**: 只编译上述 harness 文件与 3 份生产源; `TestScopeWait.kt` / `ViewModelTestSupport.kt`
  只参与编译, 没有用例执行它们 (各自的 `TestScopeWaitTest` / `ViewModelTestSupportTest` 不属本流)。
- `R` 是编译替身, 值无意义; `lifecycle-viewmodel` 的 jar 取自 AAR, 只为让 `ViewModelTestSupport` 通过编译。
- 没有 Gradle `testDebugUnitTest` 的 `testLogging`/JUnit XML 输出形态, 没有覆盖率、变异测试,
  也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余 900+ 用例。

## 结论

- `HarnessSelfTest`: **PASS** (30/30)。
- 本轮**未发现真实 bug**: 套件对当前 harness 与生产源码全绿, 无断言失败、无异常。
