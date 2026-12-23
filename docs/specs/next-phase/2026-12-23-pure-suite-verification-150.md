# 纯 JVM 套件验证 · 流 L157 (`WhitelistFilterTest` / `AppIconCacheKeyTest` / `SingleFlightLruCacheTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l157-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本: HEAD `391efd8`, 工作树里有其它并发流的未提交改动 (本流涉及的文件见下表 `git 状态` 一列)。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/test/.../ui/screen/whitelist/WhitelistFilterTest.kt` | `b8f0371a7a295382` | 干净 |
| `app/src/test/.../ui/screen/whitelist/AppIconCacheKeyTest.kt` | `b550748c7cbb1ee6` | 未跟踪 (新文件) |
| `app/src/test/.../ui/component/SingleFlightLruCacheTest.kt` | `46542517c9bdd7c3` | 未跟踪 (新文件) |
| `app/src/main/.../ui/screen/whitelist/WhitelistViewModel.kt` (`filterWhitelistApps`/`areAllSelected`/`WHITELIST_FILTER_*`) | `138f482c7ca547af` | 干净 |
| `app/src/main/.../ui/screen/whitelist/AppIconCache.kt` (`iconCacheKey`) | `00ca8731b5e7cd42` | 已修改 (未提交) |
| `app/src/main/.../ui/screen/whitelist/InstalledApp.kt` (`InstalledApp`) | `23eb553f990b8c8f` | 干净 |
| `app/src/main/.../ui/component/SingleFlightLruCache.kt` | `3ee1ca5b5cc79795` | 未跟踪 (新文件) |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Compose 编译器插件 (仅编译 `AppIconCache.kt` 的 `@Composable` 需要) | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 (`SingleFlightLruCacheTest` 运行期) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| Android API stub (编译) | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| Android 可 mock stub (运行, 只为类型解析) | `mockable-android-37.jar` (既有产物, 仓库外) | API 37 |
| 依赖 classpath | Gradle 缓存里 135 个 module jar / AAR 提取 jar (逐条核对存在) | — |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1` (缺 coroutines 时编译器起不来)。

**没有手写 stub**。Android 框架类型由 `android.jar` 提供 (编译) / `mockable-android-37.jar` 提供 (运行); `cn.srv0.sshinjector.R` 与 `BuildConfig` 直接取 AGP 的既有产物 (`app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`、`app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes`)。三个套件都不调用任何 Android 方法, 也不需要 `Log`/`VpnController` 日志替身。

生产源编译只取被测文件本身 (4 个 `.kt`): `InstalledApp.kt`、`SingleFlightLruCache.kt`、`AppIconCache.kt`、`WhitelistViewModel.kt`; 它们引用的其余应用符号 (`ServerRepository`、`SettingsDataStore`、`VpnController`、`InstalledAppsSource` …) 由工作区里**既有的 AGP debug 编译输出**解析: `app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes` (2026-12-23 16:43 生成, 晚于本流全部被测文件的 mtime)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-jdk -no-stdlib`。测试编译额外加 `-Xfriend-paths=<prod-out>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`filterWhitelistApps`/`areAllSelected`/`iconCacheKey`/`SingleFlightLruCache` 都是 `internal`)。

命令 (essence):

```bash
# 1) 生产源 (4 files) → prod-out
java -Xmx5g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -Xplugin=<compose plugin> -Xfriend-paths=<app/build/.../compileDebugKotlin/classes> \
  -classpath <deps:android.jar:R.jar:BuildConfig:app main classes> -d prod-out <4 .kt files>
# 2) 测试源 (3 files) → test-out
java -Xmx5g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=prod-out \
  -classpath <prod-out:deps:android.jar:R.jar:BuildConfig:app main classes> -d test-out <3 test files>
# 3) 运行, 每个套件单独 3 次
java -ea -cp <test-out:prod-out:app main classes:deps:mockable-android-37.jar:R.jar:BuildConfig> \
  org.junit.runner.JUnitCore <测试类>
```

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.screen.whitelist.WhitelistFilterTest` | **7** | `WhitelistViewModel.kt` 的 `filterWhitelistApps` (搜索大小写不敏感 / `hideSystemApps` 只作用于「全部/已选」/ 系统滤器不被默认开关吞掉 / 已选滤器与已选集合取交集) 与 `areAllSelected` (空过滤集恒 false, 由当前过滤集派生) | `InstalledApp` data class、三个滤器常量、JUnit4。`WhitelistViewModel` 是 Hilt `ViewModel`, 但用例只加载文件门面里的顶层纯函数, 从不构造该 ViewModel |
| `cn.srv0.sshinjector.ui.screen.whitelist.AppIconCacheKeyTest` | **8** | `AppIconCache.kt` 的 `iconCacheKey` (包名 + '@' + 像素; 同输入稳定、包名/尺寸任一不同即不同键、包名含 '@' 时仍可按末位 '@' 还原、非正尺寸原样编码、空包名仍产出键) | 纯字符串拼接; 同文件的 `@Composable`/`android.graphics` 代码只参与编译, 运行期不加载 |
| `cn.srv0.sshinjector.ui.component.SingleFlightLruCacheTest` | **16** | `SingleFlightLruCache.kt`: LRU 命中/按权重淘汰/替换记账/超重不留存/remove/clear; 单飞 (同 key 并发只加载一次且共享实例、不同 key 不全局串行); 失败/`null` 不缓存且可重试; 等待者 (队长取消收 null、失败广播、clear 不打断在途加载) | `kotlinx-coroutines-core-jvm 1.10.1` (`runBlocking`/`CompletableDeferred`/`Dispatchers.Default`/`withTimeout`)、JUnit4; 并发用例全是 `CompletableDeferred` 闸门 + 10s 有界超时, 无 sleep |

