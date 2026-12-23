# 纯 JVM 套件验证 · 流 L151 (`MultiExitViewModelTest` / `MultiExitRulesViewModelTest` / `MultiExitRulesSaveTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l151-verify`
> (`tools.sh`、`compile_main.sh`、`compile_test.sh`、`run.sh`、`mutate.sh`、`logs/`)。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`, 工作树里有其它并发流的未提交改动, 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧 class。

被测文件与直接相关源码 (SHA-256, 前 16 位; git 状态列见 `git status --porcelain`):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/test/.../ui/screen/routing/MultiExitViewModelTest.kt` | `645a1a34193251dc` | 已修改 (未提交) |
| `app/src/test/.../ui/screen/routing/MultiExitRulesViewModelTest.kt` | `93bd57171048adfd` | 已修改 (未提交) |
| `app/src/test/.../ui/screen/routing/MultiExitRulesSaveTest.kt` | `0018b2bf929d3010` | 干净 |
| `app/src/main/.../ui/screen/routing/MultiExitViewModel.kt` | `b87ebca0f383f586` | 干净 |
| `app/src/main/.../ui/screen/routing/MultiExitRulesViewModel.kt` | `bd44f81e88cb8fc0` | 干净 |
| `app/src/main/.../ui/screen/whitelist/InstalledApp.kt` | `23eb553f990b8c8f` | 干净 |
| `app/src/main/.../ui/screen/whitelist/InstalledAppsSource.kt` | `765f3b907fbc57bf` | 干净 |
| `app/src/main/.../data/local/preferences/SettingsDataStore.kt` | `e04f3f0832d2dd73` | 干净 |
| `app/src/main/.../domain/usecase/VpnController.kt` | `c2148a5d04301057` | 已修改 (未提交) |
| `app/src/main/.../domain/vpn/tunnel/TunnelManager.kt` | `9fdc94568ff20765` | 已修改 (未提交) |
| `app/src/test/.../testing/MainDispatcherRule.kt` | `6b7e185b8b9c334e` | 已修改 (未提交) |
| `app/src/test/.../testing/ViewModelTestSupport.kt` | `7c9bdc218078afba` | 未跟踪 (新文件) |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`)、本地 Android SDK 与上次本地构建的两个 AGP 生成物, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 (项目 pin) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 |
| ViewModel 基类 | `androidx.lifecycle:lifecycle-viewmodel` / `lifecycle-viewmodel-ktx` (`classes.jar` 从 AAR 解出) | 2.9.4 |
| Hilt 注解 | `com.google.dagger:hilt-android` 的 `classes.jar` (`@HiltViewModel`) + `dagger` / `hilt-core` | 2.60.1 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 运行期 Android API | AGP 的 mockable `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6…/transformed/android.jar`, 框架方法返回默认值而不是 `Stub!`) | 上次构建产物 |
| 资源类 `R` | `app/build/intermediates/compile_and_runtime_r_class_jar/debug/processDebugResources/R.jar` (带真实 id) | 12-23 14:05 |
| `BuildConfig` | `app/build/generated/source/buildConfig/debug/cn/srv0/sshinjector/BuildConfig.java` (javac 编译) | 上次构建产物 |
| 依赖 classpath | Gradle 缓存里每构件一个版本的 **380** 项 (289 个普通 jar + 91 个从 AAR 解出的 `classes.jar`) + `android.jar` + `R.jar` | 逐条核对存在 |

**零手写 stub**: 没有任何手写的 Android/Hilt/生产类替身。`R` 与 `BuildConfig` 是 AGP 生成的构建产物 (不是手写代码), `android.util.Log` 等框架类直接来自 `android.jar` (编译) / mockable `android.jar` (运行)。`VpnController`、`SettingsDataStore`、`TunnelManager`、`InstalledAppsSource` 全部是**真实生产源**, 由用例用 Mockito mock。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译额外加 `-Xfriend-paths=<classes-main>` (等价于 Gradle 同模块测试对 `internal` 的可见性)。

步骤 (两段构建 + 多次运行):

1. **生产源编译** → `classes-main/` (**206 个文件 → 1016 个 class**, 退出码 0): `app/src/main/java` 全部非 UI 源码, 除 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`), 外加 4 个 UI 文件 (`MultiExitViewModel.kt`、`MultiExitRulesViewModel.kt`、`InstalledApp.kt`、`InstalledAppsSource.kt`)。两个 ViewModel 的真实闭包 (`RoutingTableStore`/`RoutingRuleEditor`/`ExitRuleParser`/`SimpleRoutingPolicyCodec`/`SettingsDataStore`/`VpnController`/`TunnelManager` …) 全在其中。
2. **测试源编译** → `classes-test/` (**5 个文件 → 54 个 class**, 退出码 0, 0 warning): 三个套件 + `testing/MainDispatcherRule.kt` + `testing/ViewModelTestSupport.kt` (`cancelAndDrain`)。
3. **运行**: `java -ea -cp <classes-test:classes-main:classes-buildconfig:R.jar:mockable-android.jar:依赖…> org.junit.runner.JUnitCore <测试类…>`。

