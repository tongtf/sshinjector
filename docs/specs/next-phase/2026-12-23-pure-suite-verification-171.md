# 纯 JVM 套件验证 · 流 S43 (`TcpSessionScopeTest`)

> 2026-12-23 OCR 复核修复波次, 只读验证流 S43: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-43`
> (`logs/compile-main.log`、`logs/compile-test.log`、`logs/run-1..3.log`、`logs/compile-patched.log`、`logs/run-patched-1..3.log`、`logs/compile-drained.log`、`logs/run-drained-1..3.log`、`logs/compile-probe.log`; 类输出 `out/`、`test-out/`、`test-out-patched/`、`test-out-drained/`、`probe-out/`)。
> 编译/运行的是**执行时刻工作区**的源码, 不是 `HEAD` 的副本: HEAD `24d0287`, 工作树里仍有其它并发流的未提交改动。

被测文件与直接相关源码 (SHA-256, 前 16 位; `git status --porcelain` 口径):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/test/.../domain/vpn/TcpSessionScopeTest.kt` | `0644672ec1b3b73a` | 已修改 (未提交) |
| `app/src/test/.../testing/TcpStateMachineFixture.kt` | `52b1214239c12401` | 干净 |
| `app/src/test/.../domain/vpn/FakeTunnelFixtures.kt` (`FakeSocksServer`/`FakeSocksPlugin`) | `fdaa16a0f9b1acb1` | 干净 |
| `app/src/test/.../testing/Wait.kt` (`awaitCount`/`awaitLatch`) | `1e813c05406ad9a5` | 干净 |
| `app/src/test/.../testing/FakeTunSink.kt` | `74f7d4c4fbf9c80f` | 干净 |
| `app/src/main/.../domain/vpn/TcpHandshake.kt` (`TcpSessionScope`、`forwardSynToTunnel`、`forwardThroughLocalSocks`) | `2c3a20496e3025d3` | 已修改 (未提交) |
| `app/src/main/.../domain/vpn/TcpStateMachine.kt` (`reset`、`markEstablished`、`closeTcpConnection`) | `e5455e3f08a9fc3c` | 干净 |
| `app/src/main/.../domain/vpn/TcpSynState.kt` (`markSynSent`) | `277c4cd2e177af3d` | 干净 |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存里唯一可用版本) |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (与项目 pin 一致) |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 (只作类型解析) |
| 依赖 classpath | 前序流已装配的 `stream268-verify/classpath.txt` | **380** 项, 逐条核对全部存在 |

编译器**自身**进程的 `java -cp`: `kotlin-compiler-embeddable 2.4.20` + `kotlin-script-runtime 2.4.20` + `kotlin-daemon-embeddable 2.4.20` + `trove4j 1.0.20200330` + `org.jetbrains:annotations 23.0.0` + `kotlinx-coroutines-core-jvm 1.10.1` + `kotlin-stdlib 2.4.20` (缺 coroutines 时编译器报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译额外加 `-Xfriend-paths=out`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`TcpSessionScope`、`TcpConnection`、`TcpStateMachine.TAG`、`FakeSocksServer`/`FakeSocksPlugin`、`session`/`scope` 等都是 `internal`)。

**手写 stub (全部在仓库外, 只替代生成代码/Android 框架, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java): 保留真实常量; `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回默认值 (对齐 AGP 的 `unitTests.isReturnDefaultValues = true`), `isLoggable` 恒 false → 生产 `IS_DEBUG` 为 false。`TcpStateMachine.kt` / `TcpHandshake.kt` 顶层 `Log.isLoggable(...)` 与失败分支的 `Log.*` 落在它上面。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按**本轮编译的 202 个非 UI 源**实际引用的 **24 个 `R.string.*`** 名字生成 int 常量。本套件不读 `R` 字段, 只为让同批生产源编译通过。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` (及 `APPLICATION_ID` 等无害常量)。

除此之外没有 stub 任何 Android/Hilt 类; `VpnController` 的日志入口 (`appLog`/`appLogThrottled`) 是真实生产实现 (转发到进程级 `AppLogHub`), 不需要替身。

步骤 (三段构建 + 运行):

```bash
# 1) 生产源 → out/   (202 个 .kt = app/src/main/java 除 ui/** 与 5 个依赖 UI 的装配文件)
java -Xmx6g -cp <compiler-cp> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:依赖:android.jar> -d out @main-sources.txt
# 2) 测试源 → test-out/  (TcpStateMachineFixture, FakeTunSink, Wait, FakeTunnelFixtures, TcpSessionScopeTest)
java -Xmx6g -cp <compiler-cp> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:依赖:android.jar> -d test-out @test-sources.txt
# 3) 运行
java -ea -cp <stub-classes:test-out:out:依赖:android.jar> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpSessionScopeTest
```

