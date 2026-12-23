# 纯 JVM 套件验证 · 流 215 (WaitLazyDescriptionTest / WaitNegativeTest / ViewModelTestSupportTest / TestScopeWaitTest / SingleFlightLruCacheTest)

> 2026-12-23 安全/性能波次, 只读验证流 (占流 209 释放的槽位): 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-215`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 生命周期 (仅编译面) | `androidx.lifecycle:lifecycle-common-jvm` + 从 `lifecycle-viewmodel-android` AAR 抽出的 `classes.jar` (真实 `ViewModel`/`ViewModelKt.viewModelScope`) | 2.9.1 |
| 注解 | `androidx.annotation:annotation-jvm` | 1.9.1 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`, **不进**被测代码/测试的 classpath, 因此不可能掩盖被测代码的问题):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `kotlin-reflect 2.3.20` (缓存里没有 2.4.20 的 reflect, 编译器接受 2.3.20), `org.jetbrains.intellij.deps:trove4j 1.0.20200330`, `org.jetbrains:annotations 13.0`, `kotlinx-coroutines-core-jvm 1.10.2`。
实测缺失时的指纹: 缺 coroutines 报 `ClassNotFoundException: kotlinx.coroutines.CoroutineScope`, 缺 stdlib 报 `NoClassDefFoundError: kotlin/jvm/internal/markers/KMappedMarker`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-no-stdlib` (标准库经 `-classpath` 显式给出)。一次编译把 5 个套件与它们的支撑源码放在同一模块里 (共 10 个源文件):

- 支撑源码: `testing/Wait.kt`、`testing/ViewModelTestSupport.kt`、`testing/TestScopeWait.kt`、`testing/MainDispatcherRule.kt`、`ui/component/SingleFlightLruCache.kt` (后者是 `internal`, 同模块编译才可见);
- 5 个套件: `testing/{WaitLazyDescriptionTest,WaitNegativeTest,ViewModelTestSupportTest,TestScopeWaitTest}.kt`、`ui/component/SingleFlightLruCacheTest.kt`。

产物: 115 个 class 文件, 编译器退出码 0, **0 error / 4 warning**。4 条 warning 全是 `WaitLazyDescriptionTest` 里读 `testScheduler.currentTime` 的 `ExperimentalCoroutinesApi` opt-in 提示 (与 Gradle 构建同源), 不影响结果。

运行: `java -cp "classes:lib/*" org.junit.runner.JUnitCore <5 个测试类>` (lib/* = 上表测试面 jar)。

**Stub: 无。** 全部生产/测试源码按仓库原文编译; `ViewModel`/`viewModelScope` 用的是真实 AAR 里的 `classes.jar`, 没有手写替身。

## Suites

| 测试类 | 被测源码 | 支撑源码 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.testing.WaitLazyDescriptionTest` | `testing/Wait.kt` (`awaitUntilLazy` / `awaitValueLazy` 及 eager 对照) | `Wait.kt` | kotlinx-coroutines-test (虚拟时间) + JUnit |
| `cn.srv0.sshinjector.testing.WaitNegativeTest` | `testing/Wait.kt` (`awaitNever` 有界反向等待) | `Wait.kt` | 仅 JDK + JUnit |
| `cn.srv0.sshinjector.testing.ViewModelTestSupportTest` | `testing/ViewModelTestSupport.kt` (`awaitChannelValue` / `awaitDeferred`) | `ViewModelTestSupport.kt` | coroutines-test + lifecycle-viewmodel (编译面) + JUnit |
| `cn.srv0.sshinjector.testing.TestScopeWaitTest` | `testing/TestScopeWait.kt` (`awaitMainQueueUntil`) | `TestScopeWait.kt` + `MainDispatcherRule.kt` | coroutines-test (`Dispatchers.setMain`) + JUnit |
| `cn.srv0.sshinjector.ui.component.SingleFlightLruCacheTest` | `ui/component/SingleFlightLruCache.kt` (LRU + 单飞) | `SingleFlightLruCache.kt` | kotlinx-coroutines-core + JUnit |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 | 用时 |
|---|---|---|---|---|---|---|---|
| `WaitLazyDescriptionTest` | OK | 11 | 0 | 0 | 0 | PASS | 0.536s |
| `WaitNegativeTest` | OK | 7 | 0 | 0 | 0 | PASS | 0.253s |
| `ViewModelTestSupportTest` | OK | 8 | 0 | 0 | 0 | PASS | 0.818s |
| `TestScopeWaitTest` | OK | 6 | 0 | 0 | 0 | PASS | 0.210s |
| `SingleFlightLruCacheTest` | OK | 16 | 0 | 0 | 0 | PASS | 0.039s |
| 合并一次运行 (`JUnitCore` 同时装载 5 类) | OK | 48 | 0 | 0 | 0 | `OK (48 tests)` | 1.737s |

用例数按 `@Test` 注解清点 (11 + 7 + 8 + 6 + 16 = 48) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤、无 `@Ignore`。

## Failures

无。5 个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 macOS 的 JDK 17.0.20.1 上运行, 不是 Android 运行时。这 5 个套件都是纯 JVM (无 Android 框架调用), 所以结论可迁移; 但仍无 Robolectric / instrumentation / 设备覆盖。
- **lifecycle-viewmodel 来自 Android AAR 的 `classes.jar`**: `ViewModelTestSupport.kt` 里的 `awaitState` / `cancelAndDrain` 只被编译、未被本套件执行 (`ViewModelTestSupportTest` 只测 `awaitChannelValue` / `awaitDeferred`), 它们在真机 Main 调度器上的语义不在本次验证范围内。
- **并发/时序类用例本质是概率性的**: `SingleFlightLruCacheTest` 用 `CompletableDeferred` 闸门 + `withTimeout(10s)` 有界等待, `runTest` 外层还有 30s 墙钟看门狗。本次每个套件跑了两次 (单独一次 + 合并一次), 两次全绿; 高负载 CI 上仍可能抖动。
- **kotlin-reflect 版本不是编译器的原配**: 缓存只有 2.3.20, 而编译器是 2.4.20。它只在编译器进程里, 不在测试 classpath 上, 不影响被测代码; 若未来编译器内部用到新 reflect API 才会暴露。
- **没有 Gradle**: 无测试过滤、无 JUnit XML 报告、无 `testLogging` 输出形态, 也没有 ktlint/detekt/lint/覆盖率/变异门禁; 不代表全仓其余 900+ 用例。

## 结论

- `WaitLazyDescriptionTest`: **PASS** (11/11)
- `WaitNegativeTest`: **PASS** (7/7)
- `ViewModelTestSupportTest`: **PASS** (8/8)
- `TestScopeWaitTest`: **PASS** (6/6)
- `SingleFlightLruCacheTest`: **PASS** (16/16)

合计 **48/48 PASS**, 未发现真实 bug。
