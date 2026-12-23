# 纯 JVM 套件验证 · 流 L112 (ConnectingStatusTest · PeakRateWindowTest · DurationFormatTest · ResourceProfileViewModelTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-112`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 378 个未提交改动条目 (仓库被其它流并发修改), 本报告只对下表哈希负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 或已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose 编译器插件 | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` (inline mock maker) + `org.mockito.kotlin:mockito-kotlin` (Byte Buddy 1.14.15, Objenesis 3.3) | 5.12.0 / 5.4.0 |
| Lifecycle | `androidx.lifecycle:lifecycle-viewmodel(-ktx)` (`ViewModel`/`viewModelScope`) | 2.9.1 |
| Hilt 注解 | `com.google.dagger:hilt-android` (`@HiltViewModel`/`@ApplicationContext`), `javax.inject:javax.inject` | 2.60.1 / 1 |
| Android 平台 jar (编译) | `platforms/android-37.0/android.jar` (SDK, 来自 `local.properties` 的 sdk.dir) | compileSdk 37 |
| Android 平台 jar (运行) | AGP 的可 mock `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6…/transformed/android.jar`, 等价 `testOptions.unitTests.isReturnDefaultValues = true`) | AGP 9.3.1 产物 |

依赖 classpath 是从上一次真实构建的 resolved debug-unit-test 依赖图 (lint model `debug-artifact-dependencies.xml`) 重建的 94 条依赖 jar (编译时另加 SDK `android.jar`) / 118 条 runtime jar 列表 (AAR 已抽出 `classes.jar`), 全部在缓存中命中, 无任何下载。编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j`、`org.jetbrains:annotations`。

**手写 stub (只两个, 都是 AGP 生成物, 无任何 Android/Hilt/Room 类替身)**:

| Stub | 为什么需要 | 保真度 |
|---|---|---|
| `cn.srv0.sshinjector.R` | AGP 生成的资源类; `MainViewModel.kt` 引用 `R.string.*` | 由缓存 `R.txt` (706 个 app-local 符号) ∪ 当前 `res/` 树重新生成, 共 **707 个符号 / 6 个类型** (string/xml/mipmap/style/drawable/color), id 确定且全局唯一; 资源内容本身不加载 |
| `cn.srv0.sshinjector.BuildConfig` | AGP 生成; `MainViewModelSession.kt` / `StrictModeReporter.kt` 引用 `BuildConfig.DEBUG` | 只保证 `DEBUG = true`, 其余字段为占位常量 |

**步骤** (全量主源编译 + 测试编译 + JUnit 运行):

1. **生产源编译** → `classes-main/`: 工作树里**全部 292 个** `app/src/main/java/**/*.kt` (不是只挑本套件的闭包), `-no-stdlib -no-reflect -jvm-target 17 -Xplugin=<compose plugin> -classpath <src.cp + r-out>`; **exit 0, 0 error, 2 warning** (均为 `PacketProcessor.kt:157/183` 已知的 `ParsedPacket?` 平台可空性提示), **1636 个 class**。
2. **测试源编译** → `classes-test/`: 4 个套件 + 2 个共享 helper (`testing/MainDispatcherRule.kt`、`testing/ViewModelTestSupport.kt`), `-Xfriend-paths=classes-main` (等价 Gradle 同模块测试对 `internal` 的可见性); **exit 0, 0 error, 0 warning**, 34 个 class。
3. **运行**: `java -cp <classes-test:classes-main:r-out:mockable android.jar:runtime.cp> org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.viewmodel.<Suite>`。运行 classpath **刻意不含** `kotlinx-coroutines-android`, 于是 `Dispatchers.Main` 就是 `MainDispatcherRule` 通过 `Dispatchers.setMain` 安装的 `StandardTestDispatcher` (标准 JVM 单测语义)。

## Suites

| 测试类 | 用例数 (`@Test` 清点 = JUnit 执行数) | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.viewmodel.ConnectingStatusTest` | 3 | `ui/viewmodel/ConnectingStatus.kt` (`clearConnectingStatus`) | JUnit |
| `cn.srv0.sshinjector.ui.viewmodel.PeakRateWindowTest` | 10 | `ui/viewmodel/MainViewModelSession.kt` (`reducePeakRate`/`resetPeakRateWindow`/`PeakRateResult`) + `MainViewModel.kt` (companion `PEAK_RATE_WINDOW_MS`/`PEAK_RATE_MIN_SPAN_MS`) | JUnit |
| `cn.srv0.sshinjector.ui.viewmodel.DurationFormatTest` | 8 | `MainViewModel.kt` (companion `formatDuration`) | JUnit |
| `cn.srv0.sshinjector.ui.viewmodel.ResourceProfileViewModelTest` | 12 | `ui/viewmodel/ResourceProfileViewModel.kt`, `domain/vpn/ResourceLimits.kt`, 以及 `SettingsDataStore`/`AppUsageStore`/`AppUidLabels`/`AppCategoryClassifier`/`AppLimitOverride`/`AppUsageSummary` 等真实类型 (Android/重依赖用 mock) | JUnit, Mockito + mockito-kotlin, coroutines core/test, lifecycle-viewmodel, Hilt 注解, android.jar, `testing/MainDispatcherRule.kt` + `testing/ViewModelTestSupport.kt` |

