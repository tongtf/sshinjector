# 纯 JVM 套件验证 · 流 L145 (`SettingsStatsListStoreTest` / `SettingsRoutingTableSourceTest` / `SettingsRoutingTextStoreTest` / `RemoteListFetcherTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l145-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本: HEAD 为 `391efd8`, 工作树里有其它并发流的未提交改动, 本流涉及的文件见下表 `git 状态` 一列。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/test/.../data/local/SettingsStatsListStoreTest.kt` | `e70a84d3e8a7bff9` | 已修改 (未提交) |
| `app/src/test/.../data/local/SettingsRoutingTableSourceTest.kt` | `b9e5135bc75e48dd` | 已修改 (未提交) |
| `app/src/test/.../data/local/SettingsRoutingTextStoreTest.kt` | `9ec25668e0b39c17` | 已修改 (未提交) |
| `app/src/test/.../data/local/RemoteListFetcherTest.kt` | `e1fb578c0e29c09b` | 已修改 (未提交) |
| `app/src/main/.../data/local/SettingsStatsListStore.kt` | `a839d5dc4ac0d375` | 干净 |
| `app/src/main/.../data/local/SettingsRoutingTableSource.kt` | `a2487569bac75d72` | 干净 |
| `app/src/main/.../data/local/SettingsRoutingTextStore.kt` | `bfc7ec90d7a8448f` | 干净 |
| `app/src/main/.../data/local/RemoteListFetcher.kt` | `d29abdb24e6f6c6f` | 干净 |
| `app/src/main/.../data/local/preferences/SettingsDataStore.kt` (mock 目标, 真实编译) | `e04f3f0832d2dd73` | 干净 |
| `app/src/main/.../domain/vpn/DnsTransportPolicy.kt` (`DNS_MODE_REMOTE`) | `168ab2cde68438ae` | 干净 |
| `app/src/main/.../domain/usecase/StatsListStore.kt` | `0d1284eba13684b7` | 干净 |
| `app/src/main/.../domain/vpn/routing/RoutingTableSource.kt` | `63dc0d138e019b8c` | 干净 |
| `app/src/main/.../domain/vpn/routing/RoutingTextStore.kt` | `1a538f9cb7705e2c` | 干净 |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (运行期, 缓存里唯一版本) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | **1.10.1 / 1.10.1** (项目 pin; 见下) |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | Gradle 缓存 289 个 module jar + transforms 缓存里 98 个 AAR 提取的 `classes.jar` (+ `android.jar`) | 共 **388** 项 (逐条核对存在) |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2` (缺 coroutines 时编译器报 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`)。

