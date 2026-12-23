# 纯 JVM 套件验证 · 流 64 (TunnelManagerExitTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-64`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`) 和 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.2 / 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (运行期) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存中最高版本; mockito-kotlin 的 reified `mock()` 需要) |
| DI 注解 | `javax.inject:javax.inject` | 1 |
| DNS | `dnsjava:dnsjava` | 3.6.5 |
| SSH (运行期) | `com.github.mwiede:jsch` / `org.bouncycastle:bcprov-jdk18on` | 2.28.7 / 1.85.2 |
| Compose 编译器插件 | `kotlin-compose-compiler-plugin-embeddable` (仅主代码编译) | 2.4.20 |
| Android 类型 | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | SDK 37.0 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程): `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`、`kotlin-stdlib 2.4.20`。

**主代码是本次现编译的, 不是 15:33 的旧 `classes.jar`。** 仓库里现成的 `app/build/intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar` 时间戳为 15:33, 早于当前 `TunnelManager.kt` (16:02)、`VpnController.kt` (15:53)、`VpnStatsPublisher.kt` (16:03); 用 `javap` 核对确认它**缺少**本套件要用的 `TunnelManager.failedExitsSnapshot()` 与 `VpnController.Companion.markRunningForTest()`, 直接链接必然编译失败。因此主代码改为: 把 `app/src/main/java` 下全部 **291 个 `.kt`** + `BuildConfig.java` 一次编译 (`-no-stdlib -no-reflect -jvm-target 17 -Xplugin=<compose 插件>`, classpath = android.jar + `R.jar` + 缓存依赖), 2026-12-23 **16:18:52** 完成, 退出码 **0**, 产出 **1631** 个 class 文件 (仅 2 条 Java 类型推断 warning)。KSP 生成的 Java/Kotlin 源码**未**参与编译; 编译与运行都证明本套件不需要它们 (运行期 classpath 里根本没有旧 `classes.jar`)。

测试编译: 6 个测试源码文件 (`TunnelManagerExitTest.kt`、`TcpStateMachineFixture.kt` (含 `VpnControllerFixture`)、`Wait.kt`、`TestScopeWait.kt`、`ViewModelTestSupport.kt`、`FakeTunSink.kt`), `-Xfriend-paths=<现编译的主代码输出>` (`internal` 成员: `VpnController.reclaimDisabledExit` / `markRunningForTest` / `emitDataPlaneSnapshot`、`AppLogHub.resetForTest` / `APP_LOG_THROTTLE_MS`、`Socks5TunnelPluginFactory.clientFor` 等), classpath = 主代码输出 + android.jar + R.jar + 全部缓存依赖。退出码 **0**, 无 error、无 warning, 产出 154 个 class 文件 (2026-12-23 **16:21:17**)。

**唯一 stub**: `android/util/Log.java` (javac 编译, 运行期置于 `android.jar` 之前) —— 无操作 `d/e/w/i/v/wtf/isLoggable=false`, 等价 Gradle 的 `isReturnDefaultValues=true`; 本套件不断言 logcat 输出。

