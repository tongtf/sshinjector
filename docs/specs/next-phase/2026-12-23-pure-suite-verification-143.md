# 纯 JVM 套件验证 · 流 L148 (`MainActivitySecureFlagTest` / `HostKeyTrustDialogSourceGuardTest` / `BiometricGateTest` / `StatusDisplayTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l148-verify`。
> 被编译的是**工作区当前状态**的源码与测试: HEAD `391efd8`, 但本流的输入**不是干净树** —— `ui/MainActivity.kt`、`ui/StatusDisplay.kt`、`ui/StatusDisplayTest.kt` 有未提交修改; `ui/component/HostKeyTrustDialog.kt`、`ui/MainActivitySecureFlagTest.kt`、`ui/component/HostKeyTrustDialogSourceGuardTest.kt` 是未跟踪的新文件; `ui/biometric/GateAction.kt`、`ui/biometric/BiometricGateTest.kt`、`domain/model/DomainModels.kt` 干净。结论只描述这份工作区内容。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与本机 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 注解 (编译期) | `androidx.annotation:annotation-jvm` (供 `@StringRes`) | 1.9.1 |
| Android 平台 | `platforms/android-37.0/android.jar` (compileSdk 37) | API 37 |
| 生物识别依赖 | `androidx.biometric:biometric` (AAR 内 `classes.jar`) | 1.2.0-alpha05 — 与 `app/build.gradle.kts:214` 声明的版本完全一致 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-stdlib 2.4.20`、`kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2` 与 `org.jetbrains:annotations 23.0.0` (缺 stdlib 报 `NoClassDefFoundError`)。这些只进编译器进程, **不进**被测代码/测试的 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译额外需要 `-Xfriend-paths=<classes-main-status,classes-main-bio>`: `BiometricGateTest` 调用 `internal fun biometricGateDecision` (Gradle 单测同样以 friend-path 编译)。

**Stub (只有 1 个)**: `cn.srv0.sshinjector.R` (Kotlin `object`) —— aapt 生成的资源类不是源码。`StatusDisplayTest` 闭包引用 21 个 string id (8 个 `health_step_*`、5 个 `connect_stage_*`、8 个 `status_*`), stub 只声明这些常量, 值为互不相同的合成 id (`0x7f0f00xx`), 否则测试里按 id 建表的假 resolver 会把不同状态混成一个。没有其它 stub: `android.content.Context` 用真实 `android.jar`, `androidx.biometric.BiometricManager` 用真实 AAR 的 `classes.jar`。

## Compilation closure

生产源 (工作区原文件, 逐字未改) **3 个**, 分两次编译:

- `domain/model/DomainModels.kt` + `ui/StatusDisplay.kt` (+ R stub) → `classes-main-status`, **12 个 class**
- `ui/biometric/GateAction.kt` (`GateAction` + `biometricGateDecision` + `biometricAvailable`) → `classes-main-bio`, **2 个 class**

测试源 4 个 → `classes-test`, **7 个 class** (`StatusDisplayTest` 含 `RecordingResolver` 与文件级 `statusLabels`; `HostKeyTrustDialogSourceGuardTest` 含 `Companion`)。三次编译 (status / bio / test) 均退出码 0、**0 error、0 warning**。

命令 (essence):

```bash
# 1) StatusDisplay 闭包 + R stub
java -cp <compiler-embeddable:stdlib:script-runtime:coroutines-1.10.2:annotations-23> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:annotation-jvm> -d classes-main-status \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <repo>/app/src/main/java/cn/srv0/sshinjector/domain/model/DomainModels.kt \
  <repo>/app/src/main/java/cn/srv0/sshinjector/ui/StatusDisplay.kt \
  stubs-src/cn/srv0/sshinjector/R.kt
# 2) 生物识别门禁
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:android.jar:biometric/classes.jar:annotation-jvm> -d classes-main-bio \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <repo>/app/src/main/java/cn/srv0/sshinjector/ui/biometric/GateAction.kt
# 3) 测试
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:junit:hamcrest:annotation-jvm:android.jar:biometric/classes.jar:classes-main-status:classes-main-bio> \
  -Xfriend-paths=$PWD/classes-main-status,$PWD/classes-main-bio -d classes-test \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <MainActivitySecureFlagTest.kt HostKeyTrustDialogSourceGuardTest.kt BiometricGateTest.kt StatusDisplayTest.kt>
# 4) 运行 (cwd = 仓库根, 源码守卫用例按 app/src/... 候选路径找文件)
java -cp <stdlib:junit:hamcrest:annotation-jvm:android.jar:biometric/classes.jar:classes-main-status:classes-main-bio:classes-test> \
  org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.ui.MainActivitySecureFlagTest \
  cn.srv0.sshinjector.ui.component.HostKeyTrustDialogSourceGuardTest \
  cn.srv0.sshinjector.ui.biometric.BiometricGateTest \
  cn.srv0.sshinjector.ui.StatusDisplayTest
