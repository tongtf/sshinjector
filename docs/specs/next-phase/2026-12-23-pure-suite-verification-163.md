# 纯 JVM 套件验证 · 流 S34 (`SingleFlightLruCacheTest`)

> 2026-12-23 OCR-review 修复波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-s34-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本: HEAD `24d0287`。

被测文件 (SHA-256):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/main/java/cn/srv0/sshinjector/ui/component/SingleFlightLruCache.kt` | `2ea106b53897b6ef0411241553221c7a6c838312b9e772ee7d0422815ea0d2a2` | 已跟踪, 相对 HEAD 修改 (`M`) |
| `app/src/test/java/cn/srv0/sshinjector/ui/component/SingleFlightLruCacheTest.kt` | `0df898be1a124e6f818b3daf3b5ebf1faf846d3e469af26f29578c1eb0ae18bd` | 已跟踪, 相对 HEAD 修改 (`M`) |

S11 增补后 `SingleFlightLruCacheTest.kt` 是 **21** 例 (`@Test` 注解清点 = 21; 无 `@Ignore`、无 `Assume.`)。早前 L175 验证 (2026-12-23) 时同一文件是 19 例、哈希 `ea0c0c83…`; 现在源码与测试都已被修改, 所以两个哈希都不同。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (编译 + 运行) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 是: `kotlin-compiler-embeddable 2.4.20` + `kotlin-stdlib 2.4.20` + `kotlin-script-runtime 2.4.20` + `kotlin-daemon-embeddable 2.4.20` + `trove4j 1.0.20200330` + `org.jetbrains:annotations 23.0.0` + `kotlinx-coroutines-core-jvm 1.10.1`。

> 装配记录: 第一次尝试时编译器 classpath 只有 embeddable + script-runtime + daemon + trove4j + annotations + coroutines, 编译器起不来:
> `错误: 无法初始化主类 org.jetbrains.kotlin.cli.jvm.K2JVMCompiler / 原因: java.lang.NoClassDefFoundError: kotlin/jvm/internal/markers/KMappedMarker`。
> `KMappedMarker` 在 `kotlin-stdlib` 里 —— `kotlin-compiler-embeddable` 不自带标准库, 补上 `kotlin-stdlib-2.4.20.jar` 后编译正常。这是本流唯一一次工具链装配失败, 不是套件问题。

**未使用任何 Android stub**: 被测生产源只 import `kotlinx.coroutines` 与 `java.util`, 测试只 import `kotlinx.coroutines`、`org.junit` 与 `java.util.concurrent.*`, 两者都不触碰 Android 框架类型, 所以不需要 `android.jar`、`mockable-android-*.jar`、`R.jar` 或 `BuildConfig`, 也不需要仓库里既有的 AGP 编译输出。

编译参数与 `app/build.gradle.kts` 对齐 (`jvmTarget = JVM_17`, `-opt-in=kotlin.RequiresOptIn`): `-no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn` (不传 `-no-jdk`, 由 JDK 17 提供 `java.*` 类型)。测试编译额外加 `-Xfriend-paths=<prod-out>`, 等价于 Gradle 同模块测试对 `internal` 声明 (`SingleFlightLruCache` 是 `internal`) 的可见性。

命令 (essence):

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
# 1) 生产源 (1 file) → prod-out
"$JAVA" -Xmx5g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stdlib:coroutines> -d prod-out SingleFlightLruCache.kt
# 2) 测试源 (1 file) → test-out
"$JAVA" -Xmx5g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=prod-out \
  -classpath <prod-out:stdlib:coroutines:junit:hamcrest> -d test-out SingleFlightLruCacheTest.kt
# 3) 运行, 3 次
"$JAVA" -ea -cp <test-out:prod-out:stdlib:coroutines:junit:hamcrest> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.component.SingleFlightLruCacheTest
```

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.component.SingleFlightLruCacheTest` | **21** | `SingleFlightLruCache.kt`: LRU (命中刷新 / 按权重淘汰 / 替换记账 / 超重不留存 / remove / clear / 非正容量与非正条目权重拒绝); 单飞 (同 key 并发只加载一次且共享同一实例、不同 key 不全局串行、**队长在上一任完成后的竞态窗口里赢下在途槽位时必须复查缓存而不是二次加载**); 失败/`null` 不缓存且可重试; 等待者 (队长取消收 null、失败广播、clear 不打断在途加载) | `kotlinx-coroutines-core-jvm 1.10.1` (`runBlocking`/`CompletableDeferred`/`Dispatchers.Default`/`withTimeout`)、JUnit4; 并发用例全是 `CompletableDeferred` 闸门 + 10s 有界超时, 无 sleep |

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 | OK (exit 0, 0 warning), 4 个 class |
| 测试源编译 | OK (exit 0, 0 warning), 57 个 class |
| 运行 1 | **`OK (21 tests)`**, 0.046s (墙钟 142ms) |
| 运行 2 | **`OK (21 tests)`**, 0.049s (墙钟 125ms) |
| 运行 3 | **`OK (21 tests)`**, 0.093s (墙钟 182ms) |

用例数 21 / 失败 0 / 错误 0 / 跳过 0, 三次运行结果完全一致 (无抖动)。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 变异文件单独编译后放在 classpath 最前):

| 变异 | 结果 |
|---|---|
| `LinkedHashMap(…, accessOrder = true)` → `false` | `Tests run: 21, Failures: 2` — `put beyond capacity evicts the least recently used entry` / `replacement that grows evicts the LRU head and keeps the replaced entry` 红 |
| 成为队长后的缓存复查 (`val raced = get(key)`) 改成恒 null | `Tests run: 21, Failures: 1` — `leader that wins the in-flight slot after a completed load reuses the cached value` 红 (这正是 S11 新增的那条用例) |
| 替换时不扣旧权重 (`if (previous != null) currentWeight -= previous.weight` 删除) | `Tests run: 21, Failures: 3` — `replacement that fits must not evict another entry` / `replacement without eviction books the old weight out…` / `replacement that grows…` 红 |

3 条变异全部被捕获, 说明套件不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。本套件不触碰 Android 框架 (若被测代码触碰, 会以明显的 `NoClassDefFoundError` 暴露, 本次没有); 无 Robolectric、无 instrumentation、无 Hilt。
- **不是全量模块编译**: 只编译了 1 个生产文件与 1 个测试文件, 未用 `R.jar`/`BuildConfig`/AGP 既有输出; 其它应用代码是否可编译不在本流范围。
- **工作树是脏的**: HEAD `24d0287`; 两个文件都是已跟踪但被修改的状态, 其它并发流仍在改文件。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表 3 处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 并发用例的 3 次全绿不等于高负载下无抖动: 套件依赖 `Dispatchers.Default` 的并行度与 10s 超时。

## 结论

- `SingleFlightLruCacheTest`: **PASS (21/21)**, 连续 3 次全绿; 生产源与测试源均编译通过且零 warning。
- 3 条关键变异全部被捕获 (LRU 访问序 / 队长竞态复查 / 替换权重记账), 其中队长竞态那条正是 S11 新增用例。
- 本轮**未发现真实 bug**: 当前源码下, `SingleFlightLruCache` 的 LRU/权重记账/单飞/失败/取消/clear 语义全部符合套件断言, 无断言失败、无异常、无跳过。
