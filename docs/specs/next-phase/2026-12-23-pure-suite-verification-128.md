# 纯 JVM 套件验证 · 流 L131 (`StageCountersTest` / `TuningAdvisorTest` / `AppCategoryClassifierTest` / `AppCategoryRulesTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l131-verify` (含 `run_all.sh` 与 `run-all.log`)。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`; 本流涉及的 4 个生产源与 4 个测试文件 `git status` 全部干净 (无未提交改动; 工作区里其它波次的未提交改动与本流无关)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与本机 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (`SshIoDispatcher`/`AppUsageStore` 闭包) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (与 `app/build.gradle.kts` 一致) |
| 注解 (编译期) | `androidx.annotation:annotation-jvm` / `javax.inject:javax.inject` | 1.9.1 / 1 |
| Hilt 注解 (编译期) | `com.google.dagger:hilt-android` 的 `classes.jar` (从 AAR 解出) | 2.60.1 |
| Android 框架 (编译期, S2/S3) | SDK platform `android-37.0` 的 `android.jar` | API 37 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock (`AppCategoryClassifierTest`) | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mock 运行时 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| `kotlin-reflect` (仅运行时, 见下) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存内最高版本) |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-stdlib 2.4.20`、`kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.1` 与 `org.jetbrains:annotations 23.0.0` (缺 stdlib 报 `NoClassDefFoundError`)。这些只进编译器进程, **不进**被测代码/测试的 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。本流的所有套件都不触碰 `internal` 声明, 因此不需要 `-Xfriend-paths`。

### Stubs (全部是 Android/框架/Hilt 传递依赖, 不含任何被测逻辑)

| Stub | 用在哪 | 理由 |
|---|---|---|
| `cn.srv0.sshinjector.R` (只有 `object string` + 被引用到的 24 个常量) | 全部套件 | 真实 `R` 由 AGP 生成, 仓库里没有; 常量值任意且唯一, 断言只做相等比较 |
| `android.util.Log` (`isLoggable`/`d`/`w`) | S3 运行时 | `AppCategoryClassifier.classify` 真的会打日志, 而 `android.jar` 的桩方法抛 `RuntimeException("Stub!")`; 运行时排在 `android.jar` 之前 |
| `cn.srv0.sshinjector.domain.usecase.VpnController` (仅 companion 的 `appLog`/`appLogThrottled`, 签名与默认值照抄生产) | S4 编译期 | `SshIoDispatcher` 只用到这个 log-sink; 真正的 `VpnController` 是庞大的 Android/Hilt 类, 与要验证的 `MAX_THREADS` 常量无关 |
| `android.util.AndroidException` (4 个构造器, 签名照抄 `javap`) | S3 运行时 | `PackageManager.NameNotFoundException` 的父类; `android.jar` 的桩构造器抛 `Stub!` |
| `android.content.pm.PackageManager$NameNotFoundException` (同名顶层类, 二进制名一致) | S3 运行时 | 它的构造器本身在 `android.jar` 里就是 `Stub!`, 而单测会真的 `new` 它; 只在运行时排到 `android.jar` 之前, 编译期仍用真实签名 |

## Compilation closure

生产源 (工作区原文件, 逐字未改) 按套件闭包编译, 每个套件独立 main/test 两次编译, 全部退出码 0、**0 error、0 warning**:

| 套件 | 生产源 (闭包) | main class 数 | test class 数 |
|---|---|---|---|
| S1 `StageCountersTest` | `domain/vpn/StageCounters.kt`、`domain/vpn/StageHealthEvaluator.kt` (`StageSignals`)、`domain/model/DomainModels.kt` (`HealthStep`) | 14 | 1 |
| S2 `AppCategoryRulesTest` | `domain/vpn/AppCategoryRules.kt`、`domain/model/ResourceProfile.kt` (`AppCategory`) | 9 | 1 |
| S3 `AppCategoryClassifierTest` | `domain/vpn/AppCategoryClassifier.kt`、`domain/vpn/AppCategoryRules.kt`、`domain/model/ResourceProfile.kt` | 11 | 2 |
| S4 `TuningAdvisorTest` | `domain/vpn/TuningAdvisor.kt`、`AutoTuner.kt`、`UsageRecommendation.kt`、`AppUsageStore.kt` (`AppUsageSummary`)、`AppUsagePersistence.kt`、`ResourceLimits.kt`、`SshIoDispatcher.kt` (`MAX_THREADS`)、`domain/model/ResourceProfile.kt`、`domain/obs/LogLevel.kt` | 48 | 1 |

命令 (essence, 完整脚本见产物目录的 `run_all.sh`):

```bash
# 1) 生产源 (每套件一次)
java -cp <compiler-embeddable:stdlib:script-runtime:coroutines:annotations> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:coroutines:javax.inject:androidx.annotation:android.jar:hilt-classes:stubs:...> \
  -d <suite>/main -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <该套件闭包的生产源...>
# 2) 测试源
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:junit:hamcrest:[mockito/byte-buddy/objenesis/android.jar]:<stubs>:<suite>/main \
  -d <suite>/test -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  app/src/test/java/cn/srv0/sshinjector/domain/vpn/<Suite>Test.kt