命令 (essence; 完整脚本在产物目录):

```bash
./compile_main.sh   # K2JVMCompiler: 206 个生产源 + R.jar + BuildConfig → classes-main (1016 class)
./compile_test.sh   # K2JVMCompiler: 3 个套件 + 2 个测试支撑文件 → classes-test (54 class)
./run.sh cn.srv0.sshinjector.ui.screen.routing.MultiExitViewModelTest \
         cn.srv0.sshinjector.ui.screen.routing.MultiExitRulesViewModelTest \
         cn.srv0.sshinjector.ui.screen.routing.MultiExitRulesSaveTest
```

`-verbose:class` 复核: 运行时加载的 `MultiExitRulesUiState` / `MultiExitRulesViewModelKt` 来自本次新编译的 `classes-main/`, 不是旧构建产物。

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.screen.routing.MultiExitViewModelTest` | **7** | `MultiExitViewModel.kt`: DNS 模式 → `supported`/`unsupportedReason` 矩阵、出口行映射 (服务器名/引用规则数/运行态快照)、新增出口上限与失败文案映射、出口变更闸门 (活跃连接时拒绝改名/删除且不写库)、改名/删除联动规则文本、启停出口的副作用、连接中打开多出口的"需重连"提示 | 真实 `RoutingTableStore`/`RoutingRuleEditor`, 假 `RoutingTextStore`/`ProxyExitStore`/`ServerStore`, Mockito(kotlin) mock 的 `SettingsDataStore`/`VpnController`/`TunnelManager`, 协程 test 虚拟时间 + 对 `flowOn(Dispatchers.Default)` 的有界真实等待 (2s) |
| `cn.srv0.sshinjector.ui.screen.routing.MultiExitRulesViewModelTest` | **6** | `MultiExitRulesViewModel.kt`: `updateText` 重算 issues/unresolved/tooMany/network 标志、512 行上限边界、简单↔高级模式切换不丢文本、可表达文本往返不产生 dirty、保存期间继续输入不被旧快照覆盖、非法域名添加 no-op | 真实 `RoutingRuleEditor`/`RoutingTableStore`/`ExitRuleParser`/`SimpleRoutingPolicyCodec`, 假 `RoutingTextStore`/`ProxyExitStore`, Mockito mock 的 `SettingsDataStore`/`InstalledAppsSource`, `MainDispatcherRule` 虚拟时间 + `CompletableDeferred` 写闸 |
| `cn.srv0.sshinjector.ui.screen.routing.MultiExitRulesSaveTest` | **2** | `MultiExitRulesUiState.afterSave`: `savedText` = 本次落库内容, `text` 保留最新输入, `dirty`/`canSave` 派生 | 纯 JVM: Kotlin 标准库 + JUnit4 |

用例数按 `@Test` 注解清点 (7 + 6 + 2 = 15), 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `MultiExitViewModelTest` | OK (exit 0) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 0.731s |
| `MultiExitRulesViewModelTest` | OK (exit 0) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)`, 0.689s |
| `MultiExitRulesSaveTest` | OK (exit 0) | 2 | 0 | 0 | 0 | PASS — `OK (2 tests)`, 0.004s |
| **合并一次运行** (`JUnitCore` 同时装载三类) | OK | **15** | 0 | 0 | 0 | `OK (15 tests)` ×3 轮 (1.345s / 1.567s / 0.931s) |

