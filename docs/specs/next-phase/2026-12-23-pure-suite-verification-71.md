# 纯 JVM 套件验证 · 流 L52 (DnsDeliveryGenerationTest / DnsDeliveryGenerationSourceGuardTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/L52-verify`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (与项目依赖一致) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` / ByteBuddy / Objenesis | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| Android 类型面 | SDK `platforms/android-37.0/android.jar` | 37.0 |
| DNS / SSH 依赖 | `dnsjava:dnsjava` / `com.github.mwiede:jsch` | 3.6.5 / 2.28.7 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, 不进被测代码/测试的语义):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`, 以及上面的 stdlib/coroutines。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn`, `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`acceptForDelivery`、`dnsSessionGeneration`、`TunWriter.sessionTagForTest`、`VpnController.tunWriter` 等都是 `internal`), 只影响可见性检查, 不影响生成逻辑。

步骤 (两段编译 + 一次运行):

1. 编译生产源子集 → `out-main` (192 个 `.kt` → 971 个 class, 只有 2 条**既有**的 `PacketProcessor.kt` Java type mismatch 警告, 无错误);
2. 编译测试支撑与两个套件 (`TcpStateMachineFixture.kt`、`FakeTunSink.kt`、两个套件) → `out-test` (12 个 class, 0 警告 0 错误);
3. `java -ea -XX:+EnableDynamicAgentLoading -cp <out-test:out-main:依赖> org.junit.runner.JUnitCore <两个测试类>`。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.usecase.DnsDeliveryGenerationTest` | `domain/usecase/VpnController.kt`、`VpnTunIo.kt`、`VpnPacketRouting.kt`; `domain/vpn/DnsInterceptor.kt` + `DnsResponseQueue.kt`、`TunWriter.kt`、`StageCounters.kt`; `domain/obs/AppLogHub.kt`; 测试侧 `testing/TcpStateMachineFixture.kt` (`VpnControllerFixture`) | 真 `DnsInterceptor` / `TunWriter` / `ResourceContext`+`ResourceLimits` / `StageCounters` / `AppLogHub` / `VpnPacketRouting`; 其余协作者由 Mockito mock; `android.util.Log` 用最小 stub |
| `cn.srv0.sshinjector.domain.usecase.DnsDeliveryGenerationSourceGuardTest` | 只读源码文本: `domain/usecase/VpnTunIo.kt`、`domain/vpn/DnsResponseQueue.kt`、仓库根 `AGENTS.md` | 仅 JDK 文件读取 + JUnit |

生产源子集 = `app/src/main/java` 去掉 Compose UI 层 (`ui/`)、Hilt 接线层 (`di/`)、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`SshInjectorApplication.kt`。两个套件实际读到的每一个生产类都在该子集内、由源码编译; 预编译的旧 `classes.jar` 与 `R.jar` 只在编译 Classpath 上提供生成的 `R`/`BuildConfig` 与被排除层, 运行时用**不含旧 `classes.jar`** 的 lean Classpath 重跑同样 16/16 通过, 证明这两个套件不会加载任何被排除层的类。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DnsDeliveryGenerationTest` | OK | 9 | 0 | 0 | 0 | PASS (`OK (9 tests)`, 3.137s) |
| `DnsDeliveryGenerationSourceGuardTest` | OK | 7 | 0 | 0 | 0 | PASS (`OK (7 tests)`, 0.129s) |
| 合并一次运行 (`JUnitCore` 同时装载两类, 含 lean Classpath 复跑) | OK | 16 | 0 | 0 | 0 | `OK (16 tests)`, 2.33s / 2.82s |

用例数按 `@Test` 注解清点: `DnsDeliveryGenerationTest` 9 条 (出口标签、T8 旧应答拒绝、T9 旧包投旧流、T10 无出口计 TUN 失败、`writeDnsResponse` 结构守卫、旁路同标签投递、旁路旧标签拒绝、旁路既有复核、旁路标签捕获接线), `DnsDeliveryGenerationSourceGuardTest` 7 条 (投递循环顺序、每处 TUN 写都在 `acceptForDelivery` 守卫块内、`sessionLock` 内比对与拒绝、陈旧计数独立节流键、AGENTS 残余窗口文档、锁外 `return true` 与循环不持锁、`writeDnsResponse` 唯一调用点)。与 JUnit 实际执行数逐一相符, 无动态过滤、无 `@Ignore`。

## Failures

无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 这次在 JDK 17.0.20.1 上跑, 不是 Android 运行时。Android 框架类型来自 `android.jar`, 另编译了一个最小的 `android.util.Log` stub (no-op): `VpnController.kt` 的顶层 `IS_DEBUG = Log.isLoggable(...)` 在类初始化时就执行, 而 `android.jar` 的方法会抛 `Stub!`。除此之外没有 stub, 也没有 Robolectric/instrumentation。
- **Fixture 把多数协作者 mock 掉**: `VpnControllerFixture` 用 Mockito 装配 `VpnController`, 真正运行的是 DNS 代际/出口身份这条链上的生产代码 (`DnsInterceptor`、`DnsResponseQueue`、`TunWriter`、`VpnPacketRouting`、`VpnTunIo`、`VpnController` 的相关成员、`StageCounters`、`AppLogHub`、`ResourceContext/Limits`)。`TunnelManager`、`PacketProcessor`、`Context`、SSH IO 等是 mock, 因此本验证不覆盖真实 SSH/TUN/Android 服务行为。
- **生产源子集而非全仓**: 排除了 `ui/`、`di/`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`SshInjectorApplication.kt` (与两个套件不可达)。旧 `classes.jar`/`R.jar` 只在编译期兜底生成的 `R`/`BuildConfig`; 运行期 lean 复跑通过, 说明结果不依赖旧编译产物。但这不是 `testDebugUnitTest` 的完整替代。
- **Classpath 是全量缓存的近似**: 长尾 jar 存在多版本共存 (优先 jar 已固定为项目版本: stdlib 2.4.20、coroutines 1.10.1、JUnit 4.13.2、Mockito 5.12.0); 真正用到的依赖版本已在 Toolchain 表里列明。
- **源码守卫套件读的是当前工作树文本**: 包含未提交改动, 对格式/注释敏感; 它们验证的正是当前树的文档与结构不变量, 这是本波次想要的语义, 但也意味着换一次格式化就可能翻红。
- 单 JVM 顺序执行, 无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
- `PacketProcessor.kt` 的两条 Java type mismatch 警告是既有状态, 与本套件无关。

## 结论

- `DnsDeliveryGenerationTest`: **PASS** (9/9)。
- `DnsDeliveryGenerationSourceGuardTest`: **PASS** (7/7)。
- 本轮**未发现真实 bug**: 两个套件对当前工作树源码全绿, 无断言失败、无异常、无跳过。
