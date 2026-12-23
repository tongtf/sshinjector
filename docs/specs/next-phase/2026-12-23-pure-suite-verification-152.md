# 纯 JVM 套件验证 · 流 152 (HostKeyTrustFlowTest)

> 2026-12-23 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-152`。
> 源码快照取自工作树 (repo: `/Users/tongtengfei/workspace/sshinjector`), 四个文件的 SHA-256:

| 文件 | SHA-256 (前 8 位) | 对比流 52 快照 |
|---|---|---|
| `data/remote/ssh/HostKeyTrustAnswer.kt` | `8a57a391` | 未变 |
| `data/remote/ssh/HostKeyTrustCoordinator.kt` | `22d05e44` | **已变** (流 52 为 `7fffa65b`) |
| `domain/vpn/HostKeyTrustDecision.kt` | `c1e1069e` | 未变 |
| `domain/vpn/HostKeyTrustFlowTest.kt` | `ec0d5121` | 未变 |

> 汇总哈希 (`cat copysrc/*.kt | shasum -a 256`): `3f3dcfb9…e559a3`。
> 协调器已按"结果在锁外完成 / 冲突路径叫醒提示"改过 (见其 `Pending.decided`、`finishLocked`、
> `request()` 冲突分支的 `result.complete` + `cancelled.complete`), 本报告验证的是**改动后**的协调器;
> 测试文件本身未变, 仍在旧快照下全部通过。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 协程测试 | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` (提供 `runTest`/虚拟时间) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、
`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`
(沿用流 52 的发现: Kotlin 2.4.20 编译器运行时自身依赖协程, 缺了会 `NoClassDefFoundError:
kotlinx/coroutines/CoroutineScope`)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:coroutines-core:coroutines-test:junit:hamcrest> -d classes <4 个源文件>`。

**零 stub**: 3 个主源 + 1 个测试源只依赖标准库、协程与 JUnit, 不触碰 Android/Hilt/Room/VpnController,
没有任何替身需要记录。4 个文件同段编译, `internal` (`decideHostKeyTrust`、`pendingCount()`) 自然可见,
等价于 Gradle 同模块测试可见性。

## Suite

| 测试类 (快照 SHA-256 前 8 位) | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.HostKeyTrustFlowTest` (`ec0d5121`, 10 用例) | `data/remote/ssh/HostKeyTrustCoordinator.kt`、`HostKeyTrustAnswer.kt`、`domain/vpn/HostKeyTrustDecision.kt` (`HostKeyPresentation`/`decideHostKeyTrust`) | kotlinx-coroutines (core + test, `runTest` 虚拟时间 + `CompletableDeferred` 闸门)、JUnit |

## Results

| 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|
| OK — 52 个 class, 0 error, 0 warning | 10 | 0 | 0 | 0 | **PASS** — `OK (10 tests)`, 0.057s |

- 用例数按 `@Test` 注解清点 = 10, 与 JUnit 实际执行数逐一相符; 无 `@Ignore`/`Assume.`。
- 连跑 3 次均为 `OK (10 tests)`, 无抖动 (全部用例由 `runTest` 虚拟时间 + `CompletableDeferred` 闸门驱动, 不赌真实时间)。
- 冲突用例 (`concurrent conflicting presentations are both rejected and never trusted`) 对**改动后**的协调器通过:
  闯入者拿到 `Rejected(CONFLICT)` 且只弹过一次提示, 组长在闸门放行「信任」之后仍被判 `Rejected(CONFLICT)`。

## Failures

无。0 失败、0 错误、0 跳过, 不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 该套件是纯 JVM 逻辑, 不依赖 Android。
- **不是全量主源编译**: 只编译了套件闭包内的 3 个主源文件; 无 Hilt/KSP/Room 代码生成, 也不代表其它套件。
- **快照不是稳定工作树**: 仓库正被其它流并发修改; 本报告只对开头列出的四个文件哈希负责。
- 单线程测试调度只覆盖协程交错, 不是真正的多线程竞态压测 (协调器的 `synchronized(lock)` 未被并发线程压)。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。

## 结论

- `HostKeyTrustFlowTest`: **PASS** (10/10), 编译 0 error 0 warning。
- **未发现真实 bug**: 套件全绿, 无断言失败、无异常、无跳过。协调器在流 52 之后有过改动
  (哈希 `7fffa65b` → `22d05e44`, 完成动作移出锁 + 冲突路径唤醒提示), 本套件对改动后的版本仍然通过。
