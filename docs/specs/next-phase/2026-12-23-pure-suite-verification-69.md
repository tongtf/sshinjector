# 纯 JVM 套件验证 · 流 L48 (`ChannelCandidateOrderingTest` / `JschSshClientLeakTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l48-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件 (HEAD `391efd8` + 并发流的未提交改动; 其中 `SshSessionPool.kt` / `JschSshClient.kt` 为 `M`, 两个测试文件本身未修改), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与项目 pin 一致) | 1.10.1 |
| SSH | `com.github.mwiede:jsch` | 2.28.7 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` + `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mock 运行时 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| Mock 反射支持 | `org.jetbrains.kotlin:kotlin-reflect` (缓存中最高版本; 无 2.4.20) | 2.3.20 |
| Android API 面 | SDK `platforms/android-37.0/android.jar` | Android 37 |
| 其它生产依赖 | `javax.inject:javax.inject` 1 · `androidx.room:room-common-jvm` 2.8.4 · `androidx.annotation:annotation-jvm` 1.9.1 · `dnsjava:dnsjava` 3.6.5 · `com.google.dagger:dagger` 2.60.1 · `hilt-core` 2.60.1 · `hilt-android` 2.60.1 (`classes.jar` 从 AAR 解出) | — |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-stdlib 2.4.20`、`kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2` 与 `org.jetbrains:annotations 23.0.0` (缺 stdlib 报 `NoClassDefFoundError: kotlin/jvm/internal/markers/KMappedMarker`, 缺后三者按 AGENTS.md 已知形态报错)。这些只进编译器进程, **不进**被测代码/测试的 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`PooledSession`、`seedPooledSessionForTest`、`poolSizeForTest`、`checkPoolHealth`、`verifySessionRoundTrip`、`awaitProbeOrCancel`、`ROUND_TRIP_*` 都是 `internal`)。

**Stub (全部在 `stubs-src/`, 只有 3 个)**:

- `android.util.Log` — 手写 Java no-op 替身 (真实实现在 `android.jar` 里且方法体是 `throw new RuntimeException("Stub!")`)。它排在 `android.jar` **之前**的 classpath 位置, 编译与运行都解析到替身; 不加它, `checkPoolHealth`/`drainPool` 的第一条日志就会抛异常。
- `cn.srv0.sshinjector.domain.usecase.VpnController` — 只给日志汇 (log sink): `appLog(message, level)` / `appLogThrottled(message, windowMs, level, throttleKey)` / `isNetworkSwitchWindow()`, 参数名与真实类逐字一致 (调用点用了具名实参)。真实 `VpnController` 是 Hilt 管理的 VPN 运行时门面, 与被测语义无关。
- `cn.srv0.sshinjector.R` — Android aapt 生成的资源类 (不是源码), 只含 `DomainModels.kt` 引用的 13 个 `R.string` id。

`android.jar` 只提供 Android 框架类型面 (`android.content.Context`、`android.security.keystore.*`、`android.util.Base64` 等, 被 `SshKeyManager` 等生产源的签名引用)。**它在运行时也必须在 classpath 上**: 去掉它后 Mockito (inline mock maker) 无法改写 `SshKeyManager`, 4 个 leak 用例全部以 `NoClassDefFoundError: android/content/Context` 失败 (实测)。被 stub 的 Android 方法在用例里从不被真正调用 (相关类全部是 mock)。

## Compilation closure

生产源 (工作区原文件, 逐字未改) 共 **39 个**; 与 2 个 Kotlin stub 一起编译出 **183 个 class**:

- `data/remote/ssh/` **整个包 29 个文件** (含被测的 `SshSessionPool.kt`、`ChannelCandidateOrdering.kt`、`ChannelOpenBudget.kt`、`JschSshClient.kt`、`JschPoolHealth.kt`);
- 支撑闭包 10 个: `domain/obs/LogLevel.kt`、`domain/model/{DomainModels,ResourceProfile}.kt`、`domain/vpn/{ResourceLimits,TunnelChannel,RemoteDomainResolver,HostKeyTrustDecision,SshIoDispatcher}.kt`、`data/local/dao/Daos.kt`、`data/local/entity/Entities.kt`。

测试源 2 个, 编译出 **7 个 class** (含 lambda 合成类)。两次编译 (main / test) 均退出码 0, **0 error、0 warning**。

命令 (essence):

```bash
# 1) Java stub
javac -source 17 -target 17 -d stubs stubs-src/android/util/Log.java
# 2) 生产源 + Kotlin stub
java -cp <compiler-embeddable:stdlib:script-runtime:coroutines-1.10.2:annotations-23> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:coroutines-1.10.1:jsch:javax.inject:room-common:annotation:dnsjava:dagger:hilt-core:hilt-android:android.jar:stubs> \
  -d classes-main -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect <39 production files + VpnController/R stubs>
# 3) 测试 (同 classpath + junit/hamcrest/mockito/mockito-kotlin/byte-buddy/byte-buddy-agent/objenesis)
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <test jars:classes-main:stubs> -Xfriend-paths=classes-main \
  -d classes-test -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  ChannelCandidateOrderingTest.kt JschSshClientLeakTest.kt
