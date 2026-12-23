# 纯 JVM 套件验证 · 流 L101 (PacketChecksumPropertyTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-106`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 366 个未提交改动 (仓库被其它流并发修改), 本报告只对下列哈希负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| DNS 库 | `dnsjava:dnsjava` (`RemoteLookup` 的 `org.xbill.DNS` 依赖) | 3.6.5 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`, 以及 `kotlinx-coroutines-core-jvm 1.10.1` (编译器启动时要加载 `kotlinx.coroutines.CoroutineScope`; 首次尝试缺它时在任何源码被编译之前就报 `ClassNotFoundException`, 补上后正常)。
**不需要 android.jar, 也不需要任何 stub**: 本套件的生产源闭包 (`ChecksumCalculator` / `PacketWriter` / `RemoteLookup`) 是纯 JVM, 没有 Android/Hilt/Room 引用。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`; 测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (本套件调用 `internal object RemoteLookup` 的 `normalizeQueryId`, 且测试在 `domain.vpn` 包、实现在 `data.remote.ssh` 包, 没有 friend-paths 根本编译不过)。

步骤 (两段编译 + JUnitCore 运行):

1. **生产源编译** → `out-main/`: 3 个真实 `.kt` (`domain/vpn/ChecksumCalculator.kt`、`domain/vpn/PacketWriter.kt`、`data/remote/ssh/RemoteLookup.kt`), **3 个 class, 0 error, 0 warning**。
2. **测试源编译** → `out-test/`: `PacketChecksumPropertyTest.kt`, **1 个 class, 0 error, 0 warning**。
3. `java -cp <out-test:out-main:libs> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.PacketChecksumPropertyTest`。

**源码快照 (SHA-256)**:

| 文件 | SHA-256 |
|---|---|
| `domain/vpn/ChecksumCalculator.kt` | `47f5e32d3c7cb54fa8ce3c1b40eb08e5d37f379f1a84a23cf3fbcc1c0f0e4e81` |
| `domain/vpn/PacketWriter.kt` | `51aaf88eff82545367ba1480cd245a67c16902b2cea6fad580b7f8e3a75bb26f` |
| `data/remote/ssh/RemoteLookup.kt` | `b31ec34b720d6208b2bf91e5f153adc0a544fc1fc32ae8255e3208972fb61e4b` |
| `domain/vpn/PacketChecksumPropertyTest.kt` (测试) | `2f8589770cc0d73c3aaa5494e7502c01db891fe39feab53c04d4667fec586131` |

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.PacketChecksumPropertyTest` | 3 (`@Test` 清点 = JUnit 执行数) | `ChecksumCalculator.kt`、`PacketWriter.kt`、`RemoteLookup.kt` | JUnit 4, dnsjava |

文件内没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。三条用例分别是: 随机 IPv4 头的 one's complement 校验和自洽 (500 组)、随机 IPv4/IPv6 TCP 段校验和验算为 0 (400 组)、DNS 查询 ID 归一化恒在 1..65535 (10000 组 + 两条边界断言)。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `PacketChecksumPropertyTest` | OK | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, JUnit 计时 0.033s |

共运行 4 次, 全部 `OK (3 tests)`。每次进程的实际耗时 (含 JVM 启动) 在 **0.16s ~ 0.22s** 之间; 已按 300s 进程超时兜底, 远未触发。属性测试固定种子 (`Random(20261130)`), 结果可复现。

## Failures

无。3 个用例全绿, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 本闭包不含 Android 类, 所以这一点影响很小。
- **工作树是并发修改中的状态**: 仓库当时有 366 个未提交改动, 结果只对表中哈希负责; 之后的改动可能改变结论。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 只影响可见性检查。
- **属性测试是有限样本, 不是证明**: 固定种子只覆盖 500 个 IPv4 头 / 400 个 TCP 段 / 10000 个查询 ID; 种子固定换来可复现, 也意味着样本集永远相同。
- **TCP 用例是自洽性断言而非独立正确性**: 它用 `PacketWriter.writeTcpChecksum` 写校验和, 再用 `ChecksumCalculator.tcpChecksum` 复算为 0 —— 两条路径共用同一实现, 伪头若有系统性错误会被同时抵消。IPv4 头用例则用测试内**独立实现**的 one's complement 求和, 强度更高。`icmpv6Checksum` 不在本套件覆盖范围内。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总, 不代表全仓其余用例。
- 本套件不触资源 (无线程池/文件/socket), 不是资源泄漏矩阵的替代品。

## 结论

- **`PacketChecksumPropertyTest`: PASS (3/3)**。
- **未发现真实 bug**: 当前 `ChecksumCalculator` / `PacketWriter` / `RemoteLookup.normalizeQueryId` 通过全部三条属性不变量 (IPv4 头校验和自洽、IPv4/IPv6 TCP 校验和验算为 0、查询 ID 恒非零且不越界)。
