# 纯 JVM 套件验证 · 流 52 (HostKeyTrustCoordinatorTest / HostKeyTrustFlowTest)

> 2026-12-23 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-52`。
> 源码快照取自工作树 HEAD `391efd8` (repo: `/Users/tongtengfei/workspace/sshinjector`), 五个文件的 SHA-256:

| 文件 | SHA-256 (前 8 位) |
|---|---|
| `data/remote/ssh/HostKeyTrustAnswer.kt` | `8a57a391` |
| `data/remote/ssh/HostKeyTrustCoordinator.kt` | `7fffa65b` |
| `domain/vpn/HostKeyTrustDecision.kt` | `c1e1069e` |
| `data/remote/ssh/HostKeyTrustCoordinatorTest.kt` | `5dd386a3` |
| `domain/vpn/HostKeyTrustFlowTest.kt` | `ec0d5121` |

> 汇总哈希 (`cat main/*.kt test/*.kt | shasum -a 256`): `152c5177…c95393a`。验证期间仓库仍被其它流并发修改, 结果只对上述快照负责。
> 注: `HostKeyTrustCoordinator` 实际位于 `data/remote/ssh/` (不是 `domain/vpn/`), `HostKeyTrustCoordinatorTest` 同样在 `data/remote/ssh/`; 本流按真实路径取证。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 协程测试 | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` (提供 `runTest`/`runCurrent`/`TestScheduler`) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:coroutines-core:coroutines-test:junit:hamcrest> -d classes <5 个源文件>`。

**零 stub**: 这五个源文件只依赖标准库、协程与 JUnit, 不触碰 Android/Hilt/Room/VpnController, 因此不需要任何替身 (`R`/`BuildConfig`/`android.util.Log`/`VpnController` log-sink 都没有用到)。

步骤:

1. 快照 5 个源文件到 `copysrc/` 并记录哈希 (上表)。
2. **单段编译**: 3 个主源 + 2 个测试源一起编译进 `classes/` —— 同模块编译, `internal` (`pendingCount()`, `decideHostKeyTrust`) 自然可见, 等价于 Gradle 同模块测试可见性, 无需 `-Xfriend-paths`。结果 **95 个 class, 0 error, 0 warning**。
3. 逐套件运行: `java -cp <classes:stdlib:coroutines-core:coroutines-test:junit:hamcrest> org.junit.runner.JUnitCore <测试类>`。

## Suites

| 测试类 (快照 SHA-256 前 8 位) | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinatorTest` (`5dd386a3`, 14 用例) | `data/remote/ssh/HostKeyTrustCoordinator.kt`、`HostKeyTrustAnswer.kt`、`domain/vpn/HostKeyTrustDecision.kt` (`HostKeyPresentation`) | kotlinx-coroutines (core + test, `runTest` 虚拟时间)、JUnit |
| `cn.srv0.sshinjector.domain.vpn.HostKeyTrustFlowTest` (`ec0d5121`, 10 用例) | 同上 (协调器 + `decideHostKeyTrust` 纯策略接线) | kotlinx-coroutines (core + test)、JUnit |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `HostKeyTrustCoordinatorTest` | OK | 14 | 0 | 0 | 0 | PASS — `OK (14 tests)`, 0.153s |
| `HostKeyTrustFlowTest` | OK | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)`, 0.113s |

用例数按 `@Test` 注解清点 (14 + 10 = 24), 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

## Failures

最终运行: 无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

过程中出现过一次**工具链层面**的阻碍 (不是断言失败, 也不是源码缺陷):

1. **首次编译即失败**: 编译器进程自身抛
   `java.lang.NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`
   (栈顶 `CoreApplicationEnvironment.createApplication`)。原因是 Kotlin 2.4.20 的编译器运行时自身依赖协程, 而初始编译器 classpath 只含 compiler-embeddable/stdlib/script-runtime/daemon/trove4j/annotations。
   把缓存里的 `kotlinx-coroutines-core-jvm 1.10.1` 加入**编译器进程** classpath 后编译通过 (**95 class, 0 error**)。这是本验证流 classpath 的缺口, 与被测代码无关。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 好在两个套件都是纯 JVM 逻辑 (协调器/策略不依赖 Android)。
- **不是全量主源编译**: 只编译了两个套件闭包内的 3 个主源文件; 没有 Hilt/KSP/Room 代码生成, 也不代表全仓其它用例。
- **快照不是稳定工作树**: 验证期间仓库被其它流并发修改; 本报告只对开头列出的五个文件哈希负责。
- `runTest` 使用虚拟时间调度器, 两个套件的并发都由 `CompletableDeferred` 闸门驱动 (不用 sleep、不赌真实时间), 因此结果对机器速度不敏感; 但真实多线程交错 (协调器的 `synchronized(lock)`) 在单线程测试调度下只覆盖到协程交错, 不是真正的线程竞态压测。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。

## 结论

- `HostKeyTrustCoordinatorTest`: **PASS** (14/14)。
- `HostKeyTrustFlowTest`: **PASS** (10/10)。
- **未发现真实 bug**: 两个套件全绿, 无断言失败、无异常、无跳过。