- 三个套件合并连跑 **3 轮全部 OK**, 无抖动 (`MultiExitViewModelTest` 含对真实线程的有界等待 2s, 但 3 轮都在亚秒级完成)。
- 生产源编译仅 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与这三个套件无关; 测试源编译 0 warning。
- 运行时有 Mockito inline mock maker 在 JDK 17 上自附加 agent 的 JVM 提示 `Sharing is only supported for boot loader classes…`, 无失败。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 变异文件单独编译后放在 classpath 最前):

| 变异 | 结果 |
|---|---|
| `MultiExitRulesUiState.afterSave` 退回老实现 (`copy(savedText = savedText, text = savedText)`, 即用旧快照覆盖最新输入) | `MultiExitRulesSaveTest`: `Tests run: 2, Failures: 1` — 首个失败 `after save keeps the newest text and marks only the saved content as clean` 红 |
| `MultiExitViewModel.renameExit` 的繁忙闸门 `if (isExitBusy(from))` → `if (false)` | `MultiExitViewModelTest`: `Tests run: 7, Failures: 1` — 首个失败 `rename and delete are refused while the exit has active connections` 红 |
| `MultiExitRulesViewModel.save` 的 `latest.afterSave(savedText)` → `latest.afterSave(latest.text)` | `MultiExitRulesViewModelTest`: `Tests run: 6, Failures: 1` — 首个失败 `save in flight is not clobbered by later typing` 红 |

三条变异各自被**对应的那一条**用例抓住, 说明三个套件不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败" (变异自检里的失败是刻意注入的, 不是产品代码的问题, 见上表)。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时; 无 Robolectric、无真机、无 Hilt 容器。`android.jar` 只提供 API 37 的类型面, 运行期用 AGP mockable jar (框架方法返回默认值); 被 mock 的 `SettingsDataStore`/`VpnController`/`TunnelManager`/`InstalledAppsSource` 的真实 Android 方法一次都没有执行。
- **不是全量模块编译**: 只编译了这三个套件的闭包 (206 个生产源 + 5 个测试源); `ui/**` 的其余页面、5 个 UI 装配文件、`app/src/test` 里其余 900+ 用例都未编译、未运行。
- **工作树是脏的**: HEAD `391efd8`; 其它并发流仍在改 `domain/**`、`ui/**`、`testing/**` (本流涉及的 `VpnController.kt`、`TunnelManager.kt`、`MainDispatcherRule.kt` 与两个 ViewModel 测试文件也在其中, 见哈希表)。结论只描述编译那一刻的树; 源码再变必须重跑。
- 依赖 classpath 是从 Gradle 缓存按"每构件一个版本 (项目声明优先, 否则最高稳定版)"启发式拼装的, 不是 Gradle 依赖图解析; `kotlin-reflect` 是缓存里最高的 2.3.20。其它构件若有版本偏差这里不会发现。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- Mockito 以 inline mock maker 在 JDK 17 上自附加 agent 运行; `MultiExitViewModelTest` 对 `flowOn(Dispatchers.Default)` 的等待是有界的 (2s 超时即失败), 在极慢的机器上仍可能抖动 (本次 3 轮全绿)。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表三处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。

## 结论

- `MultiExitViewModelTest`: **PASS (7/7)**。
- `MultiExitRulesViewModelTest`: **PASS (6/6)**。
- `MultiExitRulesSaveTest`: **PASS (2/2)**。
- 合并运行: **PASS (15/15)**, 3 轮一致; 3 条关键变异均被捕获。
- 本轮**未发现真实 bug**: 当前工作区源码下, 多出口页的 DNS 模式矩阵、行映射、出口变更闸门与规则联动, 规则编辑器的解析/模式往返/保存在途快照纪律, 以及 `afterSave` 的合并语义全部符合套件断言, 无断言失败、无异常、无跳过。
