# 纯 JVM 套件验证 · 流 30 (StatsRuleTextTest / StatsListOpsTest / DomainSuffixSetTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-33`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 生产源传递依赖 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (项目本身用的版本) | 1.10.1 |
| 生产源传递依赖 | `javax.inject:javax.inject` | 1 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest:coroutines:inject> -d <out>`。
生产源与测试源放在**同一次编译调用**里, 编译退出码 0, 无警告。
**本轮没有任何 stub**: 五个生产文件全部按真实源码编译。`Suggestion`/`SuggestionTarget`/`SuggestionDirection`/`SuggestionNote`
来自真实的 `domain/vpn/StatsSuggestionStore.kt` (该文件还含 Hilt 注解的存储类, 所以 classpath 必须有
`kotlinx-coroutines-core-jvm` 与 `javax.inject`; 二者同样取自缓存, 不是手写桩)。

## Suites

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.StatsRuleTextTest` | `StatsRuleText.kt` + `DomainSuffixSet.kt` + `GfwListMatcher.kt` | JDK + kotlin-stdlib + JUnit |
| `cn.srv0.sshinjector.domain.vpn.StatsListOpsTest` | `StatsListOps.kt` + `StatsRuleText.kt` + `DomainSuffixSet.kt` + `GfwListMatcher.kt` + `StatsSuggestionStore.kt` (仅 `Suggestion*` 类型声明) | 上者 + kotlinx-coroutines 1.10.1 + javax.inject 1 |
| `cn.srv0.sshinjector.domain.vpn.DomainSuffixSetTest` | `DomainSuffixSet.kt` | JDK + kotlin-stdlib + JUnit |

三个套件都只测纯逻辑值对象/纯变换: `DomainSuffixSet` 的规范化与后缀匹配 (lookalike 域、空集/空 host、
多条目)、`StatsRuleText` 的行级增删/幂等/计数与经 `GfwListMatcher` 的真实拦截效果 (例外优先)、
`StatsListOps` 的方向语义 (`ADD` 摘例外、`REMOVE` 精确删行或加例外救援)、集合互斥收敛、
域名规范化, 以及撤销 token 的值语义 (apply 不就地修改快照)。无 Android 依赖、无 IO、无 sleep。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DomainSuffixSetTest` | OK | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.019s |
| `StatsRuleTextTest` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 0.051s |
| `StatsListOpsTest` | OK | 11 | 0 | 0 | 0 | PASS — `OK (11 tests)`, 0.042s |
| 合计 | 3/3 OK | 25 | 0 | 0 | 0 | 全部 PASS |

用例数按 `@Test` 注解清点 (5 / 9 / 11) 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`、
没有 `Assume.`、没有动态过滤。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。这三个套件全是纯字符串/集合逻辑,
  平台差异面很小 (不触 DNS、不碰 `InetAddress`、无 Keystore/Context)。
- **最小闭包, 不是完整模块**: 只编译了上述五个生产文件, 没有真实调用方
  (`StatsListApplier` 的读-改-写串行化、`DomainListManager` 的叠加层、`VpnController` 的名单重载) ——
  验证的是纯变换本身, 不是它们在数据面/UI 的接线。
- `StatsSuggestionStore.kt` 只是为了拿到真实的 `Suggestion*` 声明才被编译; 存储类本身不被这些套件执行,
  其协程/Hilt 行为未验证。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试,
  也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余 900+ 用例。
- 编译的是工作区当前状态, 不是 `HEAD`。

## 结论

- `DomainSuffixSetTest`: **PASS** (5/5)。
- `StatsRuleTextTest`: **PASS** (9/9)。
- `StatsListOpsTest`: **PASS** (11/11)。
- 本轮**未发现真实 bug**: 三个套件对当前源码全绿, 无断言失败、无异常。
