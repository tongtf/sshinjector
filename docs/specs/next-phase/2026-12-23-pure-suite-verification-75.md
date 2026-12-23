# 纯 JVM 套件验证 · 流 L57 (AppLogHubTest / AppMetricsTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream57-verify`。
> 输出文件: `docs/specs/next-phase/2026-12-23-pure-suite-verification-75.md` (本流唯一写过的文件, 新建; 未改动索引或其它报告)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (入口 `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (`AppLogHub` 的 `MutableSharedFlow` 与测试的 `runBlocking`/`Dispatchers.Default`) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

协程与 JUnit 版本与 `app/build.gradle.kts` 一致 (`kotlinx-coroutines-android:1.10.1`、JUnit 4.13.2)。

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的 classpath):
`kotlin-stdlib 2.4.20`, `kotlin-script-runtime 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`。
实测: 编译器进程的 classpath 不含 `kotlin-stdlib` 时 `K2JVMCompiler` 直接起不来
(`NoClassDefFoundError: kotlin/jvm/internal/markers/KMappedMarker`), 所以 stdlib 同时出现在
"编译器进程"和"被测代码"两个 classpath 上, 但二者互不影响。

编译参数与 `app/build.gradle.kts` 对齐: `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出),
`-jvm-target 17` (`jvmTarget.set(JvmTarget.JVM_17)`)。主源与测试源在**同一次编译器调用**里编译
(同一模块), 等价于 Gradle 同模块测试对 `internal` 声明的可见性
(`AppLogHub.resetForTest`/`emitFailureCount`/`AUDIT_RING_CAPACITY`、`AppMetrics.countsForTest`/`normalize`
都是 `internal`), 不需要 `-Xfriend-paths`。

**没有使用任何 Android stub, 也不需要**: 被测的四个生产文件全部是纯 JVM
(`AppLogHub` 用 `MutableSharedFlow` + `ConcurrentHashMap`, `AppMetrics` 用 `ConcurrentHashMap`,
`LogLevel`/`LogLine` 是普通枚举/数据类)。`android.jar` **根本不在** classpath 上, 编译仍然通过,
这本身就是"依赖闭包与 Android 无关"的证据, 而不是靠断言。

命令 (逐字):

```bash
WORK=/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream57-verify
# 编译: 4 个生产源 + 2 个测试类, 一次调用 → $WORK/out/classes
java -cp "$COMPILER:$SCRIPT:$TROVE:$ANNOT:$COROUTINES:$STDLIB" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -classpath "$STDLIB:$COROUTINES:$JUNIT:$HAMCREST" \
  -d "$WORK/out/classes" \
  <repo>/app/src/main/java/cn/srv0/sshinjector/domain/obs/{AppLogHub,AppMetrics,LogLevel,LogLine}.kt \
  <repo>/app/src/test/java/cn/srv0/sshinjector/domain/obs/{AppLogHubTest,AppMetricsTest}.kt
# 运行: 每个套件单独一个 JVM, 带 -ea (Gradle test task 默认开断言)
java -ea -cp "$WORK/out/classes:$STDLIB:$COROUTINES:$JUNIT:$HAMCREST" \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.obs.<测试类>
```

编译结果: **0 error / 0 warning**, 18 个 `.class` (4 个生产类 + 2 个测试类 + 12 个内部/lambda/inlined 类)。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.obs.AppLogHubTest` | `domain/obs/AppLogHub.kt` + `AppMetrics.kt` + `LogLevel.kt` + `LogLine.kt` | 协程 core (`MutableSharedFlow`) + JUnit |
| `cn.srv0.sshinjector.domain.obs.AppMetricsTest` | `domain/obs/AppMetrics.kt` + `LogLevel.kt` | 仅 Kotlin 标准库 + JUnit (`ConcurrentHashMap`, `kotlin.concurrent.thread`) |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `AppLogHubTest` | OK | 30 | 0 | 0 | 0 | PASS — `OK (30 tests)` ×3 轮 (0.52s / 0.516s / 0.46s) |
| `AppMetricsTest` | OK | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)` ×3 轮 (0.058s / 0.085s / 0.059s) |
| 合并一次运行 (`JUnitCore` 同时装载两类) | OK | 38 | 0 | 0 | 0 | `OK (38 tests)`, 0.604s |

用例数按源码 `@Test` 注解清点 (30 + 8 = 38) 与 JUnit 实际执行数逐一相符, 无 `@Ignore`、无 `Assume.`、无动态过滤。
两个套件都含多线程用例 (`AppLogHubTest` 的并发写入/审计环/慢订阅者; `AppMetricsTest` 的并发 record + 反复 reset),
所以各跑 3 轮再合并跑 1 轮: 4 次运行结果一致, 未观察到抖动。

## Failures

无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。本次被测闭包不调用任何 Android API (`android.jar` 都不在编译 classpath 上就能编过), 所以这个差异风险很低, 但仍不等于真机/Instrumentation 结果。
- **没有走 Gradle/AGP/Hilt/KSP 的真实构建管线**: 编译参数与 `jvmTarget` 已对齐, `internal` 可见性由"主源+测试源同一次编译"近似; 若 CI 的编译 classpath 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- 只有 JUnit 控制台汇总: 无 XML 报告、无覆盖率 (JaCoCo)、无变异测试, 也不覆盖 ktlint/detekt/lint 门禁或全仓其余用例。
- 两个套件的并发用例本质上依赖真实线程时序; 4 次连跑全绿只是采样, 不构成"绝无 flake"的证明 (用例自身已用有界等待/有界 join, 最坏情况是失败而不是挂死)。
- 同一包里的其它测试类 (`AppLogHubSourceGuardTest`, `AppMetricsSummaryOnceTest`) **不在本流范围**, 未编译未运行。
- 编译器进程必须把 `kotlin-stdlib` 放进自己的 `java -cp` (见 Toolchain), 这是本流实测的额外要求, 与被测代码无关。

## 结论

- `AppLogHubTest`: **PASS** (30/30, 重复 4 次全绿)。
- `AppMetricsTest`: **PASS** (8/8, 重复 4 次全绿)。
- **未发现真实 bug**: 两个套件对当前真实生产源全绿, 无断言失败、无异常、无跳过。
