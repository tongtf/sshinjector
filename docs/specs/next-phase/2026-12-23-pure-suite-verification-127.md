# 纯 JVM 套件验证 · 流 L130 (DnsAbsoluteNameTest / DnsTransportPolicyTest / WhitelistFilterTest / ConnectIntentTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream130-verify` (含 `classes-main`/`classes-test`、编译日志与各套件运行日志)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| DNS 库 (被测代码直接依赖) | `dnsjava:dnsjava` | 3.6.5 |
| dnsjava 的运行时依赖 | `org.slf4j:slf4j-api` | 2.0.17 |
| 仅编译期 (被测代码引用) | `javax.inject:javax.inject` / `androidx.annotation:annotation-jvm` / `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1 / 1.9.1 / 1.10.2 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的运行 classpath): `kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn`, `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`absoluteName`、`dnsTransportFor`、`effectiveWhitelist` 都是 `internal`), 只影响可见性检查, 不影响被测代码的生成逻辑。

步骤 (两段编译 + 运行):
1. 编译生产源 → `classes-main` (32 个 class, 无诊断输出);
2. 编译四个测试类 → `classes-test` (4 个 class, 无诊断输出);
3. `java -cp <stdlib:dnsjava:slf4j:junit:hamcrest:classes-main:classes-test> org.junit.runner.JUnitCore <测试类>` (逐套件各跑一次, 再合并跑一次)。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.DnsAbsoluteNameTest` | `domain/vpn/DnsInterceptor.kt` 的 companion `absoluteName` (连带同包 `DnsFakeIp.kt`/`DnsCache.kt`/`LruStringMap.kt`/`AdBlocker.kt`/`GfwListMatcher.kt` 为满足整文件编译) | dnsjava (`Name`/`RelativeNameException`/`TextParseException`) + JUnit |
| `cn.srv0.sshinjector.domain.vpn.DnsTransportPolicyTest` | `domain/vpn/DnsTransportPolicy.kt` (+ `DnsInterceptor.DnsTransport` 枚举) | Kotlin 标准库 + JUnit |
| `cn.srv0.sshinjector.domain.vpn.WhitelistFilterTest` | `domain/vpn/WhitelistFilter.kt` 的 `effectiveWhitelist` | Kotlin 标准库 + JUnit |
| `cn.srv0.sshinjector.domain.vpn.ConnectIntentTest` | `domain/vpn/ConnectIntent.kt` 的 `connectIntent` | Kotlin 标准库 + JUnit |

**使用的 stub (全部在仓库外的临时目录, 未改动仓库任何文件)**:
- `android.util.Log` — JVM 空实现 (`d`/`v`/`i`/`w`/`e` 返回 0), `DnsInterceptor`/`AdBlocker` 只调用 `Log.d`;
- `cn.srv0.sshinjector.data.local.DomainListManager` — 只提供 `matches(String): Boolean = false`; 真实类依赖 Android `Context`/Room/Hilt/协程, 属于允许的最小桩。被测的 `absoluteName` 不触碰它;
- `cn.srv0.sshinjector.domain.usecase.VpnController` — 只提供 companion 的 `appLogThrottled(message, windowMs, level, throttleKey)` 日志 sink (签名与真实实现一致; 任务明确允许)。

其余全部用真实生产源编译: `DnsInterceptor.kt`、`DnsFakeIp.kt`、`DnsCache.kt`、`LruStringMap.kt`、`DnsTransportPolicy.kt`、`WhitelistFilter.kt`、`ConnectIntent.kt`、`AdBlocker.kt`、`GfwListMatcher.kt`、`domain/obs/LogLevel.kt`。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DnsAbsoluteNameTest` | OK | 7 | 0 | 0 | 0 | PASS (`OK (7 tests)`, 0.02s) |
| `DnsTransportPolicyTest` | OK | 5 | 0 | 0 | 0 | PASS (`OK (5 tests)`, 0.004s) |
| `WhitelistFilterTest` | OK | 3 | 0 | 0 | 0 | PASS (`OK (3 tests)`, 0.023s) |
| `ConnectIntentTest` | OK | 4 | 0 | 0 | 0 | PASS (`OK (4 tests)`, 0.001s) |
| 合并一次运行 (`JUnitCore` 同时装载四类) | OK | 19 | 0 | 0 | 0 | `OK (19 tests)`, 0.029s |

用例数按 `@Test` 注解清点 (7 + 5 + 3 + 4 = 19) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。

## Failures

最终运行**无失败**。过程中唯一一次失败是环境/classpath 问题, 记录如下以免被误读成代码缺陷:

- 首次运行 `DnsAbsoluteNameTest` (dnsjava 在 classpath 上但没有 `slf4j-api`): **7/7 全部错误**, 首个失败
  `java.lang.NoClassDefFoundError: org/slf4j/LoggerFactory`, 起因是 `org.xbill.DNS.Name.<clinit>` (`Name` 的静态初始化需要 SLF4J)。
  把 Gradle 缓存里的 `org.slf4j:slf4j-api:2.0.17` (dnsjava 3.6.5 传递依赖) 加进**运行** classpath 后, 同一字节码 7/7 全绿。
  这不是被测代码的 bug —— 真实 Gradle 构建本来就会带上该依赖; 缺少它只是本次手工拼 classpath 的疏漏。运行日志里的 `SLF4J(W): No SLF4J providers were found.` 是该 jar 无绑定实现的正常提示, 与测试结果无关。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上跑, 不是 Android 运行时。`absoluteName` 只用 dnsjava (与 App 内同一个 3.6.5 jar) 和 JDK 字符串处理, 不直接调 Android API, 但 Conscrypt 等设备侧实现差异不在本验证范围内。
- **`DnsInterceptor` 从未被实例化**: 四个套件只走 companion 成员 (`absoluteName`、`DnsTransport` 枚举、`dnsTransportFor`)。因此协程库只在编译期出现 (整文件有 `kotlinx.coroutines.channels.Channel` 字段), 运行期不创建 `Channel`; 若将来的测试实例化该类, 运行 classpath 必须补上 coroutines。
- **两个最小 stub 是近似**: `DomainListManager` 用桩而非真实类 (真实类拉 Android/Room/Hilt/协程), `VpnController` 只模拟日志 sink。被验证的函数不经过它们, 但"整文件可编译"这一点不完全等价于 Gradle 全量构建。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 不是真实的 Gradle 模块配置; 若 CI 的编译 classpath (`android.jar` 等) 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- **同名测试类**: `app/src/test/java/cn/srv0/sshinjector/ui/screen/whitelist/WhitelistFilterTest.kt` 是另一个测试 (7 用例, 测 UI 层 `filterWhitelistApps`/`areAllSelected`)。本流给定的测试目录是 `domain/vpn/`, 故只跑了 `domain/vpn/WhitelistFilterTest` (3 用例), UI 那个不在范围内。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
- 未运行 Gradle 的 `testDebugUnitTest`, 因此 JUnit 报告 XML / `testLogging` 输出形态与 CI 不同 (这里只有控制台汇总)。

## 结论

- `DnsAbsoluteNameTest`: **PASS** (7/7)
- `DnsTransportPolicyTest`: **PASS** (5/5)
- `WhitelistFilterTest` (domain/vpn): **PASS** (3/3)
- `ConnectIntentTest`: **PASS** (4/4)
- 本轮**未发现真实 bug**: 四个套件对当前源码全绿, 无断言失败、无异常。
