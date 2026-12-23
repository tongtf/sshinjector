# 纯 JVM 套件验证 · 流 L139 (`SshVpnServiceLockTest` / `LastServerBootstrapTest` / `VpnReconnectSchedulerTest` / `VpnHealthProbeRunnerTest` / `MapConnectFailureToStepTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l139-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本: HEAD `391efd8`, 工作树里有其它并发流的未提交改动 (401 条 `git status` 条目), 也有未跟踪的新文件。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/test/.../vpn/SshVpnServiceLockTest.kt` | `5ede1b6348a6d424` | 干净 |
| `app/src/test/.../vpn/LastServerBootstrapTest.kt` | `e0d651d7044d1988` | 未跟踪 (新文件) |
| `app/src/test/.../vpn/VpnReconnectSchedulerTest.kt` | `995b8dc2538198c0` | 已修改 (未提交) |
| `app/src/test/.../vpn/VpnHealthProbeRunnerTest.kt` | `455d2dc156e2dba5` | 未跟踪 (新文件) |
| `app/src/test/.../vpn/MapConnectFailureToStepTest.kt` | `93e0c2e234531d10` | 未跟踪 (新文件) |
| `app/src/main/.../vpn/SessionLock.kt` (`acquireLockBounded` / `shouldCleanupFailureSession`) | `d64fe5552dbc5409` | 干净 |
| `app/src/main/.../vpn/LastServerResolution.kt` (`LastServerResolution` / `resolveLastServerId`) | `6ae8c4ce8339afc4` | 未跟踪 (新文件) |
| `app/src/main/.../vpn/VpnReconnectScheduler.kt` | `f4f7fa8491a8b979` | 干净 |
| `app/src/main/.../vpn/VpnHealthProbeRunner.kt` (两个套件共用) | `fcb9b5d5f597c66a` | 已修改 (未提交) |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存里最高版本) |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 (项目 pin; 缓存里另有 1.10.2, 刻意不用, 保持 core 与 test 同版) |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | Gradle 缓存 289 个 module jar + transforms 缓存里 104 个 AAR 提取的 `classes.jar` (+ `android.jar`) | 共 **394** 项 (逐条核对存在) |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1` (缺 coroutines 时编译器无法启动)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译额外加 `-Xfriend-paths=out`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`acquireLockBounded` / `shouldCleanupFailureSession` / `resolveLastServerId` / `LastServerResolution` / `VpnReconnectScheduler` / `VpnHealthProbeRunner` / `fetchExitIpGuarded` / `describeFailureChain` 都是 `internal`)。

**手写 stub (全部在仓库外, 只替代生成代码/Android 框架, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java): `android.jar` 里方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量, 让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。运行期 `VpnReconnectScheduler` (重连触发/退避补跑的 `Log.d`/`Log.w`) 与 `VpnHealthProbeRunner` (出口 IP 成功落库的 `Log.d`) 落在它上面。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按当前非 UI 生产源实际引用的 **24 个 `R.string.*`** 名字生成常量。没有任何套件读 `R` 字段, 它只为让同批生产源 (含 `HealthStep`/`ConnectStage` 枚举构造器) 编译通过。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID` (`StrictModeReporter` 读 `BuildConfig.DEBUG`)。

除此之外没有 stub 任何 Android/Hilt 类; `VpnController` 的日志入口 (`appLog`/`appLogThrottled`) 是真实生产实现 (转发到进程级 `AppLogHub`), 不需要替身。`Context` / `SettingsDataStore` / `JschSshClient` / `VpnController` / `TunnelManager` / `CoroutineScope` 在测试里是 Mockito mock, 用到的是真实类定义。

步骤 (三段构建 + 多次运行):

1. **stub 编译** → `stub-classes/` (javac, 4 个 class: `Log`、`R`、`R$string`、`BuildConfig`)。
2. **生产源编译** → `out/` (**978 个 class**, 退出码 0)。范围 = 202 个 `.kt`: `app/src/main/java` 全部源码中除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部源码。五个套件的闭包 (`SessionLock`、`LastServerResolution`、`VpnReconnectScheduler`、`VpnHealthProbeRunner`、`VpnController`、`SettingsDataStore`、`JschSshClient`、`TunnelManager`、`ConnectivityProber`、`HealthTracker`、`DomainModels`、`AppLogHub` 等) 全在其中。
3. **测试源编译** → `test-out/` (**42 个 class**, 退出码 0, 0 warning): 只编译上表五个测试文件 (无测试夹具依赖)。
4. **运行**: `java -ea -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore <测试类…>`, 每个套件单独跑 3 次, 另合并跑 1 次。

