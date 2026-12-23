# 纯 JVM 套件验证 · 流 L30 (`VpnControllerLifecycleTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-58`。
> 源码快照: 2026-12-23T08:03:52Z 拷贝到 `copysrc/` / `testsrc/` (HEAD `391efd8`), 汇总哈希 `fafdfbcc…45f867`;
> `VpnControllerLifecycleTest.kt` = `c001a545…325af` (7 个 `@Test`), `testing/TcpStateMachineFixture.kt` = `52b12142…dd09c`,
> `testing/FakeTunSink.kt` = `74f7d4c4…df26e` (验证期间仓库仍在被其它流并发修改, 结果只对该快照负责)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 反射 (仅运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存中最高版本) |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 协程测试 | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 1.14.15 / 3.3 |
| 注入/DI 注解 | `javax.inject:javax.inject` / `com.google.dagger:dagger` / `hilt-core` / `hilt-android` (AAR classes) | 1 / 2.60.1 / 2.60.1 / 2.60.1 |
| Room | `androidx.room:room-common-jvm` / `room-migration-jvm` / `room-runtime-android` (AAR classes) | 2.8.4 |
| AndroidX | `androidx.annotation:annotation-jvm` / `androidx.datastore:{datastore-core, datastore-preferences-core, datastore-preferences}` (AAR classes) / `androidx.sqlite:{sqlite, sqlite-framework}` (AAR classes) | 1.9.1 / 缓存版本 / 缓存版本 |
| SSH / 加密 / DNS | `com.github.mwiede:jsch` / `org.bouncycastle:bcprov-jdk18on` / `dnsjava:dnsjava` / `org.slf4j:slf4j-api` | 2.28.7 / 1.85.2 / 3.6.5 / 2.0.17 |
| Android API stub (编译 + 运行期供 Mockito mock `Context`) | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | 对应 compileSdk 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译/运行参数 (三段):

1. **生产源编译** → `out-final/`:
   `K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -opt-in=kotlinx.coroutines.InternalCoroutinesApi -classpath <LIBS> -d out-final @final-main-sources.txt`
2. **测试源编译** → `test-out/`:
   `K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -Xfriend-paths=<out-final> -classpath <out-final:LIBS> -d test-out @final-test-sources.txt`
   (`-Xfriend-paths` 等价于 Gradle 同模块测试对 `internal` 声明的可见性: `markRunningForTest`、`reconcilerJobCount`、`sessionGenerationForTest`、`seedPendingQueryForTest`、`reconcilerScope` 等都是 `internal`。)
3. **运行**:
   `java -cp runtime-stubs:test-out:out-final:<LIBS>:<kotlin-reflect> org.junit.runner.JUnitCore cn.srv0.sshinjector.VpnControllerLifecycleTest`

**两处编译 stub** (均为"生成代码/Android 框架"的替身, 不替代任何被测生产逻辑):

- `cn.srv0.sshinjector.R` (只声明被编译源码实际引用的 24 个 `R.string.*`) + `BuildConfig` (`DEBUG=false` / `APPLICATION_ID`) —— AGP 资源/常量类的产物, 无 Gradle 时不存在。
- **运行期** `android.util.Log` 替身 (classpath 最前, `runtime-stubs/`): `android.jar` 里的方法全是 `throw new RuntimeException("Stub!")`, 替身把 `v/d/i/w/e/wtf/isLoggable/getStackTraceString/println` 实现为静默返回。本套件不断言日志内容。

**唯一偏离仓库声明参数的编译开关**是第 1 段的 `-opt-in=kotlinx.coroutines.InternalCoroutinesApi`: 当前工作树的 `domain/vpn/SshIoDispatcher.kt:205` 调用 `kotlinx.coroutines.handleCoroutineException` 而没有 `@OptIn(InternalCoroutinesApi::class)` (全仓搜索无该注解), 仓库声明的唯一 opt-in 是 `-opt-in=kotlin.RequiresOptIn`, 对这条用法不够, 独立 K2 编译器直接报 error (`this is an internal kotlinx.coroutines API…`)。补这个开关只是让验证能跑起来, 不改变被测代码的运行时行为; 详见 Failures 第 2 条。

## Suite

