# 纯 JVM 套件验证 · 流 L127 (`TcpPacketBuilderTest` / `TargetEofClassificationTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l127-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`, 工作树里有其它并发流的未提交改动 (本流涉及的测试/夹具也在其中), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../domain/vpn/TcpPacketBuilderTest.kt` | `fe967c29a81e201a` |
| `app/src/test/.../domain/vpn/TargetEofClassificationTest.kt` | `be27ad02237f5934` |
| `app/src/main/.../domain/vpn/TcpPacketBuilder.kt` | `b19e23097ae8c427` |
| `app/src/main/.../domain/vpn/Socks5Connection.kt` (含 `classifyTargetEof`) | `3ee5d0af933b8d7e` |
| `app/src/main/.../domain/vpn/TcpStateMachine.kt` | `281313139b8f76ef` |
| `app/src/test/.../testing/TcpStateMachineFixture.kt` | `52b1214239c12401` |
| `app/src/test/.../testing/FakeTunSink.kt` | `74f7d4c4fbf9c80f` |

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

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`TcpStateMachine` 的组包扩展、`TcpConnection`、`classifyTargetEof` 等都是 `internal`)。

**手写 stub (全部放在仓库外, 仅 3 个, 都是生成代码/Android 框架的替身, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java, 编译进 `stub-classes` 并放在运行期 classpath 最前): `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量并让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。`TcpPacketBuilder.kt` 的 `IS_DEBUG = Log.isLoggable(...)` 与失败分支的 `Log.e` 都落在它上面。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按当前非 UI 生产源实际引用的 24 个 `R.string.*` 名字生成常量。本套件不读任何 `R` 字段, 只为让同批生产源编译通过。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID`。

除此之外没有 stub 任何 Android/Hilt 类; `VpnController` 的日志入口 (`appLog`/`appLogThrottled`) 是真实生产实现 (转发到进程级 `AppLogHub`), 不需要替身。

步骤 (三段构建 + 多次运行):

1. **stub 编译** → `stub-classes/` (javac 1 个 class + kotlinc 3 个 class)。
2. **生产源编译** → `out/` (**979 个 class**, 退出码 0)。范围 = 202 个 `.kt`: `app/src/main/java` 全部源码中除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部源码。两个套件的闭包 (`TcpStateMachine` 及 `Tcp*` 拆分文件、`Socks5*`、`TunnelPlugin`/`TunnelManager`、`DnsInterceptor`、`Resource*`、`VpnController`、`Icmpv6Responder` 等) 全在其中。
3. **测试源编译** → `test-out/` (**11 个 class**, 退出码 0, 0 warning): `testing/TcpStateMachineFixture.kt`、`testing/FakeTunSink.kt` 与两个测试类。
4. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore <测试类>`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:依赖 (含 android.jar)> -d out @main-sources.txt   # 202 files
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:依赖> -d test-out @test-sources.txt           # 4 files
java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:依赖> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpPacketBuilderTest \
  cn.srv0.sshinjector.domain.vpn.TargetEofClassificationTest
```

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpPacketBuilderTest` | **12** | `TcpPacketBuilder.kt`: `seqIsOlder` (RFC 1982)、`parseSynWindowScale`、`browserAckNumber`、`buildSynAckPacket`/`buildSynAckWithSeq`、`buildAckPacket`、`buildClosePacket`、`buildTcpResponsePacket`、`writeSynAck`; `TcpStateMachine` 的序号字段推进 (`serverSeq`/`synAckSeq`)、`TcpConnection` 快照字段; `ChecksumCalculator` 交叉校验 | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + 真实 `SshIoDispatcher` + `FakeTunSink`/`DomainStatsStore`, `TunnelManager` 为 Mockito mock)、`testing/FakeTunSink`、Mockito(kotlin)、协程、JUnit4; `android.jar` 只为类型解析 |
| `cn.srv0.sshinjector.domain.vpn.TargetEofClassificationTest` | **4** | `Socks5Connection.kt` 的 `classifyTargetEof` (state × transportAlive × remoteEof 真值表与判定顺序) + `SocksState`、`tunnel/TargetEof` | `Socks5Connection` (构造需 `java.nio.channels.SocketChannel` mock、`SshIoDispatcher`、`onClosed` 回调)、mockito-kotlin `mock<SocketChannel>()`、JUnit4 |

用例数按 `@Test` 注解清点 (12 + 4 = 16), 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

`TcpPacketBuilderTest` 全为同步纯调用 (不碰 TUN、不起线程、不 sleep); `TargetEofClassificationTest` 只构造一个 `Socks5Connection` 并逐例切换 `state`, `@After` 里 `conn.close()`。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpPacketBuilderTest` | OK (exit 0, 0 warning) | 12 | 0 | 0 | 0 | PASS — `OK (12 tests)`, 1.206s |
| `TargetEofClassificationTest` | OK (exit 0, 0 warning) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, 1.119s |
| **合并一次运行** (`JUnitCore` 同时装载两类) | OK | **16** | 0 | 0 | 0 | `OK (16 tests)`, 1.483s |

