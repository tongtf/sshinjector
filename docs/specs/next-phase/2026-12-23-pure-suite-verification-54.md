# 纯 JVM 套件验证 · 流 L25 (`AppUidLabelsTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-L25`
> (`build-run.sh`、`logs/compile-main.log`、`logs/compile-test.log`、`logs/run-junit.log`、`logs/run-verbose.log`、
> `mockable-android.jar`)。
> 源码快照 = 执行时刻的工作区, HEAD `391efd8`; `AppUidLabels.kt` 与 `AppUidLabelsTest.kt` 均为未提交修改
> (` M`), 均按工作区原文编译。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Kotlin 反射 | `org.jetbrains.kotlin:kotlin-reflect` (缓存无 2.4.20, 取最近的 2.3.20) | 2.3.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` (byte-buddy + agent 1.14.15, objenesis 3.3, 默认 inline mock maker) | 5.12.0 / 5.4.0 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| 注解/DI | `javax.inject` 1, `com.google.dagger:hilt-android` 2.60.1 (从 AAR 取 `classes.jar`, 仅需 `@ApplicationContext`) | — |
| Android API (编译) | `platforms/android-37.0/android.jar` | compileSdk 37 |
| Android API (运行) | **AGP 自己生成的 mockable `android.jar`** (`MockableJarGenerator`, `returnDefaultValues=false`) | AGP `builder-9.3.1.jar` + guava 33.7.2-jre + asm/asm-tree 9.9.1, 生成耗时 1.3s |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`): `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17` (测试趟另加 `-Xfriend-paths=<main-out>`, 因为套件访问 `internal` 的 `AppUidLabels.MAX_CACHED_LABELS` 与 `LabelLruCache`)。

**两趟编译, 全部 exit 0, 无任何编译诊断**:

1. **主源码趟**: 当前工作区的 `app/src/main/java/cn/srv0/sshinjector/ui/screen/settings/AppUidLabels.kt` (`AppUidLabels` + `LabelLruCache`) 编译到 `main-out`, classpath = 真 `android.jar` + `kotlin-stdlib` + `javax.inject` + hilt-android `classes.jar`。
2. **测试趟**: `app/src/test/java/cn/srv0/sshinjector/ui/screen/settings/AppUidLabelsTest.kt`, classpath 最前是第 1 趟的 `main-out`。

**手写 stub: 无。** 起初用 SDK `android.jar` 直接跑时 9 条失败, 全部是环境缺口而非产品问题, 逐一定位后修的是**环境**:

- `kotlin.jvm.KotlinReflectionNotSupportedError` (7 条) → 缓存/真实依赖图里 `mockito-kotlin` 会带进 `kotlin-reflect`, 本组装补上 2.3.20。
- `PackageManager.NameNotFoundException` 构造抛 `RuntimeException: Stub!` (2 条, 含 1 条连带 `UnfinishedStubbingException`) → SDK `android.jar` 把构造函数也打成了 `Stub!`, 而 AGP 的 mockable jar 对构造函数只保留 super 链。最终**不手写 stub**, 而是用 AGP 自己的 `MockableJarGenerator` 从 SDK `android.jar` 生成运行期 mockable jar (与真实 `testDebugUnitTest` 完全同一机制)。