| 测试类 (快照 SHA-256 前 8 位) | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.VpnControllerLifecycleTest` (`c001a545`, 7 用例) | 7 | `domain/usecase/VpnController.kt` + `VpnTunIo`/`VpnSessionLifecycle`/`VpnExitCoordinator`/`VpnRoutePlanner`/`VpnStatsPublisher`/`VpnResourceController`、`SessionTeardown.kt`、`domain/vpn/DnsInterceptor.kt`、`tunnel/TunnelManager.kt`、`PacketProcessor`、`ResourceArbiter`/`ResourceLimits`、`HostKeyTrustGate` 门面 | `testing/VpnControllerFixture` (真实 `VpnController` + mock 协作者)、Mockito + mockito-kotlin、kotlinx-coroutines、JUnit |

7 个用例 (快照内逐一清点, 无 `@Ignore`/`Assume.`): `disconnect` 共享 teardown 顺序与终态 / `disconnect` 在停隧道抛错时仍完成清理 / `forceReset` 已停止时也跑共享 teardown / 主机密钥信任门面的暴露与取消 / `connect` 隧道启动失败的清理 / 已运行时 `connect` 拒绝第二条隧道 / **出口对账 scope 在 connect+disconnect 循环后不增长** (`reconcilerJobCount() == 1`, 即本轮新增的 reconciler-bounded 用例)。

辅助测试源: `testing/TcpStateMachineFixture.kt` (`VpnControllerFixture` 定义在此) 与 `testing/FakeTunSink.kt`。`VpnControllerFixture.close()` 会 `closeTunWriter()` + 取消 `reconcilerScope` + 取消控制器, 是测试侧能做的完整清理 (`VpnController` 没有 close API)。

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 (201 个真实 `.kt` + 2 个 stub = 203 个文件) | **OK** — 976 个 class, 0 error, 2 warning (均为 `PacketProcessor.kt:157/183` 的 `Java type mismatch: ParsedPacket? vs ParsedPacket` 可空性提示) |
| 测试源编译 (3 个文件: 测试类 + 两个 `testing/` 辅助) | **OK** — 20 个 class, 0 error, 0 warning |
| `VpnControllerLifecycleTest` 运行 | **PASS** — `OK (7 tests)`, 3.24s (复跑两次 3.17s / 2.86s, 均 `OK (7 tests)`) |

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `VpnControllerLifecycleTest` | OK | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)` |

用例数按 `@Test` 注解清点 (7), 与 JUnit 实际执行数一致; 没有跳过。

## Failures

最终运行: **无失败、无错误、无跳过**, 因此不存在"首个失败"。

过程中出现过两次**工具链/源码状态层面**的阻碍 (均不是断言失败):

1. **首次快照恰逢并发改动中间态** (08:02:27Z): 主源编译 28 个 error / 0 class, 集中在两处 —— `VpnStatsPublisher.kt` 使用 `TunnelManager.ActiveExit`/`ExitSnapshot` 却缺 `TunnelManager` import; `SshIoDispatcher.kt` 调用 `isSshIoDispatchRejection()` 而该函数当时尚未写进文件。85 秒后重新快照 (08:03:52Z), **未打任何补丁**即 0 error 完整编译 (两个文件此刻已含 import 与函数定义)。仓库正被其它流并发修改, 这是快照时序问题, 不是用例或产品缺陷。
2. **`InternalCoroutinesApi` opt-in 缺失**: `SshIoDispatcher.kt:205` 使用 `handleCoroutineException` 而全仓无 `@OptIn(InternalCoroutinesApi::class)`; 按仓库声明的 `-opt-in=kotlin.RequiresOptIn` 编译会得到 error。本流为运行测试额外加了 `-opt-in=kotlinx.coroutines.InternalCoroutinesApi`。这是当前工作树在途改动 (`git diff` 可见) 的编译态问题, 不是本套件的失败; 若合入时仍未补 opt-in, Gradle 构建会红。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub, 运行期仅用于让 `Context` 可被 mock; 若被测代码在运行期触碰未替身的 Android 类, 会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: UI 层与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`, `vpn/SshVpnService.kt`, `vpn/VpnNotificationController.kt`, `vpn/VpnObservers.kt`, `vpn/BootReceiver.kt`) 未编译 (不在本套件的闭包里); 没有 Hilt/KSP/Room 代码生成, 注解只对着 `hilt-core`/`hilt-android`/`room-common-jvm` 等 jar 编译。
- **`kotlin-reflect` 版本是近似**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20; 本次运行没有出现不兼容。`-Xfriend-paths` 也只是对 Gradle `internal` 可见性的近似。
- **`android.util.Log` 是替身**, 日志路径不产生真实输出; 本套件不断言 logcat 内容。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行 (JVM 打印 "Sharing is only supported for boot loader classes" 提示, 无失败); 无 Robolectric、无 instrumentation、无 Hilt。
- 套件用真实线程与真实 `VpnController` 编排 (出口对账 collector 跑在 `Dispatchers.IO`), 结果依赖桌面 JVM 的调度时序; 等待都是有界超时 (5s `withTimeout`), 但极慢机器上仍可能出现与产品逻辑无关的时序抖动。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总, 不代表全仓其余用例。
- 验证期间仓库被其它流并发修改; 本报告只对 08:03:52Z 的快照 (汇总哈希 `fafdfbcc…45f867`, 文件哈希见开头) 负责。报告落笔时再次核对 `VpnControllerLifecycleTest.kt` 哈希仍为 `c001a545…325af`。

## 结论

- `VpnControllerLifecycleTest`: **PASS** (7/7, 含 reconciler-bounded 用例; 需运行期 `kotlin-reflect`)。
- **未发现真实 bug**: 套件全绿, 出口对账 scope 在 5 轮 connect→disconnect 与 3 次失败 connect 后仍恰好 1 条子任务, 没有增长; teardown 顺序/单步失败语义均与断言一致。
- 唯一值得上游处理的观察是编译态: `SshIoDispatcher.kt` 的 `handleCoroutineException` 缺 `@OptIn(InternalCoroutinesApi::class)` (见 Failures 第 2 条) —— 属于在途改动, 不是本套件覆盖的产品行为。