命令 (essence):

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
$JAVA -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:依赖 (含 android.jar)> -d out @main-sources.txt        # 202 files
$JAVA -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:依赖> -d test-out @test-sources.txt                # 5 files
$JAVA -ea -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.vpn.SshVpnServiceLockTest cn.srv0.sshinjector.vpn.LastServerBootstrapTest \
  cn.srv0.sshinjector.vpn.VpnReconnectSchedulerTest cn.srv0.sshinjector.vpn.VpnHealthProbeRunnerTest \
  cn.srv0.sshinjector.vpn.MapConnectFailureToStepTest
```

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.vpn.SshVpnServiceLockTest` | **6** | `SessionLock.kt`: `acquireLockBounded` (空闲必得、超时不持有/不泄漏、成对 acquire/unlock 恰好归零、0 窗口不阻塞) 与 `shouldCleanupFailureSession` 的布尔判定 | 真实 `kotlinx.coroutines.sync.Mutex`、`runBlocking`/`withTimeout`、守护线程 + 有界 `CountDownLatch`、JUnit4 |
| `cn.srv0.sshinjector.vpn.LastServerBootstrapTest` | **10** | `LastServerResolution.kt`: `resolveLastServerId` (null→NoOp 不写盘、0/负数→Clear、存在→Keep、悬空→Clear、只判存在性) | 纯 Kotlin 数据类、JUnit4 |
| `cn.srv0.sshinjector.vpn.VpnReconnectSchedulerTest` | **9** | `VpnReconnectScheduler.kt`: 去抖只提前不推后、fire 时复查闸门、重连 CAS、排队切换恰好交回一次、用户断开丢弃排队、池失败补跑去重/执行前复查/可取消 | `kotlinx-coroutines-test` 的 `runTest` 虚拟时间 + `backgroundScope`、`ServerConfig`、JUnit4、`android.util.Log` (stub) |
| `cn.srv0.sshinjector.vpn.VpnHealthProbeRunnerTest` | **5** | `VpnHealthProbeRunner.kt`: `fetchExitIpGuarded` 的单飞、每会话 2 轮配额、会话代际丢弃、成功后短路、结果只发布一次 | Mockito(kotlin) mock 的 `Context`/`SettingsDataStore`/`JschSshClient`/`VpnController`/`TunnelManager`、`runTest` + `CompletableDeferred` 闩锁 (无 sleep)、JUnit4 |
| `cn.srv0.sshinjector.vpn.MapConnectFailureToStepTest` | **8** | `VpnHealthProbeRunner.kt`: `mapConnectFailureToStep` (String/Throwable 两个重载, 优先级 AUTH > TUNNEL > TUN > PROXY > DNS > SSH) 与 `describeFailureChain` (顺序、跳空/相邻重复、防环、深度上限 8) | Mockito(kotlin) mock 依赖、`HealthStep` 枚举、JUnit4 |

用例数按 `@Test` 注解清点 (6 + 10 + 9 + 5 + 8 = 38), 与 JUnit 实际执行数逐一相符; 五个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

全部等待有界: `SshVpnServiceLockTest` 用守护线程 + `CountDownLatch.await(10s)` 与 `runBlocking` 超时; 两个 `runTest` 套件用虚拟时间和 `timeout = 30.seconds`, 并发用 `CompletableDeferred` 排序而不是 sleep。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `SshVpnServiceLockTest` | OK (exit 0) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` ×3 |
| `LastServerBootstrapTest` | OK (exit 0) | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)` ×3 |
| `VpnReconnectSchedulerTest` | OK (exit 0) | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)` ×3 |
| `VpnHealthProbeRunnerTest` | OK (exit 0) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)` ×3 |
| `MapConnectFailureToStepTest` | OK (exit 0) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)` ×3 |
| **合并一次运行** (`JUnitCore` 同时装载五类) | OK | **38** | 0 | 0 | 0 | `OK (38 tests)`, 1.004s |

- 每个套件单独运行 **3 次**, 15 次全部 `OK` (无抖动); 合并运行 1 次 `OK (38 tests)`。
- 生产源编译有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与这五个套件无关, 不按 error 处理; 测试源编译 0 warning。
- 运行时 JVM 打印一条无害提示 `OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 变异文件单独编译后放在 classpath 最前):

