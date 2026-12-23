# 纯 JVM 套件验证 · 流 20 (HostKeyTrustGateTest / HostKeyTrustWiringTest / VpnControllerLifecycleTest)

> 2026-12-23 流程逻辑波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-20`。
> 源码快照: 2026-12-23T07:11:22Z 拷贝到 `copysrc/`, 汇总哈希 `2e005074…29afe`; 三个测试类与
> `testing/TcpStateMachineFixture.kt` 的哈希见下 (验证期间仓库仍在被其它流并发修改, 结果只对快照负责)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 反射 (仅运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存中最高版本) |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 协程测试 | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 1.14.15 / 3.3 |
| 注入/DI 注解 | `javax.inject:javax.inject` / `com.google.dagger:dagger` / `hilt-core` / `hilt-android` (AAR classes) | 1 / 2.60.1 / 2.60.1 / 2.60.1 |
| Room | `androidx.room:room-common-jvm` / `room-migration-jvm` / `room-runtime-android` (AAR classes) | 2.8.4 |
| AndroidX | `androidx.annotation:annotation-jvm` / `androidx.datastore:{datastore-core, datastore-preferences-core, datastore-preferences}` (AAR classes) / `androidx.sqlite:{sqlite, sqlite-framework}` (AAR classes) | 1.9.1 / 缓存版本 / 缓存版本 |
| SSH / 加密 / DNS | `com.github.mwiede:jsch` / `org.bouncycastle:bcprov-jdk18on` / `dnsjava:dnsjava` / `org.slf4j:slf4j-api` | 2.28.7 / 1.85.2 / 3.6.5 / 2.0.17 |
| Android API stub (只编译) | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | 对应 compileSdk 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`; 测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`markRunningForTest`、`sessionGenerationForTest`、`seedPendingQueryForTest`、`reconcilerScope` 等都是 `internal`)。

步骤 (两段编译 + 逐套件运行):

1. **生产源编译** → `out-final/`: 203 个源文件 = 201 个真实 `.kt` + 2 个 stub, **964 个 class, 0 error**。范围与流 19 相同: `app/src/main/java` 除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`, `vpn/SshVpnService.kt`, `vpn/VpnNotificationController.kt`, `vpn/VpnObservers.kt`, `vpn/BootReceiver.kt`)。
2. **测试源编译** → `test-out/`: `testing/TcpStateMachineFixture.kt` (含 `VpnControllerFixture`)、`testing/FakeTunSink.kt` + 三个测试类, **106 个 class, 0 error**。
3. `java -cp <Log stub:test-out:out-final:依赖:kotlin-reflect> org.junit.runner.JUnitCore <测试类>`。

**唯一的编译 stub** (均为"生成代码/Android 框架"的替身, 不替代任何被测生产逻辑):

- `cn.srv0.sshinjector.R` + `BuildConfig`: R 是 AGP 资源编译的产物, 按被编译源码实际引用的 24 个 `R.string.*` 名字生成; `BuildConfig` 只给 `DEBUG=false` / `APPLICATION_ID`。
- **运行期** `android.util.Log` 替身 (classpath 最前): `android.jar` 里的方法全是 `throw new RuntimeException("Stub!")`; 替身把 `v/d/i/w/e/wtf/isLoggable/getStackTraceString/println` 实现为静默返回。`android.jar` 本身留在运行期 classpath 上, 只为了让 `HostKeyTrustWiringTest` 能用 Mockito mock `android.content.Context` 并 stub `filesDir`。

## Suites

| 测试类 (快照 SHA-256 前 8 位) | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGateTest` (`dc0a71aa`, 31 用例) | `HostKeyTrustGate.kt`、`HostKeyTrustCoordinator.kt`、`HostKeyTrustAnswer.kt`、`domain/vpn/HostKeyTrustDecision.kt` (`HostKeyPresentation`)、`domain/obs/{AppLogHub,AppMetrics,LogLevel,LogLine}.kt` | kotlinx-coroutines (core + test, `runTest` 虚拟时间)、JUnit |
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustWiringTest` (`afb0bea2`, 9 用例) | `KnownHostsHostKeyRepository.kt`、`JschKnownHosts.kt` (`KnownHostsManager`)、`KnownHostsV2Codec.kt`、`KnownHostsMigrator.kt`、`HostKeyTrust{Gate,Coordinator,Answer}.kt` | JSch (`HostKeyRepository`)、Mockito + mockito-kotlin (mock `Context`)、JUnit `TemporaryFolder`、真实线程池 + 有界 `Future.get` |
| `cn.srv0.sshinjector.VpnControllerLifecycleTest` (`70774141`, 6 用例) | `domain/usecase/VpnController.kt` + `VpnTunIo`/`VpnSessionLifecycle`/`VpnExitCoordinator`/`VpnRoutePlanner`/`VpnStatsPublisher`/`VpnResourceController`、`SessionTeardown.kt`、`domain/vpn/DnsInterceptor.kt`、`tunnel/TunnelManager.kt`、`PacketProcessor`、`ResourceArbiter`/`ResourceLimits`、`HostKeyTrustGate` 门面 | `testing/VpnControllerFixture` (真实 `VpnController` + mock 协作者)、Mockito + mockito-kotlin、kotlinx-coroutines、JUnit |

辅助测试源: `testing/TcpStateMachineFixture.kt` (`52b12142`, `VpnControllerFixture` 定义在此)、`testing/FakeTunSink.kt`。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `HostKeyTrustGateTest` | OK | 31 | 0 | 0 | 0 | PASS — `OK (31 tests)`, 0.31s |
| `HostKeyTrustWiringTest` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 3.58s |
| `VpnControllerLifecycleTest` | OK | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)`, 7.10s |
| 合并一次运行 (`JUnitCore` 同时装载三类) | OK | 46 | 0 | 0 | 0 | `OK (46 tests)` |

