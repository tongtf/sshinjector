# 纯 JVM 套件验证 · 流 L132 (`TcpSocksHandshakeTest` / `FakeTunnelFixturesSelfTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l132-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本: HEAD `391efd8`, 但工作树里有其它并发流的未提交改动 (本流涉及的文件见下表 `git status` 一列), 也有未跟踪的新文件。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/test/.../domain/vpn/TcpSocksHandshakeTest.kt` | `6d6fd802ae112baf` | 已修改 (未提交) |
| `app/src/test/.../domain/vpn/FakeTunnelFixturesSelfTest.kt` | `b9525fba73e145eb` | 未跟踪 (新文件) |
| `app/src/test/.../domain/vpn/FakeTunnelFixtures.kt` (`FakeSocksServer`/`FakeSocksPlugin`) | `fdaa16a0f9b1acb1` | 已修改 (未提交) |
| `app/src/main/.../domain/vpn/TcpSocksHandshake.kt` (`buildSocks5ConnectRequest`) | `5ed16440bb26ade8` | 干净 |
| `app/src/test/.../testing/TcpStateMachineFixture.kt` | `52b1214239c12401` | 已修改 (未提交) |
| `app/src/test/.../testing/FakeTunSink.kt` | `74f7d4c4fbf9c80f` | 已修改 (未提交) |
| `app/src/test/.../testing/Wait.kt` (`awaitUntil`) | `1e813c05406ad9a5` | 已修改 (未提交) |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存里唯一版本) |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.2 (缓存里最高; 项目 pin 1.10.1) |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | Gradle 缓存 289 个 module jar + transforms 缓存里 98 个 AAR 提取的 `classes.jar` (+ `android.jar`) | 共 **387** 项 (逐条核对存在) |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2` (缺 coroutines 时编译器报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译额外加 `-Xfriend-paths=<out>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`TcpStateMachine.TAG`、`TcpConnection`、`FakeSocksServer`/`FakeSocksPlugin` 都是 `internal`)。

**手写 stub (全部在仓库外, 只替代生成代码/Android 框架, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java): `android.jar` 里方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量, 让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。`TcpSocksHandshake.kt` 顶层 `Log.isLoggable(...)` 与失败分支的 `Log.e` 落在它上面。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按当前非 UI 生产源实际引用的 24 个 `R.string.*` 名字生成常量。两个套件都不读 `R` 字段, 只为让同批生产源编译通过。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID`。

除此之外没有 stub 任何 Android/Hilt 类; `VpnController` 的日志入口 (`appLog`/`appLogThrottled`) 是真实生产实现 (转发到进程级 `AppLogHub`), 不需要替身。

步骤 (三段构建 + 多次运行):

1. **stub 编译** → `stub-classes/` (javac 1 个 class + kotlinc 3 个 class)。
2. **生产源编译** → `out/` (**978 个 class**, 退出码 0)。范围 = 202 个 `.kt`: `app/src/main/java` 全部源码中除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部源码。两个套件的闭包 (`TcpStateMachine` 及 `Tcp*` 拆分文件、`Socks5*`、`TunnelPlugin`/`TunnelManager`、`DnsInterceptor`、`Resource*`、`VpnController`、`AppLogHub` 等) 全在其中。
3. **测试源编译** → `test-out/` (**16 个 class**, 退出码 0, 0 warning): `testing/TcpStateMachineFixture.kt`、`testing/FakeTunSink.kt`、`testing/Wait.kt`、`domain/vpn/FakeTunnelFixtures.kt` 与两个测试类。
4. **运行**: `java -ea -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore <测试类…>`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:依赖 (含 android.jar)> -d out @main-sources.txt        # 202 files
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:依赖> -d test-out @test-sources.txt                 # 6 files
java -ea -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.TcpSocksHandshakeTest \
  cn.srv0.sshinjector.domain.vpn.FakeTunnelFixturesSelfTest
```

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpSocksHandshakeTest` | **10** | `TcpSocksHandshake.kt` 的 `buildSocks5ConnectRequest` (RFC 1928 CONNECT: 三种 ATYP、端口大端、长度字节、缓冲区边界、域名优先于地址族、非 ASCII 域名的 US-ASCII 编码) | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + 真实 `SshIoDispatcher` + `DomainStatsStore`/`PacketStats`/`FakeTunSink`, `TunnelManager` 为 Mockito mock)、Mockito(kotlin)、协程、`java.net.InetAddress`、JUnit4; `android.jar` 只为类型解析 |
| `cn.srv0.sshinjector.domain.vpn.FakeTunnelFixturesSelfTest` | **10** | `FakeTunnelFixtures.kt`: `FakeSocketsServer` 的 `awaitConnect` (成功/超时)、`received()` 上行记账、`stallConnectReply`/`releaseConnectReply` 门控 (含幂等)、`beforeConnectReply` 钩子、`bannerThenClose` (banner 后 clean EOF)、默认立即应答; `FakeSocksPlugin` 的默认回调记录、配置异常抛出且不覆盖已有回调 | 真实 loopback `ServerSocket`/`Socket`、`testing/Wait.kt` 的 `awaitUntil`、`domain/vpn/tunnel/TunnelPlugin`/`TunnelConfig`/`TargetEof`、JUnit4 |

用例数按 `@Test` 注解清点 (10 + 10 = 20), 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

全部等待有界: `FakeTunnelFixturesSelfTest` 用 socket `soTimeout` (5s / 500ms 探测窗) + latch/`awaitUntil` deadline, 不 sleep 赌时序; `TcpSocksHandshakeTest` 全是同步纯调用 (只构造夹具, 不碰 TUN、不起数据面线程)。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpSocksHandshakeTest` | OK (exit 0, 0 warning) | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)` ×3 |
| `FakeTunnelFixturesSelfTest` | OK (exit 0, 0 warning) | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)` ×3 |
| **合并一次运行** (`JUnitCore` 同时装载两类) | OK | **20** | 0 | 0 | 0 | `OK (20 tests)`, 2.829s |

