# 纯 JVM 套件验证 · 流 L34 (`Socks5BackpressureTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-L34`
> (`build-run.sh`、`logs/compile-main.log`、`logs/compile-test.log`、`logs/run-junit.log`、`main-out/`、`test-out/`)。
> 源码快照 = 执行时刻的工作区, HEAD `391efd8`。被测的 `BackpressureGate.kt` 与 `Socks5BackpressureTest.kt`
> 都是工作区原文且 **git 干净 (无未提交修改)**: sha256 `aa5a3426…c4abc8` (94 行) / `d984641f…0a53bb` (123 行)。
> 同目录的 `Socks5Connection.kt`/`Socks5Relay.kt` 是未提交修改 ` M` (仅阅读其接线, 本套件不编译它们)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与 Homebrew JDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 | `kotlinx-coroutines-core-jvm` (与 `app/build.gradle.kts` 的 1.10.1 同版) | 1.10.1 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`): `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`annotations 23.0.0`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -module-name app_debug` (与 Gradle 构建同模块名), 测试趟另加 `-Xfriend-paths=<main-out>` (套件访问 `internal class BackpressureGate`)。

**手写 stub: 零个; 也不需要 Android SDK jar。** 被测生产文件 `BackpressureGate.kt` 只 import `kotlinx.coroutines.channels.*` 与 `java.util.ArrayDeque`, 没有任何 Android/Hilt 类型; 测试也只 import `BackpressureGate`、协程、JUnit 与 `java.util.concurrent.*`。因此没有 `android.util.Log`, 没有 `VpnController` 替身, 没有 `R`。

**两趟编译, 全部 exit 0, 无任何编译诊断** (`compile-main.log`/`compile-test.log` 均为 0 字节):

1. **主源码趟**: 工作区的真实 `app/src/main/java/cn/srv0/sshinjector/domain/vpn/BackpressureGate.kt` 编译到 `main-out` (只产出 `BackpressureGate.class`)。
2. **测试趟**: 工作区的真实 `app/src/test/java/cn/srv0/sshinjector/Socks5BackpressureTest.kt` 编译到 `test-out` (3 个 class: 外层 + 第 1 条用例的 `runBlocking` lambda 与其中的 writer 协程 lambda)。

## Suite

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.Socks5BackpressureTest` | `domain/vpn/BackpressureGate.kt` (`BackpressureGate`: `Channel` 出向队列 + 锁内单槽 `pending`/`backlog`、`enqueue` 双检 `trySend`、`resumeIfSpace` 回填、`isBlocked`) | JUnit4; `Dispatchers.Default` 写协程 + `runBlocking` 生产者; 无 Mockito、无假件、无设备 |

用例数按源码 `@Test` 注解清点 = **2**, 与 JUnit 实际执行数一致。文件里没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

覆盖 (这两条正是 `Socks5Connection.backpressureLock`/`enqueueData`/`resumeLocalReadIfSpace` 的底层生产逻辑, 2026-09 抽取成 `BackpressureGate` 后测试与生产共用同一份 `trySend + 单槽发布` 原子代码):

1. `channel outgoing backpressure preserves order and no data loss` (`@Test(timeout = 60_000)`): capacity=4 的闸上并发生产 10_000 条两字节序号, 写协程逐条断言严格递增并 `resumeIfSpace`; 生产者满时走单槽路径, 以 **30s 有界 deadline** 等回填 (无界等待曾让 CI 挂 26min)。最后断言无丢数据、末值 = 9999、`onBlocked` 确实触发过。
2. `single slot refills in order and stays blocked until consumer drains`: capacity=1, 断言第二条进单槽并触发一次 `onBlocked`; 未消费时 `resumeIfSpace` 不解除挂起 (不丢不覆盖); 消费一条后回填成功、`onResumed` 恰好一次、顺序仍是 1 → 2。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `Socks5BackpressureTest` | OK (两趟均 exit 0, 无诊断) | 2 | 0 | 0 | 0 | PASS — `OK (2 tests)`, 连续 **5 轮**独立运行全部通过 |

每轮都是完整 JVM 启动 → JUnit → 退出, 没有复用进程:

| 轮次 | JUnit 报告耗时 | 进程墙钟 (含 JVM 启动) |
|---|---|---|
| 1 | 0.22s | 1s |
| 2 | 未记录 (每轮覆盖 `logs/run-junit.log`, 终端只留墙钟 0s) | 0s |
| 3 | 0.217s | 1s |
| 4 | 0.13s | 1s |
| 5 | 0.107s | 0s |

`build-run.sh` 里对每条 JVM 进程都挂了 **180s 硬看门狗** (`kill -9`), 5 轮一次都没触发; `@Test(timeout = 60_000)` 与内部 30s deadline 也远未接近。没有挂起迹象。

## Failures

无。2 个用例 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **被测面是 `BackpressureGate`, 不是整个 `Socks5Connection`**: 套件只 import 这个闸类。它确实是 `Socks5Connection.outgoingGate` 的生产实现 (构造时传 `lock = backpressureLock`, `onBlocked = { backpressureCount++; suspendLocalRead() }`, `onResumed = resumeLocalReadOps`; `Socks5Relay.startSshWriteLoop` 消费后调 `resumeIfSpace`) —— 这些接线已逐行读对, 但 `Socks5Connection`/`Socks5Relay` 本身 (以及 `fromFlush` 之外的回程、关闭、超时路径) **不在本套件的编译/执行/断言面内**。为免误导, 没有为它们造大量 stub 去"编译一下"; 那既不被用例触达, 也不产生任何断言。
- **并发/时序用例**: 第 1 条依赖 `Dispatchers.Default` 的调度, 但全部等待有界 (30s deadline + JUnit 60s 上限); 慢 CI 上仍可能抖动。本机 5 轮稳定通过 (JUnit 耗时 0.1~0.22s)。
- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行, 无 Robolectric、无真机; 不过本套件本来就不碰 Android API, 这一条对它几乎没有语义损失。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这一个套件, 不代表全仓其余用例。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数。

## 结论

- `Socks5BackpressureTest`: **PASS (2/2)**, 连续 5 轮独立运行一致, 编译零诊断, 无挂起。
- 本轮**未发现真实 bug**: 当前工作区的 `BackpressureGate` (双检 `trySend` + 锁内单槽/后备队列、FIFO 回填、挂起期间不丢不覆盖) 在两条断言下全绿, 无失败、无异常、无跳过。