运行方式: `java -cp <stub:test-out:main-out:R.jar:全部依赖:android.jar> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManagerExitTest cn.srv0.sshinjector.domain.vpn.tunnel.Socks5TunnelPluginFactoryHostKeyTrustTest`, cwd = 仓库外临时目录。

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManagerExitTest` (**38** 用例) | `TunnelManager.kt` + `VpnExitCoordinator.kt` 的 `reclaimDisabledExit` + `VpnStatsPublisher.kt` 的多出口诊断段, 经 `VpnControllerFixture` 装配真实 `VpnController` / `DnsInterceptor` / `AppLogHub` / `AppMetrics` 与手写假插件 | kotlinx-coroutines (core + test) + Mockito + JUnit + 本流现编译的主代码 |
| `cn.srv0.sshinjector.domain.vpn.tunnel.Socks5TunnelPluginFactoryHostKeyTrustTest` (**3** 用例) | `Socks5TunnelPluginFactory.clientFor` / `JschSshClient.hostKeyTrust` / `HostKeyTrustCoordinator` | 同上 + jsch |

`TunnelManagerExitTest.kt` 文件内共 **41** 个 `@Test` (38 + 3), 无 `@Ignore`、无 `Assume.`; 任务里"expect 41"指的就是这个文件总数, 其中 3 个属于同文件的兄弟类。覆盖语义: 同 id 幂等启动、Starting 可观测、启动中重复调用明确失败、`stopAll` 回收建池中的出口、断开后完成的启动自我回收 (per-entry 身份复查而非全局代际)、计数累加、`exitsState` 不可变快照确实发射、`publishExitsNow` 刷新连接数、`stopExit`/`stopAll` 的失败 WARNING 与取消原样上抛、静态 throttleKey 的窗口语义与字典序断开顺序、`reclaimDisabledExit` 恰好一次回收/兄弟出口不受影响/等待窗口内重新启用即取消/不存在 id 为 no-op/未运行时零协程, 以及 **L6 失败出口诊断** (`snapshot diagnostics lists a failed exit with its reason beside active exits in id order`、`stopping a failed exit removes it from the snapshot diagnostics`、`snapshot diagnostics bounds the number of failed exits`、`snapshot diagnostics truncates an overlong failure reason`、`failedExitsSnapshot is id sorted, plugin free and cleared by stop`)。全部等待有界 (5s), 由闸门/轮询驱动, 不 sleep 赌时序。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TunnelManagerExitTest` | OK (exit 0, 无 warning) | 38 | 0 | 0 | 0 | PASS |
| `Socks5TunnelPluginFactoryHostKeyTrustTest` | OK (同一次编译) | 3 | 0 | 0 | 0 | PASS |
| 合计 | 1/1 文件 OK | 41 | 0 | 0 | 0 | **PASS** — `OK (41 tests)` |

`@Test` 注解清点 (41) 与 JUnit 实际执行数 (41 个点, `OK (41 tests)`) 逐一相符; 分class 单跑也分别是 `OK (38 tests)` 与 `OK (3 tests)`。为排除并发用例偶发, 整套连跑 **4 次**: 3.592s / 2.022s / 1.755s / 1.828s, 全部 `OK (41 tests)`, 无 flake。

## Failures

无。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **没有 Gradle**: 没有 JUnit XML / `testLogging` 形态, 也没有覆盖率、变异测试, 不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余套件。
- **classpath 是"缓存里每个 artifact 取最高版本"的拼装**, 不是 Gradle 实际的依赖解析结果 (例: coroutines-core 1.10.2 配 coroutines-test 1.10.1, `kotlin-reflect` 2.3.20 配 stdlib 2.4.20)。本套件 4 次全绿, 但严格版本组合未核对。
- **只证明 JVM 行为**: JDK 17.0.20.1 + Mockito inline mock maker, 不是 Android 运行时 (无 ART / Robolectric); `android.util.Log` 是手写 no-op stub, `android.content.Context` 只作 Mockito mock。
- **工作树在并发改动中**: 本报告锁定的是 16:18:52 的主代码编译快照。之后 `TcpHandshake.kt` / `DnsInterceptor.kt` 又被其它流改动 (二者都不在本套件的聚焦路径上, 但严格说快照之后的改动未被本次运行覆盖)。关键源码在快照时刻的时间戳: `TunnelManager.kt` 16:02:37、`VpnController.kt` 15:53:45、`VpnStatsPublisher.kt` 16:03:27、`VpnExitCoordinator.kt` 2026-12-22 23:08:30、`AppLogHub.kt` 11:38:27、`TunnelManagerExitTest.kt` 16:03:11、`TcpStateMachineFixture.kt` 14:21:31。
- KSP 生成的 Hilt/Room 源码未编译 (本套件不需要); 主代码编译仅有 2 条与本套件无关的 `Java type mismatch` warning。

## 结论

- `TunnelManagerExitTest` + 同文件 `Socks5TunnelPluginFactoryHostKeyTrustTest`: **PASS** (41/41, 4 次运行稳定)。
- 本轮**未发现真实 bug**: 当前 `TunnelManager.kt` (含失败出口轻量记录 `failedExitsSnapshot`)、`VpnExitCoordinator.kt` (回收路径) 与 `VpnStatsPublisher.kt` (失败出口诊断段) 的行为与套件锁定的全部不变量一致, 无断言失败、无异常。
