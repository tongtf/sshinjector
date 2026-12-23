# 纯 JVM 套件验证 · 流 L59 (`DomainStatsCsvTest` / `StatsSuggestionStoreTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-77`。
> 两个套件都对着**真实生产源码**编译运行, **零 stub** (全部传递依赖都是纯 JVM 构件)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与 `app/build.gradle.kts` 一致) | 1.10.1 |
| 注入注解 | `javax.inject:javax.inject` (生产代码的 `@Inject`/`@Singleton`) | 1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <junit:hamcrest:kotlin-stdlib:coroutines-core:javax.inject> -d <tmp>/out`,
**生产源码与测试源码单趟编译** (同一编译模块, 所以 `internal` 的 `DomainStatsCsv` 对测试可见):

```
app/src/main/java/cn/srv0/sshinjector/domain/vpn/DomainStatsCsv.kt
app/src/main/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStore.kt        (只为 DomainStatSnapshot)
app/src/main/java/cn/srv0/sshinjector/domain/vpn/DomainSuffixSet.kt         (StatsSuggestionStore 的 normalize)
app/src/main/java/cn/srv0/sshinjector/domain/vpn/StatsSuggestionStore.kt
app/src/test/java/cn/srv0/sshinjector/domain/vpn/DomainStatsCsvTest.kt
app/src/test/java/cn/srv0/sshinjector/domain/vpn/StatsSuggestionStoreTest.kt
```

**单趟编译, 退出码 0, 无任何编译警告**。

命令 (essence):

```bash
java -Xmx2g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -classpath junit-4.13.2.jar:hamcrest-core-1.3.jar:kotlin-stdlib-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:javax.inject-1.jar \
  -d /private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-77/out \
  <上述 6 个源文件>
```

运行方式:

```bash
java -cp <tmp>/out:junit-4.13.2.jar:hamcrest-core-1.3.jar:kotlin-stdlib-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:javax.inject-1.jar \
  org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.DomainStatsCsvTest \
  cn.srv0.sshinjector.domain.vpn.StatsSuggestionStoreTest
```

## Suites

| 测试类 | 被测对象 (真实生产源码) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.DomainStatsCsvTest` | `domain/vpn/DomainStatsCsv.kt` (CSV 渲染/转义/公式中和/文件名), 数据类 `DomainStatSnapshot` 来自 `domain/vpn/DomainStatsStore.kt` | JUnit4 + JDK (`SimpleDateFormat`/`Locale`) + kotlin-stdlib |
| `cn.srv0.sshinjector.domain.vpn.StatsSuggestionStoreTest` | `domain/vpn/StatsSuggestionStore.kt` (建议列表去重/方向/规范化) + `domain/vpn/DomainSuffixSet.kt` (`normalize`) | JUnit4 + kotlinx-coroutines (`MutableStateFlow`/`StateFlow`) + `javax.inject` + kotlin-stdlib |

两个套件均无 `@Ignore`、无 `Assume.`, 且不需要任何 stub (`DomainStatsStore.kt` 的 Android 面为零: 只用 JDK 并发、协程与 `javax.inject`)。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DomainStatsCsvTest` | OK (exit 0, 无警告) | 13 | 0 | 0 | 0 | PASS — `OK (13 tests)`, 0.061s, exit 0 |
| `StatsSuggestionStoreTest` | OK (exit 0, 无警告) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)`, 0.024s, exit 0 |

- 合并运行 (两个类同一次 `JUnitCore`): `OK (21 tests)` 0.084s, exit 0, 无 `S`/`F`/`E` 标记。
- 用例数按 `@Test` 注解清点 = **13** 与 **8**, 与 JUnit 实际执行数一致。
- `DomainStatsCsvTest` 覆盖: 冻结表头逐字符、列序、null IP 空字段、RFC4180 转义 (逗号/引号/换行)、CSV 注入中和 (`= + - @` 四种前缀)、uid/label 两列的渲染 (单值、多值加引号、未知 uid 退 `uid N`、空槽 `-1` 过滤)、空列表只有表头、文件名正则 + 固定时刻确定性。
- `StatsSuggestionStoreTest` 覆盖: toggle 的 ADD/REMOVE 方向、二次 toggle 取消、同域名双目标独立、`put` 替换、`remove`/`clear`、域名规范化 (大小写/空白/尾部点) 与空域名忽略、`pendingDirection` 的 null 语义。

## Failures

无。21 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只验证这两个套件**: 不代表全仓其余用例; 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率 (JaCoCo)、变异测试, 也不覆盖 ktlint/detekt/lint 门禁。
- **只证明 JVM 行为**: 在 macOS JDK 17.0.20.1 上运行, 不是 Android 运行时; 不过这两个套件与 `DomainStatsStore.kt` 的依赖面都是纯 JVM (无 Android API), 与 Android 运行时语义无关。
- **依赖闭包是"缓存里按需挑出的构件", 不是 Gradle 的完整解析结果**: 只放进实际引用到的 jar (stdlib/coroutines/javax.inject/junit/hamcrest); `DomainStatsStore.kt` 在本套件里只为 `DomainStatSnapshot` 而编译, 其协程淘汰逻辑没有被执行。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数 (如 freeCompilerArgs 里的额外开关)。

## 结论

- `DomainStatsCsvTest`: **PASS (13/13)**。
- `StatsSuggestionStoreTest`: **PASS (8/8)**。
- 本轮**未发现真实 bug**: 当前 `DomainStatsCsv.kt` 的导出契约 (列序、RFC4180 转义与公式中和叠加) 与 `StatsSuggestionStore.kt` 的去重/方向/规范化语义全部符合测试锁定的行为。
