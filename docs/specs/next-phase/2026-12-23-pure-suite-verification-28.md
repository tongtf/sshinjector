# 纯 JVM 套件验证 · 流 21 (ChannelOpenPlannerTest / ChannelOpenBudgetTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-21`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**
(首次尝试漏了 stdlib, 编译器直接 `NoClassDefFoundError: kotlin/jvm/internal/markers/KMappedMarker`; 补上后正常)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest> -d <out>`。
生产源与测试源放在**同一次编译调用**里, 因此 `internal` 声明 (`ChannelOpenPlanner` / `ChannelOpenBudget` /
`ChannelOpenFailureKind`) 天然可见, 不需要 `-Xfriend-paths`。没有使用 `-opt-in`, 两个套件都无 opt-in 需求。
**本轮没有任何 stub** —— 两个套件只依赖 JDK、Kotlin 标准库与 JUnit。

## Suites

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.ChannelOpenPlannerTest` | `data/remote/ssh/ChannelOpenPlanner.kt` (+ `ChannelOpenBudget.kt` 经 `attemptTimeoutMs`/`isFastRejectOnAllCandidates`) | JDK + kotlin-stdlib + JUnit |
| `cn.srv0.sshinjector.data.remote.ssh.ChannelOpenBudgetTest` | `data/remote/ssh/ChannelOpenBudget.kt` | JDK + kotlin-stdlib + JUnit |

`ChannelOpenPlannerTest` 里有三条用例在**运行时读源码文件** (`plannerSourceCode()`):
它先找 `src/main/java/cn/srv0/sshinjector/data/remote/ssh/ChannelOpenPlanner.kt`,
找不到再找 `app/src/main/java/...`。所以 JUnit 必须从**仓库根目录**启动 (本次即如此, 走的是 `app/` 前缀那条),
否则这三条会以 "缺少 ChannelOpenPlanner.kt" 失败 —— 那是启动目录问题, 不是代码问题。
另外两条时钟用例断言 `monotonicNowMs()` / `DEFAULT_PLANNER_CLOCK()` 的读数落在前后两次
`System.nanoTime()` 的毫秒区间内 (证明默认时钟是 nanoTime 而非墙钟), 本质上依赖真实时钟, 但断言是区间式而非定值。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ChannelOpenPlannerTest` | OK | 27 | 0 | 0 | 0 | PASS — `OK (27 tests)`, 0.088s |
| `ChannelOpenBudgetTest` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 0.014s |
| 合计 | 2/2 OK | 36 | 0 | 0 | 0 | 全部 PASS |

用例数按 `@Test` 注解清点 (27 / 9) 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Failures

无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。`ChannelOpenPlanner` 是纯逻辑,
  这层差别很小, 但 `System.nanoTime()` 的粒度在不同平台上不同, 时钟区间断言只在桌面 JVM 上验证过。
- **最小闭包, 不是完整模块**: 只编译 `ChannelOpenPlanner.kt` + `ChannelOpenBudget.kt` 两份生产源,
  没有 Hilt/KSP/Room 代码生成, 也没有 `JschSshClient`/`SshSessionPool` 的真实调用方 ——
  验证的是预算/账本/归因的纯算术, 不是它在 `createDirectChannel` 里的接线。
- **三条源码守卫用例依赖启动目录**: 从仓库根启动才成立 (见 Suites), 单独拷走测试文件会失败。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、
  变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余 900+ 用例。

## 结论

- `ChannelOpenPlannerTest`: **PASS** (27/27)。
- `ChannelOpenBudgetTest`: **PASS** (9/9)。
- 本轮**未发现真实 bug**: 两个套件对当前源码全绿, 无断言失败、无异常。
