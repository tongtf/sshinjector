# 纯 JVM 套件验证 · 流 154 (Socks5CloseRobustnessTest)

> 2026-12-23 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-154`。
> 源码快照取自工作树 (repo: `/Users/tongtengfei/workspace/sshinjector`), SHA-256 (前 8 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../domain/vpn/Socks5CloseRobustnessTest.kt` | `7163bf4a` |
| `app/src/test/.../testing/FakeTunnelChannel.kt` | `f96ad2d3` |
| `app/src/test/.../testing/Wait.kt` | `1e813c05` |
| `app/src/main/.../domain/vpn/Socks5Connection.kt` | `3ee5d0af` |
| `app/src/main/.../domain/vpn/Socks5ProxyServer.kt` | `f407d3f6` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock 框架 | `org.mockito:mockito-core` + `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mock 运行期 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| 注入注解 | `javax.inject:javax.inject` | 1 |
| DNS 报文 | `dnsjava:dnsjava` (包名 `org.xbill.DNS`) | 3.6.5 |
| 注解 | `androidx.annotation:annotation-jvm` | 1.9.1 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 编译器进程自身依赖 | `kotlin-script-runtime` / `kotlin-daemon-embeddable` (2.4.20), `trove4j` 1.0.20200330, `annotations` 23.0.0, coroutines 1.10.1 | — |

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs:stub-classes> -d classes <32 个主源 + 2 个 Kotlin 替身>`; 测试编译追加 `-Xfriend-paths=classes` (等价 Gradle 同模块 test 对 `internal` 的可见性)。

**手写替身 (全部在仓库外, 只替代生成代码/Android 框架/无法纯 JVM 编译的传递依赖, 不替代被测逻辑)**:

1. `android.util.Log` (Java): `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量, `v/d/i/w/e/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP `unitTests.isReturnDefaultValues = true`。
2. `cn.srv0.sshinjector.R` (Java): AGP 生成的资源类。只含 `DomainModels.kt` 引用的 13 个 `R.string` id (health_step_* 8 + connect_stage_* 5), 数值任意。
3. `cn.srv0.sshinjector.domain.usecase.VpnController` (Kotlin): 只保留数据面用到的日志出口 `appLog` / `appLogThrottled` (签名与默认参数同生产 companion, **逐字委托真实 `AppLogHub`**, 所以用例断言的"同静态键只记一条"节流语义仍是生产实现) 与 `isFakeIp` (委托真实 `VpnNetwork.isFakeIp`)。真实 `VpnController` 会拖进 Hilt/Room/UI 整图, 无法纯 JVM 编译。
4. `cn.srv0.sshinjector.data.local.DomainListManager` (Kotlin): `DnsInterceptor` 只把它当可空成员并调用 `matches(String)`; 替身恒返回 false。真实类依赖 `android.content.Context` / `SettingsDataStore` / Hilt 限定符。本套件不涉及域名匹配。

除此之外没有替身任何逻辑: `Socks5Connection`、`Socks5ProxyServer`、`SshIoDispatcher`、`ConnectionBudget`、`BackpressureGate`、`AppLogHub`、`AppMetrics` 及 DNS/SOCKS 同包闭包都是工作区原文件逐字未改。

## Suite

| 测试类 (SHA-256 前 8 位) | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.Socks5CloseRobustnessTest` (`7163bf4a`, **8 用例**) | `Socks5Connection.close()` (`3ee5d0af`)、`Socks5ProxyServer.handleConnectionClosed()` (`f407d3f6`) | Mockito 5 inline mock maker (final `SocketChannel.close()` 可 stub)、真实 `Selector`/`ServerSocketChannel`/loopback TCP、`SshIoDispatcher`、`ConnectionBudget`、`AppLogHub`、JUnit |

用例清点 = 8 个 `@Test`, 无 `@Ignore`/`Assume.`; 覆盖 close() 的失败聚合/取消重抛/EOF 回调异常/正常幂等, 以及 onClosed 执行体的摘除失败聚合/顺序/取消重抛/真实连接归还预算。

## Results

| 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|
| OK — 主源 104 个 class / 测试 10 个 class, 0 error, 0 warning | 8 | 0 | 0 | 0 | **PASS** — `OK (8 tests)`, 0.527s |

- 连跑 3 次均为 `OK (8 tests)` (退出码 0), 无抖动; 含真实 loopback TCP 的接线用例 (`handleAccept → handleConnectionClosed → budget.release`) 也稳定。
- 运行命令: `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-classes:classes:libs> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.Socks5CloseRobustnessTest`。
- Mockito 5 的 inline mock maker 在运行期经 byte-buddy agent 动态挂载; JDK 打印的 `Sharing is only supported for boot loader classes` 是 CDS 提示, 与结果无关。

## Failures

无。0 失败、0 错误、0 跳过, 不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译/类型解析 stub; 运行期唯一被替身的 Android 类是 `android.util.Log`, 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块编译**: 只编译了套件闭包内的 32 个主源 + 3 个测试源 + 2 个 Kotlin 替身 + 2 个 Java 替身; 无 Hilt/KSP/Room 代码生成, 不代表其它套件。
- **4 个文档化替身** (见 Toolchain): `Log`、`R`、`VpnController` 日志出口、`DomainListManager`。其中 `VpnController` 的节流行为来自真实 `AppLogHub`, 但 `DnsInterceptor` 等传递类自身的逻辑未被本套件验证。
- **快照不是稳定工作树**: 仓库可能被其它流并发修改; 本报告只对开头列出的文件哈希负责。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。

## 结论

- `Socks5CloseRobustnessTest`: **PASS** (8/8), 编译 0 error 0 warning, 连跑 3 次全绿。
- **未发现真实 bug**: 无断言失败、无异常、无跳过。`Socks5Connection.close()` 的失败隔离/取消重抛/幂等语义与 `Socks5ProxyServer.handleConnectionClosed()` 的预算恰好归还一次 (含重复调用不重复 release) 均被用例证实。
