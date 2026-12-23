# 纯 JVM 套件验证 · 流 L95 (HostKeyTrustGateTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-101`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 365 个未提交改动 (仓库被其它流并发修改), 本报告只对下列哈希负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 协程测试 | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`。
**不需要 android.jar**: 本套件的生产源闭包 (gate/coordinator/answer/判定核心/观测) 是纯 JVM, 没有 Android/Hilt/Room 引用。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`; 测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (本套件用到 `HostKeyTrustCoordinator.pendingCount()`、`AppLogHub.resetForTest()`)。

步骤 (两段编译 + JUnitCore 运行):

1. **生产源编译** → `out-main/`: 9 个文件 = 8 个真实 `.kt` + 1 个 stub, **37 个 class, 0 error**。
2. **测试源编译** → `out-test/`: `HostKeyTrustGateTest.kt`, **82 个 class, 0 error**。
3. `java -cp <out-test:out-main:libs> org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGateTest`。

**唯一的 stub** (不替代任何被测信任逻辑): `cn.srv0.sshinjector.domain.usecase.VpnController` —— gate 的 `cancelAll` 降级路径只用到它的日志出口。stub 与生产同名 companion 函数**同语义**: `appLog(message, level)` 逐字转发 `AppLogHub.appLog(message, level)` (对照 `VpnController.kt` 的 companion)。真 `VpnController` 的 VPN 编排与本套件无关, 为它编译半个 app 只会引入无关噪声。
**stub 保真度自检 (变异)**: 把 stub 换成 no-op 后重编译重跑, 恰好 1 条用例失败 —— `cancelAll completes the pending answer when the coordinator provider throws`, `AssertionError: 取消失败必须恰好记一条 WARNING: [] expected:<1> but was:<0>`。说明该 stub 是承重的、与生产行为一致, 并没有把断言悄悄放行。

**源码快照 (SHA-256)**:

| 文件 | SHA-256 |
|---|---|
| `data/remote/ssh/HostKeyTrustGate.kt` | `ad79764b…21c4` |
| `data/remote/ssh/HostKeyTrustCoordinator.kt` | `22d05e44…20d` |
| `data/remote/ssh/HostKeyTrustAnswer.kt` | `8a57a391…936` |
| `domain/vpn/HostKeyTrustDecision.kt` | `c1e1069e…39c` |
| `domain/obs/AppLogHub.kt` | `789d05c2…ae4` |
| `domain/obs/AppMetrics.kt` | `ca5846dc…854` |
| `domain/obs/LogLevel.kt` | `ff86c1f6…71a` |
| `domain/obs/LogLine.kt` | `ae659787…437` |
| `data/remote/ssh/HostKeyTrustGateTest.kt` (测试) | `dc0a71aa…435` |

测试文件哈希与流 20 报告 (recipe `2026-12-23-pure-suite-verification-27.md`) 记录的快照**完全相同** (`dc0a71aa`); 生产侧 gate/coordinator 是当前工作树版本, 已含协调器的可取消提示信号 (`Pending.cancelled`) 与锁外完成 (`decided` + `finishLocked`)。

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGateTest` | 31 (`@Test` 清点 = JUnit 执行数) | `HostKeyTrustGate.kt`、`HostKeyTrustCoordinator.kt`、`HostKeyTrustAnswer.kt`、`domain/vpn/HostKeyTrustDecision.kt` (`HostKeyPresentation`)、`domain/obs/{AppLogHub,AppMetrics,LogLevel,LogLine}.kt` | kotlinx-coroutines (core + test, `runTest` 虚拟时间)、JUnit |

文件内没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `HostKeyTrustGateTest` | OK | 31 | 0 | 0 | 0 | PASS — `OK (31 tests)`, 0.392s |

重复运行 3 次 (共 4 次) 全部 `OK (31 tests)`: 套件用 `runTest` 虚拟时间 + `runCurrent` 驱动, 不 sleep、不赌真实线程时序, 结果确定。

## Failures

无。31 个用例全绿, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 本闭包不含 Android 类, 所以这一点影响很小。
- **`VpnController` 是 stub**: 只覆盖日志出口 (与生产逐字同语义, 且有上述变异自检); 没有编译真正的 `VpnController`/VPN 编排。其它 8 个生产文件都是仓库原文。
- **工作树是并发修改中的状态**: 仓库当时有 365 个未提交改动 (7 个相关文件里 `AppLogHub.kt` 已修改, 其余 6 个为未跟踪的新文件)。结果只对表中哈希负责; 之后的改动可能改变结论。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 只影响可见性检查。
- 无覆盖率、无变异测试 (除上面那次 stub 自检)、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总, 不代表全仓其余用例。
- 本套件不触资源 (无线程池/文件/socket), 不是资源泄漏矩阵的替代品。

## 结论

- **`HostKeyTrustGateTest`: PASS (31/31)**。
- **未发现真实 bug**: 当前 gate/coordinator (含可取消提示信号与锁外完成改动) 通过全部 31 条不变量 (批准/拒绝/迟到答案/串行化/合并/取消/UI 可见性/调用方取消)。
