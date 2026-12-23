# 纯 JVM 套件验证 · 流 L120 (`TcpUplinkFlushTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-118`。
> 被编译的是**工作区当前状态**的源码与测试文件 (HEAD `391efd8`, 工作树有其它并发流的未提交改动), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../domain/vpn/TcpUplinkFlushTest.kt` | `c3ca00c6a3fe4ffa` |
| `app/src/main/.../domain/vpn/TcpUplink.kt` (含 `forwardToSocks` / `flushPendingUpstream` / `UplinkDrain`) | `1032e79ef9a28b48` |
| `app/src/main/.../domain/vpn/TcpStateMachine.kt` | `281313139b8f76ef` |
| `app/src/main/.../domain/vpn/TcpConnection.kt` | `9a25ecbc8305eb59` |
| `app/src/test/.../testing/TcpStateMachineFixture.kt` | `52b1214239c12401` |
| `app/src/test/.../testing/FakeTunSink.kt` | `74f7d4c4fbf9c80f` |
| `app/src/test/.../testing/Wait.kt` | `1e813c05406ad9a5` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (缓存里最高版本; 项目 pin 1.10.1) | 1.10.2 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | Gradle 缓存 289 个 module jar + transforms 缓存里 98 个 AAR 提取的 `classes.jar` (+ `android.jar`, 共 388 项) | 每构件一个版本 (最高) |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`TcpConnection`、`UplinkDrain`、`forwardToSocks`、`flushPendingUpstream` 等都是 `internal`)。

**手写 stub (全部放在仓库外, 仅 3 个, 都是生成代码/Android 框架的替身, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java, 编译进 `stub-classes` 并放在运行期 classpath 最前): `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量并让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。`TcpUplink.kt` 的 `IS_DEBUG = Log.isLoggable(...)` 与各失败分支的 `Log.w/e` 都落在它上面。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按缓存依赖里被引用的名字生成 `R.string`/`R.drawable` 常量。本套件不读任何 `R` 字段, 只为让同批生产源编译通过。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID`。

除此之外没有 stub 任何 Android/Hilt 类; `VpnController` 的日志入口 (`appLog`/`appLogThrottled`) 是真实生产实现 (转发到进程级 `AppLogHub`), 不需要替身。

步骤 (两段编译 + 四次运行):

1. **stub 编译** → `stub-classes/` (javac 1 个 class + kotlinc 4 个 class: `R`/`R$string`/`R$drawable`/`BuildConfig`)。
2. **生产源编译** → `out/` (**979 个 class**, 退出码 0)。范围 = 202 个 `.kt`: `app/src/main/java` 全部源码中除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部源码。套件闭包 (`TcpStateMachine` + `TcpConnection`/`TcpUplink`/`TcpDownlink`/`TcpHandshake`/`TcpSocksHandshake`/`TcpFakeIpLease`/`TcpPacketBuilder`/`TcpDiagnostics`、`Socks5*`、`TunnelPlugin`/`TunnelManager`、`DnsInterceptor`、`ResourceArbiter`/`ResourceLimits`/`ResourceContext`、`VpnController` 等) 全在其中。
3. **测试源编译** → `test-out/` (**13 个 class**, 退出码 0, 0 warning): `testing/Wait.kt`、`testing/TcpStateMachineFixture.kt`、`testing/FakeTunSink.kt` 与 `TcpUplinkFlushTest.kt`。
4. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:依赖:android.jar> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpUplinkFlushTest`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:388 项依赖 (含 android.jar)> -d out @main-sources.txt   # 202 files
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:依赖:android.jar> -d test-out <4 test/fixture .kt files>
java -ea -XX:+EnableDynamicAgentLoading \
  -cp <stub-classes:test-out:out:依赖:android.jar> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpUplinkFlushTest
```

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpUplinkFlushTest` | **5** | `TcpUplink.kt`: `UplinkDrain.drain` (取队首 → 非阻塞写 → 记账 → 失败/写不动结束本轮)、`TcpStateMachine.forwardToSocks` 的队列优先闸门与 seq 复核、`flushPendingUpstream` 的失败关连接; `TcpConnection.pendingUpstream*`/`uplinkFlushing`/`forwardedBytes`/`uplinkWriteLock` | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + 真实 `SshIoDispatcher` + `FakeTunSink`/`DomainStatsStore`, `TunnelManager` 为 Mockito mock)、`testing/FakeTunSink`、Mockito(kotlin)、协程、`java.net.ServerSocket`/`SocketChannel`、JUnit4; `android.jar` 只为类型解析 |

