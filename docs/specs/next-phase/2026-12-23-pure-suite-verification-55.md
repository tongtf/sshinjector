# 纯 JVM 套件验证 · 流 55 (DataPlaneSnapshotTest)

> 2026-12-23 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-55`。
> 源码快照取自工作树 HEAD `391efd8` (repo: `/Users/tongtengfei/workspace/sshinjector`), 两个文件的 SHA-256:

| 文件 | SHA-256 (前 8 位) |
|---|---|
| `domain/vpn/DataPlaneSnapshot.kt` | `f0c17b5e` |
| `domain/vpn/DataPlaneSnapshotTest.kt` | `3100ac08` |

> 汇总哈希 (`cat DataPlaneSnapshot.kt DataPlaneSnapshotTest.kt | shasum -a 256`): `dc6e7411…60ebed`。验证期间仓库仍被其它流并发修改, 结果只对上述快照负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1` (流 52 曾因缺协程在编译器进程里抛 `NoClassDefFoundError`, 本流预先带上; 本流未再遇到该问题)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest> -d classes DataPlaneSnapshot.kt DataPlaneSnapshotTest.kt`。

**零 stub**: 两个源文件只依赖标准库与 JUnit。`DataPlaneSnapshot` 是纯字符串拼装 + 速率算术 (`buildList`/`joinToString`/`String.format(Locale.ROOT)`), 不触碰 Android/Hilt/Room/VpnController, 也没有 `R`/`BuildConfig`/`android.util.Log`/log-sink 需求。

步骤:

1. 快照 2 个源文件到 `copysrc/` 并记录哈希 (上表)。
2. **单段编译**: 主源 + 测试源一起编译进 `classes/` —— 同模块编译, `internal data class DataPlaneSnapshot` 对测试自然可见, 等价于 Gradle 同模块测试可见性, 无需 `-Xfriend-paths`。结果 **3 个 class, 0 error, 0 warning**。
3. 运行: `java -cp <classes:stdlib:junit:hamcrest> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.DataPlaneSnapshotTest`。

## Suites

| 测试类 (快照 SHA-256 前 8 位) | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.DataPlaneSnapshotTest` (`3100ac08`, 24 用例) | `domain/vpn/DataPlaneSnapshot.kt` (`render()` / `bytesText()` / `rateText()`) | Kotlin 标准库、JUnit |

用例覆盖: 方向语义 (`upBytes` = 读 TUN = 上行, `downBytes` = 写 TUN = 下行)、每个排障字段仍被渲染、新增计数器字段 (日志丢弃 / 审计环 / DNS 代际拒绝 / reconciler 子任务) 的零值显式渲染与独立性、故障归因/出口诊断节的省略与固定追加顺序、字节格式化与速率算术 (整数除法不虚高、无基线不编速率)、两条逐字节 golden。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DataPlaneSnapshotTest` | OK | 24 | 0 | 0 | 0 | PASS — `OK (24 tests)`, 0.045s |

用例数按 `@Test` 注解清点 (24), 与 JUnit 实际执行数 (24 个点) 逐一相符; 文件里没有 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

## Failures

无。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 好在被测代码是纯 JVM 逻辑 (无 Android 依赖)。
- **不是全量主源编译**: 只编译了本套件闭包内的 1 个主源文件; 没有 Hilt/KSP/Room 代码生成, 也不代表全仓其它用例。
- **快照不是稳定工作树**: 验证期间仓库被其它流并发修改; 本报告只对开头列出的两个文件哈希负责。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。
- 该套件全是纯函数断言, 无并发/时序成分, 结果对机器速度不敏感。

## 结论

- `DataPlaneSnapshotTest`: **PASS** (24/24)。
- **未发现真实 bug**: 套件全绿, 无断言失败、无异常、无跳过。
