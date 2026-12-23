# 纯 JVM 套件验证 · 流 L89 (`Socks5EofFlushTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-97`
> (编译输出 `out/`、`test-out/`、stub、`build.sh` 与 `main-compile.log` / `test-compile.log` / `run.log` 都在那里)。
> 被编译的是**工作区当前状态**的源码与测试, 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`、`~/.gradle/caches/9.5.0/transforms/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1 (2026-08-18) |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (缓存中最高版本; 项目 pin 1.10.1) | 1.10.2 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock 框架 | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` | 5.4.0 / 5.12.0 |
| Mock 运行时 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| SSH | `com.github.mwiede:jsch` | 2.28.7 |
| 注解 | `com.google.dagger:dagger` / `hilt-core` / `javax.inject:javax.inject` | 2.60.1 / 2.60.1 / 1 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | Gradle 缓存 module jar + transforms 缓存里 AAR 提取的 `classes.jar`, 加 `android.jar` 共 **387 项** | 每构件一个版本 (最高) |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`、以及 `kotlin-stdlib 2.4.20`。

编译参数与 `app/build.gradle.kts` 对齐: `-no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn`; 测试编译额外加 `-Xfriend-paths=<out>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性。

**不需要额外 opt-in**: `SshIoDispatcher` 只在 KDoc 里提到 `handleCoroutineException`, 代码不调用它; `-opt-in=kotlin.RequiresOptIn` 与 app 构建配置一致即可。

**手写 stub (全部放在仓库外, 仅 3 个, 都是生成代码/Android 框架的替身, 不替代任何被测生产逻辑)**:

| Stub | 原因 |
|---|---|
| `android.util.Log` (Java, 编译进 `stub-classes`, 运行期 classpath 最前) | `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量、`d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP `unitTests.isReturnDefaultValues = true` |
| `cn.srv0.sshinjector.R` | AGP 资源编译产物, 无 Gradle 时不存在; 按非 UI 主源码引用到的名字生成常量 |
| `cn.srv0.sshinjector.BuildConfig` | 只给 `DEBUG = false` 与 `APPLICATION_ID` |

除此之外没有 stub 任何 Android/Hilt 类: `dagger` / `hilt-core` / `javax.inject` 用缓存里的真实 jar; **`VpnController` 不是 stub**, 用的是从当前源码编译出的真实生产类 (日志 sink、节流、companion 全部真实)。

步骤 (两段编译 + 一次运行):

1. **生产源编译** → `out/` (**977 个 class**, 退出码 0)。范围 = 202 个 `.kt`: `app/src/main/java` 下除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部当前工作树源码。本套件的被测闭包 (`Socks5ProxyServer` / `Socks5Connection` / `Socks5Handshake` / `Socks5Relay` / `Socks5TargetConnector`、`DnsInterceptor`、`SshIoDispatcher`、`BackpressureGate`、`TunnelChannel`、`ConnectionBudget`、`ResourceLimits`、`VpnController` 等) 全在其中。
2. **测试源编译** → `test-out/` (**11 个 class**, 退出码 0, **0 warning**): `testing/Wait.kt`、`testing/FakeTunnelChannel.kt`、`domain/vpn/Socks5EofFlushTest.kt`。
3. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:387 deps> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.Socks5EofFlushTest`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:387 deps> -d out @main-sources.txt
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:387 deps> -d test-out \
  testing/Wait.kt testing/FakeTunnelChannel.kt domain/vpn/Socks5EofFlushTest.kt
java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:387 deps> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.Socks5EofFlushTest
```

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.Socks5EofFlushTest` (1 用例) | `Socks5Relay.relayFromTarget` 的远端 clean EOF 收尾 + `Socks5Connection.closeWhenReturnFlushed` / `handleWrite` 对 `pendingWrites` 的排空纪律, 经真实 `Socks5ProxyServer` 事件环端到端驱动 | `testing/FakeTunnelChannel` (内存双向流, 有界回程读), `testing/Wait.kt` (`awaitUntil`), Mockito(-Kotlin) mock 的 `SshChannelFactory`, 真实 `DnsInterceptor()` / `SshIoDispatcher()`, kotlinx-coroutines, `java.nio.channels.SocketChannel`, JUnit4 |

覆盖点: 回程灌入 4MB 且客户端**先不读** (有界等到回程已全部从隧道读入, 此刻 `pendingWrites` 必有积压), 远端随即 clean EOF; 断言客户端最终收到**完整 4MB** (首/中/尾各抽 256B 比对), 而不是内核缓冲里的半截。旧实现在 EOF 处直接 `close()` 会 cancel selectionKey 丢掉队列尾部, 该用例是它的确定性回归。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `Socks5EofFlushTest` | OK (主源 exit 0, 测试源 exit 0, 测试源 0 warning) | 1 | 0 | 0 | 0 | PASS — `OK (1 test)`, exit 0 |

- 连续 4 次运行全绿: `Time: 1.685` / `1.69` / `1.483` / `1.241` 秒, 每次都是 `OK (1 test)`。
- 用例数按 `@Test` 注解清点 = **1**, 与 JUnit 实际执行数 (1) 一致; 文件里没有 `@Ignore`、没有 `Assume.`。
- 主源编译只有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与本套件无关, 不按 error 处理; 测试源编译 0 warning。
- 运行期唯一 stderr 输出是 Mockito inline mock maker 在 JDK 17 上自附加 agent 的 `OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes…`, 不影响结果。

## Failures

无。1 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: macOS JDK 17.0.20.1, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期唯一被替身的 Android 类是 `android.util.Log`, 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: `ui/**` 与 5 个依赖 UI 的装配文件未编译 (它们不在本套件闭包内); 闭包内的 202 个生产文件全部是当前工作树源码。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的, 不是 Gradle 依赖图解析: 缓存里用 coroutines **1.10.2** 而项目 pin **1.10.1** (套件只用到基础 API); 其它构件若有版本偏差这里不会发现。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实模块配置, 只影响可见性检查。
- `R` / `BuildConfig` / `android.util.Log` 是生成代码/框架替身; `android.util.Log` 为 no-op, 日志路径不产生真实输出 (本套件不断言日志内容)。
- 只有 **1 个**用例, 且它依赖真实内核 socket 缓冲与事件环时序: 4 次全绿是经验证据而不是证明 (用例自身的注释也说明旧实现的丢尾量随内核缓冲浮动 0.5~2.9MB, 新实现必须完整 4MB)。
- Mockito inline mock maker 在 JDK 17 上自附加 agent; 无 Robolectric、无 instrumentation、无 Hilt。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总; 不代表全仓其余用例。
- 运行期间工作树可能含其它并发流的未提交改动; 结论描述的是编译那一刻的树。

## 结论

- `Socks5EofFlushTest`: **PASS (1/1)**, 4 次运行全绿。
- 本轮**未发现真实 bug**: 远端 clean EOF 前回程队列被完整排空并写给客户端, 当前源码的 `closeWhenReturnFlushed` / `handleWrite` 路径符合套件断言, 无断言失败、无异常、无跳过。
