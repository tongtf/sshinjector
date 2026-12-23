# 纯 JVM 套件验证 · 流 L137 (`AdBlockerTest` / `GfwListMatcherTest` / `DomainListManagerTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l137-verify`。
> 被编译的是**工作区当前状态**的源码与测试: HEAD `391efd8`, 本流涉及的 10 个文件在该 HEAD 下无未提交改动 (`git status` 为空)。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../AdBlockerTest.kt` | `456a98ec70336dd7` |
| `app/src/test/.../GfwListMatcherTest.kt` | `5c78dcf07235fd6d` |
| `app/src/test/.../DomainListManagerTest.kt` | `cd04e0ad8cd35c3e` |
| `app/src/main/.../domain/vpn/AdBlocker.kt` | `bc2df45c6a1710cd` |
| `app/src/main/.../domain/vpn/GfwListMatcher.kt` | `d157e00a2216c932` |
| `app/src/main/.../domain/vpn/DomainSuffixSet.kt` | `36650e5868de9007` |
| `app/src/main/.../domain/vpn/DnsTransportPolicy.kt` | `168ab2cde68438ae` |
| `app/src/main/.../data/local/DomainListManager.kt` | `6b158883e098d4e7` |
| `app/src/main/.../data/local/RemoteListFetcher.kt` | `d29abdb24e6f6c6f` |
| `app/src/main/.../data/local/preferences/SettingsDataStore.kt` | `e04f3f0832d2dd73` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (仅运行期) | `org.jetbrains.kotlin:kotlin-reflect` (缓存里最高版本) | 2.3.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与项目 pin 一致) | 1.10.1 |
| 注解 / DI | `androidx.annotation:annotation-jvm` / `javax.inject:javax.inject` | 1.9.1 / 1 |
| DataStore (编译 `SettingsDataStore` 用) | `androidx.datastore:datastore{,-core,-preferences,-preferences-core}` AAR 内 `classes.jar` + `datastore-core-okio-jvm` + `okio-jvm` | 1.2.1 / 3.9.1 |
| Hilt 注解 (编译 `SettingsDataStore`/`DomainListManager` 用) | `com.google.dagger:hilt-android` AAR 内 `classes.jar` (`@ApplicationContext`) | 2.60.1 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`; 缺 coroutines 时 2.4.20 编译器会报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。生产源与测试源在**同一次** `kotlinc` 调用里编译 (同一个 Kotlin 模块), 因此 `AdBlocker.setMatcher` 这类 `internal` 声明对测试可见 —— 与 Gradle 同模块测试的语义一致, 不需要 `-Xfriend-paths` 近似。

**手写 stub (全部放在仓库外, 仅 2 个)**:

- `android.util.Log` (Java, 编译进 `stub-classes` 并放在运行期 classpath 最前): `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量并让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。`AdBlocker` 的 `Log.d` 落在它上面。
- `cn.srv0.sshinjector.domain.vpn.DnsInterceptor` (Kotlin, 只有一个嵌套 `enum class DnsTransport { REMOTE, SYSTEM, WHITELIST, DOMAIN_SPLIT }`, 取值与真实定义逐项一致): 被验证的 `SettingsDataStore` 经 `import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE` 引到真实 `DnsTransportPolicy.kt`, 而该文件返回类型写的是 `DnsInterceptor.DnsTransport`。真实 `DnsInterceptor` 依赖 dnsjava / `VpnController` / `DomainListManager` / Android 框架, 编译它会拖入大半个数据面, 与本流三个套件无关。被验证的常量 `DNS_MODE_REMOTE = 0` 仍来自真实源文件。

除此之外没有 stub 任何 Android/Hilt 类: `android.content.Context` 用的是 `android.jar` 里的真实 API 37 stub (测试里被 Mockito mock, 只打桩 `filesDir`), `SettingsDataStore`、`DomainListManager` 都是真实生产源。本流不需要 `R` / `BuildConfig` / `VpnController` 替身 —— 闭包内没有文件引用它们。

步骤:

1. **stub 编译** → `stub-classes/` (javac, 1 个 class)。
2. **生产源 + 测试源一次编译** → `out/` (**226 个 class**, 退出码 0, **0 warning**)。
3. **运行**: `java -ea -cp <stub-classes:out:依赖> org.junit.runner.JUnitCore <测试类>`。

命令 (essence):

```bash
java -Xmx4g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <依赖 (含 android.jar)> -d out @sources.txt   # 7 个真实生产源 + 载体 stub + 3 个测试类
java -ea -cp <stub-classes:out:依赖> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.AdBlockerTest cn.srv0.sshinjector.GfwListMatcherTest cn.srv0.sshinjector.DomainListManagerTest
```

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.AdBlockerTest` | **8** | `AdBlocker.kt`: `setEnabled` 总开关、`setMatcher` 注入、`isBlocked` 的归一化 (trim/小写/尾点)、空串、IP 字面量、`.arpa` 跳过; 匹配语义经真实 `GfwListMatcher` | JUnit4, `android.util.Log` 替身 (运行期), `javax.inject` 注解 (仅编译) |
| `cn.srv0.sshinjector.GfwListMatcherTest` | **12** | `GfwListMatcher.kt`: 解析 (注释/头部/正则/IP:port 行忽略)、`ruleCount`、`||` 后缀、`.domain`/裸域名、URL 提 host、`*` 通配、`@@` 例外优先、大小写/尾点归一、空 host | JUnit4; 纯 Kotlin, 无 Android |
| `cn.srv0.sshinjector.DomainListManagerTest` | **1** | `DomainListManager.kt`: 刷新失败 (`file://` 非 http/https → `fetchListText` 抛 `IOException`) 时 `update()` 返回 `DomainListState.Error` 且 **`activeMatcher` 不被清空**, `matches()` 继续命中内置清单 (`google.com`/`github.com`); 传递覆盖 `RemoteListFetcher.kt`、`DomainSuffixSet.kt`、`SettingsDataStore.kt` (整个被 mock) | Mockito(kotlin) 5.12.0 inline mock maker, 协程, JUnit4, `android.jar` 的 `Context` (只打桩 `filesDir`), 真实 `SettingsDataStore` 类 (被 mock) |