# 4) 运行 (android.jar 在运行时保留, Log stub 目录排最前)
java -cp <stubs:classes-main:classes-test:...deps...:android.jar> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.data.remote.ssh.ChannelCandidateOrderingTest \
  cn.srv0.sshinjector.data.remote.ssh.JschSshClientLeakTest
```

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.ChannelCandidateOrderingTest` (7 用例) | `data/remote/ssh/ChannelCandidateOrdering.kt` + `ChannelOpenBudget.kt` (`isRecentlyStalled`/`STALL_DEMOTE_MS`) + `SshSessionPool.kt` 的 `PooledSession` (身份 = `session` + `scope`, 其余全是 body 属性) | jsch `Session` (mock)、协程 (`CoroutineScope`/`SupervisorJob`)、JUnit4、mockito-kotlin |
| `cn.srv0.sshinjector.data.remote.ssh.JschSshClientLeakTest` (4 用例) | `data/remote/ssh/JschSshClient.kt` + `SshSessionPool.kt` (`drainPool`/`releasePooledSession`/`PooledSession`) + `JschPoolHealth.kt` (`check`/`verifyRoundTrip`/`awaitOrCancel`) | jsch `Session`/`ChannelExec` (mock)、协程、JUnit4、mockito-kotlin (inline mock maker) |

`PooledSession` 用例走的是**兼容次构造器** (`keepAliveJob/healthy/activeChannels` 形参): 它只把值赋给 body 属性, **不参与 equals** —— 身份仍只有 `session` + `scope`, 与生产主构造器口径一致。

用例清单 (按源码 `@Test` 注解):

- `ChannelCandidateOrderingTest` (7): `filters out disconnected and unhealthy sessions` · `recently stalled session is demoted even with fewer active channels` · `stall exactly at the window boundary is no longer demoted` · `orders remaining sessions by active channel count ascending` · `stays stable for equal active channel counts` · `stalled group is also ordered by active channel count` · `never reorders the caller's list in place`
- `JschSshClientLeakTest` (4): `disconnect drains pool even when the connected flag was already cleared` (LEAK-1) · `connect starts with an empty pool` · `round-trip disconnects the exec channel on exception` (LEAK-2) · `round-trip cancels the probe on timeout` (LEAK-2)

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ChannelCandidateOrderingTest` | OK (exit 0, 0 warning) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, exit 0 |
| `JschSshClientLeakTest` | OK (exit 0, 0 warning) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, exit 0 |
| 合并一次运行 (`JUnitCore` 同时装载两类) | OK | 11 | 0 | 0 | 0 | `OK (11 tests)`, 用时 1.906s |

- 用例数按 `@Test` 注解清点 (7 + 4 = 11) 与 JUnit 实际执行数逐一相符, 无 `@Ignore`、无 `Assume.`、无动态过滤。
- 两个套件各连续运行 3 次全绿: 排序套件 0.671s / 1.057s / 1.046s; 泄漏套件 1.188s / 1.709s / 1.820s (含 mock 类生成, 首次最慢属正常)。

## Failures

无。11 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

装配期出现过两次**非套件**失败, 都已定位为 classpath 问题而非代码问题:

1. 首次运行 `connect starts with an empty pool` 报 `KotlinReflectionNotSupportedError` (mockito-kotlin 的 `any()` 需要 `kotlin-reflect`) → 加入缓存里的 `kotlin-reflect-2.3.20.jar` 后消失 (真实 Gradle 构建里它由 mockito-kotlin 传递依赖提供)。
2. 反向实验: 运行时去掉 `android.jar` → 4 个 leak 用例 `MockitoException: Could not modify all classes [SshKeyManager]` / `NoClassDefFoundError: android/content/Context`。保留 `android.jar` 即恢复全绿。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。两个套件都只用 JSch 的 Java 实现 + mock, 不加载 Android 框架方法; 但 `android.jar` 的 stub 方法若被真实调用会抛 `Stub!` (本验证里从不调用)。
- **不是全量模块编译**: 只编译了这两个套件的闭包 (39 个生产源 + 2 个测试源), 不代表全仓其它源码或用例; 同包中依赖未编译代码的其它测试未运行。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- 依赖版本取自缓存而非 Gradle 解析结果: `kotlin-reflect` 用 2.3.20 (缓存无 2.4.20), `hilt-android` 的 `classes.jar` 从 AAR 手工解出; `kotlinx-coroutines` 用项目 pin 的 1.10.1。
- Mockito 5.12 的 inline mock maker 在 JDK 17 上会打印 "Sharing is only supported for boot loader classes" 的 VM 警告并使用动态 attach, 不影响结果; 无 `-javaagent`。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 运行期间工作树含其它并发流的未提交改动; 结论描述的是编译那一刻的树 (两个测试文件本身未改)。

## 结论

- `ChannelCandidateOrderingTest`: **PASS (7/7)**, 3 次运行全绿。
- `JschSshClientLeakTest`: **PASS (4/4)**, 3 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下, 候选过滤/排序语义 (只留 connected+healthy、超时会话后置且边界严格、按活跃通道升序、稳定排序、不改调用方列表) 与泄漏回归语义 (池失败后 `disconnect` 仍无条件排空、`connect` 起始即排空、exec 通道异常释放、超时探活必取消) 全部符合套件断言, 无断言失败、无异常、无跳过。
