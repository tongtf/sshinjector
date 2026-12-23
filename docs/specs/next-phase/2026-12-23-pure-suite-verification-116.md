# 纯 JVM 套件验证 · 流 L114 (`TcpConnectionLifecycleTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l114-verify`。
> 被编译的是**工作区当前状态**: HEAD `391efd801b257ef9a399c0b38d14c2a6f5a58b0a`, 但工作树是波次进行中的活树 (验证时刻 393 条未提交改动; 本套件相关的 `TcpStateMachine.kt`、`TcpConnectionLifecycleTest.kt`、`TcpStateMachineFixture.kt`、`Wait.kt`、`FakeTunSink.kt`、`FakeTunnelFixtures.kt` 全部是 `M`)。编译在两个不同时刻各做一次, 结论取自最终一次全量运行 (17:15 前后)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与既有构建产物, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Compose 编译器插件 | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`) | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` | 5.4.0 / 5.12.0 |
| Mock 运行时 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| Kotlin 反射 (测试运行时) | `org.jetbrains.kotlin:kotlin-reflect` | 1.9.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| Android 编译面 | SDK `platforms/android-37.0/android.jar` (compileSdk 37) | API 37 |
| 资源/构建常量 | 既有产物 `app/build/intermediates/compile_and_runtime_r_class_jar/debug/processDebugResources/R.jar` + `app/build/generated/source/buildConfig/debug/.../BuildConfig.java` | 当前构建 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-stdlib 2.4.20`、`kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2` 与 `org.jetbrains:annotations 23.0.0`。这些只进编译器进程, **不进**被测代码/测试的 classpath。

`kotlin-reflect 1.9.20` 不是猜的: Gradle 执行历史 (`.gradle/9.5.0/executionHistory/executionHistory.bin` 的字符串块) 里 `jetified-kotlin-reflect-1.9.20.jar` 与 `mockito-kotlin-5.4.0`、`kotlinx-coroutines-test-jvm-1.10.1`、`jsch-2.28.7`、`kotlin-stdlib-2.4.20` 同处一份 unit test 运行时 classpath 上。缺它时 Mockito 内联 mock 的 Kotlin 值类探测 (`ClassReference.isValue`) 抛 `KotlinReflectionNotSupportedError` (见 Failures)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。两处按 Gradle 行为补齐:

- **main 编译加 Compose 编译器插件** (`-Xplugin=...kotlin-compose-compiler-plugin-embeddable-2.4.20.jar`): 生产含 Compose UI, 缺插件时编译器在 `MainScreen` 的内联 `collectAsState` 代码生成处直接崩溃 (内部异常, 不是源码错误);
- **test 编译加 `-Xfriend-paths=classes/main`**: 测试与共享夹具访问 `internal` 成员 (`TcpStateMachine.tcpConnections`/`closeTcpConnection`、`TcpConnection`、`VpnController.reconcilerScope` 等), 这正是 Gradle 单测的编译方式。

**Stub (只有 1 个)**: `android.util.Log` (Java, 全部静态方法 no-op 返回 0)。真实 `android.jar` 仍在运行时 classpath 上, 只是排在 stub 之后; 被跑到的代码路径没有调用其它 Android 框架方法 (若调用会立刻 `RuntimeException: Stub!`, 实际一次都没有)。`R` 与 `BuildConfig` 用的是既有构建产物, 不是手写 stub。

## Suite

`cn.srv0.sshinjector.domain.vpn.TcpConnectionLifecycleTest` (文件 `app/src/test/java/.../domain/vpn/TcpConnectionLifecycleTest.kt`, 5 个 `@Test`, 无 `@Ignore` / `Assume.`), 覆盖 `TcpStateMachine` 连接表生命周期四条不变量:

1. map 删除是 **identity remove** (两参) —— 同五元组"先关旧再建新"时单参 `remove(key)` 会误删新连接;
2. `cleanupStaleConnections` 只关 idle 连接且**幂等** (第二次不再发 RST);
3. 假 IP 引用与分类许可在陈旧清理里**恰好释放一次**;
4. `reset()` 必须唤醒停在回程窗口闸门上的发送线程, 且 `notifyBrowser=false` 不产生关闭包 (`FakeSocksServer`/`FakeSocksPlugin` 真实 loopback 握手 + daemon 注入线程 + 有界闩锁)。

被测生产面 (工作区原文件, 逐字未改): `domain/vpn/TcpStateMachine.kt`、`TcpConnection.kt`、`TcpHandshake.kt`、`TcpDownlink.kt`、`TcpUplink.kt`、`TcpDiagnostics.kt` (`closeForTest`)、`TcpFakeIpLease.kt` (`fakeIpActiveConnCount`)、`IpPacketParser.kt` (`ParsedPacket` 测试构造), 以及资源与 DNS 协作者 `ResourceContext/ResourceArbiter/ResourceLimits`、`DnsInterceptor` (`seedFakeIpMappingForTest`/`lookupDomain`)。

共享夹具 (工作区原文件): `testing/TcpStateMachineFixture.kt`、`testing/Wait.kt` (`awaitUntil`)、`testing/FakeTunSink.kt`、`domain/vpn/FakeTunnelFixtures.kt` (`FakeSocksServer`/`FakeSocksPlugin`)。

## Compilation closure

因为共享夹具 `TcpStateMachineFixture.kt` 直接引用 `VpnController`、`PacketProcessor`、`AdBlockManager`、`DomainListManager`、`HostKeyTrustGate` 等类型, 最诚实的闭包就是**整个 main source set**:

- 生产源 **292 个 Kotlin 文件** (全量 `app/src/main/java`), 加上 `R.jar`、`BuildConfig` 与 `android.jar`, 编译出 **1635 个 class**。最终一次: exit 0, **0 error、0 warning**。
- 测试源 **5 个文件** (`TcpConnectionLifecycleTest.kt` + 上列 4 个共享夹具), 带 `-Xfriend-paths`, 编译出 **14 个 class**。exit 0, **0 error、0 warning**。
- 依赖 classpath 由本机 Gradle 缓存重建 (161 个模块 → 157 个条目): 读取上一次 `debugRuntimeClasspath` 依赖树并按解析后版本映射到缓存构件, AAR 解出 `classes.jar`; 测试侧再补 `junit/hamcrest/mockito-kotlin/mockito-core/byte-buddy/byte-buddy-agent/objenesis/kotlin-reflect`。关键测试条目与 Gradle 执行历史里真实 unit test classpath 逐项对过。

命令 (essence):

```bash
# 1) 生产源 (全量 292 文件) + R.jar + BuildConfig + android.jar
java -cp <compiler-embeddable:stdlib:script-runtime:coroutines-1.10.2:annotations-23> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <android.jar:R.jar:classes-aux:<157 个依赖条目>> -d classes/main \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  -Xplugin=<compose-compiler-plugin-embeddable-2.4.20.jar> @main-sources.txt
# 2) 测试 + 共享夹具
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <main classpath:classes/main:junit:hamcrest:mockito-kotlin:mockito-core:byte-buddy:byte-buddy-agent:objenesis:kotlin-reflect> \
  -d classes/test -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  -Xfriend-paths=classes/main \
  <TcpConnectionLifecycleTest.kt TcpStateMachineFixture.kt Wait.kt FakeTunSink.kt FakeTunnelFixtures.kt>
