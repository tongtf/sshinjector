# 纯 JVM 套件验证 · 流 L49 (ResourceProfileTest / ResourceArbiterTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream249-verify`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与既有 AGP 产物, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `-android` | 1.10.1 |
| Android API | SDK `platforms/android-37.0/android.jar` | 37 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`, **不进**被测代码/测试的 classpath): `kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.1`, `trove4j 1.0.20200330`, `org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-no-stdlib -no-reflect`, `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`TcpStateMachine.RETURN_BATCH_PACKETS` 是 `internal const val`), 只影响可见性检查, 不影响被测代码的生成逻辑。

生产编译的 classpath 除上表外, 还包含: 从缓存 AAR 解出的 `classes.jar` (`androidx.core:core`/`core-ktx` 1.16.0、`androidx.datastore` 1.2.1 四件、`androidx.room:room-runtime`/`room-ktx` 2.8.4、`androidx.sqlite:sqlite`/`sqlite-framework` 2.6.2、`com.google.dagger:hilt-android` 2.60.1) 及其普通 jar (`dagger` 2.60.1、`hilt-core` 2.60.1、`javax.inject` 1、`androidx.annotation:annotation-jvm` 1.9.1、`androidx.room:room-common-jvm` 2.8.4、`okio-jvm` 3.9.1、`jsch` 2.28.7、`dnsjava` 3.6.5、`bcprov-jdk18on` 1.85.2)。

两个 AGP 生成物 (不是手写 stub): `app/build/.../generateDebugRFile/R.jar` 与 `app/build/intermediates/javac/debug/.../BuildConfig.class` (`StrictModeReporter` 引用 `BuildConfig.DEBUG`)。它们来自本机既有的 debug 构建产物, 只提供常量。

步骤 (两段编译 + 运行):
1. **生产源编译** → `classes-main`: `domain/` + `data/` + `di/` 共 **195 个 `.kt`**, **0 error**, 942 个 class; 仅 2 条既有 warning (`PacketProcessor.kt:157/183` 的 Java type mismatch, 与本波无关)。范围与非 UI 闭包前例一致: `vpn/` 包 (含 `SshVpnService` 等 10 个 import UI 的文件) 不在闭包内, `TcpStateMachine` 所在的 `domain/vpn/` 已完整编译。
2. **测试源编译** → `classes-test`: `ResourceProfileTest.kt` + `ResourceArbiterTest.kt`, **0 error / 0 warning**, 2 个 class。
3. **运行**: 每个套件单独一个 JVM, `java -cp <classes-test:classes-main:测试依赖> org.junit.runner.JUnitCore <测试类>`, 共 3 轮; 最后合并一次运行。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.model.ResourceProfileTest` | `domain/model/ResourceProfile.kt` (`ResourceTier`/`ProfileLimits`/`CategoryQuota`/`AppCategory`) + `domain/vpn/TcpStateMachine.kt` (只取 `RETURN_BATCH_PACKETS`, 编译的是真实文件) | Kotlin 标准库 + JUnit; 编译期需 `android.jar` |
| `cn.srv0.sshinjector.domain.vpn.ResourceArbiterTest` | `domain/vpn/ResourceArbiter.kt` + `domain/vpn/ResourceLimits.kt` | Kotlin 标准库 + `javax.inject` + JUnit |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ResourceProfileTest` | OK | 11 | 0 | 0 | 0 | PASS — `OK (11 tests)` |
| `ResourceArbiterTest` | OK | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)` |
| 合并一次运行 (`JUnitCore` 同时装载两类) | OK | 19 | 0 | 0 | 0 | `OK (19 tests)`, 用时 0.204s |

用例数按 `@Test` 注解清点 (11 + 8 = 19) 与 JUnit 实际执行数逐一相符, 无 `@Ignore`、无 `Assume.`、无动态过滤。两个套件都无并发/计时用例, 仍各跑 3 轮: 3/3 轮结果一致 (`11` / `8`)。

## Failures

无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 本次在 JDK 17.0.20.1 上运行, 不是 Android 运行时。`android.jar` 只在**编译** classpath 上 (因为 `ResourceProfileTest` 引用的 `TcpStateMachine.kt` import 了 `android.util.Log`), 运行期 `-verbose:class` 证实**没有加载任何 `android.*` 类**: `TcpStateMachine.RETURN_BATCH_PACKETS` 是 `const val`, 调用点已被内联, 该类在运行期根本不会加载 (运行时只加载 `ResourceProfile`/`ResourceTier`/`ProfileLimits`/`CategoryQuota`/`AppCategory`、`ResourceArbiter`、`ResourceLimits` 与两个测试类)。没有使用 `isReturnDefaultValues` 之类的改写, 也没有手写 Android stub。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 不是真实的 Gradle 模块配置。
- **AAR 依赖是从 Gradle 缓存解出的 `classes.jar`**, 不是 AGP 处理后的产物; `R.jar`/`BuildConfig.class` 是既有 debug 构建的生成物 (只含常量)。没有 Gradle 的 classpath 排序/desugaring/lint 检查。
- 生产闭包只含 `domain/` + `data/` + `di/` (195 文件), 不含 `ui/` 与 `vpn/` 包; 这两个套件的依赖闭包不触及它们, 排除不影响被测语义。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
- 未运行 Gradle 的 `testDebugUnitTest`, 因此没有 JUnit 报告 XML / `testLogging` 输出形态, 只有控制台汇总。

## 结论

- `ResourceProfileTest`: **PASS** (11/11)。
- `ResourceArbiterTest`: **PASS** (8/8)。
- **未发现真实 bug**: 两个套件对当前源码全绿, 无断言失败、无异常、无跳过。