编译结果:

- **生产源** (`out/`): 退出码 **0**, **982 个 class**, 0 error, **2 条既有 warning** (`domain/vpn/PacketProcessor.kt:157/183` 的 `IpPacketParser.ParsedPacket?` vs `ParsedPacket` 平台类型可空性, 与本套件无关)。
- **测试源** (`test-out/`): 退出码 **0**, **40 个 class**, 0 error, **0 warning**。

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpSessionScopeTest` | **10** (`@Test` 注解清点, 与 JUnit 视图一致) | `TcpSessionScope` (`capture`/`launch`/`rotate` 代际闸门)、`TcpStateMachine.reset` (关闭全部连接后 rotate、计数器清零)、`markSynSent` (Closed 终态不被覆写)、`forwardSynToTunnel` (取消不算故障、完成回调收尾)、`forwardThroughLocalSocks`/`forwardThroughBypass` 的通道归属 (交接前 `finally` 关闭、交接后归连接) | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + 真实 `SshIoDispatcher` + `DomainStatsStore`/`PacketStats`/`FakeTunSink`/`AppUidResolver`, `TunnelManager` 为 Mockito mock)、`domain/vpn/FakeTunnelFixtures.kt` (`FakeSocksServer`/`FakeSocksPlugin`, 真实回环 SOCKS5 服务端)、`testing/Wait.kt` 的 `awaitCount`/`awaitLatch`、Mockito(kotlin)、协程、`java.net`/`java.nio`、JUnit4; `android.jar` 只为类型解析 |

无 `@Ignore`、无 `Assume.`、无动态过滤。用例内的等待全部有界 (闩锁 + 5s 超时), 不 sleep 赌时序; 仅 `TcpSessionScopeTest` 自己的两个私有辅助类 (`EofObservingSocksServer`、`HeldDispatcher`) 与 Fixture 一起编译。

## Results

| 运行 | 编译 | 声明用例 | 实际执行 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|---|
| **工作区原文** `TcpSessionScopeTest` | OK (exit 0, 0 warning) | 10 | **0** | 1 (初始化错误) | 0 | 0 | **FAIL** — `InvalidTestClassError`, 3/3 次完全一致 |
| 诊断变体 1: 仅把第 316 行改成 `runBlocking<Unit>` | OK (exit 0, 0 warning) | 10 | 10 | 1 | 0 | 0 | **FAIL** — `expected:<Closed> but was:<SynSent>`, 3/3 次一致 |
| 诊断变体 2: 变体 1 + 在断言前排空 `HeldDispatcher` | OK (exit 0, 0 warning) | 10 | 10 | 0 | 0 | 0 | **PASS** — `OK (10 tests)`, 3/3 次 |

- 原文运行 3 次 (默认方法顺序) 全部是同一个初始化错误; 诊断变体各 3 次, 结果同上表, 无抖动。
- 变体 1/2 是**产物目录里的副本** (类名改为 `TcpSessionScopeTestPatched`/`TcpSessionScopeTestDrained`), 只用于定位, 不代表仓库文件; 仓库文件本身未改动, 其权威结论是上表第一行。
- `InvalidTestClassError` 是 JUnit 4 的类校验 (发生在 `BlockJUnit4ClassRunner` 构造时), 与构建系统无关: Gradle 的 `testDebugUnitTest` 用同一个 JUnit 4.13.2, 会同样拒绝整个类。

## Failures

**首个失败 (工作区原文, 3/3 次)**:

```
org.junit.runners.model.InvalidTestClassError: Invalid test class 'cn.srv0.sshinjector.domain.vpn.TcpSessionScopeTest':
  1. Method a handshake cancelled before it starts is still settled exactly once() should be void
```

**根因 1 (阻断整个类)**: `TcpSessionScopeTest.kt:316` 是表达式体

```kotlin
fun `a handshake cancelled before it starts is still settled exactly once`() =
    runBlocking { … verify(fixture.tunnelManager, never()).getActiveOrFallback() }