用例数按 `@Test` 注解清点 (7 + 8 + 16 = 31), 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `WhitelistFilterTest` | OK (exit 0, 0 warning) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)` ×3 |
| `AppIconCacheKeyTest` | OK (exit 0, 0 warning) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)` ×3 |
| `SingleFlightLruCacheTest` | OK (exit 0, 0 warning) | 16 | 0 | 0 | 0 | PASS — `OK (16 tests)` ×3 |
| **合并一次运行** (`JUnitCore` 同时装载三类) | OK | **31** | 0 | 0 | 0 | `OK (31 tests)`, 0.16s |

- 生产源子集编译: exit 0, 20 个 class, 无 warning; 测试源编译: exit 0, 52 个 class, 无 warning。
- 每个套件单独运行 **3 次**, 9 次全部 `OK` (无抖动); 合并运行 1 次 `OK (31 tests)`。
- `SingleFlightLruCacheTest` 的并发用例跑在 `Dispatchers.Default` 上, 单次全套 60~65ms。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 变异文件单独编译后放在 classpath 最前):

| 变异 | 结果 |
|---|---|
| `WhitelistViewModel.kt`: `if (hideSystemApps && filterMode != WHITELIST_FILTER_SYSTEM)` → `if (hideSystemApps)` | `Tests run: 7, Failures: 2` — `system filter must not be emptied by hideSystemApps default` 与 `search combines with the system filter` 红 |
| `AppIconCache.kt`: 键分隔符 `@` 去掉 (`"$packageName$sizePx"`) | `Tests run: 8, Failures: 4` — `sameInputProducesSameKey` / `packageContainingSeparatorKeepsKeyRoundTrippable` / `nonPositiveSizesAreEncodedVerbatim` / `emptyPackageStillProducesKey` 红 |
| `SingleFlightLruCache.kt`: `LinkedHashMap(…, accessOrder = true)` → `false` | `Tests run: 16, Failures: 1` — `put beyond capacity evicts the least recently used entry` 红 |
| `SingleFlightLruCache.kt`: 替换时不扣旧权重 (`if (previous != null) currentWeight -= previous.weight` 置空) | **存活** (`OK (16 tests)`) — 之后 `trimLocked()` 恰好又淘汰了另一条, 总权重回到断言期望的 7; 该用例只断言总权重, 不断言"留下的是哪一条" |

前三条被抓住, 说明套件不是恒绿; 第四条存活是**用例断言强度的缺口** (生产代码本身是正确的, 确实扣了旧权重), 不是生产 bug。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub, 运行期用 `mockable-android-37.jar` 做类型解析; 三个套件都不调用 Android 框架方法 (若被测代码触碰, 会以明显的缺失/异常暴露, 本次没有)。无 Robolectric、无 instrumentation、无 Hilt。
- **不是全量模块编译**: 只从源码编译了 4 个生产文件, 其余应用符号来自既有的 AGP debug 编译输出 (`app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes`, 2026-12-23 16:43, 晚于被测文件 mtime), 加上 AGP 的 `R.jar`/`BuildConfig`。该输出不是本流生成的, 若它与工作区源码不一致, 本流不会发现。
- **工作树是脏的**: HEAD `391efd8`; 其它并发流仍在改文件 (本流的 `AppIconCache.kt` 已修改, `SingleFlightLruCache.kt` 与两个测试文件是未跟踪的新文件, 见上文哈希表)。结论只描述编译那一刻的树; 源码再变必须重跑。
- 依赖 classpath 是从 Gradle 缓存启发式拼装的 135 个 jar, 不是 Gradle 依赖图解析; 版本偏差 (如缓存里的 `kotlin-reflect 1.9.20`) 这里不会发现。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表 4 处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 并发用例的 3 次全绿不等于高负载下无抖动: `SingleFlightLruCacheTest` 依赖 `Dispatchers.Default` 的并行度与 10s 超时。

## 结论

- `WhitelistFilterTest`: **PASS (7/7)**。
- `AppIconCacheKeyTest`: **PASS (8/8)**。
- `SingleFlightLruCacheTest`: **PASS (16/16)**。
- 合并运行: **PASS (31/31)**; 每个套件单独 3 次全绿; 3 条关键变异被捕获, 1 条权重记账变异存活 (见变异自检)。
- 本轮**未发现真实 bug**: 当前源码下, 白名单过滤/全选语义、图标缓存键的唯一性与可还原性、以及 `SingleFlightLruCache` 的 LRU/单飞/失败/取消/clear 语义全部符合套件断言, 无断言失败、无异常、无跳过。
