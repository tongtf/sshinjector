# 纯 JVM 套件验证 · 流 102 (HostKeyTrustCoordinatorTest)

> 2026-12-23 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-102`。
> 源码快照取自工作树 (repo: `/Users/tongtengfei/workspace/sshinjector`, HEAD `391efd8`; 这 4 个文件当前在工作树里是**未跟踪**状态 `??`, 即快照 = 工作树内容), 四个文件的 SHA-256:

| 文件 | SHA-256 (前 8 位) |
|---|---|
| `data/remote/ssh/HostKeyTrustAnswer.kt` | `8a57a391` |
| `data/remote/ssh/HostKeyTrustCoordinator.kt` | `22d05e44` |
| `domain/vpn/HostKeyTrustDecision.kt` | `c1e1069e` |
| `data/remote/ssh/HostKeyTrustCoordinatorTest.kt` | `340a4ca0` |

> 汇总哈希 (`cat main/*.kt test/*.kt \| shasum -a 256`): `0e22f0c9…fd2b72`。
> 与流 52 的旧配方相比: 协调器 (`7fffa65b` → `22d05e44`) 与测试 (`5dd386a3`, 14 用例 → `340a4ca0`, 16 用例) 都已变化 (L77 新增 2 条用例)。验证期间仓库仍被其它流并发修改, 本报告只对上述快照负责。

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

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1` (沿用流 52 已确认的缺口修复: 编译器运行时自身依赖协程)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:coroutines-core:coroutines-test:junit:hamcrest> -d classes <4 个源文件>`。

**零 stub**: 这 4 个源文件只依赖标准库、协程与 JUnit, 不触碰 Android/Hilt/Room/VpnController (`R`/`BuildConfig`/`android.util.Log`/`VpnController` log-sink 都没有用到), 因此不需要任何替身类。

步骤:

1. 快照 4 个源文件到 `copysrc/{main,test}/` 并记录哈希 (上表)。
2. **单段编译**: 3 个主源 + 1 个测试源一起编译进 `classes/` —— 同模块编译, `internal` (`pendingCount()`, `holdsLockForTest()`) 自然可见, 等价于 Gradle 同模块测试可见性, 无需 `-Xfriend-paths`。
3. 运行: `java -cp <classes:stdlib:coroutines-core:coroutines-test:junit:hamcrest> org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinatorTest`。

## Suite

| 测试类 (快照 SHA-256 前 8 位) | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinatorTest` (`340a4ca0`, **16 用例**) | `data/remote/ssh/HostKeyTrustCoordinator.kt`、`HostKeyTrustAnswer.kt`、`domain/vpn/HostKeyTrustDecision.kt` (`HostKeyPresentation`) | kotlinx-coroutines (core + test, `runTest` 虚拟时间)、JUnit |

用例数按 `@Test` 注解清点 = **16**, 与 JUnit 实际执行数逐一相符; 文件里没有 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `HostKeyTrustCoordinatorTest` | OK (76 class, 0 error, 0 warning) | 16 | 0 | 0 | 0 | PASS — `OK (16 tests)`, 0.111s, 退出码 0 |

连续运行 2 次, 两次均为 `OK (16 tests)`。

## Failures

无。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 好在本套件是纯 JVM 逻辑 (协调器/呈现类型不依赖 Android)。
- **不是全量主源编译**: 只编译了本套件闭包内的 3 个主源文件; 没有 Hilt/KSP/Room 代码生成, 也不代表全仓其它用例。
- **快照不是稳定工作树**: 验证期间仓库被其它流并发修改, 且这 4 个文件相对 HEAD `391efd8` 是未跟踪文件; 本报告只对开头列出的四个文件哈希负责。
- `runTest` 使用虚拟时间调度器, 并发都由 `CompletableDeferred` 闸门驱动 (不用 sleep、不赌真实时间), 因此结果对机器速度不敏感; 但真实多线程交错 (协调器的 `synchronized(lock)`) 在单线程测试调度下只覆盖到协程交错, 不是真正的线程竞态压测。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。

## 结论

- `HostKeyTrustCoordinatorTest`: **PASS** (16/16)。
- **未发现真实 bug**: 全绿, 无断言失败、无异常、无跳过。