## Suite

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.screen.settings.AppUidLabelsTest` | `AppUidLabels.kt` (`AppUidLabels.label` 的解析/退化/缓存纪律, `LabelLruCache` 有界 LRU) | JUnit4 + Mockito(kotlin) inline mock maker + `kotlinx-coroutines-test` (`runTest` 虚拟时间); `Context`/`PackageManager`/`ApplicationInfo` 全部由 Mockito mock (来自 mockable `android.jar`) |

用例数按源码 `@Test` 注解清点 = **15**, 与 JUnit 实际执行数一致。文件里没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

覆盖: 解析链每一步失败都退化而不崩 (`uid N` / 包名 / 负 uid 空串); 成功解析后缓存命中 (PackageManager 只问一次); 无包 / 共享 uid (多包) 退化为 `uid N`; 失败/空标签/`NameNotFoundException` 的退化值**不缓存**、下一次刷新能解析出真名; 32 路并发解析同一 uid 结果一致; 负 uid 不触碰 Context; `LabelLruCache` 容量硬上限、读与重复写都提升 MRU、最旧先淘汰; 8 线程 × 500 次并发读写下有界且命中值绝不错配。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `AppUidLabelsTest` | OK (两趟均 exit 0, 无诊断) | 15 | 0 | 0 | 0 | PASS — `OK (15 tests)`; 两轮独立运行 2.304s / 1.908s 一致 |

`-verbose:class` 复核 (第三轮, 同样 `OK (15 tests)`): `AppUidLabels`、`AppUidLabels$Companion`、`LabelLruCache` 全部来自本次新编译的 `main-out`; `android.content.Context`、`android.content.pm.PackageManager` (含 `$NameNotFoundException`/`$ApplicationInfoFlags`)、`ApplicationInfo` 来自生成的 `mockable-android.jar`。

## Failures

无。15 个用例 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

(过程记录: 补齐 `kotlin-reflect` 与 mockable `android.jar` 之前曾有 9 条失败, 首个为
`a label lookup failure falls back to the package name and can refresh later` 的
`java.lang.RuntimeException: Stub! at android.util.AndroidException.<init>`; 它们是组装环境缺少真实测试运行期依赖所致, 与产品代码无关, 最终配置下全部消失。)

## Limitations

- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行, 无 Robolectric、无真机。`Context`/`PackageManager`/`ApplicationInfo` 是 mockable `android.jar` 上的 Mockito mock; 真实 PackageManager IPC、typed flags 重载的真机行为不在断言面内 (产品代码本来就把 `ApplicationInfoFlags.of` 的失败当作可回退路径)。
- **`kotlin-reflect` 版本是 2.3.20 而不是 2.4.20**: 缓存里没有 2.4.20 的 reflect。它只被 `mockito-kotlin` 的 `KClass.isValue` 检查用到, 产品代码不依赖反射; stdlib 2.4.20 与 reflect 2.3.20 组合在本套件下运行正常, 但严格说不是真实依赖图的精确版本。
- **mockable `android.jar` 是本地重新生成的**: 使用 AGP 9.3.1 的 `MockableJarGenerator` (`returnDefaultValues=false`) 原样生成, 但组装它所需的 guava 33.7.2-jre / asm 9.9.1 取自缓存, 未必与 AGP POM 钉的版本逐字节相同; 生成器只用到了 `ImmutableSet`/`Preconditions`/`ByteStreams` 与 asm tree API, 行为不依赖这些小版本差异。
- **并发用例不是压力证明**: `concurrent resolves…` 与 `concurrent reads and writes…` 依赖真实线程与时间, 所有等待都有界 (`Future.get` 5s, `runTest` 30s 超时), 两轮均通过, 但偶发竞态只能靠重复运行与既有 CI 兜底, 一次验证不能证明不存在。
- **与 Gradle 结果的交叉核对受限**: `app/build/test-results/testDebugUnitTest` 里该套件最近一次 XML 是**旧的 8 用例版本** (全绿), 而当前工作区文件是 15 用例 (未提交修改新增了 7 条 LRU 用例) —— 没有 15 用例版本的 Gradle 运行记录可直接比对。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这一个套件, 不代表全仓其余用例。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数。

## 结论

- `AppUidLabelsTest`: **PASS (15/15)**, 两轮独立运行 + 一轮 `-verbose:class` 复核一致。
- 本轮**未发现真实 bug**: 当前工作区的 `AppUidLabels` 解析/退化/缓存与 `LabelLruCache` 有界 LRU 实现在 15 条用例下全绿, 无失败、无异常、无跳过。
