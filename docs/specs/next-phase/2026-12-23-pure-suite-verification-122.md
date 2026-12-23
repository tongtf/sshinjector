# 纯 JVM 套件验证 · 流 L125 (`ConnectionBudgetTest` / `CategoryQuotaMathTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l125-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`; 本流涉及的 4 个生产源与 2 个测试文件 `git status` 全部干净 (无未提交改动; 工作区里其它波次的未提交改动与本流无关)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 注解 (编译期) | `javax.inject:javax.inject` (供 `ConnectionBudgetHolder` 的 `@Inject`/`@Singleton`) | 1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-stdlib 2.4.20`、`kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2` 与 `org.jetbrains:annotations 23.0.0` (缺 stdlib 报 `NoClassDefFoundError`)。这些只进编译器进程, **不进**被测代码/测试的 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译**不需要** `-Xfriend-paths`: 这两个套件不触碰任何 `internal` 声明。

**Stub: 无。** `javax.inject` 用的是缓存里的真实 jar (不是一个手写 stub); 这两个套件的闭包不引用 `R`、`Log`、任何 Android 框架类或 Hilt 生成代码, 因此没有需要 stub 的传递依赖。

## Compilation closure

生产源 (工作区原文件, 逐字未改) **4 个**, 编译出 **12 个 class**:

- `domain/vpn/ConnectionBudget.kt` (+ `ConnectionBudget$Companion`)
- `domain/vpn/ConnectionBudgetHolder.kt`
- `domain/vpn/CategoryQuotaMath.kt`
- `domain/model/ResourceProfile.kt` (`ResourceTier`/`AppCategory`/`CategoryQuota`/`ProfileLimits` 及其 Companion)

测试源 2 个, 编译出 **2 个 class**。两次编译 (main / test) 均退出码 0、**0 error、0 warning**。

命令 (essence):

```bash
# 1) 生产源
java -cp <compiler-embeddable:stdlib:script-runtime:coroutines-1.10.2:annotations-23> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:javax.inject-1> -d classes-main \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <ConnectionBudget.kt ConnectionBudgetHolder.kt CategoryQuotaMath.kt ResourceProfile.kt>
# 2) 测试
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:javax.inject-1:junit:hamcrest:classes-main> -d classes-test \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <ConnectionBudgetTest.kt CategoryQuotaMathTest.kt>
# 3) 运行
java -cp <stdlib:javax.inject-1:junit:hamcrest:classes-main:classes-test> \
  org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.ConnectionBudgetTest \
  cn.srv0.sshinjector.domain.vpn.CategoryQuotaMathTest
```

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.ConnectionBudgetTest` (6 用例) | `ConnectionBudget.kt` + `ConnectionBudgetHolder.kt` | JUnit4, `javax.inject` 注解 |
| `cn.srv0.sshinjector.domain.vpn.CategoryQuotaMathTest` (4 用例) | `CategoryQuotaMath.kt` + `ResourceProfile.kt` (`ResourceTier`/`AppCategory`/`CategoryQuota`/`ProfileLimits`) | JUnit4 |

无 mock、无协程、无 Android 类型参与运行; `ConnectionBudgetTest` 的并发用例用 daemon 线程池 + 10s 有界 `CountDownLatch.await`, 其余是确定性纯逻辑断言。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ConnectionBudgetTest` | OK (exit 0, 0 warning) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` |
| `CategoryQuotaMathTest` | OK (exit 0, 0 warning) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)` |
| **合并一次运行** (`JUnitCore` 同时装载两类) | OK | **10** | 0 | 0 | 0 | `OK (10 tests)` |

- 用例数按 `@Test` 注解清点 (6 + 4 = 10) 与 JUnit 实际执行数逐一相符; 无 `@Ignore`、无 `Assume.`、无动态过滤。
- 合并运行共执行 **4 次** (1 次首跑 + 3 次稳定性复跑): 均 `OK (10 tests)` (并发用例 `concurrent acquisitions never exceed the limit` / `paired acquire and release returns to zero` 没有抖动)。
- 每个套件另单独运行一次, 计数见上表。

## Failures

无。10 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。这两个套件都是纯逻辑类, 不加载任何 Android 框架方法; 本验证没有放 `android.jar`, 也不需要它。
- **不是全量模块编译**: 只编译了这两个套件的闭包 (4 个生产源 + 2 个测试源), 不代表全仓其它源码或用例。
- `ConnectionBudgetHolder` 的 `@Inject`/`@Singleton` 来自缓存里的真实 `javax.inject-1.jar`; Hilt 的生成代码不在闭包里, 也不参与运行 (holder 在测试里直接 `ConnectionBudgetHolder()` 构造)。
- 依赖版本取自缓存而非 Gradle 解析结果; 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 结论只描述编译那一刻的树: HEAD `391efd8`, 相关文件均无未提交改动。

## 结论

- `ConnectionBudgetTest`: **PASS (6/6)**
- `CategoryQuotaMathTest`: **PASS (4/4)**
- 合并运行: **PASS (10/10)**, 4 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下, 连接预算的"拒绝不占名额 / release 不减成负数 / 并发放行恰等于上限 / acquire-release 配对归零 / 每会话新预算且断开清空"与分类配额归一化的"份额和恒 100 / 每类不低于保底 / target 夹到可达上限 / 漂移不产生负份额"全部符合套件断言, 无断言失败、无异常、无跳过。