- 合并运行另复跑 **2 次**, 均 `OK (16 tests)` (共 3 次, 无抖动)。
- 生产源编译只有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与这两个套件无关, 不按 error 处理。
- 每次运行 JVM 都打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 只重编译被变异的那个文件, 其余 class 复用 `out/`):

| 变异 | 结果 |
|---|---|
| `classifyTargetEof` 交换前两行: 先判 `!transportAlive` 再判 `remoteEof && state != Relaying` | `Tests run: 4, Failures: 2` — 真值表与"远端 EOF 但本栈已关闭"两条均红 |
| `browserAckNumber` 去掉 `clientFinSeen` 的那 1 个序号 | `Tests run: 12, Failures: 2` — `browserAckNumber counts ISN payload and FIN ...` 与 `pure ACK and close packets share the browser ack ...` 均红 |

两条变异都被抓住, 说明这两个套件对"归因顺序"与"FIN 占序号"这两条核心不变量确有判定力, 不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物), 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块编译**: 只编译了这两个套件的闭包, 即非 UI 生产源 202 个文件; `ui/**` 与 5 个依赖 UI 的装配文件未编译。闭包内的文件全部是当前工作树源码。
- **工作树是脏的**: HEAD `391efd8`, 其它并发流仍在改 `domain/vpn/**`、`testing/**` 等文件 (本次涉及的文件见上文哈希表)。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的 (复用同一工作区上一个验证流已拼好并逐条核验存在的清单), 不是 Gradle 依赖图解析; coroutines 缓存是 1.10.2 而项目 pin 1.10.1, `kotlin-reflect` 是 2.3.20。其它构件若有版本偏差这里不会发现。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 两个套件都不断言日志内容, 不影响结论。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行; 无 Robolectric、无 instrumentation、无 Hilt。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表两处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总; 也不代表全仓其余用例。

## 结论

- `TcpPacketBuilderTest`: **PASS (12/12)**。
- `TargetEofClassificationTest`: **PASS (4/4)**。
- 合并运行: **PASS (16/16)**, 3 次全绿; 两条关键变异均被捕获。
- 本轮**未发现真实 bug**: 当前源码下, 组包面的 "u32 回绕比较 / 畸形 SYN 选项有界退出 / WS clamp / browser ack 覆盖 FIN / SYN-ACK 重传复用 ISN / 写失败不发布 synAckWritten / 回程组包推进 serverSeq 取模" 与归因面的 "state 先于 transportAlive、Relaying + 活会话 + 真 EOF 才是 REMOTE_CLEAN、非 EOF 永不为 REMOTE_CLEAN" 全部符合套件断言, 无断言失败、无异常、无跳过。
