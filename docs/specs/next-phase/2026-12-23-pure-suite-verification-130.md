# 纯 JVM 套件验证 · 流 L133 (`AppIdentityTest` / `PhysicalNetworkSelectorTest` / `PacketWriterTest` / `TcpExitSelectionTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l133-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`, 工作树里有其它并发流的未提交改动 (`git status --porcelain` 395 条), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。上一验证流 (L127) 编译之后 `TcpHandshake.kt` / `TcpStateMachine.kt` 又有改动, 所以本流全部重编译, 不复用任何旧产物。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../domain/vpn/AppIdentityTest.kt` | `70368f7d7f33e750` |
| `app/src/test/.../domain/vpn/PhysicalNetworkSelectorTest.kt` | `b7d1dbce97082489` |
| `app/src/test/.../domain/vpn/PacketWriterTest.kt` | `b6b4063b2accfa0c` |
| `app/src/test/.../domain/vpn/TcpExitSelectionTest.kt` | `0750fcf171e39fdd` |
| `app/src/test/.../domain/vpn/FakeTunnelFixtures.kt` (`FakeSocksServer`/`FakeSocksPlugin`) | `fdaa16a0f9b1acb1` |
| `app/src/test/.../testing/TcpStateMachineFixture.kt` | `52b1214239c12401` |
| `app/src/test/.../testing/FakeTunSink.kt` | `74f7d4c4fbf9c80f` |
| `app/src/test/.../testing/Wait.kt` (`awaitUntil`) | `1e813c05406ad9a5` |
| `app/src/main/.../domain/vpn/AppIdentity.kt` | `62361e3acfeb3040` |
| `app/src/main/.../domain/vpn/PhysicalNetworkSelector.kt` | `d6c514a4d7b92397` |
| `app/src/main/.../domain/vpn/PacketWriter.kt` | `51aaf88eff825453` |
| `app/src/main/.../domain/vpn/ChecksumCalculator.kt` | `47f5e32d3c7cb54f` |
| `app/src/main/.../domain/vpn/TcpDiagnostics.kt` (`selectExit`/`retryOnPrimaryIfAllowed`) | `35488f0914d4c5d7` |
| `app/src/main/.../domain/vpn/TcpHandshake.kt` | `af77e239b092a8cf` |
| `app/src/main/.../domain/vpn/TcpStateMachine.kt` | `e5455e3f08a9fc3c` |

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

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`PhysicalNetworkSelector`、`PhysicalNetworkSnapshot`、`TcpStateMachine` 的 `selectExit`、夹具里的 `TunnelManager.ActiveExit` 读取等都是 `internal`)。

**手写 stub (全部放在仓库外, 仅 3 个, 都是生成代码/Android 框架的替身, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java, 编译进 `stub-classes` 并放在运行期 classpath 最前): `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量并让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。`isLoggable` 返回 false, 与 release 构建一致。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按当前非 UI 生产源实际引用的 24 个 `R.string.*` 名字生成常量。四个套件都不读任何 `R` 字段, 只为让同批生产源编译通过。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID`。

除此之外没有 stub 任何 Android/Hilt 类; `VpnController` 的日志入口 (`appLog`/`appLogThrottled`) 是真实生产实现 (转发到进程级 `AppLogHub`), 不需要替身。

步骤 (三段构建 + 多次运行):

1. **stub 编译** → `stub-classes/` (javac 1 个 class + kotlinc 3 个 class)。
2. **生产源编译** → `out/` (**978 个 class**, 退出码 0)。范围 = 202 个 `.kt`: `app/src/main/java` 全部源码中除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部源码。四个套件的闭包 (`TcpStateMachine` 及 `Tcp*` 拆分文件、`TunnelManager`、`RoutingTable`、`PacketWriter`/`ChecksumCalculator`、`AppIdentity`、`PhysicalNetworkSelector`、`VpnController`、`DnsInterceptor` 等) 全在其中。
3. **测试源编译** → `test-out/` (**18 个 class**, 退出码 0, 0 warning): 四个测试类 + `FakeTunnelFixtures.kt` + `testing/{TcpStateMachineFixture,FakeTunSink,Wait}.kt`。
4. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:deps> org.junit.runner.JUnitCore <测试类>`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:deps> -d out @main-sources.txt                   # 202 files
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:deps> -d test-out @test-sources.txt          # 8 files
java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:deps> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.AppIdentityTest \
  cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSelectorTest \
  cn.srv0.sshinjector.domain.vpn.PacketWriterTest \
  cn.srv0.sshinjector.domain.vpn.TcpExitSelectionTest
```

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.AppIdentityTest` | **5** | `AppIdentity.kt`: `packageOf` (命中缓存 / 不写负缓存 / 负 uid 直接返回) / `clear` / `diagnostics` | 仅生产 `out/` + JUnit4; 无 Android 运行时依赖 (注入的是 lambda) |
| `cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSelectorTest` | **9** | `PhysicalNetworkSelector.kt`: `orderUpstreamNetworks` (VPN 排除 / active 优先 / VALIDATED 排序 / 稳定序) / `selectPhysicalNetworkId` (传输类型与 INTERNET 门槛 / 非正 id) / `orderUpstreamDnsServers` (环回与链路本地过滤 / 去重 / v4 先于 v6) | 仅生产 `out/` + JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.PacketWriterTest` | **5** | `PacketWriter.kt`: `writeIpHeader` (IPv4 版本/IHL/长度/协议/TTL/id 单调计数/DF, IPv6 版本/payload length/hop limit) / `writeTcpHeader` / `writeIpv4HeaderChecksum` / `writeTcpChecksum`; 与 `ChecksumCalculator` 交叉校验 (IPv4 头和 == 0xFFFF, TCP 校验和 == 计算器) | 仅生产 `out/` + JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.TcpExitSelectionTest` | **6** | `TcpDiagnostics.kt` 的 `selectExit` (命中规则→附加出口插件 / 不可用+failover→主出口 / 不可用+no-failover→RST / 软上限→主出口) 与 `retryOnPrimaryIfAllowed` (握手期秒失败重试一次), 经 `TcpHandshake`/`TcpStateMachine` 的真建连路径 | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + 真实 `SshIoDispatcher` + `FakeTunSink`/`DomainStatsStore`, `TunnelManager` 为 Mockito mock), `domain/vpn/FakeTunnelFixtures.kt` (`FakeSocksServer`/`FakeSocksPlugin`), `testing/FakeTunSink`, `testing/Wait.awaitUntil`, Mockito(kotlin), 协程, JUnit4, 真实 loopback socket |

用例数按 `@Test` 注解清点 (5 + 9 + 5 + 6 = 25), 与 JUnit 实际执行数逐一相符; 四个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。三个纯套件全是同步纯调用 (不起线程、不 sleep); `TcpExitSelectionTest` 用有界 `awaitUntil(5_000, …)` 等真实 socket/线程事件, `@After` 里 `fixture.close()`。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `AppIdentityTest` | OK (exit 0, 0 warning) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.008s |
| `PhysicalNetworkSelectorTest` | OK (exit 0, 0 warning) | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 0.016s |
| `PacketWriterTest` | OK (exit 0, 0 warning) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.006s |
| `TcpExitSelectionTest` | OK (exit 0, 0 warning) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)`, 0.707s |
| **合并运行** (`JUnitCore` 同时装载四类) | OK | **25** | 0 | 0 | 0 | `OK (25 tests)` — 另复跑 2 次, 均全绿 (0.689s / 0.619s) |

