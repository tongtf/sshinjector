# 纯 JVM 套件验证 · 流 268 (TcpExitSelectionTest / MultiExitCallbackTest / TcpConnectionLifecycleTest)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream268-verify`。
> 被编译的是**工作区当前状态** (该测试文件有未提交改动), 不是 `HEAD`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` → `mockito-core` / `byte-buddy` / `objenesis` | 5.4.0 → 5.12.0 / 1.14.15 / 3.3 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| DNS 库 | `dnsjava:dnsjava` | 3.6.5 |
| Android 框架签名 | 本地 SDK `platforms/android-37.0/android.jar` | API 37 (compile + 运行时类型解析) |
| Compose 编译器插件 | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` | 2.4.20 |

**依赖 classpath 的组装** (无 Gradle): 一个 Python 脚本遍历 Gradle 缓存, 每个模块只取一个版本
(项目 `app/build.gradle.kts` 显式声明的版本优先, 否则取缓存中最高版本), AAR 解出 `classes.jar`,
得到 **380 个条目**。编译器**自身**运行所需的附加 jar (只进编译器进程, 不进被测代码 classpath):
`kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2`、`org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn`, `-no-stdlib -no-reflect`。
Compose 插件是**编译整个 main 源集**的必要条件: UI 源码内联 `androidx.compose.runtime` 的 inline 函数
(`remember` 等), 这些函数体由 Compose 插件生成, 不加插件编译器在 inline 展开时报
`couldn't find inline method ... remember`。

步骤 (两段编译 + 多次运行):

1. **编译生产源**: `app/src/main/java` 全部 **290 个 `.kt`** → `classes-main` (**1600 个 class**), 退出码 0。
   classpath = 缓存依赖 + `android.jar` + 上一轮本地构建的 `R.jar` + 由
   `app/build/generated/source/buildConfig/debug/.../BuildConfig.java` 用 `javac` 编出的 `BuildConfig`。
   **没有任何生产代码被 stub 或裁剪**。
2. **编译测试**: 3 个目标套件 + 共享夹具 `testing/{TcpStateMachineFixture,Wait,FakeTunSink}.kt` +
   `domain/vpn/FakeTunnelFixtures.kt` 共 7 个文件 → `classes-test` (15 个 class), 退出码 0。
   额外加 `-Xfriend-paths=classes-main`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性
   (`TcpStateMachine.tcpConnections`、`flowWaiters`、`markEstablished`、`closeForTest` 等都是 `internal`)。
3. **运行**: `java -cp <classes:junit:mockito:dnsjava:coroutines:…> org.junit.runner.JUnitCore <套件>`。

运行时唯一替代品是 **`android.util.Log` 的手写空实现** (任务允许): 生产代码大量调用它, 而 `android.jar`
里的同名类是抛 `RuntimeException("Stub!")` 的桩。`android.jar` 本身留在运行时 classpath 上, **只为让
JVM 能加载签名里出现的 Android 类型** (Mockito mock `AppCategoryClassifier` 时需要解析
`android.content.pm.PackageManager$NameNotFoundException` 等), 用例不会调用任何 Android 方法。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpExitSelectionTest` | `TcpStateMachine` + `TcpHandshake`/`TcpSocksHandshake`/`TcpFakeIpLease`/`TcpDiagnostics`, `TunnelManager` 出口选路, `RoutingTable`/`RoutingSnapshotSource` | 整套 main 类 + 共享夹具 + Mockito + 协程 + JDK |
| `cn.srv0.sshinjector.domain.vpn.MultiExitCallbackTest` | 同上, 聚焦"回程回调记在连接上而非机器级字段" (`TunnelPlugin.registerTunCallback`/`removeTunCallback`) | 整套 main 类 + 共享夹具 + Mockito + 协程 + JDK |
| `cn.srv0.sshinjector.domain.vpn.TcpConnectionLifecycleTest` | `TcpStateMachine.closeTcpConnection`/`reset`/`cleanupStaleConnections` + `DnsInterceptor` 假 IP 引用 + `ResourceArbiter` 分类许可 | 整套 main 类 + 共享夹具 + Mockito + 协程 + JDK |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpExitSelectionTest` | OK | 6 | 0 | 0 | 0 | PASS (`OK (6 tests)`, 连续 3 次) |
| `MultiExitCallbackTest` | OK | 1 | 0 | 0 | 0 | PASS (`OK (1 test)`, 连续 3 次) |
| `TcpConnectionLifecycleTest` | OK | 5 | 0 | 0 | 0 | PASS (`OK (5 tests)`, 连续 3 次) |
| 合并一次运行 (`JUnitCore` 同时装载三类) | OK | 12 | 0 | 0 | 0 | `OK (12 tests)`, 用时 1.498s |

用例数按 `@Test` 注解清点 (6 + 1 + 5 = 12) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。
三个套件都是并发/时序敏感用例, 因此每个套件各跑了 **3 次**, 9 次运行全部 `OK`。

## Failures

最终配置下无失败, 因此不存在"首个失败"。

如实记录: **第一次运行** (运行时 classpath 尚未加 `android.jar`) 有 2 条失败, 均为 classpath 环境问题, 不是产品缺陷:

1. `TcpConnectionLifecycleTest > stale cleanup releases the fake ip and the category permit exactly once`:
   `MockitoException: Mockito cannot mock this class: AppCategoryClassifier … class redefinition failed: invalid class`
   (Mockito inline mock maker 在解析不到构造函数签名里的 Android 类型时无法 retransform)。
2. `TcpConnectionLifecycleTest > double close emits one close packet and releases each permit once`:
   `NoClassDefFoundError: android/content/pm/PackageManager$NameNotFoundException`。

把 `android.jar` 加入运行时 classpath (仅类型解析, 见 Toolchain) 后两条都转为通过, 无任何生产/测试代码改动。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。`android.util.Log` 是空实现;
  Android 框架类只用于类型解析。设备上 (Conscrypt、ART、真实 `Log`) 的差异不覆盖。
- **依赖版本是"缓存里最接近项目声明"的一个**, 不是 Gradle 实际解析出的依赖图; 项目显式声明的版本
  (junit、mockito-kotlin、dnsjava、coroutines、jsch、room、hilt 等) 全部命中, 但传递依赖可能取到
  其它项目留下的更高版本。
- `R.jar` 与 `BuildConfig` 取自上一轮本地构建的生成产物 (不是源码); 已确认没有比 `R.jar` 更新的资源文件。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖
  ktlint/detekt/lint 门禁, 也不代表全仓其余 900+ 用例。
- 并发用例连跑 3 次全绿只能说明这次没有抖动, 不能证明无竞态; 变异冒烟 (`scripts/mutation_smoke.py`)
  才是"用例有判定力"的门禁。
- 编译生产源时用了 `-nowarn` (只为让日志可读), 不影响生成代码。

## 结论

- `TcpExitSelectionTest`: **PASS** (6/6)。
- `MultiExitCallbackTest`: **PASS** (1/1)。
- `TcpConnectionLifecycleTest`: **PASS** (5/5)。
- 本轮**未发现真实 bug**: 三个套件对当前工作区源码全绿 (连续 3 次, 共 12 用例/次), 无断言失败、无异常。
  首次运行的两条失败已定位为缺少 `android.jar` 的验证环境问题, 补齐后消失。
