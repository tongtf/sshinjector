# 纯 JVM 套件验证 · 流 257 (SshIoDispatcherTest / DomainIpResolverTest / ResourceProfileTest)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/verify21`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与 `app/build.gradle.kts` 同版本) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程测试 | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` (`runTest`) | 1.10.1 |
| Android API | SDK `platforms/android-37.0/android.jar` | 37 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的 classpath):
`kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.1`, `org.jetbrains:annotations 23.0.0`
(缺 coroutines 报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`, 缺 annotations 报 `org/jetbrains/annotations/NotNull`)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn`, `-no-stdlib -no-reflect`
(标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对
`internal` 声明的可见性 (`TcpStateMachine.RETURN_BATCH_PACKETS` 是 `internal const val`), 只影响可见性检查,
不影响被测代码的生成逻辑。

生产编译的 classpath 除上表外, 还包含这些依赖的 `classes.jar` (从缓存里的 AAR 解出) 或其 jar:
Hilt/Dagger (`hilt-android`/`hilt-core`/`dagger` 2.60.1, `javax.inject` 1), `androidx.core`/`core-ktx` 1.16.0,
`androidx.datastore` 1.2.1 (+ `okio-jvm` 3.9.1), `androidx.room` 2.8.4, `androidx.sqlite` 2.6.2,
`jsch` 2.28.7, `dnsjava` 3.6.5, `bcprov-jdk18on` 1.85.2, `androidx.annotation` 1.9.1。

步骤 (两段编译 + 逐套运行):
1. 编译生产源 (`domain/` + `data/` + `di/`, 共 194 个 `.kt`) → `main-classes`: **0 错误**, 919 个 class, 2 条既有 warning
   (`PacketProcessor.kt:157/183` 的 Java type mismatch, 与本波无关)。
2. 编译三个测试类 → `test-classes`: **0 错误**, 13 个 class。
3. 每个测试类单独一个 JVM: `java -cp <classes-test:classes-main:android.jar:stdlib:coroutines:coroutines-test:junit:hamcrest> org.junit.runner.JUnitCore <测试类>`。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.SshIoDispatcherTest` | `domain/vpn/SshIoDispatcher.kt` (动态线程池 / `isSaturated()` / `diagnostics()`) | Kotlin 标准库 + coroutines + `javax.inject` + JUnit |
| `cn.srv0.sshinjector.domain.usecase.DomainIpResolverTest` | `domain/usecase/DomainIpResolver.kt` + `domain/vpn/DnsInterceptor.kt` (真实实现, 未注入 `protectSocket` → 本地腿确定性返回空表且不发包) + `domain/vpn/RemoteDomainResolver.kt` + `domain/vpn/SshIoDispatcher.kt` | Kotlin 标准库 + coroutines(-test) + dnsjava + Android SDK (编译期) + JUnit |
| `cn.srv0.sshinjector.domain.model.ResourceProfileTest` | `domain/model/ResourceProfile.kt` (`ResourceTier`/`ProfileLimits`/`CategoryQuota`) + `domain/vpn/TcpStateMachine.kt` (只取 `RETURN_BATCH_PACKETS`, 编译的是真实文件) | Kotlin 标准库 + JUnit |

三个套件都不涉及 Hilt 注入执行, 也不起 Android 组件。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `SshIoDispatcherTest` | OK | 1 | 0 | 0 | 0 | PASS — `OK (1 test)` |
| `DomainIpResolverTest` | OK | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` |
| `ResourceProfileTest` | OK | 11 | 0 | 0 | 0 | PASS — `OK (11 tests)` |
| 合计 | OK | 18 | 0 | 0 | 0 | 连续 3 轮全部 PASS |

用例数按 `@Test` 注解清点 (1 + 6 + 11) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤、无 `@Ignore`。
由于含并发用例 (`SshIoDispatcherTest` 起 40 条阻塞任务), 三个套件各重复运行 3 轮, 3/3 轮结果一致:
`run1/run2/run3` 均为 `OK (1 test)` / `OK (6 tests)` / `OK (11 tests)`。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 本次在 JDK 17.0.20.1 上运行, 不是 Android 运行时。`android.jar` 在编译/运行 classpath 上, 但三个套件实际走到的路径都不调用它: `TcpStateMachine.RETURN_BATCH_PACKETS` 是
  `const val`, 调用点已被内联, 该类在运行期根本不会加载; `DomainIpResolverTest` 的 `DnsInterceptor` 未注入 `protectSocket`, 本地腿确定性返回空表且不发包; `VpnController.appLog` 只转发到纯 Kotlin 的 `AppLogHub`。
  所以没有 Android API 行为被验证 (也没有用到 `isReturnDefaultValues` 之类的改写)。
- **`vpn/` 包 (10 个文件, 含 `SshVpnService`/`VpnNotificationController`/`BootReceiver`) 未参与编译**: 它们 import
  `cn.srv0.sshinjector.ui.StatusDisplay` (Compose 邻近的 UI 代码)。该包不在三个套件的依赖闭包里 (grep 显示 `domain/data/di`
  只在 KDoc 里提到它), 排除不影响被测语义。
- **两个 stub 是 AGP 生成类**: `cn.srv0.sshinjector.R` (27 个资源常量) 与 `cn.srv0.sshinjector.BuildConfig.DEBUG`。
  正常构建由 AGP 生成, 这里手写最小常量版; 它们只是常量, 无行为。除此之外**没有 stub 任何生产类**:
  `TcpStateMachine.kt`、`DnsInterceptor.kt`、`DomainIpResolver.kt`、`ResourceProfile.kt`、`SshIoDispatcher.kt` 都是原文件整体编译。
- **AAR 依赖是从 Gradle 缓存解出的 `classes.jar`**, 不是 AGP 处理后的产物; 没有 Gradle 的 classpath 排序/desugaring/lint 检查。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 不是真实的 Gradle 模块配置。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
- `SshIoDispatcherTest` 是并发/计时用例 (5s 有界等待), 在负载很高的 CI runner 上仍有抖动可能; 本机 3 轮全绿只说明当前稳定, 不等于永不抖动。

## 结论

- `SshIoDispatcherTest`: **PASS** (1/1)。
- `DomainIpResolverTest`: **PASS** (6/6)。
- `ResourceProfileTest`: **PASS** (11/11)。
- **未发现真实 bug**: 三个套件在真实生产源上全部通过, 没有失败可供归因。