| 变异 | 结果 |
|---|---|
| `SessionLock.kt` 的 `shouldCleanupFailureSession` 去掉 `!isReconnecting` | `Tests run: 6, Failures: 1` — `failure observer skips when reconnect pending or reconnecting` 红 |
| `LastServerResolution.kt` 的 `storedId <= 0L` 分支改为 `NoOp` (不清脏值) | `Tests run: 10, Failures: 2` — `zero id is cleared without connecting` / `negative id is cleared without connecting` 红 |
| `VpnReconnectScheduler.kt` 删除 "只提前不推后" 的 deadline 判定 (`if (current > 0 && current <= deadline) return`) | `Tests run: 9, Failures: 1` — `later reconnect request never pushes an existing deadline out` 红 |
| `VpnHealthProbeRunner.kt` 的 `fetchExitIpGuarded` 删除 fetch 之后的会话代际复查 | `Tests run: 5, Failures: 1` — `an in-flight fetch from a previous session is discarded` 红 |
| `VpnHealthProbeRunner.kt` 的 `mapConnectFailureToStep` 把 `tunnel` 分支归成 `TUN` | `Tests run: 8, Failures: 2` — `the mapping only produces the documented steps` / `attribution table maps every representative failure message` 红 |

五条变异全部被对应套件抓住 (5/5), 每个套件至少一条: 这五个套件不是恒绿, 分别锁着"超时不得泄漏锁 / 脏值必须清除 / 去抖不得推后 / 旧会话结果不得写入新会话 / tunnel 必须先于 tun 归因"。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译/类型解析 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物), 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块编译**: 只编译了非 UI 生产源 202 个文件; `ui/**` 与 5 个依赖 UI 的装配文件未编译; `app/src/test` 里其余 900+ 用例未编译、未运行。
- **工作树是脏的**: HEAD `391efd8`, 其它并发流仍在改 `domain/vpn/**`、`domain/usecase/**`、`data/remote/ssh/**` 等文件 (本流涉及的测试与生产文件也在其中, 见上文哈希表)。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的, 不是 Gradle 依赖图解析; 协程刻意取 1.10.1 (与项目 pin 和 `coroutines-test` 一致), `kotlin-reflect` 是 2.3.20。其它构件若有版本偏差这里不会发现。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 没有任何套件断言 `android.util.Log` 的内容 (`VpnHealthProbeRunnerTest` 断言的是被 mock 的 `VpnController.addLog`, 不是 logcat)。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行 (因此能看到上面那条 Sharing 提示); 无 Robolectric、无 instrumentation、无 Hilt。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表五处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- `SshVpnServiceLockTest` 与 `VpnHealthProbeRunnerTest` 涉及真实线程/并发, 在极慢的机器上理论上可能因超时抖动; 本次各自 3 次连跑全绿。

## 结论

- `SshVpnServiceLockTest`: **PASS (6/6)**。
- `LastServerBootstrapTest`: **PASS (10/10)**。
- `VpnReconnectSchedulerTest`: **PASS (9/9)**。
- `VpnHealthProbeRunnerTest`: **PASS (5/5)**。
- `MapConnectFailureToStepTest`: **PASS (8/8)**。
- 合并运行: **PASS (38/38)**; 每个套件单独 3 次全绿; 5 条关键变异全部被捕获。
- 本轮**未发现真实 bug**: 当前源码下, 锁获取的"返回 false 时一定未持有"、lastServerId 的"只按存在性判定"、重连调度的"去抖只提前/切换恰好交回一次/池失败补跑去重与复查"、出口 IP 的"单飞/配额/代际/短路"、失败归因的"优先级与异常链拼接"全部符合套件断言, 无断言失败、无异常、无跳过。