```

最后一条表达式 `verify(...).getActiveOrFallback()` 的返回类型是 `TunnelPlugin`, 于是 `runBlocking` 的返回值就是它, 方法签名不是 `void`。`javap` 实证:
`descriptor: ()Lcn/srv0/sshinjector/domain/vpn/tunnel/TunnelPlugin;`。JUnit 4 要求 `@Test` 方法返回 `void`, 一个方法不合法就会让**整个类**在初始化阶段被拒 (10 个用例一个都不执行, JUnit 只报 1 个 failure)。

**根因 2 (修掉根因 1 之后仍失败的断言)**: `TcpSessionScopeTest.kt:338-344`

```
sm.reset() // rotate 取消会话
assertEquals("the completion handler must settle a handshake that never started", Closed, conn.state)
```

失败: `java.lang.AssertionError: the completion handler must settle a handshake that never started expected:<Closed> but was:<SynSent>`。

`forwardSynToTunnel` (`TcpHandshake.kt:228-230`) 用 `job.invokeOnCompletion { … closeTcpConnection(…) }` 兜底, 但 kotlinx-coroutines **不会**在 `cancel()` 时同步完成一个"已派发、尚未启动"的协程: 取消只把它置为 cancelling, 协程要等派发的任务被调度器执行时才以 `JobCancellationException` 完成, 完成回调在那时才运行。独立探针 (`probe/CancelProbe.kt`, 纯 kotlinx-coroutines 1.10.1, 与仓库无关) 实测:

```
A (直接 cancel 子 Job)  cancel 后: isCompleted=false handlerRan=false;  排空后: isCompleted=true handlerRan=true cause=JobCancellationException
B (cancel 父 SupervisorJob) cancel 后: isCompleted=false handlerRan=false;  排空后: isCompleted=true handlerRan=true cause=JobCancellationException
```

`HeldDispatcher` 刻意不执行队列里的任务, 所以断言时回调必然还没跑; 测试 KDoc 里"修复后完成回调在取消线程上幂等收尾"的前提不成立。生产兜底本身是有效的: 变体 2 在断言前排空队列后, 连接变 `Closed`, `recordClose` 恰好一次, `getActiveOrFallback()` 一次都没读, 全套 10 个用例通过。即**不存在已证实的生产数据面 bug**, 问题在测试: ① 非 void 的 `@Test` 方法; ② 对完成回调时机做了同步假设 (应先有界等待 Job 完成/排空再断言)。

另一条相关事实: 该用例的注释提到"全类顺序运行时实测 2/5~4/5 失败"的顺序依赖, 本轮 3 次默认顺序运行没有观察到其它用例偶发失败 (变体 2 全绿)。

## Limitations

- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 (arm64) 上运行。`android.jar` 只是 API 37 的编译/类型解析 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物)。若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块编译**: 生产源只编译非 UI 闭包 (202 个文件); `ui/**` 与 5 个依赖 UI 的装配文件未编译, `app/src/test` 其余用例未编译、未运行。依赖闭包是"够用即止", 不代表整个模块可编译。
- **工作树是脏的、且在并发改动中**: 结论只描述编译那一刻的树 (上表哈希)。其它流仍在改 `domain/vpn/**`、`testing/**`, 源码再变必须重跑。
- **依赖 classpath 是拼装而非解析**: 来自前序流的 380 项清单 (每构件选定版本), 不是 Gradle 依赖图; `kotlin-reflect` 是 2.3.20。若有版本偏差, 本次不会发现。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实模块配置。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 本套件对日志的断言只经 `AppLogHub` (真实实现), 不受影响。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行 (JVM 打印一条无害的 boot loader sharing 提示); 无 Robolectric、无 instrumentation、无 Hilt。
- **并发套件的通过不等于稳定**: 变体 2 的 3/3 全绿只说明本机当前调度下无抖动, 不能证明任意 CI 机器零抖动; 反之, 原文的失败 3/3 一致, 是确定性的 (类校验 + 未排空的派发队列), 不是偶发。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、全量变异测试, 也不覆盖 ktlint/detekt/lint 门禁。

## 结论

- **工作区原文 `TcpSessionScopeTest`: FAIL** —— 编译通过, 但 JUnit 4 在初始化阶段拒绝整个类 (`a handshake cancelled before it starts is still settled exactly once() should be void`), **10 个用例一个都没有执行**, 3/3 次一致。
- 修正签名后: 10 个用例全部执行, **1 个失败** (`expected:<Closed> but was:<SynSent>`, 对 `invokeOnCompletion` 时机的同步假设, 3/3 次一致); 再在断言前排空派发队列则 **10/10 通过** 3/3 次。
- **发现的真实问题都在测试里, 不在生产数据面**: ① 非 void 的 `@Test` 方法 (阻断整类); ② 对"已派发未启动"协程的完成回调做了同步假设。生产的 `invokeOnCompletion` 兜底经排空后验证有效 (连接 Closed、`recordClose` 恰好一次、隧道插件从未被读)。未发现生产代码 bug。
