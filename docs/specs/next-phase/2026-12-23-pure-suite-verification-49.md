# 纯 JVM 套件验证 · 流 54 (`MainViewModelFormatTest`)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-54`
> (`build-run.sh`、`logs/compile-main.log`、`logs/compile-test.log`、`logs/run-junit.log`)。
> 源码快照 = 执行时刻的工作区, HEAD `391efd8`; `MainViewModel.kt` 与 `StatusDisplay.kt` 是未提交的工作区修改 (`git status` 显示 ` M`), 本次按工作区原文编译。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`)、已安装的 Android SDK 与上次 Gradle 构建的中间产物, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` (byte-buddy 1.14.15 + agent + objenesis 3.3, Mockito 5 默认 inline mock maker) | 5.12.0 / 5.4.0 |
| 协程 | `kotlinx-coroutines-core-jvm` (只用于 ViewModel stub 的签名) | 1.10.1 |
| Android API | `platforms/android-37.0/android.jar` | compileSdk 37 |
| 资源类 `R` | `app/build/intermediates/compile_and_runtime_r_class_jar/debug/processDebugResources/R.jar` (带真实 id) | 12-23 14:05 生成 |
| 其余模块类 | 上次 Gradle 构建的 debug 主源码输出 `app/build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs` | 12-23 14:21 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`): `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -Xfriend-paths=<旧类目录>` (测试趟另加新类目录), `-classpath <stdlib:旧类目录:R.jar:android.jar:coroutines:...>`。

**两趟编译, 全部 exit 0, 无任何编译诊断**:

1. **主源码趟**: 3 个小 stub 源 + **当前工作区的 4 个真实生产文件**同趟编译到 `main-out`:
   `ui/viewmodel/MainViewModel.kt`、`ui/StatusDisplay.kt`、`domain/model/DomainModels.kt`、`ui/component/ByteSizeText.kt`。
2. **测试趟**: `app/src/test/java/cn/srv0/sshinjector/MainViewModelFormatTest.kt`, classpath 最前是第 1 趟的 `main-out`。

运行方式 (**cwd 必须是 `app/`** —— 套件按相对路径 `src/main/res` 解析真实资源):

```bash
cd app/
java -cp <test-out:main-out:旧类目录:R.jar:android.jar:stdlib:coroutines:junit:hamcrest:mockito…> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.MainViewModelFormatTest
```

**手写 stub (全部在仓库外临时目录, 未改动任何真实文件; 没有 stub 任何被测生产类)**:

| stub | 原因 |
|---|---|
| `androidx.lifecycle.ViewModel` (open class) + `viewModelScope` 扩展 (只有签名, 取值即抛) | `MainViewModel` 的父类与扩展属性。本套件从不构造 `MainViewModel`, 所以 `viewModelScope` 不会被求值 |
| `dagger.hilt.android.lifecycle.HiltViewModel` / `dagger.hilt.android.qualifiers.ApplicationContext` 注解 | Hilt 注解只是装饰; 真实注解在 `hilt-android-2.60.1` |

`javax.inject.Inject` / `androidx.annotation.StringRes` 用缓存里的真实 jar; `android.util.Log`、`Context` 等直接来自 `android.jar` (Log 在本套件执行的路径上一次都没被调用)。

> **装配教训 (不是产品缺陷)**: 首次运行用了 `compile_r_class_jar/.../R.jar` —— 它的字段是**非 final 的声明, 运行时全部为 0**, 于是 `R.string` 反射表塌成一个 id, 7 个用例假失败 (文案全变成 "一键服务器配置")。换成 `compile_and_runtime_r_class_jar/.../R.jar` (带真实 id) 后全绿。这与 AGENTS.md 里"R 字段非 final"的形态一致, 判读一个零 id 的 R 时别把失败归给被测代码。

## Suite

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.MainViewModelFormatTest` | `ui/viewmodel/MainViewModel.kt` (`formatBytes`/`formatDuration`/`buildStatusDisplay`/`nextDnsMode`/`dnsModeLabel`), `ui/StatusDisplay.kt`, `domain/model/DomainModels.kt` (`HealthStep`/`ConnectStage`/`VpnState`), `ui/component/ByteSizeText.kt`; `DNS_MODE_*` 常量来自 `domain/vpn/DnsTransportPolicy.kt` (上次构建产物) | JUnit4 + Mockito(kotlin) + JDK DOM (`DocumentBuilderFactory`) + 真实 `app/src/main/res/values*/strings.xml`; 其余模块类链接上次 Gradle 构建输出 |

用例数按源码 `@Test` 注解清点 = **17**, 与 JUnit 实际执行数一致。文件里没有 `@Ignore`、没有 `Assume.`、没有动态过滤。
覆盖: 字节/时长格式化 (含负数与天档), 状态文案映射 (`Connected` 已验证/验证中/降级、`Failed`/`Disconnected` 带步骤、`Connecting` 的五个 `ConnectStage`、失败步骤优先于阶段), `HealthStep`/`ConnectStage` 的 `labelRes` 逐枚举显式映射, 全部 label 经真实 `strings.xml` 可解析, DNS 模式四态循环与互异文案 (含未知模式回退), ViewModel 一次性消息 key 在默认资源与 en/ru/zh-rCN 四语种齐全。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `MainViewModelFormatTest` | OK (两趟均 exit 0, 无诊断) | 17 | 0 | 0 | 0 | PASS — `OK (17 tests)`, 两轮独立运行 0.984s / 1.312s 一致 |

`-verbose:class` 复核: 运行时加载的 `MainViewModel` / `MainViewModel$Companion` / `MainViewModelKt` / `StatusDisplay` 全部来自本次新编译的 `main-out`, 不是旧构建产物。

## Failures

无。17 个用例 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。(首轮 7 个失败是 R.jar 用错导致的装配问题, 见 Toolchain 的"装配教训", 不是被测代码的失败。)

## Limitations

- **hybrid 方案**: 只有被测面 4 个生产文件从当前源码重编; `MainViewModel` 的协作者 (`VpnController`、`SettingsDataStore`、`SshVpnService`、`VpnNetworkMonitor`、`ServerRepository`、`ServerDeleter`、`MainViewModelSessionKt`/`MainViewModelNetworkKt`/`ConnectingStatusKt`、`DnsTransportPolicyKt`) 链接的是 12-23 14:21 的构建产物, 不是当前源码。若它们在 14:21 之后改了签名, 本验证看不到; 但套件实际执行的成员都落在重编的 4 个文件里。
- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行, 无 Robolectric、无真机。`Context` 是 `android.jar` 抽象类上的 Mockito mock, `R` 只是 int 常量 + 测试自己解析 `strings.xml` 文本, 不经过 Android 资源系统。
- **cwd 受限**: 套件自带哨兵, 只在 `app/` 下有意义; 从仓库根运行会按设计失败, 因此只报了 `app/` 的结果。
- **Mockito inline mock maker** 打印一行 "Sharing is only supported for boot loader classes…" 的 JVM 提示, 不是失败。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这一个套件, 不代表全仓其余用例。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数 (本套件不需要 Compose 编译器插件)。

## 结论

- `MainViewModelFormatTest`: **PASS (17/17)**, 两轮独立运行一致。
- 本轮**未发现真实 bug**: 当前工作区的 `MainViewModel.kt`/`StatusDisplay.kt`/`DomainModels.kt`/`ByteSizeText.kt` 在 17 条断言下全绿, 无失败、无异常、无跳过。