# 3) 运行 (每个测试类单独一次 JUnitCore)
java -cp <<android-stubs>:<stubs>:stdlib:kotlin-reflect:coroutines:junit:hamcrest:[mockito/.../android.jar]:<suite>/main:<suite>/test> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.<Suite>Test
```

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.StageCountersTest` (3 用例) | `StageCounters.kt` + `StageSignals` | JUnit4; 纯原子计数 |
| `cn.srv0.sshinjector.domain.vpn.AppCategoryRulesTest` (6 用例) | `AppCategoryRules.kt` + `AppCategory` | JUnit4; 编译期需 `android.jar` (`ApplicationInfo` 常量, 运行时全部内联, 无需 `android.jar`) |
| `cn.srv0.sshinjector.domain.vpn.AppCategoryClassifierTest` (8 用例) | `AppCategoryClassifier.kt` + `AppCategoryRules.kt` + `AppCategory` | JUnit4 + Mockito (`PackageManager`/`Context`/`AssetManager`/`ApplicationInfo` mock), 运行时需 `android.jar` + `Log`/`AndroidException`/`NameNotFoundException` stub + `kotlin-reflect` |
| `cn.srv0.sshinjector.domain.vpn.TuningAdvisorTest` (6 用例) | `TuningAdvisor.kt` + `AutoTuner.kt` + `UsageRecommendation.kt` + `AppUsageSummary` + `ResourceTier`/`ProfileLimits`/`CategoryQuota` + `SshIoDispatcher.MAX_THREADS` | JUnit4; 无 mock、无 Android 类型参与运行 |

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `StageCountersTest` | OK (exit 0, 0 warning) | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)` |
| `AppCategoryRulesTest` | OK (exit 0, 0 warning) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` |
| `AppCategoryClassifierTest` | OK (exit 0, 0 warning) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)` |
| `TuningAdvisorTest` | OK (exit 0, 0 warning) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` |
| **合计** | 4/4 编译通过 | **23** | 0 | 0 | 0 | **4/4 PASS** |

- 用例数按 `@Test` 注解清点 (3 + 6 + 8 + 6 = 23) 与 JUnit 实际执行数逐一相符; 四个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。
- 最终配置下每个套件在整脚本里各跑 1 次; `AppCategoryClassifierTest` 另单跑 2 次 (共 3 次成功运行, 均 `OK (8 tests)`): Mockito 用例没有抖动。
- 唯一非测试输出是 Mockito inline mock maker 自我挂载 agent 时 JVM 打印的一行 CDS 提示 (`Sharing is only supported for boot loader classes...`), 与用例结果无关。

## Failures

最终配置下**无失败**: 23 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

装配过程中 `AppCategoryClassifierTest` 曾 5/8 失败, 原因全部是**验证环境缺件**, 不是产品缺陷, 补齐后 8/8:

1. `kotlin.jvm.KotlinReflectionNotSupportedError: Kotlin reflection implementation is not found at runtime...` (首个, 在 `AppCategoryClassifierTest.kt:371`, 共 3 例) — `mockito-kotlin` 的 `thenReturn` 在运行时会对返回类型调 `KClass.isValue`, 需要 `kotlin-reflect`; Android 工程由 Gradle 解析, 本机缓存里最高只有 2.3.20, 加入运行 classpath 后消失。
2. `java.lang.RuntimeException: Stub! at android.content.pm.PackageManager$NameNotFoundException.<init>` (1 例, 并连带下一例 `UnfinishedStubbingException`) — `android.jar` 的桩构造器抛异常, 而用例会真的 `new` 这个异常; 用上表两个同名运行时 stub 替换后消失。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。S3 的 Android 框架类型来自 `android.jar` 桩 + 2 个手写运行时 stub; mock 绕过了桩方法体, 但没有真实 Android 的 `PackageManager`/`AssetManager` 行为参与。
- **不是全量模块编译**: 只编译了四个套件的闭包 (S1 14 / S2 9 / S3 11 / S4 48 个 main class), 不代表全仓其它源码或用例。
- `kotlin-reflect` 用的是缓存里最高的 **2.3.20** (与 stdlib 2.4.20 不同版本; 项目声明的是 Kotlin 2.4.20)。它只在 S3 运行时被 `mockito-kotlin` 用到, 本机缓存没有 2.4.20 的 reflect jar。
- `R` 是手写 stub (24 个唯一常量), 不是 AGP 生成的真实资源 id; 断言只做相等比较, 语义保持, 但不证明资源真的存在 (真实 `R` 由 Gradle 构建保证)。
- `SshIoDispatcher` 是按生产原文编译的, 但其依赖的 `VpnController` 只给了 log-sink stub; `S1`/`S2`/`S4` 不加载任何 Android 框架方法, `S3` 的运行时是"桩 + stub"组合。
- 依赖版本取自缓存而非 Gradle 解析结果; 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 结论只描述编译那一刻的树: HEAD `391efd8`, 相关文件均无未提交改动。

## 结论

- `StageCountersTest`: **PASS (3/3)**
- `AppCategoryRulesTest`: **PASS (6/6)**
- `AppCategoryClassifierTest`: **PASS (8/8)**
- `TuningAdvisorTest`: **PASS (6/6)**
- 合计: **PASS (23/23)**, 全部套件复跑稳定。
- 本轮**未发现真实 bug**: 当前源码下, 分阶段计数的"成败分开记 / 各段独立 / reset 清零", 应用分类的"内置表优先于系统标记与平台 category / 未知 uid 不猜 / 共享 uid 取首个命中 / 解析器跳过坏行且同名后者覆盖", 分类器的"负 uid 不查平台 / 按 uid 缓存直到 invalidate / 资产表只读一次 / 读不到退化为系统兜底 / 平台异常只归 OTHER", 以及一键调优的"峰值接近上限升档 / 长期低使用降档 / 手动配额不改写 / 样本不足不猜数 / 已有上限只升不降 / 低内存不推大档"全部符合套件断言, 无断言失败、无异常、无跳过。
