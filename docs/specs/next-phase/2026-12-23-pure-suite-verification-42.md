# 纯 JVM 套件验证 · 流 44 (TunnelManagerExitTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-44`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (仅运行期) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存中最高版本; mockito-kotlin 的 reified `mock()` 需要, 缺失即 `KotlinReflectionNotSupportedError`) |
| DI 注解 | `javax.inject:javax.inject` | 1 |
| DNS | `dnsjava:dnsjava` | 3.6.5 |
| SSH (仅运行期) | `com.github.mwiede:jsch` / `org.bouncycastle:bcprov-jdk18on` | 2.28.7 / 1.85.2 (`JSchException` 出现在被测类签名里) |
| Android 类型 | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | SDK 37.0 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程): `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、
`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`、`kotlin-stdlib 2.4.20`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -Xfriend-paths=<主代码 classes.jar> -classpath <上述运行时依赖 + android.jar> -d <out>`。
`-Xfriend-paths` 是 Gradle 单测编译本来就会带的: 套件访问了 `internal` 成员 (`VpnController.reclaimDisabledExit` /
`markRunningForTest`、`AppLogHub.resetForTest` / `APP_LOG_THROTTLE_MS`、`JschSshClient.hostKeyTrust`、
`Socks5TunnelPluginFactory.clientFor`), 不加则编译报 20 条 "it is internal"。

**源码与 classpath 组成**:

| 来源 | 说明 |
|---|---|
| `app/src/test/java/cn/srv0/sshinjector/domain/vpn/tunnel/TunnelManagerExitTest.kt` | **现编译**: 一个文件含两个测试类 (`TunnelManagerExitTest` + `Socks5TunnelPluginFactoryHostKeyTrustTest`) |
| `app/build/intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar` | 主代码 (真实源码的上一轮完整编译产物, 今日 14:21; 含 `TunnelManager` / `VpnController` / `VpnExitCoordinator` 等) |
| `app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar` | AGP 生成的 `R` |
| `app/build/intermediates/built_in_kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes` | 测试辅助类 (`VpnControllerFixture`、`awaitUntil` / `awaitChannelValue` / `awaitDeferred` 等) |
| `android/util/Log.java` (javac 编译, 运行期置于 `android.jar` 之前) | **唯一 stub**: 无操作 `d/e/w/i/v/wtf` 与 `isLoggable=false` (等价 Gradle 的 `isReturnDefaultValues=true`), 文档化在案 |

编译退出码 **0**, 无警告 (日志 0 字节), 产出 103 个 class 文件。

运行方式: `java -cp <stub:out:测试辅助类:主代码:R:上述运行期 jar:android.jar> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManagerExitTest cn.srv0.sshinjector.domain.vpn.tunnel.Socks5TunnelPluginFactoryHostKeyTrustTest`, cwd = 仓库外临时目录。

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManagerExitTest` (28 用例) | `TunnelManager.kt` + `VpnExitCoordinator.kt` 的 `reclaimDisabledExit`, 经 `VpnControllerFixture` 装配真实 `VpnController` / `DnsInterceptor` / `AppLogHub` / `AppMetrics` 与手写假插件 | kotlinx-coroutines (core + test) + Mockito + JUnit + 主代码 classes.jar |
| `cn.srv0.sshinjector.domain.vpn.tunnel.Socks5TunnelPluginFactoryHostKeyTrustTest` (3 用例) | `Socks5TunnelPluginFactory.clientFor` / `JschSshClient.hostKeyTrust` / `HostKeyTrustCoordinator` | 同上 + jsch |

覆盖语义 (与文件 KDoc 一致): 同 id 幂等启动、Starting 可观测、启动中重复调用明确失败、`stopAll` 回收建池中的出口、
断开后完成的启动自我回收 (per-entry 身份复查而非全局代际)、计数累加 (`conn/fail/degrade/lastError`)、
`exitsState` 不可变快照确实发射、`publishExitsNow` 刷新连接数、`stopExit`/`stopAll` 的失败 WARNING 与取消原样上抛、
静态 throttleKey 的窗口语义与字典序断开顺序、`reclaimDisabledExit` 恰好一次回收 / 兄弟出口不受影响 / 等待窗口内重新启用即取消 /
不存在的 id 为 no-op / 未运行时零协程、以及附加出口复用进程级主机密钥协调器。
全部等待有界 (5s) 且由闸门/轮询驱动, 无 sleep 赌时序; 无 `@Ignore`、无 `Assume.`。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TunnelManagerExitTest` | OK (exit 0, 无警告) | 28 | 0 | 0 | 0 | PASS |
| `Socks5TunnelPluginFactoryHostKeyTrustTest` | OK (同上一次编译) | 3 | 0 | 0 | 0 | PASS |
| 合计 | 1/1 文件 OK | 31 | 0 | 0 | 0 | **PASS** — `OK (31 tests)`, 2.197s |

用例数按 `@Test` 注解清点 (31) 与 JUnit 实际执行数 (输出 31 个点, `OK (31 tests)`) 逐一相符。
为排除并发用例的偶发性, 整套连跑 **4 次** (2.197s / 3.228s / 1.643s / 2.298s) 全部 `OK (31 tests)`, 无 flake。

## Failures

无 (最终运行)。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

首次尝试时运行期 classpath 少了两组 jar, 出现 6 个**环境性**失败 (不是断言失败, 也不是产品缺陷):
2 个 `KotlinReflectionNotSupportedError` (缺 `kotlin-reflect`)、1 个随之而来的 Mockito
`UnfinishedVerificationException` (上一用例在建 stub 时抛错留下的线程状态)、3 个
`NoClassDefFoundError: com/jcraft/jsch/JSchException` (缺 jsch)。补齐缓存里已有的
`kotlin-reflect 2.3.20`、`jsch 2.28.7`、`bcprov-jdk18on 1.85.2` 后全部消失。

## Limitations

- **主代码用的是仓库内既有的 Gradle 编译产物, 不是本流现编译**: 该套件经 `VpnController` 传递依赖几乎整个模块, 在不用 Gradle 的前提下列表无法完整重编。
  classes.jar 是今日 14:21 的完整编译; 核对过 `TunnelManager.kt` / `VpnExitCoordinator.kt` / `VpnController.kt` / `AppLogHub.kt` 均比它旧。
  但工作树此后仍有并发改动 (如 `DnsInterceptor.kt` 更新), 本报告只代表该 14:21 快照 + 现编译的测试源码。
- **`android.util.Log` 是手写 no-op stub**: 仅影响日志输出, 本套件不断言日志内容以外的 Android 行为; `android.content.Context` 只作 Mockito mock, 未调用其方法。
- **只证明 JVM 行为**: JDK 17.0.20.1 + Mockito inline mock maker (动态 attach agent), 不是 Android 运行时 (无 ART / Robolectric)。
- **`kotlin-reflect` 是 2.3.20** (缓存中最高, stdlib 为 2.4.20): 仅被 mockito-kotlin 的 reified `mock()` 使用; Gradle 下的实际解析版本未核对。
- **未运行 Gradle `testDebugUnitTest`**: 没有 JUnit XML / `testLogging` 形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余用例。
- 未编译/运行本文件之外的其它套件 (不在本流范围)。

## 结论

- `TunnelManagerExitTest` + `Socks5TunnelPluginFactoryHostKeyTrustTest`: **PASS** (31/31, 4 次运行稳定)。
- 本轮**未发现真实 bug**: 当前 `TunnelManager.kt` / `VpnExitCoordinator.kt` / `Socks5TunnelPluginFactory` 的行为与套件锁定的全部不变量一致, 无断言失败、无异常。