5 个用例 (按 `@Test` 注解清点 = 5, 与 JUnit 实际执行数一致; 无 `@Ignore`、无 `Assume.`):

1. `write that returns0 keeps bytes queued and never advances forwardedBytes` — 写 0 不当排空, 不推进 `forwardedBytes`, 未写部分留在队首; 恢复后一轮排空; 空队列不重复写。
2. `partial write books only the written bytes and resumes from the queue head` — 部分写只按真实写入记账, 剩余 5B 留在队首, 续写不重复。
3. `write failure closes the connection and returns instead of spinning` — 已关闭 `SocketChannel` (任何写都抛 `ClosedChannelException`): 500ms 内必须返回 (旧实现在此无限自旋), 连接置 `Closed`, RST 关闭包恰好发出一次。
4. `new data must not overtake queued upstream data` — 队列里有旧数据时, 新包必须先排空队列; 已被排空 ACK 覆盖的重传段 (`payloadSeq = 1001`) 返回 0 且不重复上行; 真正的新段 (`payloadSeq = 1004`) 才写出。
5. `new data waits while another thread is draining the queue` — 另一条线程真的在 `UplinkDrain.drain` 的 write 里卡住时, `forwardToSocks` 必须返回 0、不推进 `forwardedBytes`、不 ACK、对端收不到字节; 排空结束后新数据才允许直写, 且顺序在旧数据之后。

所有等待都有界: 只有 `latch.await(500ms/5s)` 与带 deadline 的 socket 读 (`SO_TIMEOUT` 300ms / 3s), 没有无界 while/sleep。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpUplinkFlushTest` | OK (exit 0, 0 warning) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, exit 0 |

- 生产源编译: exit 0, 979 个 class; 只有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与本套件无关, 不按 error 处理。
- 测试源编译: exit 0, `test-compile.log` 为空 (0 error, 0 warning)。
- 连续 **4 次**运行全绿 (并发用例, 是证据不是证明): `Time: 1.349` / `1.344` / `1.301` / `1.371` 秒, 每次都是 `OK (5 tests)`。
- 每次运行 JVM 都打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 只重编译变异的 `TcpUplink.kt`, 其余 class 复用 `out/`):

| 变异 | 结果 |
|---|---|
| 删掉 `forwardToSocks` 的队列优先闸门 (`if (queuedOrFlushing && !flushPendingUpstream(conn)) return 0`) | `Tests run: 5, Failures: 2` — 用例 4 (`new data must not overtake queued upstream data`) 与用例 5 均红 |
| `UplinkDrain` 在另一条路径正在排空时返回 `drained = true` (不再报 `busy`) | `Tests run: 5, Failures: 1` — 首个失败: 用例 5 `new data waits while another thread is draining the queue` |

两条变异都被抓住, 说明这 5 条用例对"队列优先"与"排空中让路"这两条核心不变量确有判定力, 不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物), 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: UI 层 (`ui/**`) 与 5 个依赖 UI 的装配文件未编译 (不在本套件闭包内)。闭包内的 202 个生产文件全部是当前工作树源码。
- **工作树是脏的**: HEAD `391efd8`, 其它并发流仍在改 `domain/vpn/**`、`testing/**` 等文件 (本次涉及的文件见上文哈希表)。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的, 不是 Gradle 依赖图解析 (coroutines 缓存是 1.10.2 而项目 pin 1.10.1); 其它构件若有版本偏差这里不会发现。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 本套件不断言日志内容, 不影响结论。
- Mockito inline mock maker 在 JDK 17 上自附加 agent; 无 Robolectric、无 instrumentation、无 Hilt。并发套件的结果是多次运行的经验证据, 不是穷尽证明; 用例内含带 deadline 的 socket 读与 latch, 极慢机器上仍可能超时 (本次 4 次运行均 < 1.4s)。
- 无覆盖率、无变异测试门禁、无 ktlint/detekt/lint; 变异自检只有上表两处, 是可靠性佐证而不是完整变异测试。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总; 也不代表全仓其余用例。

## 结论

- `TcpUplinkFlushTest`: **PASS (5/5)**, 4 次运行全绿, 两条关键变异均被捕获。
- 本轮**未发现真实 bug**: 当前源码下上行队列的"写 0 不自旋 / 部分写不重复记账 / 写失败关连接 / 队列优先不越过 / 排空中让路"全部符合套件断言, 无断言失败、无异常、无跳过。
