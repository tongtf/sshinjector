# 纯 JVM 套件验证 · 流 237 (AppLogHub / ByteSizeText / ProbeUrlValidator)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream237`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (入口 `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (`AppLogHub`/`AppLogHubTest` 需要) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

协程与 JUnit 版本与 `app/build.gradle.kts` 一致 (`kotlinx-coroutines-android:1.10.1`、JUnit 4.13.2)。

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的 classpath, 因此不可能掩盖被测代码的问题):
`kotlin-script-runtime 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`, `org.jetbrains:annotations 13.0`, `kotlinx-coroutines-core-jvm 1.10.1`。
(`kotlin-reflect 2.4.20` 不在本地缓存里; 编译用 `-no-reflect` 所以不需要。)

编译参数: `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出), 未显式传 `-jvm-target` (编译器默认值), 产物在 JDK 17 上运行正常。
每个套件的主源 + 测试源在**同一次编译器调用**里编译 (同一模块), 这等价于 Gradle 同模块测试对 `internal` 声明的可见性
(`AppLogHub.resetForTest`/`emitFailureCount`/`AUDIT_RING_CAPACITY`、`AppMetrics.countsForTest`/`normalize`、`formatBytes`/`formatMemorySize` 都是 `internal`), 不需要 `-Xfriend-paths`。
**没有使用任何 stub**: 三个套件的被测源全部是纯 JVM (无 Android/Hilt/Context 依赖), 直接编译真实源码。

每个套件的步骤 (独立输出目录):
1. `K2JVMCompiler` 编译 "生产源子集 + 测试类" → `outN` (无诊断输出);
2. `java -cp <outN:stdlib:junit:hamcrest[:coroutines]> org.junit.runner.JUnitCore <测试类>`。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.obs.AppLogHubTest` | `domain/obs/AppLogHub.kt` + `AppMetrics.kt` + `LogLevel.kt` + `LogLine.kt` | 协程 core (SharedFlow) + JUnit |
| `cn.srv0.sshinjector.ui.component.ByteSizeTextTest` | `ui/component/ByteSizeText.kt` | 仅 Kotlin 标准库 + JUnit (`java.util.Locale`) |
| `cn.srv0.sshinjector.domain.vpn.ProbeUrlValidatorTest` | `domain/vpn/ProbeUrlValidator.kt` | 仅 Kotlin 标准库 + JUnit (`java.net.URI`) |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `AppLogHubTest` | OK | 30 | 0 | 0 | 0 | PASS (`OK (30 tests)`, 0.137s) |
| `ByteSizeTextTest` | OK | 4 | 0 | 0 | 0 | PASS (`OK (4 tests)`, 0.017s) |
| `ProbeUrlValidatorTest` | OK | 24 | 0 | 0 | 0 | PASS (`OK (24 tests)`, 0.008s) |

用例数按源码 `@Test` 注解清点 (30 + 4 + 24 = 58) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。
`AppLogHubTest` 含多线程用例 (固定线程池 + `CountDownLatch` 起跑门 + 有界 `Future.get(5s)`), 因此额外重复运行 3 次:
4 次运行全部 `OK (30 tests)`, 未观察到抖动。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。三个套件的被测源都不调用 Android API (`AppLogHub` 用 `MutableSharedFlow` + `ConcurrentHashMap`, `ByteSizeText` 用 `java.util.Locale`, `ProbeUrlValidator` 用 `java.net.URI`), 所以这个差异风险很低, 但仍不等于真机/Instrumentation 结果。
- **没有走 Gradle/AGP/Hilt/KSP 的真实构建管线**: 编译参数、`internal` 可见性由"主源+测试源同一次编译"近似, 若 CI 的编译 Classpath 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- 只有 JUnit 控制台汇总: 无 XML 报告、无覆盖率 (JaCoCo)、无变异测试, 也不覆盖 ktlint/detekt/lint 门禁或全仓其余用例。
- `AppLogHubTest` 的并发用例本质上依赖真实线程时序; 4 次连跑全绿只是采样, 不构成"绝无 flake"的证明 (用例自身已用有界等待, 最坏情况是失败而不是挂死)。
- `kotlin-reflect 2.4.20` 不在本机缓存中 (只有更旧版本); 本次编译用 `-no-reflect`, 未受影响。若将来某个套件需要 reflect, 必须先补该构件。

## 结论

- `AppLogHubTest`: **PASS** (30/30, 重复 4 次全绿)。
- `ByteSizeTextTest`: **PASS** (4/4)。
- `ProbeUrlValidatorTest`: **PASS** (24/24)。
- 本轮**未发现真实 bug**: 三个套件对当前源码全绿, 无断言失败、无异常。