- 每个套件单独运行 **3 次**, 6 次全部 `OK` (无抖动); 合并运行 1 次 `OK (20 tests)`。
- 生产源编译有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与这两个套件无关, 不按 error 处理; 测试源编译 0 warning。
- 运行时 JVM 打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 变异文件单独编译后放在 classpath 最前):

| 变异 | 结果 |
|---|---|
| `TcpSocksHandshake.kt` 的 `val atyp = if (ipBytes.size == 4) 0x01 else 0x04` → 恒 `0x01` (忽略真实地址长度) | `Tests run: 10, Failures: 2` — `atyp follows the actual address byte length` 与 `ipv6 request carries all sixteen address bytes with atyp 4` 均红 |
| `FakeTunnelFixtures.kt` 的 `releaseConnectReply()` 改为空实现 | `Tests run: 10, Failures: 1` — `stalled connect reply is withheld until released` 红 |

两条变异都被抓住, 说明这两个套件不是恒绿: 一个锁协议帧的 ATYP 判定, 一个锁 CONNECT 应答门控的真实放行语义。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译/类型解析 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物), 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块编译**: 只编译了两个套件的闭包, 即非 UI 生产源 202 个文件; `ui/**` 与 5 个依赖 UI 的装配文件未编译; `app/src/test` 里其余 900+ 用例未编译、未运行。
- **工作树是脏的**: HEAD `391efd8`, 其它并发流仍在改 `domain/vpn/**`、`testing/**` 等文件 (本流涉及的测试文件与夹具也在其中, 见上文哈希表)。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的, 不是 Gradle 依赖图解析; coroutines 缓存是 1.10.2 而项目 pin 1.10.1, `kotlin-reflect` 是 2.3.20。其它构件若有版本偏差这里不会发现。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 两个套件都不断言日志内容, 不影响结论。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行; 无 Robolectric、无 instrumentation、无 Hilt。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表两处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- `FakeTunnelFixturesSelfTest` 依赖真实 loopback socket 与 500ms 探测窗, 在极慢的机器上可能因超时抖动; 本次 3 次连跑全绿。

## 结论

- `TcpSocksHandshakeTest`: **PASS (10/10)**。
- `FakeTunnelFixturesSelfTest`: **PASS (10/10)**。
- 合并运行: **PASS (20/20)**; 每个套件单独 3 次全绿; 两条关键变异均被捕获。
- 本轮**未发现真实 bug**: 当前源码下, CONNECT 请求组包的 "ATYP 跟真实地址长度 / 端口大端 / 域名分支不读 dstIp / 长度字节等于编码字节数 / 空与 255 边界" 与夹具的 "CONNECT 闩锁 / 上行记账不含握手字节 / stall-release 门控与幂等 / 应答前钩子 / banner 后 clean EOF / 默认立即应答 / 插件回调记录与失败不改写" 全部符合套件断言, 无断言失败、无异常、无跳过。
