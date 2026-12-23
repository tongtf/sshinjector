# 纯 JVM 套件验证 · 流 105 (DomainStatsStoreTest + DomainStatsStoreEpochSourceGuardTest)

> 2026-12-23 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-109`。
> 源码快照取自工作树 (repo: `/Users/tongtengfei/workspace/sshinjector`, HEAD `391efd8`; 相对 HEAD 的状态:
> `DomainStatsStore.kt` = `M`、`DomainStatsStoreTest.kt` = `M`、`DomainStatsStoreEpochSourceGuardTest.kt` = `??`,
> 即快照 = 工作树内容), 三个文件的 SHA-256:

| 文件 | SHA-256 |
|---|---|
| `domain/vpn/DomainStatsStore.kt` (主源) | `5aeb80d2…cdfc01` (`5aeb80d24cde303c08ae05dbcc3d4d6b8a09d9b2b7b5e7ff83152c99f5cdfc01`) |
| `domain/vpn/DomainStatsStoreTest.kt` | `4fb7a963…d765f2` (`4fb7a9636048599fa3e1df2b212b5e21c17899dcc847b8cbba53b38289d765f2`) |
| `domain/vpn/DomainStatsStoreEpochSourceGuardTest.kt` | `f463b1ee…82d6d0` (`f463b1ee1ff185bdef64ebbb25bb1330779ff3eb722c3bb99478d0ffb182d6d0`) |

> 验证期间仓库仍被其它流并发修改, 本报告只对上述快照负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 协程测试 | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` (提供 `runTest`/`StandardTestDispatcher`/`advanceUntilIdle`) | 1.10.1 |
| 依赖注入注解 | `javax.inject:javax.inject` (`DomainStatsStore` 上的 `@Singleton`/`@Inject`) | 1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:coroutines-core:coroutines-test:junit:hamcrest:javax.inject> -d classes <3 个源文件>`。

**零 Android stub**: 这 3 个源文件不触碰 Android/Hilt/Room/Runtime 环境 —— 唯一的非纯 Kotlin 依赖是 `DomainStatsStore` 上的 `javax.inject` 注解 (`@Singleton`/`@Inject`), 用缓存里的 `javax.inject-1.jar` 满足, 不需要任何替身类。`DomainStatsStoreEpochSourceGuardTest` 只读源码文本, 运行时的 cwd 必须能解析 `src/main/java/...` 或 `app/src/main/java/...`, 因此两条套件都在**仓库根**执行。

步骤:

1. 快照 3 个源文件到 `copysrc/{main,test}/` 并记录哈希 (上表)。
2. **单段编译**: 1 个主源 + 2 个测试源一起编译进 `classes/` (14 个 class) —— 同模块编译, `internal` 成员 (`trimScopeForTest()`、`trimNowForTest()`、次构造器) 自然可见, 等价于 Gradle 同模块测试可见性, 无需 `-Xfriend-paths`。
3. 运行: `java -cp <classes:stdlib:coroutines-core:coroutines-test:junit:hamcrest:javax.inject> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.<Suite>`, cwd = 仓库根。

## Suites

| 测试类 (快照 SHA-256 前 8 位) | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.DomainStatsStoreTest` (`4fb7a963`, **32 用例**) | `domain/vpn/DomainStatsStore.kt` (`5aeb80d2`) | kotlinx-coroutines (core + test, `runTest` 虚拟时间 / `StandardTestDispatcher`)、JUnit |
| `cn.srv0.sshinjector.domain.vpn.DomainStatsStoreEpochSourceGuardTest` (`f463b1ee`, **10 用例**) | 同上 (运行时读取工作树里的 `DomainStatsStore.kt` 源文本做结构断言) | JUnit |

用例数按 `@Test` 注解清点 = **32** / **10**, 与 JUnit 实际执行数逐一相符; 两个文件里都没有 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DomainStatsStoreTest` | OK (14 class 合计, 0 error, 0 warning) | 32 | 0 | 0 | 0 | PASS — `OK (32 tests)`, 0.181s / 0.181s / 0.197s, 三次退出码 0 |
| `DomainStatsStoreEpochSourceGuardTest` | 同上 | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)`, 0.143s / 0.092s / 0.09s, 三次退出码 0 |

每条套件连续运行 3 次, 三次均为 `OK` (含 `concurrent recordClose does not lose updates` 这类并发用例)。

## Failures

无。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 好在这两条套件都是纯 JVM 逻辑 (聚合器不碰 Android, 守卫只读源码文本)。
- **不是全量主源编译**: 只编译了本套件闭包内的 1 个主源文件; 没有 Hilt/KSP/Room 代码生成, 也不代表全仓其它用例。
- **快照不是稳定工作树**: 验证期间仓库被其它流并发修改, 且三个文件相对 HEAD `391efd8` 处于 `M`/`M`/`??` 状态; 本报告只对开头列出的三个哈希负责。`DomainStatsStoreEpochSourceGuardTest` 运行时读的是**当时的工作树文件**而不是本次快照, 二者在验证时一致 (哈希相同), 之后若源码被并发修改, 守卫套件的结论需要按新哈希重跑。
- 并发用例使用 daemon 线程 + 有界 `CountDownLatch.await(30s)` / `runTest(timeout = 30.seconds)`, 结果对机器速度不敏感, 但不是长时间压测。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。

## 结论

- `DomainStatsStoreTest`: **PASS** (32/32, 三次)。
- `DomainStatsStoreEpochSourceGuardTest`: **PASS** (10/10, 三次)。
- **未发现真实 bug**: 全绿, 无断言失败、无异常、无跳过。
