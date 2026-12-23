# 纯 JVM 套件验证 · 流 155 (DomainStatsViewModelTest)

> 2026-12-23 资源泄漏波次, 只读验证流 L171: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-155`
> (`build-hybrid.sh`、`deps.txt`、`fresh-sources.txt`、`logs/compile-fresh.log`、`logs/run-junit.log`)。
> 源码快照 = 执行时刻的工作区, HEAD `391efd8`; 工作区有大量未提交修改 (本套件涉及的 `DomainStatsStore.kt` 16:50 修改、`AppUidLabels.kt` 修改、`DomainStatsViewModelTest.kt` 14:17 修改)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`)、上次 Gradle 构建的中间产物与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `-test-jvm` | 1.10.1 (与 `app/build.gradle.kts` 一致) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` (byte-buddy 1.14.15 + byte-buddy-agent + objenesis 3.3, inline mock maker) | 5.4.0 / 5.12.0 |
| Android API | `platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | 上次构建的 unit-test lint 模型 `app/build/intermediates/unit_test_lint_model/debug/.../debug-artifact-libraries.xml` 解析出的 **134 个 jar** (`deps.txt` 从本波次早前同类验证沿用, 本次逐条复查全部存在) | debugUnitTest 的实际解析结果 |
| 资源/生成类 | `R.jar` (`app/build/intermediates/compile_r_class_jar/debug/...`) | 12-23 14:05 |
| 其余模块类 | 上次 Gradle 构建的 debug 主源码 class 输出 (`app/build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs`) | 12-23 16:43 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`, 不进被测代码 classpath):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=<上次构建的类目录> -classpath <stdlib:134 jars:android.jar:R.jar:旧类目录> -d <out>`。
被测生产源与测试源放在**同一次编译调用**里, 因此 `internal` 声明 (`DomainStatsViewModel` 的 `publishGeneration` / `allRows` / `MAX_APP_LABELS`、`DomainStatsStore` 的 `trimNowForTest` 等) 对测试天然可见。
不需要 Compose 编译器插件 (本套件只涉及 ViewModel/领域逻辑, 不含 `@Composable`)。

**唯一的手写替身是运行期 `android.util.Log`** (同签名 no-op, 覆盖 `d/e/i/v/w/wtf/isLoggable/getStackTraceString/println`), 放在 runtime classpath 最前、`android.jar` 之前: `android.jar` 的方法体抛 `RuntimeException("Stub!")`。**没有任何生产类被 stub 或裁剪。**
运行时 `-XX:+EnableDynamicAgentLoading` 允许 Mockito inline mock maker 在 JDK 17 上自挂 agent。

## Suite

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.screen.settings.DomainStatsViewModelTest` | `ui/screen/settings/` 的 `DomainStatsViewModel.kt` + `DomainStatsActions.kt` + `DomainStatsMembership.kt` + `DomainStatsPublishing.kt` + `DomainStatsRouting.kt` + `DomainStatsUiState.kt` + `AppUidLabels.kt`, `domain/vpn/DomainStatsStore.kt` | JUnit + coroutines-test + Mockito(kotlin); **真实** `DomainStatsStore`/`StatsSuggestionStore`/`RoutingRuleEditor`, mock `SettingsDataStore`/`DomainListManager`/`VpnController`/`DomainIpResolver`/`AppUidProbe`/`AppUidLabels`/`ProxyExitRepository`/`RoutingTableStore`; 基建 `MainDispatcherRule` + `awaitState`/`cancelAndDrain` (`testing/ViewModelTestSupport.kt`) |

测试覆盖: 搜索 300ms debounce (只发布最后一个 query)、发布代际防旧任务覆盖、数据代际 `replaceAllRowsIfCurrent`、
排序/筛选立即发布、空结果保留 store 口径 total、空 store、`MAX_APP_LABELS=64` 应用名预算 (distinct uid 计、重复不占槽、空白 label 占槽、
map 每轮重建)、`resolveRealIp` 单飞/远端成功整对回写/本地回退标记/空结果/异常, 以及一键出口写入、失败与撤销 (原样回写快照)。

用例数按源码 `@Test` 注解清点 = **24**, 与 JUnit 实际执行数逐一相符; 无 `@Ignore`、无 `Assume.`、无动态过滤。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DomainStatsViewModelTest` | OK (exit 0, 0 诊断) | 24 | 0 | 0 | 0 | PASS — `OK (24 tests)` |

独立运行 3 轮, 全部一致: `OK (24 tests)`, 1.072s / 1.827s / 1.353s, 无抖动。
（Mockito inline mock maker 在 JDK 17 上的 "Sharing is only supported for boot loader classes" 一行是 JVM 提示, 不是失败。）

## Failures

无。0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **hybrid 方案的边界**: 本套件相关生产源 (`DomainStats*` 七个文件 + `AppUidLabels` + `DomainStatsStore`, 含 16:50 最后修改、带"计数器在 gate 内复位"改动的 `DomainStatsStore.kt`) 与测试/测试基建全部从**当前工作区源码**重编; 其余模块类链接 12-23 16:43 的 Gradle 编译输出。被 mock 的协作者 (`VpnController`/`SettingsDataStore`/`DomainListManager`/`DomainIpResolver`/`AppUidProbe`/路由与出口类型) 来自该旧输出, 若它们在 16:43 之后改了签名, 本验证看不到。
- **未做全模块源码编译**: 工作区处于资源泄漏波次的并发编辑中间态, 与本套件无关的文件可能尚未收敛; 为了不动仓库任何文件, 没有尝试全量编译。
- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行, 无 Robolectric、无真机。`android.jar` 的方法体是 `Stub!`, `android.util.Log` 为 no-op 替身; 本套件不执行真实 Android 框架代码。
- **并发工作区快照**: 验证的是执行时刻的工作区, 不是某个 commit。快照哈希 (sha256 前 16 位):
  `DomainStatsViewModelTest c3b80dee96148168` / `DomainStatsStore 5aeb80d24cde303c` / `DomainStatsViewModel 6fd7ac698d154430` /
  `AppUidLabels d19f6f1c1814a530` / `MainDispatcherRule 6b7e185b8b9c334e` / `ViewModelTestSupport 7c9bdc218078afba`。换个 checkout 结果可能不同。
- **真实线程等待**: ViewModel 内部 `Dispatchers.Default/IO` 用有界 `awaitState` (5s 真实时间) 等结果, 结果依赖机器调度; 本机 3/3 全绿, 不能证明任意 CI 机器零抖动。虚拟时间只由 `advanceTimeBy` 推进。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余用例。

## 结论

- `DomainStatsViewModelTest`: **PASS** (24/24, 3 轮一致)。
- **未发现真实 bug**: 套件对当前工作区源码全绿, 无断言失败、无异常、无跳过。