用例数按 `@Test` 注解清点 (31 + 9 + 6 = 46), 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

## Failures

最终运行: 无。三个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

过程中出现过两次**工具链/源码层面**的阻碍 (均不是断言失败):

1. **`kotlin-reflect` 缺失** (首次运行 `VpnControllerLifecycleTest`): 6 个用例全部以
   `kotlin.jvm.KotlinReflectionNotSupportedError: Kotlin reflection implementation is not found at runtime`
   告错, 栈顶是 `kotlin.jvm.internal.ClassReference.isValue` ← `VpnControllerLifecycleTest.newController`
   (mockito-kotlin 的 `mock<T>()` 用 `KClass.isValue` 拒绝 value class)。补上缓存里的 `kotlin-reflect 2.3.20`
   后重跑 **OK (6 tests)**。这是本验证流 classpath 的缺口, 不是用例缺陷。
2. **工作树瞬时编译错误** (在 07:11 快照之前): `domain/usecase/VpnTunIo.kt` 的新代码把
   `DnsInterceptor.sessionGeneration` 当 companion 成员静态引用, K2 报
   `error: unresolved reference 'sessionGeneration'` (附带一条 `actual type is 'MatchGroup?'` 的二次错误),
   整个主源闭包 0 class 产出。用 `javap` 取证: 该字段实际是外部类 `DnsInterceptor` 的**实例字段**
   (`private final AtomicLong sessionGeneration`), `DnsInterceptor$Companion` 里没有它, 所以只有
   `DnsInterceptor` 实例接收者 (`DnsResponseQueue.kt` 的扩展函数) 能访问。验证期间该行已被并发修改为
   `dnsSessionGeneration.get()` (`VpnTunIo.kt` 当前 SHA-256 `07504b37…`), 最终快照**未打任何补丁**即可完整编译。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub, 运行期仅用于让 `Context` 可被 mock; 若被测代码在运行期触碰未替身的 Android 类, 会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: UI 层与 5 个依赖 UI 的装配文件未编译 (不在三个套件的闭包里); 没有 Hilt/KSP/Room 代码生成, 注解只对着 `hilt-core`/`hilt-android`/`room-common-jvm` 等 jar 编译。
- **`kotlin-reflect` 版本是近似**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20; 本次运行没有出现不兼容。`-Xfriend-paths` 也只是对 Gradle `internal` 可见性的近似, 只影响可见性检查。
- **`android.util.Log` 是替身**, 日志路径不产生真实输出; 三个套件都不断言 logcat 内容 (断言的是 `AppLogHub` 审计环, 那是真实生产代码)。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行 (JVM 打印 "Sharing is only supported for boot loader classes" 提示, 无失败); 无 Robolectric、无 instrumentation、无 Hilt。
- `HostKeyTrustWiringTest` / `VpnControllerLifecycleTest` 用真实线程与真实 `VpnController` 编排, 结果依赖桌面 JVM 的调度时序; 所有等待都是有界超时 (5s `withTimeout`/`Future.get`), 但 CI 级慢机器上可能出现与产品逻辑无关的时序抖动。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总, 不代表全仓其余用例。
- 验证期间仓库被其它流并发修改 (AGENTS.md 与本报告之外的源码多次变化); 本报告只对 07:11:22Z 的快照 (汇总哈希 `2e005074…29afe`) 与列出的测试文件哈希负责。

## 结论

- `HostKeyTrustGateTest`: **PASS** (31/31)。
- `HostKeyTrustWiringTest`: **PASS** (9/9)。
- `VpnControllerLifecycleTest`: **PASS** (6/6, 需运行期 `kotlin-reflect`)。
- 三个信任套件**未发现真实 bug**: 全绿, 无断言失败、无异常、无跳过。验证过程中观察到一处相邻文件的瞬时编译错误 (`VpnTunIo.kt` 静态引用 `DnsInterceptor.sessionGeneration`, 实为实例成员), 已在验证期间由并发修改修复, 不属于本流负责的信任源码。
