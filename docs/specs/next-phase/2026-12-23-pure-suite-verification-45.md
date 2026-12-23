# 纯 JVM 套件验证 · 流 49 (`DomainStatsStoreEpochSourceGuardTest`)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-49`。
> 该套件是**纯源码文本守卫**: 运行时只 `File.readText()` 真实 `DomainStatsStore.kt`, 不需要任何 stub, 也不编译被测主源码。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <junit:hamcrest:kotlin-stdlib> -d <tmp>/out`,
只编译一个源文件 `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStoreEpochSourceGuardTest.kt`。
**单趟编译, 退出码 0, 无任何编译警告**。

命令 (essence):

```bash
java -Xmx2g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -classpath junit-4.13.2.jar:hamcrest-core-1.3.jar:kotlin-stdlib-2.4.20.jar \
  -d /private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-49/out \
  app/src/test/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStoreEpochSourceGuardTest.kt
```

运行方式 (分别从仓库根与 `app/` 各跑一次, 覆盖套件自己声明的两种 cwd):

```bash
java -cp <tmp>/out:junit-4.13.2.jar:hamcrest-core-1.3.jar:kotlin-stdlib-2.4.20.jar \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.DomainStatsStoreEpochSourceGuardTest
```

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.DomainStatsStoreEpochSourceGuardTest` | `domain/vpn/DomainStatsStore.kt` 的**会话代际协议结构不变量** (运行时读源码文本, 不编译被测类) | JUnit4 + `java.io.File` + kotlin-stdlib, 无其它依赖 |

守卫的 6 条不变量 (与测试 KDoc 一致, 共 10 个 `@Test`):

1. `clear()` 在 `synchronized(gate)` 内推进 `sessionEpoch`, 同块复位门控 / `trimRequested` / `trimInFlight`, 且 `map.clear()` 在代际推进之后;
2. `maybeTrim` 在排队临界区 (置 `trimInFlight = true` 的同一个 gate 块) 捕获代际, 早于 `trimScope.launch`, 并把 `sweepEpoch` 交给 `sweepAndTrim(nowMs, sweepEpoch)`;
3. sweep 提交区在 `gate` 内复核 `sessionEpoch != epoch`, 之后才 `map.remove(...)` / 复位 `trimPending` / `trimmedTotalCount.addAndGet(...)`;
4. 完成回调的状态改写 (`nextTrimAllowedAtMs =`, `trimInFlight = false`) 全部被 `if (sweepEpoch == sessionEpoch)` 门控;
5. 旧完成回调不能补排 (`followUp = true` 在守卫内, 调用由 `if (followUp) maybeTrim(followUpAtMs)` 门控), 也不能清掉新 sweep 的在途标记;
6. `sessionEpoch` 的任何读写都在 gate 块内 (`isCurrentEpoch` / `trimNowForTest` 也不例外), 且全文件 `map.remove(` 只出现在 sweep 的代际提交区。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DomainStatsStoreEpochSourceGuardTest` | OK (exit 0, 无警告) | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)`, 仓库根 cwd 0.382s / `app/` cwd 0.493s (exit 0) |

用例数按 `@Test` 注解清点 = **10**, 与任务说明的预期 (10) 和 JUnit 实际执行数 (10 个点, 无 `S`/`F`/`E` 标记) 一致。文件里没有 `@Ignore`、没有 `Assume.`。
两次运行均解析到真实源码 `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStore.kt` (缺文件时套件会带绝对路径抛 `AssertionError`, 不会静默跳过), 10 条断言全部在真实源码上成立。

## Failures

无。10 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明守卫在当前源码上成立**: 它检查的是结构/文本不变量, 不执行 `DomainStatsStore` 的任何运行时代际协议行为 (那由 `DomainStatsStoreTest` 的代际用例覆盖)。
- **文本匹配守卫的固有边界**: 断言基于 `codeOnly` (去注释、保留字符串) 之后的源码文本与花括号/圆括号配对, 对等价的代码重写 (改名、提取函数、改写条件表达式) 可能误报; 反之它只锁已列举的 6 条形态, 不覆盖未列举的代际使用方式。
- **只验证这一个套件**: 不代表全仓其余用例; 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁。
- **只证明 JVM 行为**: 在 macOS JDK 17.0.20.1 上运行, 不是 Android 运行时; 不过该套件只读文本文件, 与 Android 运行时语义无关。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数。

## 结论

- `DomainStatsStoreEpochSourceGuardTest`: **PASS (10/10)**, 两种 cwd 下均通过。
- 本轮**未发现真实 bug**: 当前 `DomainStatsStore.kt` 满足套件守卫的全部 6 条代际结构不变量 (epoch 只在 gate 内读写、排队时捕获并传递代际、提交区先复核再删除/复位/计数、完成回调全程门控)。
