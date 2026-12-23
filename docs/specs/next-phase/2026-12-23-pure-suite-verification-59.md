# 纯 JVM 套件验证 · 流 L31 (`KnownHostsMigrationScopeSourceGuardTest` / `AppUidLabelsCacheBoundSourceGuardTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-59`。
> 两个套件都是**纯源码文本守卫**: 运行时只 `File.readText()` 真实主源码, 不需要任何 stub, 也不编译被测主源码。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <junit:hamcrest:kotlin-stdlib> -d <tmp>/out`,
**两个源文件单趟编译**:

```
app/src/test/java/cn/srv0/sshinjector/data/remote/ssh/KnownHostsMigrationScopeSourceGuardTest.kt
app/src/test/java/cn/srv0/sshinjector/ui/screen/settings/AppUidLabelsCacheBoundSourceGuardTest.kt
```

**单趟编译, 退出码 0, 无任何编译警告**。

命令 (essence):

```bash
java -Xmx2g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -classpath junit-4.13.2.jar:hamcrest-core-1.3.jar:kotlin-stdlib-2.4.20.jar \
  -d /private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-59/out \
  app/src/test/java/cn/srv0/sshinjector/data/remote/ssh/KnownHostsMigrationScopeSourceGuardTest.kt \
  app/src/test/java/cn/srv0/sshinjector/ui/screen/settings/AppUidLabelsCacheBoundSourceGuardTest.kt
```

运行方式 (**分别从仓库根与 `app/` 各跑一次**, 两个套件的 `readSource`/`sourceText` 都声明了两种 cwd):

```bash
java -cp <tmp>/out:junit-4.13.2.jar:hamcrest-core-1.3.jar:kotlin-stdlib-2.4.20.jar \
  org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.data.remote.ssh.KnownHostsMigrationScopeSourceGuardTest \
  cn.srv0.sshinjector.ui.screen.settings.AppUidLabelsCacheBoundSourceGuardTest
```

## Suites

| 测试类 | 被测对象 (运行时只读源码文本) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.KnownHostsMigrationScopeSourceGuardTest` | `data/remote/ssh/KnownHostsMigrator.kt` + `data/remote/ssh/JschKnownHosts.kt` 的 **迁移 scope 所有权**结构不变量 | JUnit4 + `java.io.File` + kotlin-stdlib |
| `cn.srv0.sshinjector.ui.screen.settings.AppUidLabelsCacheBoundSourceGuardTest` | `ui/screen/settings/AppUidLabels.kt` 的**有界 LRU 缓存**结构不变量, 另经 `DomainStatsPublishing.kt` → `DomainStatsViewModel.kt` 解析 `MAX_APP_LABELS` | JUnit4 + `java.io.File` + kotlin-stdlib |

两个套件读到的真实文件均存在 (缺文件时套件会带绝对路径失败, 不会静默跳过):

- `app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/KnownHostsMigrator.kt`
- `app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/JschKnownHosts.kt`
- `app/src/main/java/cn/srv0/sshinjector/ui/screen/settings/AppUidLabels.kt`
- `app/src/main/java/cn/srv0/sshinjector/ui/screen/settings/DomainStatsPublishing.kt` (引用 `DomainStatsViewModel.MAX_APP_LABELS`)
- `app/src/main/java/cn/srv0/sshinjector/ui/screen/settings/DomainStatsViewModel.kt` (`MAX_APP_LABELS = 64` 的声明处)

`KnownHostsMigrationScopeSourceGuardTest` 守卫的 4 类不变量 (7 个 `@Test`):

1. `provideMigrationDispatcher` = `Dispatchers.IO.limitedParallelism(1)` (全进程一条车道);
2. `provideMigrationScope` 同时带 `@Provides/@Singleton/@KnownHostsMigrationScope`, 表达式是 `CoroutineScope(SupervisorJob() + dispatcher)`;
3. `KnownHostsMigrator` 只接收 `scope: CoroutineScope`, 类体内无 `CoroutineScope(`, 迁移用 `scope.launch {`;
4. `KnownHostsManager` 的 `@Inject` 构造器接收 `@KnownHostsMigrationScope`, 原样转交 (恰好一个 `KnownHostsMigrator(...)`, 实参以 `scope` 收尾), 只有次要构造器可以建临时 scope。

