# 纯 JVM 套件验证 · 流 L61 (`ExitHealthEvaluatorTest` / `PoolFailReconnectPolicyTest` / `NetworkReconnectPolicyTest` / `StageHealthEvaluatorTest` / `HealthTrackerTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l61-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`, 且这 8 个生产源 + 5 个测试文件 `git status` 全部干净 (无未提交改动)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 注解 (编译期) | `androidx.annotation:annotation-jvm` (供 `@StringRes`) | 1.9.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-stdlib 2.4.20`、`kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2` 与 `org.jetbrains:annotations 23.0.0` (缺 stdlib 报 `NoClassDefFoundError`)。这些只进编译器进程, **不进**被测代码/测试的 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译**不需要** `-Xfriend-paths`: 这五个套件不触碰任何 `internal` 声明。

**Stub (只有 1 个)**: `cn.srv0.sshinjector.R` (Kotlin `object`) —— aapt 生成的资源类不是源码, 而 `domain/model/DomainModels.kt` 的 `HealthStep`/`ConnectStage` 引用了 13 个 `R.string` id (只声明这 13 个常量)。没有 Android/Hilt 依赖需要 stub: 这五个套件的生产闭包全是纯 JVM 逻辑。

## Compilation closure

生产源 (工作区原文件, 逐字未改) **8 个**, 与 R stub 一起编译出 **33 个 class**:

- `domain/model/DomainModels.kt` (只用到其中的 `HealthStep`; 整个文件照常编译)
- `domain/vpn/StageHealthEvaluator.kt` (+ `StageSignals`)
- `domain/vpn/HealthTracker.kt`
- `domain/vpn/NetworkReconnectPolicy.kt`
- `domain/vpn/NetworkSwitchDecider.kt`
- `domain/vpn/PoolFailReconnectDecision.kt` (+ `decidePoolFailReconnect`)
- `domain/vpn/exit/ExitHealthEvaluator.kt` (+ `ExitHealthChange`/`ExitHealthDecision`)
- `domain/vpn/exit/ExitHealth.kt`

测试源 5 个, 编译出 **6 个 class** (`ExitHealthEvaluatorTest.kt` 内含两个测试类: `ExitHealthEvaluatorTest` 与 `ExitProbePolicyTest`)。两次编译 (main / test) 均退出码 0、**0 error、0 warning**。

命令 (essence):

```bash
# 1) 生产源 + R stub
java -cp <compiler-embeddable:stdlib:script-runtime:coroutines-1.10.2:annotations-23> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:annotation-jvm> -d classes-main \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <8 production files> stubs-src/cn/srv0/sshinjector/R.kt
# 2) 测试
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:annotation-jvm:junit:hamcrest:$PWD/classes-main> -d classes-test \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <ExitHealthEvaluatorTest.kt PoolFailReconnectPolicyTest.kt NetworkReconnectPolicyTest.kt \
   StageHealthEvaluatorTest.kt HealthTrackerTest.kt>
# 3) 运行 (一次装载全部 6 个测试类)
java -cp <stdlib:junit:hamcrest:$PWD/classes-main:$PWD/classes-test> \
  org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.exit.ExitHealthEvaluatorTest \
  cn.srv0.sshinjector.domain.vpn.exit.ExitProbePolicyTest \
  cn.srv0.sshinjector.domain.vpn.PoolFailReconnectPolicyTest \
  cn.srv0.sshinjector.domain.vpn.NetworkReconnectPolicyTest \
  cn.srv0.sshinjector.domain.vpn.StageHealthEvaluatorTest \
  cn.srv0.sshinjector.domain.vpn.HealthTrackerTest
```

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.exit.ExitHealthEvaluatorTest` (6 用例) | `exit/ExitHealthEvaluator.kt` (`decide`) + `exit/ExitHealth.kt` | JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.exit.ExitProbePolicyTest` (1 用例, 同文件) | `exit/ExitHealthEvaluator.kt` (`shouldProbe`) | JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.PoolFailReconnectPolicyTest` (9 用例) | `PoolFailReconnectDecision.kt` (`decidePoolFailReconnect`) | JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.NetworkReconnectPolicyTest` (10 用例) | `NetworkReconnectPolicy.kt` + `NetworkSwitchDecider.kt` | JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.StageHealthEvaluatorTest` (12 用例) | `StageHealthEvaluator.kt` (+ `StageSignals`) + `DomainModels.kt` 的 `HealthStep` | JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.HealthTrackerTest` (7 用例) | `HealthTracker.kt` + `DomainModels.kt` 的 `HealthStep` | JUnit4 |