四个测试文件里**没有** `@Ignore` / `Assume.`, 不存在被静默跳过的用例。用例清单:

- `ConnectingStatusTest`: 只清目标服务器; 无 pending 服务器时 map 原样; 未知 id 是 no-op。
- `PeakRateWindowTest`: 空窗口基线; 单样本无速率; 1s 窗口裁剪边界 (恰好 1000ms 不裁); 最短跨度 500ms; 整窗平均而非最后一帧; 整数截断; 峰值只增不减; 上下行任一计数器回退清窗; reset 清窗与峰值。
- `DurationFormatTest`: 负值 (含 `Long.MIN_VALUE`) 恒 `-`; 亚秒截断; 秒/分/时/天边界; 天格式切换; 混合值; `Long.MAX_VALUE` 不溢出; 输出字符集 (显式 `Locale.ROOT`)。
- `ResourceProfileViewModelTest`: init refresh 发布档位/配额/cap/标签/行; CUSTOM 档应用已存自定义上限; 预设档忽略自定义值; 自定义连接数夹取到 32..`SshIoDispatcher.MAX_THREADS`; 分类滑块归一化到 100 并置手动标志; 重置配额回默认; 畸形 CSV 回退; 限制编辑动作的 clear 标志; 保存后刷新行; 安装应用选择器 (过滤/去重/排序/单次加载/失败可重试); 分析应用/撤销快照。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ConnectingStatusTest` | OK | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, 三次 0.008s 级 |
| `PeakRateWindowTest` | OK (与主源同一次编译) | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)`, 三次 ~0.024s |
| `DurationFormatTest` | 同上 | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)`, 三次 ~0.06s |
| `ResourceProfileViewModelTest` | 同上 | 12 | 0 | 0 | 0 | PASS — `OK (12 tests)`, 首次 2.036s, 三次全绿 |

每条套件连续运行 **3 次**, 12 次运行全部 `OK`, 退出码全为 0。合计 **33/33** 用例通过。`ResourceProfileViewModelTest` 的耗时来自其真实 `Dispatchers.Default` 段的有界 (5s) 等待, 不是 sleep。

**源码快照 (SHA-256)**:

| 文件 | SHA-256 |
|---|---|
| `ui/viewmodel/ResourceProfileViewModelTest.kt` (测试) | `6e67b3452c8a4f4319beeba921187bd5dfd60e6cb0d8144ae8aa936f6e9011cd` |
| `ui/viewmodel/ConnectingStatusTest.kt` (测试) | `09e6db22b88c97f94a0d3317b549c4fc0a221feefaa6ee0c2d85f3085f2843ea` |
| `ui/viewmodel/PeakRateWindowTest.kt` (测试) | `9f7e3f2ef7cbaca75817b874c7bdeaa15c05e17814bacab4f46c3b235fed5196` |
| `ui/viewmodel/DurationFormatTest.kt` (测试) | `0258f8664f591468fe5c15d88b68dae681f429e9c0486277543c85fa5c8df03c` |
| `ui/viewmodel/MainViewModel.kt` | `9e59df6f16887c0dafc287aa545614c758788b4f0f789ad3ee37ed24a4547dbe` |
| `ui/viewmodel/MainViewModelSession.kt` | `0855788af4c0c67ad7aac2f0100d90adde744db80f323041e844463f740c00ca` |
| `ui/viewmodel/ConnectingStatus.kt` | `46b6db139e9ef37c88836a58f6140bd7b55aca43b6afbbd6a75071476e48b5c6` |
| `ui/viewmodel/ResourceProfileViewModel.kt` | `599abf61bfa6bb93e75964e7e09845e1ae167be138edcdf16c63f1dd3be2c20d` |
| `domain/vpn/ResourceLimits.kt` | `cc55f566f38849bb9ebe9616f98f6a4ef30a5720fdded625eac7dcb7fca4a4c1` |

## Failures

无。33 个用例全绿 (失败/错误/跳过均为 0), 因此不存在"首个失败"。

(过程记录: 唯一一次非零退出是我第一次测试编译时漏放 SDK `android.jar`, 报 `unresolved reference 'content'` 等 40 余条**编译**错误; 补上后 0 error。它不是用例失败, 也不涉及任何产品断言。)

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。运行用的 `android.jar` 是 AGP 的 mockable 版本 (方法体返回默认值, 如 `Looper.getMainLooper()` 为 null); 没有 Robolectric、没有 instrumentation、没有真机。
- **没有 Gradle**: 依赖 classpath 是上一次构建的 resolved 图快照, 不是现场解析; 没有 KSP/Hilt/Room 代码生成 (`R` 与 `BuildConfig` 是仅有的两个生成物 stub); 没有 JUnit XML 报告与测试过滤; 也没有 ktlint/detekt/lint/覆盖率/变异门禁。这不代表全仓其余 ~950 个用例。
- **Mockito 是 inline mock maker**: `Context`/`PackageManager`/`ResolveInfo` 等 Android 类型是对 mockable jar 的 mock, 只能证明被测代码与它们的**交互契约**, 不代表真实框架行为。
- **`ResourceProfileViewModelTest` 依赖墙钟**: ViewModel 内部 `withContext(Dispatchers.Default)` 段由真实线程执行, 测试用有界 (5s `withTimeout`) 的 `awaitState` 等待; 设计上对机器速度不敏感 (慢只会更晚满足), 但不是长时间压测。虚拟时间与真实时间两套时钟并存见该文件 KDoc。
- **工作树是并发修改中的状态**: 验证期间仓库有 378 个未提交改动条目 (`MainViewModel.kt` 今天 14:41 仍被另一条流改过), 本报告只对上面的哈希负责; 之后的改动可能改变结论。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 只影响可见性检查, 不影响生成代码。
- **主源是全量编译但不是全量验证**: 292 个主源文件全部编译通过, 但只有这 4 条套件被运行。

## 结论

- `ConnectingStatusTest`: **PASS** (3/3, 三次)。
- `PeakRateWindowTest`: **PASS** (10/10, 三次)。
- `DurationFormatTest`: **PASS** (8/8, 三次)。
- `ResourceProfileViewModelTest`: **PASS** (12/12, 三次)。
- 合计 **33/33 PASS**。**未发现真实 bug**: 无断言失败、无异常、无跳过。
