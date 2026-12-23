# 纯 JVM 套件验证 · 流 107 (三个源码守卫)

> 2026-12-23 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-107`。
> 源码快照取自工作树 (repo: `/Users/tongtengfei/workspace/sshinjector`, HEAD `391efd8`; 验证期间仓库仍被其它流并发修改, 本报告只对下面列出的哈希负责)。

被测的三个测试文件 (快照 SHA-256, 前 8 位):

| 文件 | 快照 SHA-256 |
|---|---|
| `data/remote/ssh/RemoteResolveMechanismGuardTest.kt` (tracked) | `49c78d9c…8fc14f` |
| `data/remote/ssh/HostKeyTrustClassificationSourceGuardTest.kt` (未跟踪 `??`) | `0e3a3cfb…2f09` |
| `data/remote/ssh/JschPlannerClockSourceGuardTest.kt` (未跟踪 `??`) | `923ce744…e743` |

它们是**只读源码文本**的守卫, 运行时会去读下列生产源; 运行时刻的哈希:

| 被读生产源 | SHA-256 (前 8 位) | git 状态 |
|---|---|---|
| `data/remote/ssh/RemoteCommandRunner.kt` | `634a2c17` | `M` |
| `data/remote/ssh/HostKeyTrustGate.kt` | `ad79764b` | `??` |
| `data/remote/ssh/HostKeyTrustCoordinator.kt` | `22d05e44` | `??` |
| `data/remote/ssh/HostKeyTrustAnswer.kt` | `8a57a391` | `??` |
| `data/remote/ssh/JschSshClient.kt` | `f61b31c3` | `M` |
| `data/remote/ssh/ChannelOpenPlanner.kt` | `442eb8e2` | `M` |
| `data/remote/ssh/ChannelCandidateOrdering.kt` | `88862d9f` | 干净 |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1` (编译器运行时自身依赖协程; 这与流 52/102 已确认的配方一致)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest> -d classes <3 个测试源>`。

**零 stub**: 这三个守卫只依赖标准库 (含 `java.io.File`) 与 JUnit, 不触碰 Android/Hilt/Room/VpnController/`R`/`BuildConfig`/`android.util.Log`, 也没有被测生产代码需要一起编译 (它们只读文本)。因此 classpath 里不需要任何替身类, 也不需要协程库。

步骤:

1. 快照 3 个测试文件到 `src/` 并记录哈希 (上表)。
2. **单段编译**: 3 个测试源一起编译进 `classes/` (5 个 `.class`), 退出码 0, 无警告。
3. 按各守卫声明的 cwd 模式运行 `org.junit.runner.JUnitCore <测试类>`:
   - `HostKeyTrustClassificationSourceGuardTest` / `JschPlannerClockSourceGuardTest` 的 `source()`/`readSource()` 同时尝试 `src/main/java/…` 与 `app/src/main/java/…` → 仓库根与 `app/` **两种 cwd 都跑**;
   - `RemoteResolveMechanismGuardTest` 只写死 `src/main/java/…` 一个相对路径 (没有 `app/` 兜底) → **只支持 cwd = `app/`**, 在仓库根运行必然失败 (见 Limitations)。

## Suites

| 测试类 (快照 SHA-256 前 8 位) | 用例数 | 被测/被读生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.RemoteResolveMechanismGuardTest` (`49c78d9c`) | **2** | `RemoteCommandRunner.kt` (远端解析必须走 direct-tcpip + 自组 DNS 报文, 禁 exec/getent) | JUnit、`java.io.File` |
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustClassificationSourceGuardTest` (`0e3a3cfb`) | **10** | `HostKeyTrustGate.kt`、`HostKeyTrustCoordinator.kt`、`HostKeyTrustAnswer.kt` (UI 不可用 vs 用户拒绝的归因分类) | JUnit、`java.io.File` |
| `cn.srv0.sshinjector.data.remote.ssh.JschPlannerClockSourceGuardTest` (`923ce744`) | **5** | `JschSshClient.kt`、`ChannelOpenPlanner.kt`、`ChannelCandidateOrdering.kt` (planner 单调时钟接线, 迟滞后置保留墙钟) | JUnit、`java.io.File` |

用例数按 `@Test` 注解清点 (2 / 10 / 5 = **17**), 与 JUnit 实际执行数逐一相符; 三个文件里都没有 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

## Results

| 套件 | cwd | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|---|
| `RemoteResolveMechanismGuardTest` | `app/` | OK (5 class, 0 error, 0 warning) | 2 | 0 | 0 | 0 | PASS — `OK (2 tests)`, 0.015s, 退出码 0 |
| `HostKeyTrustClassificationSourceGuardTest` | 仓库根 | OK (同上) | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)`, 0.076s, 退出码 0 |
| `HostKeyTrustClassificationSourceGuardTest` | `app/` | OK (同上) | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)`, 0.087s, 退出码 0 |
| `JschPlannerClockSourceGuardTest` | 仓库根 | OK (同上) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.059s, 退出码 0 |
| `JschPlannerClockSourceGuardTest` | `app/` | OK (同上) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.055s, 退出码 0 |
| `RemoteResolveMechanismGuardTest` (对照) | 仓库根 | OK | 2 | 2 | 0 | 0 | FAIL (按设计) — 见 Limitations |

声明了双 cwd 的两个守卫在两种 cwd 下都是全绿。全部套件连跑 2 次, 结果一致 (`OK (2/10/5 tests)`)。

## Failures

正式结果 (按声明的 cwd 模式): **0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

对照运行 (仓库根跑 `RemoteResolveMechanismGuardTest`, 该守卫并不声明支持这种 cwd) 的首个失败:

```
java.lang.AssertionError: 缺少 RemoteCommandRunner.kt: /Users/tongtengfei/workspace/sshinjector/src/main/java/cn/srv0/sshinjector/data/remote/ssh/RemoteCommandRunner.kt
    at ...RemoteResolveMechanismGuardTest.sourceText(RemoteResolveMechanismGuardTest.kt:20)
```

这是 cwd 不匹配的预期表现 (它只查 `src/main/java/…`), 不是代码缺陷; 从 `app/` 运行即通过。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 这三个套件是纯 JVM 文本守卫, 不依赖 Android。
- **不是全量主源编译**: 只编译了 3 个测试源, 生产源只被当作文本读取; 没有 Hilt/KSP/Room 代码生成, 也不代表全仓其它用例。
- **守卫读的是活的工作树**: 验证期间仓库被其它流并发修改 (上表多个生产源是 `M`/`??`), 结果只对列出的哈希负责; 生产源再变化需要重跑。
- **`RemoteResolveMechanismGuardTest` 只有单一 cwd 模式** (`app/`): 仓库根运行会因相对路径找不到文件而失败, 这是该守卫自身的路径约定, 不是缺陷。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总。

## 结论

- `RemoteResolveMechanismGuardTest`: **PASS** (2/2, cwd=`app/`)。
- `HostKeyTrustClassificationSourceGuardTest`: **PASS** (10/10, 仓库根与 `app/` 双 cwd)。
- `JschPlannerClockSourceGuardTest`: **PASS** (5/5, 仓库根与 `app/` 双 cwd)。
- **未发现真实 bug**: 17/17 全绿, 无断言失败、无异常、无跳过。
