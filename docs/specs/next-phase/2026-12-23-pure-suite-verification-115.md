# 纯 JVM 套件验证 · 流 L113 (`LogLevelLabelsTest` / `ConnectedDurationTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-113`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 其它流的未提交改动, 本报告只对下列哈希负责。

被测的两个测试文件与相关生产源 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../ui/viewmodel/LogLevelLabelsTest.kt` | `ef16e2e53a03545e` |
| `app/src/test/.../ui/viewmodel/ConnectedDurationTest.kt` | `262089ff2ff34206` |
| `app/src/main/.../domain/obs/LogLevel.kt` | `ff86c1f65030f949` |
| `app/src/main/.../ui/viewmodel/LogLevelLabels.kt` | `bf057c0b22013de8` |
| `app/src/main/.../ui/viewmodel/MainViewModelSession.kt` (整文件) | `0855788af4c0c67a` |
| `MainViewModelSession.kt` 第 151–189 行切片 (`DurationAnchor` / `ConnectedDurationResult` / `connectedDuration`) | `dd47d4e774bda852` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 注解 (`@StringRes`) | `androidx.annotation:annotation-jvm` | 1.9.1 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2` (缓存里最新的编译器运行依赖; 被测代码本身不用协程)。
**不需要 android.jar**, 也不需要 `Log` 替身; 唯一的 Java 替身是 `R` (见下)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest:annotation-jvm:classes> -d classes`。
主源与测试源**同一次编译** (同一模块 → `internal` 直接可见, 不需要 `-Xfriend-paths`)。

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.viewmodel.LogLevelLabelsTest` | **3** | `domain/obs/LogLevel.kt`、`ui/viewmodel/LogLevelLabels.kt` (`LogLevel.labelRes()`)、真实 `src/main/res/values{,-en,-ru,-zh-rCN}/strings.xml` | JUnit、JDK (`javax.xml.parsers` / DOM)、`R` 替身 |
| `cn.srv0.sshinjector.ui.viewmodel.ConnectedDurationTest` | **9** | `ui/viewmodel/MainViewModelSession.kt` 的 `DurationAnchor` / `ConnectedDurationResult` / `connectedDuration` (第 151–189 行, 逐字切片) | JUnit、纯 JDK |

用例数按 `@Test` 注解清点 (3 / 9), 与 JUnit 实际执行数逐一相符; 两个文件里都没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。

### 替身与切片 (仅两处, 均已记录)

1. **`cn.srv0.sshinjector.R` (`stub/R.java`, SHA-256 `380940c7a11702cd`)**: AGP 生成的资源类是构建产物, 不在仓库里。手写 Java 替身, 形态照 AGP 输出 (`final class R` + 嵌套 `static final class string`), **只含 `LogLevelLabels.kt` 引用的 5 个 id** (`log_level_info/debug/success/error/warning`, 值互不相同且非 0)。`LogLevelLabelsTest` 只做结构与一致性断言 (`R.string` 字段名 ↔ `strings.xml` 的 `name`), 不比对真实数值。
2. **`MainViewModelSession.kt` 的逐字切片 (`src/ui/viewmodel/ConnectedDuration.kt`, SHA-256 `fc41b7c7ee773b6b`)**: 该文件不能单独编译 —— 它 import `android.os.Debug`、`android.util.Log`、`androidx.lifecycle.viewModelScope`、`BuildConfig`、`R`、`VpnState`、协程, 并大量引用 `MainViewModel`/`SettingsDataStore`/`VpnController` 的成员, 编译它会拖进整个 Android/Hilt/Room/UI 图 (无 Gradle 不可行)。`ConnectedDurationTest` 只用到三个彼此独立的纯声明, 因此把第 151–189 行原样切出 (仅加 `package cn.srv0.sshinjector.ui.viewmodel` 一行 + 空行), 并用 `cmp` 验证切片正文与生产文件逐字节相同 (切片哈希 `dd47d4e7…`)。切片里没有任何替身逻辑。

## Results

单次编译 (2 个真实生产源 + 1 个逐字切片 + 2 个测试源, `javac` 产出 2 个 class、`kotlinc` 产出 9 个 class, 共 **11 个 class**): **退出码 0, 0 error, 0 warning** (`compile.log` 为空)。

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `LogLevelLabelsTest` | OK (同上) | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, 0.091s / 0.189s (两轮), 退出码 0 |
| `ConnectedDurationTest` | OK (同上) | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 0.022s / 0.016s, 退出码 0 |
| 两套件合并 | OK | 12 | 0 | 0 | 0 | PASS — `OK (12 tests)`, 0.294s, 退出码 0 |

`LogLevelLabelsTest` 必须在其自身的哨兵目录下运行 (cwd = `app/`, 否则 `requireAppWorkingDir()` 显式断言失败); 本轮从 `/Users/tongtengfei/workspace/sshinjector/app` 只读运行, 读取的是工作树里真实的四份 `strings.xml`。

**变异自检** (只在产物目录的副本上做, 不碰仓库):

| 变异 | 结果 |
|---|---|
| `LogLevelLabels.kt` 交换 INFO/DEBUG 两个分支 | `Tests run: 3, Failures: 1` — 首个失败: `every log level is explicitly mapped to its label resource`, `AssertionError: LogLevel.INFO.labelRes 映射被改动或互换 expected:<2131623937> but was:<2131623938>` |
| 切片里 `DurationAnchor(sessionStartWallMs, nowElapsedMs - alreadyElapsed)` → `DurationAnchor(sessionStartWallMs, nowElapsedMs)` | `Tests run: 9, Failures: 7` |

说明: 交换 `R.string` 的**数值**本身不会被 `LogLevelLabelsTest` 抓到 (它比对的是"枚举 → 同一常量引用"的映射, 多语言覆盖按字段名查 XML) —— 这不是缺口: `R` 的数值由 AGP 生成, 人不会手改; 该用例要抓的是 `LogLevelLabels.kt` 里的分支交换, 上表第一条已证明它能抓到。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 两个套件都是纯逻辑用例, 不执行任何 Android 框架代码。
- **不是全量主源编译**: 只编译了两个套件依赖闭包里的 2 个真实生产文件 + 1 个逐字切片; 没有 Hilt/KSP/Room 代码生成, 没有资源编译 (无 AAPT2 → 无真实 `R`), 也不代表全仓其它用例。
- **`R` 是替身**: 只有 5 个 id, 数值是任意的。它无法发现未来真实 `R.string` 字段改名; `LogLevelLabelsTest` 对 `strings.xml` 的检查仍是对真实文件做的。
- **`ConnectedDurationTest` 验证的是逐字切片, 不是整个 `MainViewModelSession.kt` 的编译**: 三个纯声明与生产文件第 151–189 行逐字节相同 (哈希 `dd47d4e7…`), 但周边 ViewModel 代码没有被编译。整文件哈希 `0855788a…` 变化就必须重跑。
- **工作树是脏的**: `values*/strings.xml` 四份文件当前有其它流的未提交改动 (`M`)。已核对 `git diff` 里 **没有任何 `log_level` 行**的增删改, 所以本结果对当前工作树成立; 源码再变化需要重跑。
- **无覆盖率、无变异测试门禁、无 ktlint/detekt/lint**: 变异自检只有上表两处, 是可靠性佐证而不是完整变异测试; 也没有运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。

## 结论

- `LogLevelLabelsTest`: **PASS** (3/3)。
- `ConnectedDurationTest`: **PASS** (9/9)。
- 合计 **12/12 PASS**, 两轮 + 合并运行结果一致。**未发现真实 bug**。
