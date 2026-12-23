# 纯 JVM 套件验证 · 流 L175 (`SingleFlightLruCacheTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l175-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本: HEAD `391efd8`。

被测文件 (SHA-256):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/main/java/cn/srv0/sshinjector/ui/component/SingleFlightLruCache.kt` | `3ee1ca5b5cc7979530959fd3930486b0cc1eee0c63f54f0e295bf6e8667521f6` | 未跟踪 (新文件) |
| `app/src/test/java/cn/srv0/sshinjector/ui/component/SingleFlightLruCacheTest.kt` | `ea0c0c8348cf0f1349ccfb1f9fdb12f587fb6d40b7810796a1b485315dcd2ed7` | 未跟踪 (新文件) |

`SingleFlightLruCacheTest.kt` 已不是 L157 验证时那一版 (当时 16 例, 哈希 `46542517c9bdd7c3`); 当前是 L166 增补后的 **19** 例。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (编译 + 运行) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm 1.10.1` (缺 coroutines 时编译器起不来)。

**未使用任何 Android stub**: 被测生产源只 import `kotlinx.coroutines` 与 `java.util`, 测试只 import `kotlinx.coroutines`、`org.junit` 与 `java.util.concurrent.atomic`, 两者都不触碰 Android 框架类型, 所以不需要 `android.jar`、`mockable-android-*.jar`、`R.jar` 或 `BuildConfig`, 也不需要仓库里既有的 AGP 编译输出。

编译参数与 `app/build.gradle.kts` 对齐: `-no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn` (不传 `-no-jdk`, 由 JDK 17 提供 `java.*` 类型)。测试编译额外加 `-Xfriend-paths=<prod-out>`, 等价于 Gradle 同模块测试对 `internal` 声明 (`SingleFlightLruCache` 是 `internal`) 的可见性。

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
| `cn.srv0.sshinjector.ui.component.SingleFlightLruCacheTest` | **19** | `SingleFlightLruCache.kt`: LRU (命中刷新 / 按权重淘汰 / 替换记账 / 超重不留存 / remove / clear / 非正容量拒绝); 单飞 (同 key 并发只加载一次且共享实例、不同 key 不全局串行); 失败/`null` 不缓存且可重试; 等待者 (队长取消收 null、失败广播、clear 不打断在途加载) | `kotlinx-coroutines-core-jvm 1.10.1` (`runBlocking`/`CompletableDeferred`/`Dispatchers.Default`/`withTimeout`)、JUnit4; 并发用例全是 `CompletableDeferred` 闸门 + 10s 有界超时, 无 sleep |

用例数按 `@Test` 注解清点 (19), 与 JUnit 实际执行数一致; 文件没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 | OK (exit 0, **0 warning**), 4 个 class |
| 测试源编译 | OK (exit 0, **0 warning**), 50 个 class |
| 运行 1 | **`OK (19 tests)`**, 0.042s (墙钟 0.12s) |
| 运行 2 | **`OK (19 tests)`**, 0.042s (墙钟 0.10s) |
| 运行 3 | **`OK (19 tests)`**, 0.042s (墙钟 0.10s) |

用例数 19 / 失败 0 / 错误 0 / 跳过 0, 三次运行结果完全一致 (无抖动)。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 变异文件单独编译后放在 classpath 最前):

| 变异 | 结果 |
|---|---|
| `LinkedHashMap(…, accessOrder = true)` → `false` | `Tests run: 19, Failures: 2` — `put beyond capacity evicts the least recently used entry` / `replacement that grows evicts the LRU head and keeps the replaced entry` 红 |
| 替换时不扣旧权重 (`if (previous != null) currentWeight -= previous.weight` 删除) | `Tests run: 19, Failures: 3` — `replacement that fits must not evict another entry` / `replacement without eviction books the old weight out…` / `replacement that grows…` 红 (L157 时这条变异**存活**, L166 增补后已被抓住) |
| `finally` 里不摘在途条目 (`inFlight.remove(key, deferred)` 删除) | `Tests run: 19, Failures: 4` — 取消/失败/`null`/失败重试四条红 |
| 队长取消分支 `deferred.complete(null)` 改成 `completeExceptionally(e)` | `Tests run: 19, Failures: 1` — `cancelled leader completes waiters with null…` 红 |

4 条变异全部被捕获, 说明套件不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。本套件不触碰 Android 框架 (若被测代码触碰, 会以明显的 `NoClassDefFoundError` 暴露, 本次没有); 无 Robolectric、无 instrumentation、无 Hilt。
- **不是全量模块编译**: 只编译了 1 个生产文件与 1 个测试文件, 未用 `R.jar`/`BuildConfig`/AGP 既有输出; 其它应用代码是否可编译不在本流范围。
- **工作树是脏的**: HEAD `391efd8`; 两个文件都是未跟踪的新文件, 其它并发流仍在改文件。结论只描述编译那一刻的树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表 4 处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 并发用例的 3 次全绿不等于高负载下无抖动: 套件依赖 `Dispatchers.Default` 的并行度与 10s 超时。

## 结论

- `SingleFlightLruCacheTest`: **PASS (19/19)**, 连续 3 次全绿; 生产源与测试源均编译通过且零 warning。
- 4 条关键变异全部被捕获 (含 L157 曾存活的那条权重记账变异)。
- 本轮**未发现真实 bug**: 当前源码下, `SingleFlightLruCache` 的 LRU/权重记账/单飞/失败/取消/clear 语义全部符合套件断言, 无断言失败、无异常、无跳过。