- 每个套件都独立运行 1 次, 合并运行再 2 次: 四个套件各跑 3 次, 全部 `OK`, 无抖动。
- 生产源编译只有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与这四个套件无关, 不按 error 处理。
- 运行 `TcpExitSelectionTest` 时 JVM 打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 只重编译被变异的那个文件, 其余 class 复用 `out/`):

| 变异 | 结果 |
|---|---|
| `AppIdentity.packageOf` 删掉 `if (uid < 0) return null` | `Tests run: 5, Failures: 1` — `negative uid is never looked up` 红 |
| `PhysicalNetworkSelector.orderUpstreamDnsServers` 改成 `return v6 + v4` | `Tests run: 9, Failures: 1` — `IPv4 is ordered before IPv6 across networks` 红 |
| `PacketWriter.writeIpHeader` 的 IPv4 id 改成常量 `0` | `Tests run: 5, Failures: 1` — `ipv4 identification increments so same millisecond packets differ` 红 |
| `TcpDiagnostics.selectExit` 的 failover-off 分支改成恒 `ExitChoice.Primary` | `Tests run: 6, Failures: 1` — `an unhealthy exit rejects the connection when failover is off` 红 |

四个变异全部被抓住 (每个套件一处), 说明它们对"负缓存 / v4-v6 顺序 / id 单调 / failover 关闭时不得静默换出口"这几条核心不变量确有判定力, 不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物), 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块编译**: 只编译了这四个套件的闭包, 即非 UI 生产源 202 个文件; `ui/**` 与 5 个依赖 UI 的装配文件未编译。闭包内的文件全部是当前工作树源码。
- **工作树是脏的**: HEAD `391efd8`, 395 条未提交改动, 其它并发流仍在改 `domain/vpn/**`、`testing/**` 等文件 (本次涉及的文件见上文哈希表; 上一验证流之后 `TcpHandshake.kt`/`TcpStateMachine.kt` 已有新改动)。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的 (复用同一工作区上一个验证流已拼好并逐条核验存在的清单), 不是 Gradle 依赖图解析; coroutines 缓存是 1.10.2 而项目 pin 1.10.1, `kotlin-reflect` 是 2.3.20。其它构件若有版本偏差这里不会发现。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 四个套件都不断言日志内容, 不影响结论。
- `TcpExitSelectionTest` 依赖真实 loopback socket、后台线程和 `awaitUntil` 有界轮询: 3 次全绿只是本次观测, 时序敏感的用例在极端负载的 CI 上仍有固有抖动风险 (所有等待都有 5s 上限, 不会挂死)。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表四处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总; 也不代表全仓其余用例。

## 结论

- `AppIdentityTest`: **PASS (5/5)**。
- `PhysicalNetworkSelectorTest`: **PASS (9/9)**。
- `PacketWriterTest`: **PASS (5/5)**。
- `TcpExitSelectionTest`: **PASS (6/6)**。
- 合并运行: **PASS (25/25)**, 3 次全绿; 每套件一处的变异均被捕获。
- 本轮**未发现真实 bug**: 当前源码下, `AppIdentity` 的"命中缓存、miss 不缓存、负 uid 不查询、clear 后可重解析", `PhysicalNetworkSelector` 的"VPN 网络排除、VALIDATED 优先且保持系统序、v4 先于 v6、环回/链路本地过滤去重", `PacketWriter` 的"IPv4 头字段与校验和、id 单调、IPv6 无校验和、TCP 字段与伪头校验和", 以及多出口选路的"命中→附加出口、不可用+failover→主出口、不可用+no-failover→RST、软上限→主出口、握手期秒失败重试一次"全部符合套件断言, 无断言失败、无异常、无跳过。
