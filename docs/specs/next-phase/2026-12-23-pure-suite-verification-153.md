# 纯 JVM 套件验证 · 流 164 (`TcpDomainStatsTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream164-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件 (含其它并发流的未提交改动), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`（+agent）/ `org.objenesis:objenesis`（inline mock maker） | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm`（项目 pin 1.10.1） | 1.10.1 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | Gradle 缓存 135 个条目 (module jar + transforms 里 AAR 提取的 `classes.jar`), 全部路径存在 | 每构件一个版本 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`。这些只进编译器进程, **不进**被测代码/测试的 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`ConnectivityAppUidResolver.PendingUidRequest`、`DomainStatsStore.trimNowForTest` 等是 `internal`)。

**手写 stub (全部放在仓库外, 仅 3 个, 都是生成代码/Android 框架的替身, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java, 编译进 `stub-classes` 并放在运行期 classpath 最前): `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量并让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, `isLoggable` 返回 false, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按被引用名生成 688 个常量 (`R.string` 687 + `R.drawable` 1)。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID`。

除此之外没有 stub 任何 Android/Hilt 类。

步骤 (两段编译 + 一次运行):

1. **生产源编译** → `out/` (**978 个 class**, 退出码 0, 2 条**既有**平台类型可空性 warning)。范围 = 202 个 `.kt`: `app/src/main/java` 全部 292 个文件中, 除 `ui/**` 之外, 再排除 5 个依赖 UI 的文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`)。套件的被测闭包 (`TcpStateMachine` + `TcpConnection`/`TcpDownlink`/`TcpUplink`/`TcpHandshake`/`TcpSocksHandshake`/`TcpFakeIpLease`/`TcpPacketBuilder`/`TcpDiagnostics`、`Socks5*`、`DomainStatsStore`、`ConnectivityAppUidResolver`、`TunnelPlugin`/`TunnelManager`、`VpnController` 等) 全在其中。
2. **测试源编译** → `test-out/` (**16 个 class**, 退出码 0, 0 warning): `testing/Wait.kt`、`testing/TcpStateMachineFixture.kt`、`testing/FakeTunSink.kt`、`domain/vpn/FakeTunnelFixtures.kt` (`FakeSocksServer`/`FakeSocksPlugin`) 与 `TcpDomainStatsTest.kt`。
3. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:out:依赖:android.jar> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpDomainStatsTest`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:135 依赖:android.jar> \
  -d out <202 production .kt files>
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:依赖:android.jar> \
  -d test-out <5 test/fixture .kt files>
java -ea -XX:+EnableDynamicAgentLoading \
  -cp <stub-classes:test-out:out:依赖:android.jar> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpDomainStatsTest
```

编译快照的源码标识 (sha256 前 16 位): `TcpDomainStatsTest.kt` `a41d0eac006beb03`、`testing/TcpStateMachineFixture.kt` `52b1214239c12401`、`testing/FakeTunSink.kt` `74f7d4c4fbf9c80f`、`testing/Wait.kt` `1e813c05406ad9a5`、`domain/vpn/FakeTunnelFixtures.kt` `fdaa16a0f9b1acb1`、`domain/vpn/TcpStateMachine.kt` `e5455e3f08a9fc3c`、`domain/vpn/DomainStatsStore.kt` `5aeb80d24cde303c`。

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpDomainStatsTest` (4 用例) | `TcpStateMachine.closeTcpConnection` (T-02 采集点: 每连接一次 `domainStats.recordClose`、`attachAppUid` 回写、关闭原因 → `CloseKind` 映射) + `DomainStatsStore` (`recordClose`/`attachAppUid`/`snapshot`/`size`, `NO_UID` 哨兵与 3 槽 uid 存储) + `ConnectivityAppUidResolver.PendingUidRequest` (晚到回调路径) | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + 真实 `SshIoDispatcher` + `FakeTunSink`/`DomainStatsStore`, `TunnelManager` 为 Mockito mock)、`FakeSocksPlugin`、`testing/Wait.kt` 的有界 `awaitUntil`、Mockito(kotlin)、协程、`java.net.ServerSocket`、JUnit4; `android.jar` 只为类型解析 |

用例 (全部是"已关闭端口 → 立即被拒 → 收尾分支"的确定性路线, 等待由有界 `awaitUntil(5s)` 轮询 `FakeTunSink` 捕获的 RST 驱动, 不 sleep 赌时序):

1. `a closed connection is recorded exactly once in the injected store` — 恰好一条记录、`connCount=1`、IP:port 字面量键、`isIpLiteral=true`、`failedConnCount=1`、`lastPort`。
2. `the resolved owner uid is attached to the recorded row` — uid 回写 + 反查所用五元组 (源/目的地址原始字节与端口)。
3. `a negative uid from the resolver never lands in the row` — `NO_UID` 不进任何 uid 槽。
4. `a late uid callback arriving after close is still recorded` — 关闭后晚到的回调补写。

文件里没有 `@Ignore`、没有 `Assume.`。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpDomainStatsTest` | OK (exit 0, 0 warning) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)` |

- 生产源编译: exit 0, 978 个 class; 只有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与本套件无关, 不按 error 处理。
- 用例数按源码 `@Test` 注解清点 = **4**, 与 JUnit 实际执行数 (4) 一致。
- 连续 6 次运行全绿 (含并发用例, 是证据不是证明): `Time: 0.825` / `1.048` / `0.922` / `0.658` / `0.684` / `0.768` 秒, 每次退出码 0。
- 每次运行 JVM 都打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

## Failures

无。4 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期唯一被替身的 Android 类是 `android.util.Log`, 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: UI 层 (`ui/**`) 与 5 个依赖 UI 的装配文件未编译 (它们不在本套件闭包内)。闭包内的 202 个生产文件全部是当前工作树源码。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是沿用本机缓存里既有的 135 条拼装结果, 不是 Gradle 依赖图解析; 构件版本若有偏差这里不会发现 (项目实际 pin 的 coroutines 1.10.1 与这里一致)。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 本套件不断言日志内容, 不影响结论。
- Mockito inline mock maker 在 JDK 17 上自附加 agent; 无 Robolectric、无 instrumentation、无 Hilt。并发用例的结果是多次运行的经验证据, 不是穷尽证明。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 不代表全仓其余用例。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 运行期间工作树含其它并发流的未提交改动 (`TcpStateMachine.kt`、`DomainStatsStore.kt`、`TcpDomainStatsTest.kt`、多个 testing 夹具在 `git status` 中是 modified); 结论描述的是编译那一刻的树。

## 结论

- `TcpDomainStatsTest`: **PASS (4/4)**, 6 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下"每条连接恰好记录一次、uid 回写与五元组、负 uid 哨兵、晚到回调补写"四条不变量全部符合套件断言, 无断言失败、无异常、无跳过。
