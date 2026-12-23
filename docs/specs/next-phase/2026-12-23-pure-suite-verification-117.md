# 纯 JVM 套件验证 · 流 116 (SessionTeardownWiringTest / VpnSnapshotForceEmitTest / ForcedSnapshotOrderingTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-117`。
> 源码快照取自工作树 (repo: `/Users/tongtengfei/workspace/sshinjector`, HEAD `391efd8`, 17:02 前后拷贝;
> 工作树当时仍被其它流并发修改, 本报告只对下列哈希负责)。

| 文件 | SHA-256 |
|---|---|
| `domain/vpn/SessionTeardownWiringTest.kt` | `29173254…1680a7` (`29173254a52a196e0e4d3be4939db619ad6538f59fa122b7a46447f0161680a7`) |
| `domain/usecase/VpnSnapshotForceEmitTest.kt` | `858569b8…a5fd8f` (`858569b88abe6f92fe2d0ab13c7b697452d25d63d16805ce756f28735ca5fd8f`) |
| `domain/usecase/ForcedSnapshotOrderingTest.kt` | `fa8c23b1…5d74` (`fa8c23b1aafcdc704340166448fe206fae73495a6f1cb9d6c4b890f605904d74`) |
| `testing/TcpStateMachineFixture.kt` (含 `VpnControllerFixture`) | `52b12142…11dd09c` (`52b1214239c124018b6a2b1de993050bf6e24a44188e398f8b459c85011dd09c`) |
| `testing/Wait.kt` | `1e813c05…6b33a1` (`1e813c05406ad9a54546960c563c78d4a2dd601f220b5b2e4d8e617c796b33a1`) |
| `testing/FakeTunSink.kt` | `74f7d4c4…edf26e` (`74f7d4c4fbf9c80f3cfa56309f6a46b23c0a944b2534ebc70dfda16902edf26e`) |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 (macOS 26.7.3, arm64) |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 反射 (仅运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 1.9.20 (真实单测 classpath 里的版本) |
| 协程 / 协程测试 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` (inline mock maker) | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| Android API stub (编译; 运行期仅为让 `Context` 可被 mock) | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | compileSdk 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

依赖 classpath 直接从上次构建的 unit-test lint model 重建: `app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml` 的 135 个条目 (含 Hilt/Dagger、Room、DataStore、JSch、bcprov、dnsjava、slf4j、Mockito、JUnit、协程等) 全部路径逐条核验存在, 0 缺失。

**仅有三个编译/运行替身** (均为"构建产物/Android 框架"的替身, 不替代任何被测生产逻辑):

- `cn.srv0.sshinjector.R` (`object R { object string { … } }`): 按被编译主源实际引用的 24 个 `R.string.*` 名字生成 —— R 是 AGP 资源编译的产物。
- `cn.srv0.sshinjector.BuildConfig`: `DEBUG = true` / `APPLICATION_ID = "cn.srv0.sshinjector"` (单测跑 debug 变体; 主源只引用 `BuildConfig.DEBUG`)。
- **运行期** `android.util.Log` 替身 (classpath 最前): `android.jar` 里的方法全是 `throw new RuntimeException("Stub!")`; 替身把 `v/d/i/w/e/wtf/isLoggable/getStackTraceString/println` 实现为静默返回。

没有 stub 任何 Hilt/Android 组件: 需要的框架类全部来自 `android.jar` 与缓存中的真实 jar/AAR classes。

## 步骤

1. **主源快照编译** → `out-main/`: 204 个源文件 = 202 个真实 `.kt` (即 `app/src/main/java` 除 `ui/**` (85 个) 与 5 个依赖 UI 的装配文件 `SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt` 之外的全部源码) + 2 个替身 (`R`/`BuildConfig`)。参数 `-no-stdlib -no-reflect -jvm-target 17 -classpath <135 jars + android.jar> -d out-main`, 退出码 **0**, **982 个 class**, 0 error, 2 个 warning (均为既有的 Java 类型不匹配告警: `PacketProcessor.kt:157/183` 的 `ParsedPacket?` 与期望的非空类型, 与本流三个套件无关)。
2. **测试源编译** → `out-test/`: `testing/TcpStateMachineFixture.kt` (含 `VpnControllerFixture`)、`testing/Wait.kt`、`testing/FakeTunSink.kt` + 三个套件, 共 6 个文件。参数同上, 另加 `-Xfriend-paths=out-main` (等价于 Gradle 同模块测试对 `internal` 的可见性: `emitDataPlaneSnapshot`/`statsFlushLoop`/`lastSnapshotAtMs`/`markRunningForTest`/`reconcilerScope` 等都是 `internal`)。退出码 **0**, **20 个 class**, 0 error, 0 warning。
3. **运行**: `java -cp <Log替身:out-test:out-main:135 jars:android.jar> org.junit.runner.JUnitCore <测试类>`, 工作目录 = 仓库的 **`app/`** (Gradle `Test` 任务的默认工作目录就是模块目录; 两个读源码文本的套件都靠它在 `src/main/java/...` 下解析文件)。

## Suites

| 测试类 (快照 SHA-256 前 8 位) | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.SessionTeardownWiringTest` (`29173254`) | 2 | `domain/usecase/VpnController.kt` (`c2148a5d`, 运行时读源文本): `disconnect()`/`forceReset()` 都调用 `runSessionTeardown()`, 且 `forceReset()` 不内联 7 个清理步骤 | JUnit; 纯文本解析 |
| `cn.srv0.sshinjector.domain.usecase.VpnSnapshotForceEmitTest` (`858569b8`) | 7 | `domain/usecase/VpnController.kt` + `VpnStatsPublisher.kt` (`2f3d4f32`, `emitDataPlaneSnapshot`/`statsFlushLoop`) + `domain/vpn/DataPlaneSnapshot.kt`、`VpnTunIo.kt`、`TunnelManager`、`DnsInterceptor`、`AppLogHub`/`AppMetrics`、`RoutingTableStore` 等闭包内全部真实源码 | `testing/VpnControllerFixture` (真实 17 参 `VpnController` + Mockito mock 协作者)、`testing/Wait.kt`、Mockito + mockito-kotlin、kotlinx-coroutines(-test)、JUnit |
| `cn.srv0.sshinjector.domain.usecase.ForcedSnapshotOrderingTest` (`fa8c23b1`) | 9 | 运行时读源文本: `VpnSessionLifecycle.kt` (`06438e3e`)、`VpnController.kt` (`c2148a5d`)、`VpnStatsPublisher.kt` (`2f3d4f32`)、`SessionTeardown.kt` (`4cb70992`)、`SshVpnService.kt` (`009565c8`, 运行时刻的工作树版本)、`VpnInterfaceFactory.kt` (`a18ae384`) 以及全量主源扫描 | JUnit; 纯文本解析 (词法感知掩码 + 花括号配对) |

用例数按 `@Test` 注解清点 = **2 / 7 / 9**, 与 JUnit 实际执行数逐一相符; 三个文件里都没有 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

## Results

每条套件连续运行 3 次, 三次均为 `OK` (退出码 0):

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `SessionTeardownWiringTest` | OK | 2 | 0 | 0 | 0 | PASS — `OK (2 tests)`, 0.033s / 0.050s / 0.037s |
| `VpnSnapshotForceEmitTest` | OK | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 2.239s / 2.055s / 1.863s |
| `ForcedSnapshotOrderingTest` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 0.327s / 0.283s / 0.254s |

合计 18 个用例, 3×3 次运行全部通过。

## Failures

无。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。验证过程中也没有出现工具链层面的失败 (主源与测试源首次编译即通过)。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期仅用于让 `Context` 可被 Mockito mock。若被测代码在运行期触碰未替身的 Android 类, 会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: 只编译非 UI 闭包 (202 个主源); `ui/**` 与 5 个依赖 UI 的装配文件不在编译范围, 没有 Hilt/KSP/Room 代码生成。`SshVpnService.kt` 只被 `ForcedSnapshotOrderingTest` 以文本方式读取, 不参与编译。
- **两个文本套件读的是工作树实时文件, 不是本次快照**: 验证期间仓库仍在被其它流并发修改。快照之后至少 `domain/vpn/TcpHandshake.kt` 发生了变化 (`2c90993f…08d6` → `853f22ba…b1a4`)。它不在这三个套件的断言路径上, 但 `ForcedSnapshotOrderingTest` 会扫描全部主源 (唯一性正则), 所以它的结论只对**运行时刻** (17:03–17:05) 的工作树成立; `VpnSnapshotForceEmitTest` 的结论只对快照编译产物成立。
- **`android.util.Log` 是替身**: 日志路径不产生真实输出; `VpnSnapshotForceEmitTest` 断言的是真实 `AppLogHub`, 不是 logcat。
- **`kotlin-reflect` 是 1.9.20** (真实单测 classpath 里的版本), 与 stdlib 2.4.20 不同源; 本次运行未出现不兼容。`-Xfriend-paths` 也只是对 Gradle `internal` 可见性的近似。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行 (JVM 打印一行 "Sharing is only supported for boot loader classes" 提示, 无失败); 无 Robolectric、无 instrumentation、无 Hilt。
- `VpnSnapshotForceEmitTest` 使用真实线程与真实 `VpnController` 编排, 结果依赖桌面 JVM 调度时序; 所有等待都是有界超时 (5s 闩锁/`awaitUntil`, `runTest(timeout = 30.seconds)`), 但极慢机器上可能有与产品逻辑无关的抖动。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总, 不代表全仓其余用例。

## 结论

- `SessionTeardownWiringTest`: **PASS** (2/2, 三次)。
- `VpnSnapshotForceEmitTest`: **PASS** (7/7, 三次)。
- `ForcedSnapshotOrderingTest`: **PASS** (9/9, 三次)。
- **未发现真实 bug**: 全绿, 无断言失败、无异常、无跳过; 编译期只有两条既有的 `PacketProcessor.kt` Java 类型不匹配 warning, 与本流三个套件无关。
