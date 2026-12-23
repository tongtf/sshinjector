# 纯 JVM 套件验证 · 流 255 (PacketProcessorDispatchTest / PacketProcessorParseTargetTest / TcpEstablishedGuardTest)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-19`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy` / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| Android API stub | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | 对应 compileSdk 37 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-reflect`、`kotlin-daemon-embeddable 2.4.20`、`trove4j`、`kotlinx-coroutines-core-jvm 1.10.1`、`org.jetbrains:annotations 23.0.0`; 缺 coroutines 时编译器报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`PacketProcessor.parseTargetThreadLocalForTest`、`TcpStateMachine.markEstablished`/`closeTcpConnection`/`fakeIpActiveConnCount`、`TcpConnection` 都是 `internal`)。

步骤 (两段编译 + 一次运行):

1. **生产源编译** → `out/` (950 个 class, 0 error)。范围 = 非 UI 生产闭包: 200 个 `.kt`, 即 `app/src/main/java` 除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`, `vpn/SshVpnService.kt`, `vpn/VpnNotificationController.kt`, `vpn/VpnObservers.kt`, `vpn/BootReceiver.kt`) 之外的全部源码。三个套件的被测闭包 (`PacketProcessor` → `TcpStateMachine` → `Socks5ProxyServer` → `VpnController` → 数据层, 以及 `TcpStateMachineFixture` → `VpnControllerFixture`) 都在这 200 个文件内。
2. **测试源编译** → `test-out/`: `testing/Wait.kt`、`testing/TcpStateMachineFixture.kt`、`testing/FakeTunSink.kt` + 三个测试类, 0 error。
3. `java -cp <Log stub:test-out:out:依赖> org.junit.runner.JUnitCore <测试类>`。

**唯一的 stub** (均为"生成代码/Android 框架"的替身, 不替代任何被测生产逻辑):

- `cn.srv0.sshinjector.R` + `BuildConfig`: R 是 AGP 资源编译的产物 (本机无 Gradle 时不存在), 按被编译源码实际引用的 24 个 `R.string.*` 名字生成 `object R { object string { const val ... } }`; `BuildConfig` 只给 `DEBUG=false` / `APPLICATION_ID`。只被 `TuningAdvisor`/`DomainModels`/`StrictModeReporter` 引用, 三个被测套件都不读它们。
- `android.util.Log` 运行期替身 (`runtime-stubs-classes/android/util/Log.class` 放在 classpath 最前): `android.jar` 里的方法是 `throw new RuntimeException("Stub!")`, 真实调用会炸; 替身实现 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 为静默返回。除此之外没有 stub 任何 Android/Hilt 类。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.PacketProcessorDispatchTest` (5 用例) | `domain/vpn/PacketProcessor.kt` 的 `processIpv4Packet`/`processIpv6Packet` 分派 (及 `UdpRelay`/`Icmpv6Responder`/`TcpStateMachine` 入口) | `TunnelManager` (Mockito mock)、真实 `SshIoDispatcher`、`testing/Wait.kt` 的 `awaitValue`、协程 + JUnit |
| `cn.srv0.sshinjector.domain.vpn.PacketProcessorParseTargetTest` (2 用例) | `PacketProcessor.parseTarget` (`ThreadLocal` 线程隔离契约) + `IpPacketParser` | 同上 + 两条 daemon 工作线程 (闩锁 + join 超时) |
| `cn.srv0.sshinjector.domain.vpn.TcpEstablishedGuardTest` (4 用例) | `TcpStateMachine.markEstablished` / `closeTcpConnection` / `fakeIpActiveConnCount`, `TcpConnection`, `TcpFakeIpLease` | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + `SshIoDispatcher` + `FakeTunSink`/`DomainStatsStore`, `TunnelManager` mock)、`java.nio.channels.SocketChannel`、JUnit |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `PacketProcessorDispatchTest` | OK | 5 | 0 | 0 | 0 | PASS (`OK (5 tests)`, 1.77s) |
| `PacketProcessorParseTargetTest` | OK | 2 | 0 | 0 | 0 | PASS (`OK (2 tests)`, 1.80s) |
| `TcpEstablishedGuardTest` | OK | 4 | 0 | 0 | 0 | PASS (`OK (4 tests)`, 2.28s) |
| 合并一次运行 (`JUnitCore` 同时装载三类) | OK | 11 | 0 | 0 | 0 | `OK (11 tests)`, 1.29s |

用例数按 `@Test` 注解清点 (5 + 2 + 4 = 11), 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`/`Assume`, 不存在被静默跳过的用例。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 若被测代码在运行期触碰未替身的 Android 类, 会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: UI 层与 5 个依赖 UI 的装配文件未编译 (它们不在三个套件的闭包里)。被测闭包内的 200 个生产文件全部是当前工作树源码, 没有使用 `app/build` 里的旧构建产物。
- `-Xfriend-paths` 是对 Gradle `internal` 可见性的近似, 不是真实 Gradle 模块配置; 它只影响可见性检查。
- `android.util.Log` 是替身, 所以"日志路径"在本次运行中不产生真实输出; 这不影响断言 (没有用例断言日志内容)。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行 (JVM 打印 "Sharing is only supported for boot loader classes" 提示, 无失败); 无 Robolectric、无 instrumentation、无 Hilt。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 不代表全仓其余用例。
- 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。

## 结论

- `PacketProcessorDispatchTest`: **PASS** (5/5)。
- `PacketProcessorParseTargetTest`: **PASS** (2/2)。
- `TcpEstablishedGuardTest`: **PASS** (4/4)。
- 本轮**未发现真实 bug**: 三个套件对当前源码全绿, 无断言失败、无异常、无跳过。
