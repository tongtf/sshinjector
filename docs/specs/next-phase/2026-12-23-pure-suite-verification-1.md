# 纯 JVM 套件验证 · 流 214 (KnownHostsV2CodecTest / HostKeyTrustDecisionTest)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream214-verify`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的 classpath, 因此不可能掩盖被测代码的问题):
`kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0` (缺前两者编译器报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`, 缺 annotations 报 `org/jetbrains/annotations/NotNull`)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn`, `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`KnownHostsV2Codec`、`V2Entry`、`decideHostKeyTrust` 都是 `internal`), 只影响可见性检查, 不影响被测代码的生成逻辑。

步骤 (两段编译 + 一次运行):
1. 编译生产源 → `classes-main` (19 个 class, 无诊断输出);
2. 编译两个测试类 → `classes-test` (3 个 class, 无诊断输出);
3. `java -cp <stdlib:junit:hamcrest:classes-main:classes-test> org.junit.runner.JUnitCore <两个测试类>`。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.KnownHostsV2CodecTest` | `app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/KnownHostsV2Codec.kt` (含 `V2Entry`/`V2Issue`/`V2IssueKind`/`V2DecodeResult`) | 仅 JDK (`java.io`/`java.security`/`java.util.Base64`) + JUnit |
| `cn.srv0.sshinjector.domain.vpn.HostKeyTrustDecisionTest` | `app/src/main/java/cn/srv0/sshinjector/domain/vpn/HostKeyTrustDecision.kt` (含 `HostKeyTrust`/`HostKeyConfirmation`/`HostKeyPresentation`/`decideHostKeyTrust`) | 仅 Kotlin 标准库 + JUnit |

两个生产文件都只 import JDK/Kotlin 标准库 (无 Android、无 Hilt、无 Room), 所以**没有使用任何 stub**。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `KnownHostsV2CodecTest` | OK | 45 | 0 | 0 | 0 | PASS |
| `HostKeyTrustDecisionTest` | OK | 21 | 0 | 0 | 0 | PASS |
| 合并一次运行 (`JUnitCore` 同时装载两类) | OK | 66 | 0 | 0 | 0 | `OK (66 tests)`, 用时 0.219s |

用例数按 `@Test` 注解清点 (45 + 21 = 66) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。

## Failures

无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 这次在 JDK 17.0.20.1 上跑, 不是 Android 运行时。两个套件都用 `java.util.Base64` 与 `MessageDigest("SHA-256")`; Android 13 (minSdk 33) 有 `java.util.Base64` (API 26+), 但设备上的 SHA-256 由 Conscrypt 提供, 本验证不覆盖该实现差异。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 不是真实的 Gradle 模块配置; 若 CI 的编译 Classpath (`android.jar` 等) 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余 900+ 用例。
- 编译器进程的 coroutines/annotations jar 不在测试 Classpath 上, 所以测试结果不受它们影响; 但若未来测试本身引入协程, 需要显式加回。
- 未运行 Gradle 的 `testDebugUnitTest`, 因此 JUnit 报告 XML / `testLogging` 输出形态与 CI 不同 (这里只有控制台汇总)。

## 结论

- `KnownHostsV2CodecTest`: **PASS** (45/45)。
- `HostKeyTrustDecisionTest`: **PASS** (21/21)。
- 本轮**未发现真实 bug**: 两个套件对当前源码全绿, 无断言失败、无异常。
