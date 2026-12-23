# 纯 JVM 套件验证 · 流 244 (MultiExitViewModel / MultiExitRulesViewModel / SuggestionReviewViewModel)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-12` (含 `build.sh`、编译日志与每次运行的 JUnit 输出)。
> 源码快照 = 执行时刻的工作区, HEAD `391efd8`; 三个测试文件本身是未提交的工作区修改 (`git status` 显示 ` M`), 所以全部从源码重编, 不复用旧 class。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `-test-jvm` / `-android` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` (经 byte-buddy 1.14.15 + objenesis 3.3, inline mock maker) | 5.4.0 / 5.12.0 |
| Compose 编译器插件 | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (生产源含 Compose UI) | 2.4.20 |
| Android API | `platforms/android-37.0/android.jar` | compileSdk 37 |
| 资源符号 | 用 SDK `build-tools/37.0.0/aapt2` 从当前 `app/src/main/res` 重新生成 `R.java` | AGP 37.0.0 同代 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`, 不进被测代码/测试的 classpath):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`,
`kotlin-reflect 2.3.20`, `annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

**依赖 classpath 的来源**: 从上次 Gradle 构建留下的 unit-test lint 模型
(`app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml`)
解析出 **135 个已解析 jar** (含 `debugUnitTest` 的全部 implementation/testImplementation 依赖及其 AAR 解包产物),
135 个全部存在。它给出上次构建实际使用的精确版本组合, 不需要手工猜版本。

**为什么不复用上次构建的编译产物**: 三个测试文件在当前工作区已被修改, 且本波次多个流并发改源码;
旧 `.class` 不一定对应当前源码, 直接跑等于验证旧代码。因此:

1. **资源符号**: `strings.xml` 自上次构建后有改动, 旧 `R.jar` 可能缺字段 → 用 `aapt2 compile --dir app/src/main/res`
   + `aapt2 link` (manifest 注入 `package="cn.srv0.sshinjector"`, `-I android.jar`) 重新生成并 `javac` 成 `R` classes。
2. **生产源**: `app/src/main/java` 全部 **290 个 `.kt`** + KSP 生成的 5 个 Room `*_Impl.kt` (`app/build/generated/ksp/debug/kotlin`)
   从源码重编, 共 **295 个源文件 → exit 0**。classpath = 135 jar + `android.jar` + 上次构建的 javac 生成 Java
   (`Hilt/Dagger/Room` 组件与 `BuildConfig`) + 新生成的 `R` classes。
   编译参数: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn -Xplugin=<compose plugin>`。
   仅 2 条既有警告 (`PacketProcessor.kt:157/183` 的 Java 类型可空性 mismatch), 0 error。
3. **测试源**: 3 个被测套件 + 它们直接依赖的测试基建 `testing/MainDispatcherRule.kt`、`testing/ViewModelTestSupport.kt`
   (提供 `cancelAndDrain`) 共 5 个文件 → exit 0, 0 error。额外 `-Xfriend-paths=<classes-main>`
   (等价 Gradle 同模块测试对 `internal` 的可见性)。
4. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <classes-test:classes-main:android-stub:r-classes:generated-javac-classes:android.jar:135 jars> org.junit.runner.JUnitCore <suite>`。
   加 `-ea` 对齐 Gradle `Test` 默认开启 assertions 的行为; `-XX:+EnableDynamicAgentLoading` 是 JDK 17 上 Mockito inline mock maker 自挂 agent 所需。

**唯一 Android stub (已记录)**: `android.util.Log` (同签名 no-op, 覆盖生产代码实际使用的 `d/e/i/w/isLoggable` 及 `(String,String,Throwable)` 重载),
放在 runtime classpath 上 `android.jar` **之前**。原因: `android.jar` 方法体是抛 `RuntimeException("Stub!")`, 而本机没有 AGP 的
mockable jar (`isReturnDefaultValues = true`), 生产代码确实调用 `Log.*`。没有其它 stub。

## Suites

