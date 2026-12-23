# 纯 JVM 套件验证 · 流 L39 (`TcpCloseBannerTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-63`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`（+agent）/ `org.objenesis:objenesis`（inline mock maker） | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm`（缓存中每构件取最高版本；项目 pin 1.10.1） | 1.10.2 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | Gradle 缓存 module jar + transforms 缓存里 AAR 提取的 `classes.jar`, 加 `android.jar` 共 **387 项** | 每构件一个版本 (最高) |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`、以及 `kotlin-stdlib 2.4.20`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性。

**不需要额外的 `InternalCoroutinesApi` opt-in**: `SshIoDispatcher` 只在 KDoc 注释里提到 `handleCoroutineException`, 代码里并不调用它; 只用 `-opt-in=kotlin.RequiresOptIn` 即可编译通过 (与 app 的构建配置一致)。若将来真的调用, 编译会失败并要求显式 opt-in, 届时再加 `-opt-in=kotlinx.coroutines.InternalCoroutinesApi`。

**手写 stub (全部放在仓库外, 仅 3 个, 都是生成代码/Android 框架的替身, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java, 编译进 `stub-classes` 并放在运行期 classpath 最前): `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量并让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按被引用名生成常量。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID`。

除此之外没有 stub 任何 Android/Hilt 类。

步骤 (两段编译 + 一次运行):

1. **生产源编译** → `out/` (**973 个 class**, 退出码 0)。范围 = 201 个 `.kt`: `app/src/main/java` 下除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部当前工作树源码。套件的被测闭包 (`TcpStateMachine` + `TcpConnection`/`TcpDownlink`/`TcpUplink`/`TcpHandshake`/`TcpSocksHandshake`/`TcpFakeIpLease`/`TcpPacketBuilder`/`TcpDiagnostics`、`Socks5*`、`TunnelPlugin`/`TunnelManager`、`VpnController` 等) 全在其中。
2. **测试源编译** → `test-out/` (17 个 class, 退出码 0, 0 warning): `testing/Wait.kt`、`testing/TcpStateMachineFixture.kt`、`testing/FakeTunSink.kt`、`domain/vpn/FakeTunnelFixtures.kt` (`FakeSocksServer`/`FakeSocksPlugin`) 与 `TcpCloseBannerTest.kt`。
3. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:依赖:android.jar> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpCloseBannerTest`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:387 deps:android.jar> \
  -d out <201 production .kt files>
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:387 deps:android.jar> \
  -d test-out <5 test/fixture .kt files>
java -ea -XX:+EnableDynamicAgentLoading \
  -cp <stub-classes:test-out:out:387 deps:android.jar> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpCloseBannerTest
```

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpCloseBannerTest` (9 用例) | `TcpStateMachine.closeTcpConnection`/`markEstablished`/`registerTargetEofCallback` 关闭语义、`TcpDownlink` 回程缓存与 SYN-ACK 闸门、`Socks5ProxyServer`/`Socks5Connection`/`Socks5Relay` 回程与 EOF 上报、`TunSink` 两类写语义 | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + 真实 `SshIoDispatcher` + `FakeTunSink`/`DomainStatsStore`, `TunnelManager` 为 Mockito mock)、`FakeSocksServer`/`FakeSocksPlugin` (真实回环 SOCKS5 服务端)、`testing/Wait.kt` 的 `awaitUntil`/`awaitNever`、Mockito(kotlin)、协程、`java.net.ServerSocket`、JUnit4; `android.jar` 只为类型解析 |

覆盖的关闭语义: SOCKS 拒绝 → RST 且条目移除后可同五元组重建 (F6); SYN-ACK 必须先于 banner 写入 TUN (F8); 浏览器 FIN → ACK 覆盖 FIN、不发 RST; 远端 clean EOF → FIN 而非 RST (fallback 与 direct-relay 两种路径各一条); `TargetEof.LOCAL_ABORT` → RST、`SESSION_LOST` → RST 且单独计数; SYN-ACK 非阻塞写失败时 banner 保持排队直到 SYN 重传补发成功 (F3); IP 版本感知的纯谓词 (IPv4 IHL 选项 / IPv6 固定头 / 截断与越界不读越界)。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpCloseBannerTest` | OK (exit 0, 0 warning) | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, exit 0 |

- 生产源编译: exit 0, 973 个 class; 只有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与本套件无关, 不按 error 处理。
- 用例数按源码 `@Test` 注解清点 = **9**, 与 JUnit 实际执行数 (9) 一致; 文件里没有 `@Ignore`、没有 `Assume.`。
- 连续 5 次运行全绿 (并发用例, 是证据不是证明): `Time: 2.132` / `2.323` / `1.929` / `1.932` / `2.159` 秒。
- 每次运行 JVM 都打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

## Failures

无。9 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期唯一被替身的 Android 类是 `android.util.Log`, 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: UI 层 (`ui/**`) 与 5 个依赖 UI 的装配文件未编译 (它们不在本套件闭包内)。闭包内的 201 个生产文件全部是当前工作树源码。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的, 不是 Gradle 依赖图解析: 缓存里用的是 coroutines 1.10.2 而项目 pin 1.10.1 (套件只用到基础 API); 其它构件若有版本偏差这里不会发现。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 本套件不断言日志内容, 不影响结论。
- Mockito inline mock maker 在 JDK 17 上自附加 agent; 无 Robolectric、无 instrumentation、无 Hilt。并发套件的结果是多次运行的经验证据, 不是穷尽证明。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 不代表全仓其余用例。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 运行期间工作树可能含其它并发流的未提交改动; 结论描述的是编译那一刻的树。

## 结论

- `TcpCloseBannerTest`: **PASS (9/9)**, 5 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下关闭语义 (FIN/RST 分类、FIN 的 ACK 覆盖、条目移除与同五元组重建、SYN-ACK 先于 banner、写失败排队) 全部符合套件断言, 无断言失败、无异常、无跳过。
