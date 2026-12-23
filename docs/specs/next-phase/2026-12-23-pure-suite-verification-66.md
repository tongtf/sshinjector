# 纯 JVM 套件验证 · 流 66 (SshIoDispatcherTest)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-66`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (与 app 的 `kotlinx-coroutines-android:1.10.1` 同线) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 注解 | `javax.inject:javax.inject` (供 `@Inject`/`@Singleton`) | 1 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程): `kotlin-script-runtime 2.4.20`,
`kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, 以及 `kotlin-stdlib 2.4.20`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:coroutines:junit:hamcrest:javax.inject> -d <out>`。
生产源与测试源放在**同一次编译调用**里, 因此 `internal` 声明 (`isCriticalCallerThread`、
`SshIoDispatcher.OVERFLOW_THREADS/OVERFLOW_QUEUE_CAPACITY`、`callerRunsTotal()/overflowRunsTotal()/overflowDroppedTotal()`、
`AppLogHub.resetForTest`) 天然可见, 不需要 `-Xfriend-paths`。没有使用 `-opt-in`。

**Stub (唯一一处)**: `cn.srv0.sshinjector.domain.usecase.VpnController` 的真实实现
(`domain/usecase/VpnController.kt`, Android/Hilt 编排器) 无法在纯 JVM 下编译, 而 `SshIoDispatcher`
的拒绝/丢弃分支只用到它的静态日志出口。因此临时目录里写了一个 `object VpnController`, 只含
`appLog(message, level)` 与 `appLogThrottled(message, windowMs, level, throttleKey)` 两个转发壳
(参数名/默认值与生产 companion object 一致, `windowMs` 默认取 `AppLogHub.APP_LOG_THROTTLE_MS`), 逐参转调
`AppLogHub`。其余全部是仓库源码**原样拷贝**: `SshIoDispatcher.kt`、`SshIoDispatcherTest.kt`、
`AppLogHub.kt`、`AppMetrics.kt`、`LogLevel.kt`、`LogLine.kt`。

## Suite

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.SshIoDispatcherTest` | `domain/vpn/SshIoDispatcher.kt` (+ `domain/obs/{AppLogHub,AppMetrics,LogLevel,LogLine}.kt`, `VpnController` stub) | JDK + kotlin-stdlib + kotlinx-coroutines-core-jvm 1.10.1 + JUnit |

用例数: `@Test` 注解清点 = **11**, 与 JUnit 实际执行数 (`...........` = 11 dots) 逐一相符; 没有 `@Ignore`,
没有 `Assume.`, 没有动态过滤。

该套件会**真的占满 176 条线程**的主池: `withSaturatedPool` 先派发 `SshIoDispatcher.MAX_THREADS` (=176)
个阻塞任务并以闩锁确认全部开始 (SynchronousQueue 没有队列, 少一条都不会触发拒绝), 有 6 个用例经它
运行 (溢出转交 / 非关键内联 / 溢出有界计数 / 溢出满拒绝 / `launchSshTask` 收尾 / `sshScope` 收尾);
`pool grows to cover 40 concurrent blocking readers` 另把池扩到 ≥40。所有等待都是闩锁 + 20s 有界超时
(`TIMEOUT_SECONDS`), 没有 sleep。

运行方式:
`java -cp <out>:<deps> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.SshIoDispatcherTest`,
外层给了宽松的 **600s** 预算 (远未触及)。共跑 5 次:

| 次 | JUnit 报告 Time | 墙钟 (real) |
|---|---|---|
| 1 | 0.091s | 0.17s |
| 2 | 0.206s | 0.31s |
| 3 | 0.081s | 0.17s |
| 4 | 0.106s | 0.20s |
| 5 | 0.347s | 0.43s |

差异来自线程创建/JIT/调度, 远低于任何超时阈值。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `SshIoDispatcherTest` | OK (exit 0, 0 warning) | 11 | 0 | 0 | 0 | PASS — `OK (11 tests)`, 5/5 次 |

## Failures

无。11 用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 (macOS) 上运行, 不是 Android 运行时。`SshIoDispatcher` 全部是
  `java.util.concurrent` + kotlinx.coroutines, 这层差别很小; 但线程调度与 `Thread.currentThread().name`
  的取值习惯在 Android 上可能不同 (用例 `critical caller classification` 是纯函数, 只喂字符串)。
- **饱和用例依赖机器能起 176+ 条线程**: 本机 `ulimit -u` / `kern.maxprocperuid` = 2666, 足够; 受限的
  CI 容器若线程上限更低, 失败会是环境原因而不是逻辑原因。
- **`VpnController` 是 stub**: 溢出丢弃用例验证的是 `SshIoDispatcher` 的计数 + 节流 WARNING 经过日志出口,
  不是真实 `VpnController` 的转发壳 (那只是一行委托)。
- **最小闭包, 不是完整模块**: 无 Hilt/KSP/Room 代码生成, `@Inject`/`@Singleton` 只来自注解 jar, 没有 DI 容器参与。
- **不对 `isSaturated()` 的近似性做断言**: 它基于 `ThreadPoolExecutor.activeCount` (JDK 明确说是近似值);
  用例在全部 176 条已开始后断言它为 true, 这一场景下是确定的。
- **并发用例本质上是时序敏感的**: 全部等待都有界, 但只跑了 5 次, 不能当作概率上的稳定性证明。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试,
  也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余用例。

## 结论

- `SshIoDispatcherTest`: **PASS** (11/11, 5 次运行)。
- 本轮**未发现真实 bug**: 套件对当前 `SshIoDispatcher.kt` 全绿, 无断言失败、无异常。
