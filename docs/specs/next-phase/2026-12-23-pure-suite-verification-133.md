# 纯 JVM 套件验证 · 流 L136 (`ConnectivityProberTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l136-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`, 工作树里有其它并发流的未提交改动 (本流涉及的文件除 `DomainModels.kt` 外全部是 `M` 状态), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../domain/vpn/ConnectivityProberTest.kt` | `6d2d5778cec0e80e` |
| `app/src/test/.../testing/FakeTunnelChannel.kt` | `f96ad2d34352f753` |
| `app/src/test/.../testing/Wait.kt` (含 `awaitUntil`) | `1e813c05406ad9a5` |
| `app/src/main/.../domain/vpn/ConnectivityProber.kt` | `57a8e3ff6f693443` |
| `app/src/main/.../domain/vpn/Socks5ProxyServer.kt` | `f407d3f6e0e1dba4` |
| `app/src/main/.../domain/vpn/DnsInterceptor.kt` | `ff9e91b1a18bfb7a` |
| `app/src/main/.../domain/vpn/SshIoDispatcher.kt` | `b015e130cf3746d3` |
| `app/src/main/.../domain/model/DomainModels.kt` (含 `HealthStep`) | `f21a2f0d47e5e26a` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (仅运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存里唯一版本) |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (缓存里最高版本; 项目 pin 1.10.1) | 1.10.2 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | Gradle 缓存 289 个 module jar + transforms 缓存里 98 个 AAR 提取的 `classes.jar` (+ `android.jar`, 共 387 项) | 每构件一个版本 (最高) |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`; 缺 coroutines 时编译器报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`ConnectivityProber.Endpoint`/`parseEndpoint` 是 `internal`)。

**手写 stub (全部放在仓库外, 仅 3 个源文件 / 4 个 class, 都是生成代码或 Android 框架的替身, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java, 编译进 `stub-classes` 并放在运行期 classpath 最前): `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量并让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。`Socks5ProxyServer`/`DnsInterceptor`/`TcpStateMachine` 等生产源的 `Log.*` 调用都落在它上面。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按当前非 UI 生产源实际引用的 24 个 `R.string.*` 名字 (与 `HealthStep`/`ConnectStage` 的 `labelRes` 对应) 生成常量。本套件不读任何 `R` 字段, 只为让同批生产源编译通过。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID`。

除此之外没有 stub 任何 Android/Hilt 类; `VpnController` 的日志入口 (`appLog`/`appLogThrottled`) 是真实生产实现 (转发到进程级 `AppLogHub`), 不需要替身。

步骤 (三段构建 + 多次运行):

1. **stub 编译** → `stub-classes/` (javac 1 个 class + kotlinc 3 个 class)。
2. **生产源编译** → `out/` (**978 个 class**, 退出码 0)。范围 = 202 个 `.kt`: `app/src/main/java` 全部源码中除 `ui/**` (85 个) 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部源码。本套件的闭包 (`ConnectivityProber`、`Socks5ProxyServer`/`Socks5Connection`/`Socks5Handshake`/`Socks5Relay`/`Socks5TargetConnector`、`DnsInterceptor` 及 `Dns*` 拆分文件、`SshIoDispatcher`、`VpnController`、`TunnelPlugin`/`TunnelManager`、`AppLogHub`、`Resource*` 等) 全在其中。
3. **测试源编译** → `test-out/` (**12 个 class**, 退出码 0, 0 warning): `testing/FakeTunnelChannel.kt`、`testing/Wait.kt` 与 `ConnectivityProberTest.kt`。
4. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.ConnectivityProberTest`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:依赖 (含 android.jar)> -d out @main-sources.txt   # 202 files -> 978 classes
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:依赖> -d test-out @test-sources.txt            # 3 files -> 12 classes
java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:依赖> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.ConnectivityProberTest
```

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.ConnectivityProberTest` | **18** | `ConnectivityProber.kt`: SOCKS5 握手 (greet/auth/CONNECT)、阶段归因 (`phaseToStep`)、`httpExchange` 状态行判定 (含 0 字节 EOF → TUNNEL)、`parseEndpoint` (scheme/端口/路径/TLS)、TLS 握手分支、`fetchExitIp` 正文解析 (JSON `ip` / 纯文本 / Content-Length / EOF / 非 IP); 真实 `Socks5ProxyServer` 作为本地代理, 真实 `DnsInterceptor` + `SshIoDispatcher` | `testing/FakeTunnelChannel` (共享 `TunnelChannel` 替身), `testing/Wait.kt` (`awaitUntil`), Mockito(kotlin) mock `SshChannelFactory`, 协程 (`runBlocking`), JUnit4; `android.jar` 只为类型解析 |

用例数按 `@Test` 注解清点 (18), 与 JUnit 实际执行数 (18) 逐一相符; 文件没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

网络面只有 loopback: 真实监听 `127.0.0.1:0` 的 `Socks5ProxyServer` 与原始 `ServerSocket`, 不访问外网; `FakeTunnelChannel` 提供回程字节。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ConnectivityProberTest` | OK (exit 0, 0 warning) | 18 | 0 | 0 | 0 | PASS — `OK (18 tests)` |

- 共跑 **4 次**, 全绿: 2.474s / 1.568s / 1.592s / 1.598s (无抖动, 无 flaky)。
- 生产源编译只有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与这两个套件无关, 不按 error 处理。
- 每次运行 JVM 都打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 只重编译被变异的那个文件, 其余 class 复用 `out/`):

| 变异 | 结果 |
|---|---|
| `ConnectivityProber.httpExchange` 的 0 字节 EOF 分支: `HealthStep.TUNNEL` → `HealthStep.REMOTE` | `Tests run: 18, Failures: 1` — `zero byte eof at http phase attributed to TUNNEL not REMOTE` 红 |

变异被精确捕获, 说明该套件对"0 字节关闭归 TUNNEL 不归 REMOTE"这条核心归因不变量确有判定力, 不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物), 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块编译**: 只编译了参与本套件的闭包, 即非 UI 生产源 202 个文件; `ui/**` 与 5 个依赖 UI 的装配文件未编译。闭包内的文件全部是当前工作树源码。
- **工作树是脏的**: HEAD `391efd8`, 其它并发流仍在改 `domain/vpn/**`、`testing/**` 等文件 (本次涉及的文件见上文哈希表)。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的 (复用同一工作区上一个验证流已拼好并逐条核验存在的清单, 本次 387 项逐条确认文件存在), 不是 Gradle 依赖图解析; coroutines 缓存是 1.10.2 而项目 pin 1.10.1, `kotlin-reflect` 是 2.3.20。其它构件若有版本偏差这里不会发现。
- `R`/`BuildConfig` 是生成替身, 不是 AGP 产物; 本套件不读它们, 不影响结论。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行; 无 Robolectric、无 instrumentation、无 Hilt。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表一处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总; 也不代表全仓其余用例。

## 结论

- `ConnectivityProberTest`: **PASS (18/18)**, 4 次运行全绿; 一条关键变异被捕获。
- 本轮**未发现真实 bug**: 当前源码下, 探测面的 "代理握手失败 → PROXY / CONNECT 无应答超时 → TUNNEL / CONNECT rep!=0 → REMOTE / 0 字节 EOF → TUNNEL / 垃圾状态行 → REMOTE / https 必先 TLS 握手 / 出口 IP 解析容错" 全部符合套件断言, 无断言失败、无异常、无跳过。