依赖清单是按"每构件最高版本"启发式拼装的, 其中 `kotlinx-coroutines-core-jvm` 落到 1.10.2; 因为本项目 pin 1.10.1 且 `kotlinx-coroutines-test-jvm` 缓存里只有 1.10.1, 编译/运行 classpath 里把 core **替换回 1.10.1** 以免 core/test 版本错配 (替换前后条目数都是 388)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译额外加 `-Xfriend-paths=<out>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`RemoteListFetcher.kt` 的 `fetchListText` 是 `internal`)。

**手写 stub (全部在仓库外, 只替代生成代码/Android 框架, 不替代任何被测生产逻辑)**:

- `android.util.Log` (Java): `android.jar` 里方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量, 让 `d/i/w/e/v/wtf/isLoggable/getStackTraceString/println` 静默返回, 对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物 (无 Gradle 时不存在), 按当前非 UI 生产源实际引用的 24 个 `R.string.*` 名字生成常量。四个套件都不读 `R` 字段, 只为让同批生产源编译通过。
- `cn.srv0.sshinjector.BuildConfig`: 只给 `DEBUG = false` 与 `APPLICATION_ID`。

除此之外没有 stub 任何 Android/Hilt 类: `SettingsDataStore` (四个套件里三个的 mock 目标, 含 `@ApplicationContext`/DataStore 依赖) 及其 `DNS_MODE_REMOTE` 依赖链 (`DnsTransportPolicy` → 真实 `DnsInterceptor`) 都是真实生产编译, Mockito 在运行期直接 mock 这个真实 final 类。

步骤 (三段构建 + 多次运行):

1. **stub 编译** → `stub-classes/` (javac 1 个 class + kotlinc 3 个 class)。
2. **生产源编译** → `out/` (**978 个 class**, 退出码 0)。范围 = 202 个 `.kt`: `app/src/main/java` 全部源码中除 `ui/**` 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`) 之外的全部源码。四个套件涉及的 `Settings*Store`/`SettingsDataStore`/`RemoteListFetcher` 与领域端口全在其中。
3. **测试源编译** → `test-out/` (**37 个 class**, 退出码 0, 0 warning): 四个测试类。
4. **运行**: `java -ea -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore <测试类…>`。

命令 (essence):

```bash
java -Xmx6g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stub-classes:依赖 (含 android.jar)> -d out @main-sources.txt        # 202 files
java -Xmx4g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <stub-classes:out:依赖> -d test-out @test-sources.txt                 # 4 files
java -ea -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.data.local.SettingsStatsListStoreTest \
  cn.srv0.sshinjector.data.local.SettingsRoutingTableSourceTest \
  cn.srv0.sshinjector.data.local.SettingsRoutingTextStoreTest \
  cn.srv0.sshinjector.data.local.RemoteListFetcherTest
```

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.local.SettingsStatsListStoreTest` | **8** | `SettingsStatsListStore` 对 `SettingsDataStore` 的逐成员委托: 三个统计键的读 (null / 空集 / 非空集原样透传) 与 `setStatsState` 三参数原样转发, 并用 `verifyNoMoreInteractions` 锁"没有多余读写" | `SettingsDataStore` (真实类, Mockito mock)、`domain.usecase.StatsListStore`、`runTest`、Mockito(kotlin)、JUnit4 |
| `cn.srv0.sshinjector.data.local.SettingsRoutingTableSourceTest` | **5** | `SettingsRoutingTableSource` 的三个 `Flow` 属性: `assertSame` 锁"原样透传 (不再包 map)"、默认值 (false / true / 空串) 不翻转、一次读三个成员只发生三次 settings 访问 | `SettingsDataStore` (mock)、`domain.vpn.routing.RoutingTableSource`、`kotlinx.coroutines.flow.first`、`runTest`、Mockito(kotlin)、JUnit4 |
| `cn.srv0.sshinjector.data.local.SettingsRoutingTextStoreTest` | **5** | `SettingsRoutingTextStore`: `multiExitEnabled`/`multiExitRules` 两个 Flow 原样透传, `setMultiExitRules` 对非空串 / `null` / 空串三种输入逐字转发 (不归一化) | `SettingsDataStore` (mock)、`domain.vpn.routing.RoutingTextStore`、`runTest`、Mockito(kotlin)、JUnit4 |
| `cn.srv0.sshinjector.data.local.RemoteListFetcherTest` | **4** | `RemoteListFetcher.fetchListText` 的真实 HTTP 路径: 成功读 body、大小写混合 scheme (`HTTP://` 与 `http://` 同内容)、`URL` 对混合大小写 scheme 的归一 (含 `Https://` → `HttpsURLConnection`)、非 HTTP (`ftp`/`FTP`) 与畸形 URL 统一抛 `IOException` | 真实 loopback `ServerSocket`/`Socket`、`java.net.URL`/`HttpURLConnection`、`javax.net.ssl.HttpsURLConnection`、有界 `CountDownLatch`、JUnit4 |

用例数按 `@Test` 注解清点 (8 + 5 + 5 + 4 = 22), 与 JUnit 实际执行数逐一相符; 四个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

等待全部有界: `RemoteListFetcherTest` 的本地 HTTP 服务器用 `CountDownLatch.await(2, TimeUnit.SECONDS)` + daemon 线程, 不 sleep 赌时序; 其余三个套件是纯委托调用 (mock 全部为内存行为)。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `SettingsStatsListStoreTest` | OK (exit 0) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)` ×3 |
| `SettingsRoutingTableSourceTest` | OK (exit 0) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)` ×3 |
| `SettingsRoutingTextStoreTest` | OK (exit 0) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)` ×3 |
| `RemoteListFetcherTest` | OK (exit 0) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)` ×3 |
| **合并一次运行** (`JUnitCore` 同时装载四类) | OK | **22** | 0 | 0 | 0 | `OK (22 tests)`, 0.658s |

- 每个套件单独运行 **3 次**, 12 次全部 `OK` (无抖动); 合并运行 1 次 `OK (22 tests)`。
- 生产源编译有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与这四个套件无关, 不按 error 处理; 测试源编译 0 warning。
- 运行时 JVM 打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 变异文件单独编译后放在 classpath 最前):

| 变异 | 结果 |
|---|---|
| `SettingsStatsListStore.adBlockRulesFromStats()` → 恒 `null` | `Tests run: 8, Failures: 2` — `adBlockRulesFromStats returns the stored text` 与 `… preserves the null of an absent key` 均红 |
| `SettingsRoutingTableSource.multiExitEnabled` → 读 `settings.multiExitFailoverEnabled` | `Tests run: 5, Failures: 2` — 默认值用例与"只访问三个成员"用例红 |
| `SettingsRoutingTextStore.setMultiExitRules(rules)` → `setMultiExitRules(rules?.trim())` | `Tests run: 5, Failures: 1` — `setMultiExitRules forwards non blank text unchanged` 红 (尾随换行被裁) |
| `RemoteListFetcher` 返回 `sb.toString().substringBefore("\n")` (只留首行) | `Tests run: 4, Failures: 2` — `fetches plain HTTP body` 与 `uppercase scheme …` 红 |

四条变异全部被抓住, 说明这四个套件不是恒绿: 它们分别锁住委托值不变形、Flow/属性接线、写入参数逐字转发与真实 HTTP 读取。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译/类型解析 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物), 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。`RemoteListFetcherTest` 跑的是 JDK 的 `URL`/`HttpURLConnection` 实现, 不是 Android 的。
- **不是全量模块编译**: 只编译了非 UI 生产源 202 个文件; `ui/**` 与 5 个依赖 UI 的装配文件未编译; `app/src/test` 里其余用例未编译、未运行。
- **工作树是脏的**: HEAD `391efd8`, 其它并发流仍在改 `data/local/**`、`domain/vpn/**` 等文件 (四个测试文件也在其中, 见上文哈希表)。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 依赖 classpath 是从 Gradle 缓存按"每构件最高版本"启发式拼装的, 不是 Gradle 依赖图解析; coroutines core 被显式换回 1.10.1 以匹配项目 pin 与 coroutines-test, `kotlin-reflect` 是 2.3.20。其它构件若有版本偏差这里不会发现。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 四个套件都不断言日志内容, 不影响结论。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行; 无 Robolectric、无 instrumentation、无 Hilt。`SettingsDataStore` 的 companion 在 mock 类加载时仍会初始化 preferences key 常量, 但构造器与 DataStore 委托从不执行 (Objenesis), 所以不触 Android 运行时。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表四处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- `RemoteListFetcherTest` 依赖真实 loopback socket 与 2s 有界闩锁, 在极慢的机器上可能因超时抖动; 本次 3 次连跑全绿。

## 结论

- `SettingsStatsListStoreTest`: **PASS (8/8)**。
- `SettingsRoutingTableSourceTest`: **PASS (5/5)**。
- `SettingsRoutingTextStoreTest`: **PASS (5/5)**。
- `RemoteListFetcherTest`: **PASS (4/4)**。
- 合并运行: **PASS (22/22)**; 每个套件单独 3 次全绿; 四条关键变异均被捕获。
- 本轮**未发现真实 bug**: 当前源码下, 三个 B2 适配器的"逐成员同名委托 / 值不变形 / 无多余读写"与 `fetchListText` 的"成功读取 / scheme 大小写归一 / 非 HTTP 与畸形 URL 统一 IOException"全部符合套件断言, 无断言失败、无异常、无跳过。
