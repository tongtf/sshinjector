# 纯 JVM 套件验证 · 流 25 (RoutingTableStoreTest / SimpleRoutingPolicyCodecTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-25`。
> 验证对象是 2026-12-23 的工作树 (其它流可能同时在改文件), 源码每次现编, 不复用 `app/build` 里的 class 输出。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` (byte-buddy 1.14.15, byte-buddy-agent 1.14.15, objenesis 3.3) | 5.4.0 / 5.12.0 |
| 运行时反射 | `org.jetbrains.kotlin:kotlin-reflect` (缓存里唯一版本, 与 stdlib 版本错位) | 2.3.20 |
| 注入注解 | `javax.inject:javax.inject` | 1 |
| AndroidX 注解 | `androidx.annotation:annotation-jvm` | 1.9.1 |
| Dagger / Hilt | `com.google.dagger:dagger` / `hilt-android` (AAR 内 `classes.jar`) | 2.60.1 / 2.60.1 |
| DataStore | `datastore` / `datastore-core` / `datastore-preferences` / `datastore-preferences-core` (AAR 内 `classes.jar`) | 1.2.1 |
| Android API | `platforms/android-37.0/android.jar` (SDK 在 `/opt/homebrew/share/android-commandlinetools`) | compileSdk 37 |
| 资源符号 | 上次 AGP 构建产物 `app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar` | AGP 9.3.1 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, 不在被测代码 classpath 上):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, 以及 `kotlin-stdlib 2.4.20`。

编译参数: `-no-stdlib -no-reflect -nowarn -jvm-target 17 -classpath <libs> -d <out>`。
`-jvm-target 17` 是必需的 (mockito-kotlin 的 inline 函数以 JVM target 11 构建, 不能被内联进 1.8 字节码)。
生产源与测试源放在**同一次编译调用**里, 因此 `internal` 声明 (`RoutingTableStore`/`SimpleRoutingPolicyCodec`/
`DNS_MODE_REMOTE` 等) 天然可见, 不需要 `-Xfriend-paths`。
JUnit 从**仓库根目录**启动 (`java [-ea] -cp <out>:<libs> org.junit.runner.JUnitCore <suite>`), `-ea` 对齐 Gradle 测试 JVM 的默认断言开关。

## Suites

**命名说明**: 任务点名的 `SimpleRoutingPolicyCodecTest` 在仓库里**不存在** (`glob '**/SimpleRoutingPolicyCodecTest.kt'` 与全仓
grep 均无命中; `app/src/test/java/cn/srv0/sshinjector/domain/vpn/routing/` 下也没有同类文件)。被测对象
`SimpleRoutingPolicyCodec` 的真实测试套件是 **`SimpleRoutingPolicyTest.kt`** (16 条用例, 覆盖 `parse`/`toText`/
`normalizeDomain`/`isValidPackage` 与 `SimpleRoutingPolicy` 的 upsert/remove/withDefault), 因此本轮运行的是它。

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.routing.SimpleRoutingPolicyTest` | `SimpleRoutingPolicy.kt` (含 `SimpleRoutingPolicyCodec`/`SimplePolicyResult`)、`RoutingTable.kt`、`RouteTarget.kt`、`ExitRule.kt`、`ExitRuleParser.kt`、`ExitRuleText.kt`、`ExitId.kt`、`CidrRoute.kt`、`AppUidResolver.kt` (9 份主源 + 测试 = 10 文件, **无 stub**) | JDK + kotlin-stdlib + JUnit |
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStoreTest` | `RoutingTableStore.kt` (含 `RoutingSnapshot`)、`RoutingTableSource.kt`、`RoutingSnapshotSource.kt`、`SettingsRoutingTableSource.kt`、`SettingsDataStore.kt`、`ProxyExitRepository.kt` (typealias)、`ProxyExitStore.kt`、`ProxyExit.kt`、`ExitId.kt`、`RoutingTable.kt`、`RouteTarget.kt`、`ExitRule.kt`、`ExitRuleParser.kt`、`ExitRuleText.kt`、`CidrRoute.kt`、`AppUidResolver.kt`、`DnsTransportPolicy.kt`、`LogLevel.kt`、`LogLine.kt`、`AppLogHub.kt`、`AppMetrics.kt` (21 份主源 + 测试 + 2 stub = 24 文件) | JUnit + coroutines-test + mockito(kotlin); android.jar 只为 `Context`/DataStore 类型存在 |

`RoutingTableStoreTest` 的两个 stub (仅有的两个):

- `domain/vpn/DnsInterceptor.kt` → 只含嵌套 `enum class DnsTransport { REMOTE, SYSTEM, WHITELIST, DOMAIN_SPLIT }`
  (与真实声明逐字一致)。真实 `DnsInterceptor` 会拖进整个数据面, 而 `DnsTransportPolicy.kt` (本轮编译的是**真实**源码)
  只为该枚举存在。
- `domain/usecase/VpnController.kt` → 只有 companion 里 `appLog` / `appLogThrottled` 两个转发壳, 签名与默认值与真实实现
  完全一致, 并委托给**真实** `AppLogHub`。`RoutingTableStore` 只在读取失败分支引用它们。

两个 stub 都不参与任何断言; 路由、仓库、并发逻辑全部是真实源码。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `SimpleRoutingPolicyTest` | OK (exit 0, 41 class) | 16 | 0 | 0 | 0 | PASS — `OK (16 tests)`, 0.066–0.084s |
| `RoutingTableStoreTest` | OK (exit 0, 271 class) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.71–1.09s |
| 合计 | 2/2 OK | 21 | 0 | 0 | 0 | 全部 PASS |

- 用例数按 `@Test` 注解清点 (16 / 5), 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。
- 重复运行: `SimpleRoutingPolicyTest` 4 次 (3 次普通 + 1 次 `-ea`), `RoutingTableStoreTest` 4 次 (3 次普通 + 1 次 `-ea`),
  全部 `OK`, 无偶发失败。`RoutingTableStoreTest` 的两条并发用例
  (`reset is serialized after an in flight refresh and is not overwritten` /
  `concurrent refreshes publish one complete snapshot, never a mix`) 每次都是绿的。
- JVM 启动时有一条无害的 CDS 提示 (`Sharing is only supported for boot loader classes`), 与结果无关。

## Failures

无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **`SimpleRoutingPolicyCodecTest` 不存在**: 本轮用 `SimpleRoutingPolicyTest` 代替 (见 Suites)。如果期望的是另一个
  名字/另一个分支上的新套件, 那它尚未落到当前工作树, 本轮无法验证一个不存在的文件。
- **子集编译, 不是完整模块**: 只编译两个套件的最小闭包 (10 / 24 文件), 没有 Hilt/KSP/Room 代码生成。闭包内类型检查完整,
  但模块其它地方的破坏不会被发现。
- **两个已记录的 stub** (仅 `RoutingTableStoreTest`): 见 Suites。没有 stub 任何被断言的路由/仓库/并发逻辑。
- **`R.jar` 是上次 AGP 构建的产物**, 不是从当前 `res/` 重新生成 (本轮没有 `aapt2`)。它只为 `SettingsDataStore` 闭包里的资源符号存在。
- **`kotlin-reflect` 版本错位**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20。Mockito/Kotlin 机制在运行时需要它, 实测全绿,
  但这组版本不是 Gradle 实际解析出的那组。
- **`android.jar` 是平台 stub jar** (与 Gradle 单测相同)。任何真实 Android API 调用都会抛异常; 这两个套件只 mock
  Android 相关类型 (`Context`), 从不真正调用它们。
- **只证明 JVM 行为**: JDK 17.0.20.1 上运行, 不是 Android 运行时。两个套件都是纯逻辑/并发, 这层差别很小, 但并发用例依赖调度时序。
- **并发用例是时序性的**: 4 次全绿是证据, 不是无偶发性的证明。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖
  ktlint/detekt/lint 门禁; 不代表全仓其余用例。

## 结论

- `SimpleRoutingPolicyTest` (代替不存在的 `SimpleRoutingPolicyCodecTest`): **PASS** (16/16)。
- `RoutingTableStoreTest`: **PASS** (5/5)。
- 本轮**未发现真实 bug**: 两个套件对当前源码全绿, 无断言失败、无异常。