| 测试类 | 生产面 | 依赖 |
|---|---|---|
| `cn.srv0.sshinjector.ui.screen.routing.MultiExitViewModelTest` | `MultiExitViewModel` (DNS 模式支持矩阵、行映射、出口变更闸门、规则联动、启用/禁用副作用、重连提示) | JUnit + coroutines-test + Mockito(kotlin); **真实** `RoutingTableStore`/`RoutingRuleEditor`, 假 `RoutingTextStore`/`ProxyExitStore`/`ServerStore`, mock `SettingsDataStore`/`VpnController`/`TunnelManager`; 基建 `MainDispatcherRule` + `cancelAndDrain` |
| `cn.srv0.sshinjector.ui.screen.routing.MultiExitRulesViewModelTest` | `MultiExitRulesViewModel` (issues/unresolved/tooMany 重算、简单↔高级模式矩阵、保存在途快照) | JUnit + coroutines-test + Mockito(kotlin); **真实** `RoutingRuleEditor`, 假 `RoutingTextStore`/`ProxyExitStore`, mock `SettingsDataStore`/`InstalledAppsSource`; 基建 `MainDispatcherRule` |
| `cn.srv0.sshinjector.ui.screen.settings.SuggestionReviewViewModelTest` | `SuggestionReviewViewModel` (默认勾选、新条目自动勾选、只应用勾选项且写成功后才移除、撤销用应用前快照) | JUnit + coroutines-test + Mockito(kotlin); mock `StatsSuggestionStore`/`StatsListApplier`; 基建 `MainDispatcherRule` |

用例数按源码 `@Test` 注解清点: 7 + 6 + 5 = 18, 与 JUnit 实际执行数逐一相符。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `MultiExitViewModelTest` | OK | 7 | 0 | 0 | 0 | PASS (`OK (7 tests)`; 独立重复 3 次全绿) |
| `MultiExitRulesViewModelTest` | OK | 6 | 0 | 0 | 0 | PASS (`OK (6 tests)`; 独立重复 3 次全绿) |
| `SuggestionReviewViewModelTest` | OK | 5 | 0 | 0 | 0 | PASS (`OK (5 tests)`; 独立重复 3 次全绿) |
| 合并运行 (JUnitCore 同时装载三类) | OK | 18 | 0 | 0 | 0 | PASS (`OK (18 tests)`, 1.878s) |

每个套件单独运行 3 轮、合并 1 轮, 共 4 轮全部一致 (18/18), 无抖动。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **不是 Gradle/AGP 的测试配置**: 依赖 classpath 来自上次构建的 lint 模型; 若本轮 `app/build.gradle.kts` 又增删了依赖,
  这里可能落后一版 (无 Gradle 可核对)。已解析的 135 个 jar 全部存在。
- **生成 Java 来自上次构建**: Hilt/Dagger/Room 的 Java 产物与 `BuildConfig` 用旧输出, 只有 Kotlin 源 (含全部被验证的 ViewModel 与其依赖)
  是新编译的; `R` 用当前资源经 aapt2 重新生成。这三个套件都不构建 Hilt 图, 只对接口/最终类做 Mockito mock。
- `-Xfriend-paths` 是对 Gradle `internal` 可见性的近似, 不是真实模块配置。
- `android.util.Log` 是 stub; 其它 Android 框架类都是 `android.jar` 的空壳, 只经 Mockito 使用。没有 Robolectric, 不验证真实 Android 行为。
- 三个套件里 `MultiExitViewModelTest` 有真实线程等待 (`init` 的 combine 带 `flowOn(Dispatchers.Default)`, `withTimeout` 按真实时间计),
  结果依赖机器调度; 本机 4 轮全绿, 但不能证明任意 CI 机器零抖动。
- 验证的源码快照 = 执行时刻的工作区 (多流并发编辑中), 不是某个 commit; 三个测试文件当时为未提交修改, 快照哈希 (sha256 前 16 位):
  `MultiExitViewModelTest 645a1a34193251dc` / `MultiExitRulesViewModelTest 93bd57171048adfd` / `SuggestionReviewViewModelTest a561afd9f4c17f48`,
  对应生产源 `MultiExitViewModel b87ebca0f383f586` / `MultiExitRulesViewModel bd44f81e88cb8fc0` / `SuggestionReviewViewModel af0a5d7497ec6752`。
- 只验证这三个套件, 不代表全仓用例; 未跑覆盖率、变异测试、ktlint/detekt/lint。

## 结论

- `MultiExitViewModelTest`: **PASS** (7/7)。
- `MultiExitRulesViewModelTest`: **PASS** (6/6)。
- `SuggestionReviewViewModelTest`: **PASS** (5/5)。
- 本轮**未发现真实 bug**: 三个套件对当前工作区源码全绿, 无断言失败、无异常、无跳过。
