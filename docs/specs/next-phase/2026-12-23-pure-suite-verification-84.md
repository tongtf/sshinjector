# 纯 JVM 套件验证 · 流 L69 (`TcpEstablishedGuardTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l69-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件 (HEAD `391efd8` + 并发流的未提交改动), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。验证期间仓库正被其它流并发修改 (见 Limitations)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mock 运行时 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| Mock 反射支持 | `org.jetbrains.kotlin:kotlin-reflect` (缓存中最高版本; 无 2.4.20) | 2.3.20 |
| Android API 面 | SDK `platforms/android-37.0/android.jar` | Android 37 |
| 其它生产依赖 | `com.github.mwiede:jsch` 2.28.7 · `javax.inject` 1 · `androidx.room:room-runtime` 2.8.4 (`room-common-jvm` 同版) · `androidx.sqlite:sqlite`/`sqlite-framework` 2.6.2 · `androidx.datastore:{datastore,core,preferences,preferences-core}` 1.2.1 · `androidx.annotation:annotation-jvm` 1.9.1 · `dnsjava` 3.6.5 · `com.google.dagger:dagger` 2.60.1 · `hilt-core` 2.60.1 · `hilt-android` 2.60.1 (`classes.jar` 从 AAR transforms 解出) | — |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm`。这些只进编译器进程, **不进**被测代码/测试的 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`TcpStateMachine`、`markEstablished`/`closeTcpConnection`/`fakeIpActiveConnCount`、`TcpConnection` 都是 `internal`)。

**Stub (全部在 `stubs-src/`, 只有 3 个)**:

- `android.util.Log` — 手写 Java no-op 替身 (编译与运行都排在最前)。`android.jar` 里的真实方法是 `throw new RuntimeException("Stub!")`, 而 `TcpStateMachine`/`TcpHandshake` 的静态初始化 (`Log.isLoggable`) 与多处日志会立刻触发它。
- `cn.srv0.sshinjector.R` — AGP 资源编译的产物 (不是源码), 按 201→202 个被编译源实际引用的 **24 个 `R.string` id** 生成 `object R { object string { const val … } }`。
- `cn.srv0.sshinjector.BuildConfig` — 只有 `DEBUG=false` / `APPLICATION_ID` (`StrictModeReporter` 读 `DEBUG`)。

没有 stub `VpnController`: 本流把整个非 UI 生产闭包都真实编译了, `TcpStateMachineFixture` 用的是**真实** `VpnController` (log sink 也是真的)。除此之外没有 stub 任何 Android/Hilt 类。

## Compilation closure

生产源 (工作区原文件, 逐字未改) 共 **202 个** `.kt`, 范围 = `app/src/main/java` 除 `ui/**` 与 5 个依赖 UI/`SshVpnService` 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部源码。

- **主代码编译**: 退出码 **0**, **0 error**, 2 warning (均为 `PacketProcessor.kt:157/183` 的 `Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?'`), 产出 **979 个 class**。
- **测试代码编译**: 3 个文件 (`testing/TcpStateMachineFixture.kt`、`testing/FakeTunSink.kt`、`domain/vpn/TcpEstablishedGuardTest.kt`), 退出码 **0**, 0 warning, **9 个 class**。

命令 (essence):

```bash
WORK=/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l69-verify
# 1) Log stub
javac -source 17 -target 17 -d "$WORK/stubs" "$WORK/stubs-src/android/util/Log.java"
# 2) 生产源 + R/BuildConfig stub
java -Xmx2g -cp <compiler-embeddable:stdlib:script-runtime:coroutines:annotations:daemon:trove4j> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:coroutines:jsch:javax.inject:room:sqlite:datastore:annotation:dnsjava:dagger:hilt-core:hilt-android:android.jar:stubs> \
  -d "$WORK/out2" -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  $(cat "$WORK/main-files.txt") "$WORK/stubs-src/cn/srv0/sshinjector/R.kt" "$WORK/stubs-src/cn/srv0/sshinjector/BuildConfig.kt"
# 3) 测试 (同 classpath + junit/hamcrest/mockito/mockito-kotlin/byte-buddy/byte-buddy-agent/objenesis/kotlin-reflect)
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <test jars:"$WORK/out2":"$WORK/stubs"> -Xfriend-paths="$WORK/out2" \
  -d "$WORK/test-out2" -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  testing/TcpStateMachineFixture.kt testing/FakeTunSink.kt domain/vpn/TcpEstablishedGuardTest.kt
# 4) 运行 (Log stub 目录排最前, android.jar 留在 classpath)
java -ea -XX:+EnableDynamicAgentLoading \
  -cp "$WORK/stubs:$WORK/test-out2:$WORK/out2:<全部依赖:android.jar>" \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.TcpEstablishedGuardTest
```

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpEstablishedGuardTest` (4 用例) | `TcpStateMachine.markEstablished` / `closeTcpConnection`、`TcpConnection` (state / socksChannel / fakeIpAcquired / key)、`TcpFakeIpLease` (`acquireFakeIp` / `releaseUnusedFakeIps` / `fakeIpActiveConnCount` / `acquireCategoryPermitLocked`); `TcpHandshake` 只在该状态机的编译闭包里, **不在断言路径上** | `testing/TcpStateMachineFixture` (真实 `TcpStateMachine` + 真实 `SshIoDispatcher` + `FakeTunSink`/`DomainStatsStore`, `TunnelManager` 为 Mockito mock)、真实 `VpnController` 的 `fakeIpOrNull`, `java.nio.channels.SocketChannel`, JUnit4 |

用例清单 (按源码 `@Test` 注解, `grep -c '@Test'` = **4**):

- `closed connection must not be established, and the fresh channel is closed too`
- `fresh connection is established and pairs the fake ip acquire`
- `a real destination address is not counted as a fake ip holder`
- `establishing after the real close path is refused`

无 `@Ignore`、无 `Assume.`、无动态过滤。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpEstablishedGuardTest` | OK (exit 0, 0 warning) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, exit 0 |

- 最终快照上连续运行 **3 次**全绿: 0.91s / 0.798s / 0.922s, 每次都是 `OK (4 tests)`、退出码 0。
- 用例数按 `@Test` 注解清点 (4) 与 JUnit 实际执行数一致。
- 最终快照的输入哈希: `TcpEstablishedGuardTest.kt` `7868ee33…6c5f23`、`TcpStateMachineFixture.kt` `52b12142…11dd09c`、`TcpStateMachine.kt` `4dc53d3d…9fcec3`、`TcpSynState.kt` `f879aaf9…49ccd39`、`TcpFakeIpLease.kt` `06c74a61…cb6a3be`。

## Failures

无。4 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

装配期出现过一次**非套件**失败, 已定位为并发的工作树快照问题而非代码问题: 首次主代码编译成功 (978 class) 后, 并发流在 16:34:12 新增了 `TcpSynState.kt` 并同时修改 `TcpStateMachine.kt` 引用 `beginSyn`; 用旧的文件清单重编时就报 `unresolved reference 'beginSyn'` (2 条 error)。重新生成文件清单 (202 个文件, 含 `TcpSynState.kt`) 后主代码编译 exit 0, 套件全绿。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub, 未被替身的 Android 方法若被真实调用会抛 `Stub!` (本次没有)。
- **不是全量模块编译**: UI 层与 5 个依赖 UI/`SshVpnService` 的装配文件未编译; 同仓其它测试未运行。这 202 个生产文件全部是工作区当前源码。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- `android.util.Log` 是 no-op 替身, 因此 `IS_DEBUG` 恒 false、日志不产生真实输出; 本套件不断言日志内容。
- Mockito 5.12 的 inline mock maker 在 JDK 17 上自附加 agent ("Sharing is only supported for boot loader classes" 为 VM 提示, 不影响结果); 无 `-javaagent`。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- **工作树处于并发修改中**: 验证期间 `TcpSynState.kt` 被新增, `TcpHandshake.kt` 在运行中又改过一次 (`f3b56bb2…` → `172d68cb…`)。结论描述的是上表哈希对应的编译/运行快照; `TcpHandshake.kt` 不在本套件的断言路径上。

## 结论

- `TcpEstablishedGuardTest`: **PASS (4/4)**, 3 次运行全绿、退出码 0。
- 本轮**未发现真实 bug**: 当前源码下, `markEstablished` 的两条不变量 (已 Closed 的连接不得置 Established 且新通道就地关闭、不 acquire 假 IP; 新连接 Established 与假 IP acquire 同处置位) 以及"真实关闭路径跑完后拒绝 establish"全部符合断言, 无失败、无异常、无跳过。
