# 纯 JVM 套件验证 · 流 L110 (ExitRuleParserIpLiteralTest / ExitRuleTextTest / ExitReconcileTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream112-verify`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 被测代码协程库 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与应用声明的 `coroutines-android` 同版本线) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的 classpath, 因此不可能掩盖被测代码的问题):
`kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`ExitRuleParser.parseIpLiteral`、`staleExitIds` 都是 `internal`), 只影响可见性检查, 不影响被测代码的生成逻辑。

步骤 (两段编译 + 三次单跑 + 一次合并运行):
1. 编译 8 个生产源 → `classes-main` (28 个 class, 无诊断输出);
2. 编译 3 个测试类 → `classes-test` (3 个 class, 无诊断输出);
3. `java -cp <stdlib:coroutines:junit:hamcrest:classes-main:classes-test> org.junit.runner.JUnitCore <测试类>`。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.routing.ExitRuleParserIpLiteralTest` | `app/src/main/java/cn/srv0/sshinjector/domain/vpn/routing/ExitRuleParser.kt` (`parseIpLiteral`) | 同包的 `ExitRule.kt` / `RouteTarget.kt` / `domain/vpn/CidrRoute.kt` / `domain/vpn/exit/ExitId.kt` / `domain/vpn/AppUidResolver.kt` (真实源码, 无 stub) + JDK + JUnit |
| `cn.srv0.sshinjector.domain.vpn.routing.ExitRuleTextTest` | `app/src/main/java/cn/srv0/sshinjector/domain/vpn/routing/ExitRuleText.kt` (`renameExit` / `removeExitRules` / `prependAppRule`) | 同上 (另引用 `ExitRuleParser.MAX_RULES`) + JDK + JUnit |
| `cn.srv0.sshinjector.domain.vpn.routing.ExitReconcileTest` | `app/src/main/java/cn/srv0/sshinjector/domain/vpn/routing/ExitReconcile.kt` (`staleExitIds`) | 仅 Kotlin 标准库 + JUnit |

被测闭包全部是纯 JVM/Kotlin 源码 (无 Android、无 Hilt、无 Room), 所以**没有使用任何 stub**。唯一需要显式补的传递依赖是协程库: `AppUidResolver.kt` 的 `UidRequest.await` 是 `suspend` 函数, 缺 `kotlinx-coroutines-core` 会编译失败, 因此把真实协程库放上 classpath, 而不是给 `AppUidResolver` 造替身。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ExitRuleParserIpLiteralTest` | OK | 2 | 0 | 0 | 0 | PASS (`OK (2 tests)`, JUnit 计时 0.011s) |
| `ExitRuleTextTest` | OK | 12 | 0 | 0 | 0 | PASS (`OK (12 tests)`, JUnit 计时 0.038s) |
| `ExitReconcileTest` | OK | 3 | 0 | 0 | 0 | PASS (`OK (3 tests)`, JUnit 计时 0.02s) |
| 合并一次运行 (`JUnitCore` 同时装载三类) | OK | 17 | 0 | 0 | 0 | `OK (17 tests)`, JUnit 计时 0.037s |

用例数按 `@Test` 注解清点 (2 + 12 + 3 = 17) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 这次在 JDK 17.0.20.1 上跑, 不是 Android 运行时。三个套件只用到 `java.net.InetAddress` 与字符串操作; Android 13 (minSdk 33) 的 `InetAddress` 行为理论上一致, 但本验证不覆盖设备侧实现差异。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 不是真实的 Gradle 模块配置; 若 CI 的编译 Classpath (`android.jar` 等) 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- **协程库版本是 1.10.1** (对齐应用声明), 只用于让 `AppUidResolver.kt` 的 `suspend` 签名编译通过; 三个套件都不执行协程代码。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
- 未运行 Gradle 的 `testDebugUnitTest`, 因此 JUnit 报告 XML / `testLogging` 输出形态与 CI 不同 (这里只有控制台汇总)。

## 结论

- `ExitRuleParserIpLiteralTest`: **PASS** (2/2)。
- `ExitRuleTextTest`: **PASS** (12/12)。
- `ExitReconcileTest`: **PASS** (3/3)。
- 本轮**未发现真实 bug**: 三个套件对当前源码全绿, 无断言失败、无异常、无编译告警。