无 mock、无协程、无 Android 类型参与运行; 全部是确定性纯逻辑断言。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ExitHealthEvaluatorTest` | OK (exit 0, 0 warning) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` |
| `ExitProbePolicyTest` | OK | 1 | 0 | 0 | 0 | PASS — `OK (1 test)` |
| `PoolFailReconnectPolicyTest` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)` |
| `NetworkReconnectPolicyTest` | OK | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)` |
| `StageHealthEvaluatorTest` | OK | 12 | 0 | 0 | 0 | PASS — `OK (12 tests)` |
| `HealthTrackerTest` | OK | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)` |
| **合并一次运行** (`JUnitCore` 同时装载全部 6 类) | OK | **45** | 0 | 0 | 0 | `OK (45 tests)`, exit 0 |

- 用例数按 `@Test` 注解清点 (7 + 9 + 10 + 12 + 7 = 45, 其中 exit 文件 7 个含两个测试类) 与 JUnit 实际执行数逐一相符; 无 `@Ignore`、无 `Assume.`、无动态过滤。
- 合并运行共执行 **3 次** (1 次首跑 + 2 次稳定性复跑): 均 `OK (45 tests)`, 用时 0.035s / 0.035s / 0.034s。
- 每个套件另单独运行一次, 计数见上表。

## Failures

无。45 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

装配期出现过一次**非套件**失败, 是环境问题而非代码问题: 首次测试编译时, zsh 把 `"…$HAMCREST:classes-main"` 里的 `:c` 当成参数修饰符, 吞掉了冒号和 `c` (编译器报 `classpath entry points to a non-existent location: …hamcrest-core-1.3.jarlasses-main`), 表现为 `unresolved reference 'StageHealthEvaluator'` / `'HealthStep'` 等满屏错误。改为先把 classpath 拼进变量 (`TEST_CP="…:classes-main"`) 后编译即 exit 0。源码与测试文件本身未做任何改动。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。这五个套件都是纯逻辑类, 不加载任何 Android 框架方法; 本验证没有放 `android.jar`, 也不需要它。
- **不是全量模块编译**: 只编译了这五个套件的闭包 (8 个生产源 + R stub + 5 个测试源), 不代表全仓其它源码或用例。
- `DomainModels.kt` 用最小 `R` stub 编译 (只含 13 个被引用的 string id); `@StringRes` 来自真实 `annotation-jvm`, 但注解在运行时无行为。
- 依赖版本取自缓存而非 Gradle 解析结果; 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 结论只描述编译那一刻的树: HEAD `391efd8`, 相关文件均无未提交改动。

## 结论

- `ExitHealthEvaluatorTest`: **PASS (6/6)**
- `ExitProbePolicyTest`: **PASS (1/1)**
- `PoolFailReconnectPolicyTest`: **PASS (9/9)**
- `NetworkReconnectPolicyTest`: **PASS (10/10)**
- `StageHealthEvaluatorTest`: **PASS (12/12)**
- `HealthTrackerTest`: **PASS (7/7)**
- 合并运行: **PASS (45/45)**, 3 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下, 出口健康判定 (降级立即/恢复需连续 2 次/终态不复活)、池失败退避 (首次立即/窗口内补跑/到点/时钟回拨)、网络事件顺序 (闸门先于去重/非法 id 不消费状态/500ms vs 2s)、分阶段健康窗口 (连续 2 窗降级/1 窗恢复/空闲保持原判/最早步骤优先) 与降级恢复节奏 (2 败降级/1 成恢复/immediate 首败) 全部符合套件断言, 无断言失败、无异常、无跳过。
