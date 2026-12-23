# 纯 JVM 套件验证 · 流 24 (RoutingRuleTextTest / RoutingRuleTextEdgeTest / SimpleRoutingPolicyTest)

> 2026-12-23 流程逻辑波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream24-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进编译器进程, 不进被测代码 classpath): `kotlin-script-runtime 2.4.20`、
`kotlinx-coroutines-core-jvm 1.10.2`、`org.jetbrains:annotations 23.0.0`。缺 `kotlinx-coroutines-core-jvm` 时
编译器在初始化 IntelliJ 核心环境时报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`、`-no-stdlib -no-reflect`、`-nowarn` (只为让日志可读)。

步骤 (两段编译 + 运行):

1. **编译生产源** (10 个真实文件, 无任何 stub/裁剪) → `classes-main` (**41 个 class**), 退出码 0:
   - `domain/vpn/exit/ExitId.kt`
   - `domain/vpn/CidrRoute.kt`、`domain/vpn/AppUidResolver.kt`
   - `domain/vpn/routing/` 下的 `ExitRule.kt`、`ExitRuleParser.kt`、`ExitRuleText.kt`、`RoutingRuleText.kt`、
     `SimpleRoutingPolicy.kt`、`RoutingTable.kt`、`RouteTarget.kt`

   这就是三个套件 import 面 (`ExitId`/`CidrRoute`/`AppUidResolver`/路由包) 的**传递闭包**; 闭包里没有任何
   Android 类型或第三方依赖, 所以既不需要 `android.jar`, 也不需要替代品。
2. **编译测试**: 3 个目标套件文件 → `classes-test` (3 个 class), 退出码 0。
   额外加 `-Xfriend-paths=classes-main`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性
   (如 `ExitRuleParser.isValidDomain`/`splitPort`、`SimpleAppRoute.sourceOrder`)。
3. **运行**: `java -cp <classes-main:classes-test:stdlib:junit:hamcrest> org.junit.runner.JUnitCore <套件>`。

**无任何 stub。** 唯一踩到的坑是 zsh 把 `$HAMCREST:classes-main` 里的 `:c` 当参数修饰符吃掉
(classpath 变成 `…hamcrest-core-1.3.jarlasses-main`), 改用 `${HAMCREST}:classes-main` 即正常 —— 纯 shell 问题, 与源码无关。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleTextTest` | `RoutingRuleText` (行级 upsert), `ExitRuleParser`, `ExitRuleText`, `ExitId` | 仅 Kotlin 标准库 + JUnit |
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleTextEdgeTest` | 同上 + `SimpleRoutingPolicyCodec` (往返用例) | 仅 Kotlin 标准库 + JUnit |
| `cn.srv0.sshinjector.domain.vpn.routing.SimpleRoutingPolicyTest` | `SimpleRoutingPolicyCodec`/`SimpleRoutingPolicy`, `ExitRuleParser`, `RoutingTable`/`RouteTarget`, `ExitId` | 仅 Kotlin 标准库 + JUnit (末条用例用 `java.net.InetAddress`) |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `RoutingRuleTextTest` | OK | 14 | 0 | 0 | 0 | PASS (`OK (14 tests)`, 0.042s) |
| `RoutingRuleTextEdgeTest` | OK | 25 | 0 | 0 | 0 | PASS (`OK (25 tests)`, 0.054s) |
| `SimpleRoutingPolicyTest` | OK | 16 | 0 | 0 | 0 | PASS (`OK (16 tests)`, 0.089s) |
| 合并一次运行 (`JUnitCore` 同时装载三类) | OK | 55 | 0 | 0 | 0 | `OK (55 tests)`, 0.087s |

用例数按源码 `@Test` 注解清点 (14 + 25 + 16 = 55) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。
另有合并运行一次 (同样 55 用例全绿), 即全部 55 条各被执行了两次。

## Failures

无。三个套件均为 `OK`, 因此不存在"首个失败"。

(唯一一次非绿的编译尝试是上文 zsh classpath 拼接问题, 修正 shell 写法后重编即 0 错误。)

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时 (ART、Conscrypt 等差异不覆盖)。
  不过这 10 个源文件是纯 JVM 逻辑, 不含任何 Android 类型。
- 只编译了这三个套件依赖闭包内的 10 个生产文件, 不是整个 main 源集, 也不代表全仓其余 900+ 用例。
- 依赖版本是缓存里的精确版本 (Kotlin 2.4.20 / JUnit 4.13.2 / Hamcrest 1.3), 但没有经过 Gradle 的依赖图解析;
  编译器进程附加 jar (`coroutines 1.10.2`、`annotations 23.0.0`) 只影响编译器自身, 不影响被测代码。
- 三个套件都是纯函数/确定性用例 (无并发、无时序), 因此没有做多次重复运行的压力验证;
  单次运行 + 合并运行已各执行一遍。
- 无 instrumentation、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁。
- `-Xfriend-paths` 只是近似 Gradle 的同模块 `internal` 可见性, 不是对构建配置本身的验证。

## 结论

- `RoutingRuleTextTest`: **PASS** (14/14)。
- `RoutingRuleTextEdgeTest`: **PASS** (25/25)。
- `SimpleRoutingPolicyTest`: **PASS** (16/16)。
- 本轮**未发现真实 bug**: 三个套件对当前工作区源码全绿 (合计 55 用例), 无断言失败、无异常。