# 3) 运行
java -cp <classes/stub(android.util.Log):classes/test:classes/main:classes/aux:<test libs>:<deps>:android.jar> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpConnectionLifecycleTest
```

## Results

| 阶段 | 命令 | 结果 |
|---|---|---|
| main 编译 (292 文件) | `K2JVMCompiler` | **OK** — exit 0, 0 error, 0 warning, 1635 class |
| test 编译 (5 文件) | `K2JVMCompiler -Xfriend-paths` | **OK** — exit 0, 0 error, 0 warning, 14 class |
| `@Test` 清点 | `grep -c '@Test'` | **5** (无 `@Ignore`, 无 `Assume.`) |
| 运行 | `JUnitCore TcpConnectionLifecycleTest` | **PASS** — `OK (5 tests)`, exit 0 |
| 稳定性复跑 | 同一 classpath 再跑 3 次 | 均 `OK (5 tests)`, 0.698s / 0.750s / 0.703s |

5 个用例全部真正执行 (JUnit 输出 5 个点 + `OK (5 tests)`), 没有跳过或动态过滤。最终一次全量构建的日志在 `final-build.log`。

## Failures

最终状态: **0 失败、0 错误、0 跳过**, 不存在"首个失败"。

装配期出现过三次**非套件**问题, 都不是被测代码的失败, 记录以免误读:

1. **main 编译首跑崩溃**: 缺 Compose 编译器插件时, K2 在 `MainScreen` 的内联 `collectAsState` 代码生成处抛内部异常 (exit 2, 没有 `e:` 行)。加 `-Xplugin` 后 exit 0。
2. **17:09 一次瞬时 main 编译失败**: `TunWriter.kt:390: error: unresolved reference 'joinAfterStuckClose'`。这是波次里其它流正在改 `TunWriter.kt` 造成的半写入快照, 2 分钟后重试即 exit 0 (文件不是本套件相关源, 最终状态也是干净的)。
3. **首跑 2/5 失败**: `kotlin.jvm.KotlinReflectionNotSupportedError` (来自 Mockito 内联 mock 的 Kotlin 值类探测) 出现在 `newResourceStateMachine` 的两个资源用例。原因是我手工重建的 classpath 漏了 `kotlin-reflect`; 用真实 unit test classpath 上的同一版本 `kotlin-reflect 1.9.20` 后 5/5 全绿。这是装配问题, 不是套件缺陷。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 是真实 SDK stub, 只把 `android.util.Log` 换成 no-op stub; 该套件路径没有触碰其它 Android 框架方法。
- **不是全量测试编译**: 只编译了本套件 + 它引用的共享夹具 (5 个测试文件), 仓库另有 256 个测试文件未参与, 它们可能各自有独立问题。
- 依赖版本来自缓存与上一次解析结果的重建 (含执行历史交叉核对), 不是本次 Gradle 实时解析; 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- **工作树是活树**: 验证期间有其它流并发改文件, 本报告的结论只对应最终一次全量构建所读到的快照 (HEAD `391efd8` + 393 条未提交改动); 之后任何改动都可能改变结果。
- main 编译用了 Compose 编译器插件 (生产含 Compose UI 源), 但本套件运行时不加载任何 Compose 代码。

## 结论

- `TcpConnectionLifecycleTest`: **PASS (5/5)**, 4 次运行 (1 次全量 + 3 次稳定复跑) 全绿。
- 本轮**未发现真实 bug**: 当前源码下, identity remove、陈旧清理的幂等与"恰好一次"资源释放 (假 IP 计数 + 分类许可)、`reset()` 唤醒闸门且不发关闭包, 全部符合套件断言, 无断言失败、无异常、无跳过。
