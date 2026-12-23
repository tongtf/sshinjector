# 纯 JVM 套件验证 · 流 L47 (`SessionTeardownTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-68`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (缓存中最高版本; 项目 pin 1.10.1) | 1.10.2 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm 1.10.2`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`SessionTeardown` 是 `internal class`)。

**零 stub**: 本套件的闭包 (`SessionTeardown.kt` + `SessionTeardownTest.kt`) 只 import `kotlinx.coroutines` (`CancellationException`/`NonCancellable`/`withContext`/`runBlocking`) 与 JUnit/Hamcrest, 不触碰任何 Android 框架类, 因此连 `android.jar` 都不需要进 classpath, 也没有手写任何替身 (对比其它流的 `android.util.Log`/`R`/`BuildConfig` stub)。

命令 (essence):

```bash
java -Xmx2g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stdlib:coroutines> \
  -d out app/src/main/java/cn/srv0/sshinjector/domain/vpn/SessionTeardown.kt
java -Xmx2g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stdlib:coroutines:junit:hamcrest:out> \
  -d test-out app/src/test/java/cn/srv0/sshinjector/domain/vpn/SessionTeardownTest.kt
java -ea -cp <test-out:out:stdlib:coroutines:junit:hamcrest> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.SessionTeardownTest
```

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.SessionTeardownTest` (5 用例) | `domain/vpn/SessionTeardown.kt` (`run()` 的清理顺序、单步异常隔离、`CancellationException` 记录后原样上抛、`NonCancellable` 包裹) | `kotlinx-coroutines-core-jvm` (`runBlocking`/`CancellationException`)、JUnit4 + Hamcrest; 无 Android 依赖 |

5 个用例 (按源码 `@Test` 注解):

1. `runs every step in the documented order` — 8 个步骤事件严格按 取样→DNS→TCP→落盘→停隧道→清预算→关流→再落盘 排列。
2. `a throwing step does not skip later steps` — `stopTunnels` 抛 `IllegalStateException` 后, 后续 清预算/关流/再落盘 仍全部执行, 且该步被归因 (`error:stopTunnels`)。
3. `errors in different steps are attributed and all reported` — 4 个不同步骤各抛异常, `onStepError` 收到 4 个对应步骤名 (含两次落盘的独立步骤名 `flushUsageBefore`/`flushUsageAfter`)。
4. `CancellationException is rethrown only after every cleanup step ran` — 取消点之后的清理步骤仍执行, 异常在最后原样上抛 (不被当作清理失败吞掉)。
5. `usage is flushed both before and after tunnels stop` — 恰好两次落盘, 分别在停隧道之前/之后。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `SessionTeardownTest` | OK (main exit 0, test exit 0, 0 warning) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, exit 0 |

- 生产源 (`SessionTeardown.kt`) 与测试源各一次编译均退出码 0、无 warning; `test-out` 共 15 个 class 文件 (含 lambda 合成类)。
- 用例数按源码 `@Test` 注解清点 = **5**, 与 JUnit 实际执行数 (5) 一致; 文件里没有 `@Ignore`、没有 `Assume.`。
- 连续 3 次运行全绿: `Time: 0.053` / `0.038` / `0.049` 秒。
- 本流只覆盖 `SessionTeardownTest`; 同目录的 `SessionTeardownWiringTest` (锁"两条调用路径都接线且 `forceReset` 不得重新内联") 不在本流的编译范围。

## Failures

无。5 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。不过本套件不触碰任何 Android 框架类, 运行时语义与设备无关 (纯协程编排)。
- **不是全量模块编译**: 只编译了本套件的闭包 (`SessionTeardown.kt` + `SessionTeardownTest.kt`), 不代表全仓其它源码或用例。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- 依赖 classpath 取自 Gradle 缓存: 协程用 1.10.2 而项目 pin 1.10.1 (套件只用到 `runBlocking`/`withContext`/`NonCancellable` 等稳定 API)。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 运行期间工作树可能含其它并发流的未提交改动; 结论描述的是编译那一刻的树。

## 结论

- `SessionTeardownTest`: **PASS (5/5)**, 3 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下清理编排语义 (步骤顺序、单步失败不跳过、按步骤归因、取消最后原样上抛、停隧道前后双落盘) 全部符合套件断言, 无断言失败、无异常、无跳过。