`AppUidLabelsCacheBoundSourceGuardTest` 守卫的不变量 (9 个 `@Test`): 缓存字段是 `LabelLruCache(MAX_CACHED_LABELS)` 且无 `ConcurrentHashMap`;
`MAX_CACHED_LABELS (256) >= MAX_APP_LABELS (64)` 且两者为正; `LinkedHashMap` 以 accessOrder=true 构造; `removeEldestEntry = size > maxSize`;
负 uid 早退先于缓存读取与 `context.packageManager`; `cache[uid]?.let { return it }` 单次查找且无 `containsKey`;
全文件只有一处 `cache.put`, 且排在 `label.isBlank()` 退化分支之后; 缺文件时报两种 cwd 候选的绝对路径。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `KnownHostsMigrationScopeSourceGuardTest` | OK (exit 0, 无警告) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 仓库根 cwd 与 `app/` cwd 均 exit 0 |
| `AppUidLabelsCacheBoundSourceGuardTest` | OK (exit 0, 无警告) | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 仓库根 cwd 与 `app/` cwd 均 exit 0 |

- 合并运行 (两个类同一次 `JUnitCore`): 仓库根 cwd `OK (16 tests)` 0.092s / `app/` cwd `OK (16 tests)` 0.088s, 均 exit 0, 无 `S`/`F`/`E` 标记。
- 用例数按 `@Test` 注解清点 = **7** 与 **9**。`KnownHosts...` 与任务说明的预期 (7) 一致; `AppUidLabels...` 的任务说明预期是 8, **实际源码里有 9 个 `@Test`** (第 143 行 `missing source fails with the absolute candidate paths` 也是 `@Test`) —— JUnit 实际执行数同样是 9, 所以是任务说明的预期数偏旧/偏少, 不是套件漏跑。
- 两个套件的文件里都没有 `@Ignore`、没有 `Assume.`。
- 两种 cwd 下均解析到上述真实源码; 7 + 9 条断言全部在真实源码上成立。

## Failures

无。16 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明守卫在当前源码上成立**: 它们检查结构/文本不变量, 不执行 `KnownHostsMigrator`/`KnownHostsManager`/`AppUidLabels` 的任何运行时行为 (那些由 `KnownHostsManagerTest`、`AppUidLabelsTest` 等覆盖)。
- **文本匹配守卫的固有边界**: 断言基于去注释的源码文本与括号配对, 对等价的代码重写 (改名、提取函数、改写条件表达式) 可能误报; 反之只锁已列举的形态, 不覆盖未列举的 scope/缓存使用方式。
- **只验证这两个套件**: 不代表全仓其余用例; 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁。
- **只证明 JVM 行为**: 在 macOS JDK 17.0.20.1 上运行, 不是 Android 运行时; 不过两个套件只读文本文件, 与 Android 运行时语义无关。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数。

## 结论

- `KnownHostsMigrationScopeSourceGuardTest`: **PASS (7/7)**, 两种 cwd 下均通过。
- `AppUidLabelsCacheBoundSourceGuardTest`: **PASS (9/9)**, 两种 cwd 下均通过 (任务说明预期 8, 实际 `@Test` 数为 9)。
- 本轮**未发现真实 bug**: 当前 `KnownHostsMigrator.kt`/`JschKnownHosts.kt` 满足迁移 scope 所有权的全部结构不变量 (scope 进程级单例、migrator 不自建 scope、manager 原样转交), `AppUidLabels.kt` 满足有界 LRU 缓存的全部结构不变量 (硬上限在 put 内生效、容量覆盖刷新预算、负 uid 早退、单次查找、只缓存成功解析)。