```

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.MainActivitySecureFlagTest` (6 用例) | `ui/MainActivity.kt` (只读源码文本) | JUnit4 + `java.io.File` |
| `cn.srv0.sshinjector.ui.component.HostKeyTrustDialogSourceGuardTest` (6 用例) | `ui/component/HostKeyTrustDialog.kt` (只读源码文本) | JUnit4 + `java.io.File` |
| `cn.srv0.sshinjector.ui.biometric.BiometricGateTest` (3 用例) | `ui/biometric/GateAction.kt` (`biometricGateDecision` + `GateAction`) | JUnit4; 编译期需 `android.jar`/真实 biometric jar (同文件的 `biometricAvailable`) |
| `cn.srv0.sshinjector.ui.StatusDisplayTest` (12 用例) | `ui/StatusDisplay.kt` + `DomainModels.kt` 的 `VpnState`/`HealthStep`/`ConnectStage` | JUnit4 + R stub |

两个源码守卫套件不加载任何生产 class, 只在磁盘上读源码; 另外两个不加载 Android 框架方法 (Biometric 的逻辑函数是纯 `when`, 不碰 `Context`/`BiometricManager`)。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `MainActivitySecureFlagTest` | OK (exit 0, 0 warning) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` |
| `HostKeyTrustDialogSourceGuardTest` | OK | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` |
| `BiometricGateTest` | OK | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)` |
| `StatusDisplayTest` | OK | 12 | 0 | 0 | 0 | PASS — `OK (12 tests)` |
| **合并一次运行** (`JUnitCore` 同时装载全部 4 类) | OK | **27** | 0 | 0 | 0 | `OK (27 tests)`, exit 0 |

- 用例数按 `@Test` 注解清点 (6 + 6 + 3 + 12 = 27) 与 JUnit 实际执行数逐一相符; 无 `@Ignore`、无 `Assume.`、无动态过滤。
- 合并运行共执行 **3 次** (1 次首跑 + 2 次稳定性复跑): 均 `OK (27 tests)`, 用时 0.028s / 0.028s / 0.028s。
- 每个套件另单独运行一次, 计数见上表。

## Failures

无。27 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

装配期出现过一次**非套件**失败, 是环境问题而非代码问题: 第一次执行时脚本以仓库根为工作目录运行, 于是 R stub 路径 (`$PWD/stubs-src/...`) 与 AAR 解出的 `classes.jar` 路径不存在, 生产/测试编译失败, 随后 JUnit 只报 `ClassNotFoundException` 的 initializationError。把工作目录设为产物目录后重跑, 三次编译全部 exit 0, 四个套件全绿。源码与测试文件未做任何改动。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只作编译期符号; 两个守卫套件不执行 Android 代码, 运行期也从未调用 `Context`/`BiometricManager` 方法。
- **源码守卫 ≠ 行为证明**: `MainActivitySecureFlagTest` / `HostKeyTrustDialogSourceGuardTest` 断言的是源码文本结构 (恰好一次、`setContent` 之前、无条件、不清除、安全转换链等)。`FLAG_SECURE` 的 per-window 继承与逐窗口 PASS/FAIL 只能按真机清单 **S53** 判定, 本报告不构成该项 PASS。
- **不是全量模块编译**: 只编译了这四个套件的闭包 (3 个生产源 + R stub + 4 个测试源), 不代表全仓其它源码或用例。
- `DomainModels.kt`/`StatusDisplay.kt`/`StatusDisplayTest.kt` 用最小 `R` stub 编译 (21 个合成 id); `@StringRes` 来自真实 `annotation-jvm`, 注解在运行时无行为。
- 依赖版本取自缓存而非 Gradle 解析结果; `androidx.biometric` 的传递依赖未全部展开 (只用到其 `classes.jar` 中被引用的符号)。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 结论只描述编译那一刻的工作区: HEAD `391efd8` + 上述未提交修改/未跟踪文件, 不代表任何已提交版本。

## 结论

- `MainActivitySecureFlagTest`: **PASS (6/6)**
- `HostKeyTrustDialogSourceGuardTest`: **PASS (6/6)**
- `BiometricGateTest`: **PASS (3/3)**
- `StatusDisplayTest`: **PASS (12/12)**
- 合并运行: **PASS (27/27)**, 3 次运行全绿。
- 本轮**未发现真实 bug**: 当前工作区源码下, `FLAG_SECURE` 的两处接线 (Activity 窗口一次、对话框窗口一次且由 `DisposableEffect` 独占) 与各自 KDoc 的残余风险说明、生物识别门禁的 fail-closed 三态 (不需要认证→放行 / 需要且可用→询问 / 需要但不可用→拒绝)、以及状态文案映射 (failedStep 优先于 connectStage、Disconnecting 不解析步骤文案、Connected 区分已验证/验证中/异常) 全部符合套件断言, 无断言失败、无异常、无跳过。