用例数按 `@Test` 注解清点 (8 + 12 + 1 = 21), 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `AdBlockerTest` | OK (exit 0, 0 warning) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)`, 0.018s |
| `GfwListMatcherTest` | OK (exit 0, 0 warning) | 12 | 0 | 0 | 0 | PASS — `OK (12 tests)`, 0.022s |
| `DomainListManagerTest` | OK (exit 0, 0 warning) | 1 | 0 | 0 | 0 | PASS — `OK (1 test)`, 0.760s |
| **合并一次运行** (`JUnitCore` 同时装载三类) | OK | **21** | 0 | 0 | 0 | `OK (21 tests)`, 0.901s |

- `DomainListManagerTest` 另单独复跑 **2 次** 均 `OK (1 test)` (0.596s / 0.747s), 共 3 次单独运行 + 1 次合并运行, 全绿。
- 每次运行 `DomainListManagerTest` 的 JVM 都打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。
- `DomainListManager` 构造函数里的 init 协程 (`Dispatchers.IO` 上 `loadFromDisk()` + `reloadOverlay()`) 与测试线程的 `update()` 经同一把 `updateMutex` 串行; 两种先后顺序下本用例都应通过 (见 Limitations 第 5 条: 这个竞态也解释了变异 M2 的偶发存活)。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 只重编译被变异的那个文件, 其余 class 复用 `out/`):

| 变异 | 结果 |
|---|---|
| `GfwListMatcher.matches` 把 `blockSuffixes` 命中提到 `@@` 例外之前 | `Tests run: 12, Failures: 2` — `exception pattern takes precedence over a block suffix` 与 `子域名例外规则优先于命中规则` 均红 |
| `AdBlocker.isBlocked` 去掉 `h.endsWith(".arpa")` 跳过 | `Tests run: 8, Failures: 1` — `反向解析 arpa 即使匹配规则也放行` 红 |
| `DomainListManager.update()` 的 `catch` 里追加 `activeMatcher = GfwListMatcher.parse("")` | 8 次运行中 **7 次红** (`Tests run: 1, Failures: 1`), **1 次存活** (`OK (1 test)`) — 见 Limitations 第 5 条 |

前两条变异被稳定捕获, 说明 `@@` 例外优先级与 `.arpa` 放行确有判定力。第三条偶发存活**不是生产 bug**: 当构造函数的 init 协程在 `update()` 之后才拿到 `updateMutex` 时, 它会用内置清单重新覆盖 `activeMatcher`, 把"update 清空 matcher"的回归掩盖成绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (见 Toolchain)。若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。`android.content.Context` 由 `android.jar` 的真实 stub 类提供、被 Mockito mock, 只打桩 `filesDir`。
- **不是全量模块编译**: 只编译了这三个套件的闭包 (7 个真实生产源 + 3 个测试类 + 1 个载体 stub); `ui/**`、`SshVpnService`、`VpnController`、`DnsInterceptor` 等未编译。闭包内的文件全部是当前工作树源码。
- **`SettingsDataStore` 只被编译、从未执行**: `DomainListManagerTest` 把它整个 mock 掉, 所以本流不验证 DataStore 读写行为 (那是别的套件的事)。`DnsInterceptor` 只作为嵌套枚举的类型载体被 stub, 不参与任何断言。
- 依赖 classpath 是从 Gradle 缓存手工拼装的, 不是 Gradle 依赖图解析; `kotlin-reflect` 是缓存里的 2.3.20 而 stdlib 是 2.4.20, 若有其它版本偏差这里不会发现。
- **`DomainListManagerTest` 的判定力存在竞态**: 变异 M2 (失败分支清空 `activeMatcher`) 8 次里存活 1 次 —— 构造函数 init 协程若在 `update()` 之后完成 `loadFromDisk()`, 会重新装上内置清单, 掩盖该回归。对当前真实代码这不影响结论 (用例 4 次全绿且生产代码没有该清空逻辑), 但该用例对"matcher 被清空"类回归的捕获是概率性的, 不是确定性的。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行; 无 Robolectric、无 instrumentation、无 Hilt。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表三处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总; 也不代表全仓其余用例。

## 结论

- `AdBlockerTest`: **PASS (8/8)**。
- `GfwListMatcherTest`: **PASS (12/12)**。
- `DomainListManagerTest`: **PASS (1/1)**, 4 次运行全绿 (3 次单独 + 1 次合并)。
- 合并运行: **PASS (21/21)**。
- 本轮**未发现真实 bug**: 当前源码下, `AdBlocker` 的归一化/IP/`.arpa` 放行与总开关、`GfwListMatcher` 的解析计数与 `@@` 例外优先、`DomainListManager` 的"刷新失败保留既有 matcher"全部符合套件断言, 无断言失败、无异常、无跳过。唯一值得记下的是 `DomainListManagerTest` 对"matcher 被清空"类回归的捕获存在 init 协程竞态 (变异 M2 偶发存活), 属测试强度问题, 不是生产缺陷。
