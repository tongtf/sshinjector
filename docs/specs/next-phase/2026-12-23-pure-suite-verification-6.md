# 纯 JVM 套件验证 · 流 228 (TcpStateMachineFixture / TunWriter / TcpLockWaitDiagnostics)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-6`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` (经 byte-buddy 1.14.15 + objenesis 3.3) | 5.12.0 / 5.4.0 |
| Compose 编译器插件 | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (生产源含 Compose UI) | 2.4.20 |
| Android API | `platforms/android-37.0/android.jar` | compileSdk 37 |
| 资源符号 | 用 SDK `build-tools/37.0.0/aapt2` 从当前 `app/src/main/res` 重新生成 `R.java` | AGP 37.0.0 同代 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`, 不进被测代码/测试的 classpath):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

**依赖 classpath 的来源**: 从上次 Gradle 构建留下的 unit-test lint 模型
(`app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml`)
里解析出 **135 个已解析 jar** (含 `debugUnitTest` 的全部 implementation/testImplementation 依赖及其 AAR 解包产物),
135 个全部存在。它给出的是上次构建实际使用的精确版本组合 (junit 4.13.2、mockito-kotlin 5.4.0、
coroutines 1.10.1、kotlin-stdlib 2.4.20 …), 不需要手工猜版本。

**为什么不复用上次构建的编译产物**: 工作区正在被多个流并发修改, 上次构建的 `.class` 比当前源码旧
(实证: `TcpStateMachine.class` 10:35 < `TcpStateMachine.kt` 11:42, 另含 `TcpUplink`/`TcpDownlink`/
`TcpDiagnostics`/`TunnelManager`/`DnsInterceptor`/`IpPacketParser`/`PacketProcessor`/`VpnController` 等
本波次相关文件)。若直接拿旧 class 跑, 验证的是旧代码, 所以生产源**全部从源码重新编译**。

步骤 (三段编译 + 运行):
1. **生产源**: `app/src/main/java` 全部 **290 个 `.kt`** + KSP 生成的 5 个 Kotlin 文件 (Room `*_Impl.kt`) → 1618 个 class。
   生成 Java (Hilt/Dagger/Room 组件) 来自上次构建的 javac 输出放在 classpath; `R.java` 重新生成
   (上次构建的 `R.jar` 已落后于当前 `strings.xml`, 直接用它会在 UI 文件报 `unresolved reference`)。
   编译参数: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn -Xplugin=<compose plugin>`。
2. **测试源**: 7 个文件 (见下节) → 编译参数同上, 额外 `-Xfriend-paths=<classes-main>`
   (等价 Gradle 同模块测试对 `internal` 的可见性, 三个测试类都直接用了 `internal` 成员)。
3. **运行**: `java -ea -cp <classes-test:android-stub:classes-main:135 jars:android.jar:…> org.junit.runner.JUnitCore <3 个测试类>`。
   加 `-ea` 是为了对齐 Gradle `Test` 默认开启 assertions 的行为。

**唯一 Android stub (已记录)**: `android.util.Log`。`android.jar` 的方法体是抛 `RuntimeException("Stub!")`,
而单元测试 JVM 上没有 AGP 的 mockable jar (`isReturnDefaultValues = true`), 数据面会真实调用 `Log.d/w/e`。
用同签名的最小实现 (`out/stub/android/util/Log.java`) 替代, 且放在 runtime classpath 上 `android.jar` **之前**。
没有其它 stub; `android.content.Context` 等 Android 类型只在需求处由 Mockito mock, 未真实执行。

## Suites

| 测试类 | 生产面 | 依赖 |
|---|---|---|
| `cn.srv0.sshinjector.testing.TcpStateMachineFixtureSelfTest` | `TcpStateMachineFixture.kt` / `VpnControllerFixture.kt` + `TcpStateMachine`、`TunnelManager`、`VpnController` 的真实装配 | JUnit + Mockito(kotlin) + coroutines; `FakeSocksServer`/`FakeSocksPlugin` (`FakeTunnelFixtures.kt`)、`FakeTunSink`、`Wait.kt` |
| `cn.srv0.sshinjector.domain.vpn.TunWriterTest` | `TunWriter.kt` (单写者 FIFO、控制包丢弃 vs 回程数据阻塞、批量、失败计数、close 排空) | JUnit + `Wait.kt`; 假 `OutputStream` |
| `cn.srv0.sshinjector.domain.vpn.TcpLockWaitDiagnosticsTest` | `TcpStateMachine.diagnostics()` + `LockWaits`/`blockedMillisText` (`TcpDiagnostics.kt`), 锁等待/批量峰值/回程排队峰值计数与复位 | JUnit + coroutines; `TcpStateMachineFixture`、`FakeTunSink` |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpStateMachineFixtureSelfTest` | OK | 27 | 0 | 0 | 0 | PASS (`OK (27 tests)`, 0.923s) |
| `TunWriterTest` | OK | 13 | 0 | 0 | 0 | PASS (`OK (13 tests)`, 2.259s) |
| `TcpLockWaitDiagnosticsTest` | OK | 11 | 0 | 0 | 0 | PASS (`OK (11 tests)`, 0.525s) |
| 合并运行 (`JUnitCore` 同时装载三类) | OK | 51 | 0 | 0 | 0 | PASS (`OK (51 tests)`, 3.171s; 连跑 5 次全部 5/5 OK) |

用例数按源码 `@Test` 注解清点 (27 + 13 + 11 = 51) 与 JUnit 实际执行数逐一相符。
三个套件都涉及真实线程 (SSH IO 池、TunWriter 写线程、锁竞争), 合并套件重复 5 次无一次抖动。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **不是 Gradle/AGP 的测试配置**: 依赖 classpath 来自上次构建的 lint 模型; 若本轮 `app/build.gradle.kts` 又增删了依赖,
  这里可能落后一版 (无 Gradle 可核对)。已解析的 135 个 jar 全部存在且与项目声明版本一致。
- **生成 Java 来自上次构建**: Hilt/Dagger/Room 的 Java 产物与 `BuildConfig` 用旧输出, 只有 Kotlin 源 (含全部被验证的数据面) 是新编译的;
  `R` 用当前资源经 aapt2 重新生成。若某生成类因源码变化需要重新生成, 只有加载它的用例才可能受影响, 本轮三者都不走 Hilt 图。
- `-Xfriend-paths` 是对 Gradle `internal` 可见性的近似, 不是真实模块配置。
- `android.util.Log` 是 stub; 其它 Android 框架类都是 `android.jar` 的空壳, 只经 Mockito 使用。没有 Robolectric, 不验证真实 Android 行为。
- 只验证这三个套件, 不代表全仓 900+ 用例; 未跑覆盖率、变异测试、ktlint/detekt/lint。
- 并发用例是真线程 + 有界等待, 结果依赖机器调度; 本机 5 次重复全绿, 但不能证明任意 CI 机器零抖动。
- 编译生产源时有 2 条既有警告 (`PacketProcessor.kt:157/183` 的 Java 类型可空性 mismatch), 不影响编译结果, 也与这三个套件的断言无关。
- 验证的源码快照 = 执行时刻的工作区 (多流并发编辑中), 不是某个 commit。

## 结论

- `TcpStateMachineFixtureSelfTest`: **PASS** (27/27)。
- `TunWriterTest`: **PASS** (13/13)。
- `TcpLockWaitDiagnosticsTest`: **PASS** (11/11)。
- 本轮**未发现真实 bug**: 三个套件对当前源码全绿, 无断言失败、无异常、无跳过。
