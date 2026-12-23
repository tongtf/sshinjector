# 纯 JVM 套件验证 · 流 L55 (`RoutingRuleEditorTest` / `StatsListApplierTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-74`
> (`main-sources.txt`、`deps.txt`、`logs/compile-main.log`、`logs/compile-test.log`、`logs/run-*.log`)。
> 源码快照 = 执行时刻 (16:26–16:28) 的工作区, HEAD `391efd8`; 工作树含其它并发流的未提交改动, 本报告只对下列哈希负责:
>
> | 文件 | SHA-256 (前 8 位) |
> |---|---|
> | `domain/vpn/routing/RoutingRuleEditorTest.kt` | `197fb999` |
> | `domain/usecase/StatsListApplierTest.kt` | `28ea0624` |
> | `domain/vpn/routing/RoutingRuleEditor.kt` | `d3e2872c` |
> | `domain/vpn/routing/RoutingRuleText.kt` | `f3b70114` |
> | `domain/vpn/routing/RoutingTextStore.kt` | `1a538f9c` |
> | `domain/vpn/routing/RoutingTableStore.kt` (含 `RoutingSnapshot`) | `7e8d7814` |
> | `domain/vpn/routing/RoutingTable.kt` | `77600d10` |
> | `data/local/SettingsRoutingTextStore.kt` | `bfc7ec90` |
> | `domain/usecase/StatsListApplier.kt` | `737815f8` |
> | `domain/usecase/StatsListStore.kt` | `0d1284eb` |
> | `data/local/SettingsStatsListStore.kt` | `a839d5dc` |
> | `domain/vpn/StatsListOps.kt` | `b3de93be` |
> | `domain/vpn/StatsSuggestionStore.kt` (Suggestion 类型) | `cae1727f` |
> | `data/local/preferences/SettingsDataStore.kt` | `e04f3f08` |
> | `data/local/DomainListManager.kt` | `6b158883` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` (byte-buddy 1.14.15 + agent + objenesis 3.3, inline mock maker) | 5.4.0 / 5.12.0 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 (与 `app/build.gradle.kts` 一致) |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| 依赖 classpath | 上次 debugUnitTest 构建的 lint 模型 (`app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml`) 解析出的 **135 个 jar**, 全部存在 | debugUnitTest 的实际解析结果 |
| R | 上次构建的 `R.jar` (`app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`) | 12-23 之前的构建产物 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、
`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数与 `app/build.gradle.kts` 对齐: `-no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn`;
测试编译额外加 `-Xfriend-paths=<prod-out>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性。

**替身只有两个, 且都不是被测生产逻辑**:

- `android.util.Log` (Java, 编译进 `stub-classes`, 运行期 classpath 最前): `android.jar` 的方法体是
  `throw new RuntimeException("Stub!")`; 替身保留真实常量, `d/i/v/w/e/wtf/isLoggable/getStackTraceString/println` 静默返回,
  对齐 AGP 的 `unitTests.isReturnDefaultValues = true`。
- `cn.srv0.sshinjector.BuildConfig`: 直接用 AGP 已生成的 `app/build/generated/source/buildConfig/debug/.../BuildConfig.java`
  经 `javac` 编译 (未手写)。

**没有任何生产类被 stub 或裁剪**: 4 个被 Mockito mock 的协作者 (`SettingsDataStore`、`DomainListManager`、
`VpnController`、`RoutingTableStore`) 都是当前工作树源码编译出的真实类; 它们在用例里从不执行真实实现
(Mockito 替换全部行为), 但签名/类型来自真实源码, 不存在"stub 签名漂移掩盖测试编译错误"的风险。

## Suites

| 测试类 (哈希前 8 位) | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleEditorTest` (`197fb999`, 5 用例) | `domain/vpn/routing/RoutingRuleEditor.kt` (`upsertDomain`/`undo`/`replaceText`/`edit` 的 `Mutex` 串行), `RoutingRuleText.kt`, `RoutingTextStore.kt`, `RoutingTableStore.kt` (`RoutingSnapshot.DISABLED`), `data/local/SettingsRoutingTextStore.kt` | JUnit + coroutines-test + Mockito(kotlin); mock 真实类 `SettingsDataStore` / `RoutingTableStore` |
| `cn.srv0.sshinjector.domain.usecase.StatsListApplierTest` (`28ea0624`, 5 用例) | `domain/usecase/StatsListApplier.kt` (`apply`/`restore` 的 `applyMutex` 串行, 三键一次写, 双侧重载), `StatsListStore.kt`, `domain/vpn/StatsListOps.kt`, `StatsSuggestionStore.kt` (Suggestion 类型), `data/local/SettingsStatsListStore.kt` | JUnit + coroutines-test + Mockito(kotlin); mock 真实类 `SettingsDataStore` / `DomainListManager` / `VpnController` |

用例覆盖 (按源码逐个清点):

- `RoutingRuleEditorTest`: upsert 写回行级结果并返回**应用前**文本 (撤销凭据); 重复 upsert 是 no-op (不写、不刷新快照);
  `undo` 原样回写并刷新快照; **两个并发 upsert 不丢更新** (慢速冷流让两边先读到同一旧文本, 只有 `Mutex` 串行才能保住两条规则);
  `replaceText` 整段替换且空串清空也计为改动。
- `StatsListApplierTest`: 三个统计键一次写完 + 双侧重载 (`reloadOverlay` + `reloadAdBlockRules`); 只动域名名单时不重编译广告
  matcher; `restore` 原样写回 token 并重载; 空批次 no-op 但仍返回当前状态; **两个并发 apply 被串行化** (假 store 在读与三次落盘
  之间让出线程, 无互斥时可观测到"A 的广告规则 + B 的域名集合"的半写状态)。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `RoutingRuleEditorTest` | OK (exit 0) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 1.09s / 1.20s / 1.40s (3 轮) |
| `StatsListApplierTest` | OK (exit 0) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 1.61s / 1.47s / 1.68s (3 轮) |
| 两套件合并运行 | — | 10 | 0 | 0 | 0 | PASS — `OK (10 tests)`, 2.04s |

编译步骤:

1. **快照**: 201 个非 UI 主源文件 (`app/src/main/java` 291 个中除去 `ui/**` 85 个, 再除去 5 个依赖 UI 的装配文件
   `SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`)
   与 2 个测试文件复制到临时目录并记录哈希。
2. **生产源编译** → `prod-out/`: **exit 0, 975 个 class, 0 error, 2 条既有的平台类型可空性 warning**
   (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与本套件无关。
3. **测试源编译** → `test-out/`: exit 0, 0 诊断 (两个测试文件 + 生产源同一次 classpath)。
4. **运行**: 每个套件单独 3 轮 + 合并 1 轮, 全部 `OK`:
   `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-classes:test-out:prod-out:135 jars:android.jar:R.jar> org.junit.runner.JUnitCore <suite…>`。

用例数按源码 `@Test` 注解清点 (5 + 5), 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Failures

无。10 个用例 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时, 无 Robolectric、无真机。`android.jar` 只是 API 37 编译 stub;
  运行期唯一被替身的 Android 类是 `android.util.Log` (no-op), 其它 Android 框架方法若被真实执行会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块验证**: `ui/**` 与 5 个依赖 UI 的装配文件未编译 (不在本套件闭包内); 没有 Hilt/KSP/Room 代码生成,
  `R.jar` 取自上次构建而不是当前 `res/`; 不代表全仓其余用例。
- **被 mock 的协作者不验证实现**: `SettingsDataStore`/`DomainListManager`/`VpnController`/`RoutingTableStore` 的真实行为
  (DataStore 原子写、叠加层应用、名单重编译) 不在本套件范围内; 套件只验证 `RoutingRuleEditor`/`StatsListApplier` 的接线与串行语义。
- **依赖 classpath 来自 lint 模型, 不是 Gradle 依赖图解析**: 135 个 jar 是全量 debugUnitTest 解析结果, 版本应与构建一致,
  但本流程无法复核 Gradle 的冲突消解结果。
- **并发用例是经验证据**: 两个串行化用例都用真实线程 (`Dispatchers.Default`/`IO`)、真实延迟与有界超时 (10s/20s/30s),
  3 轮全绿只能说明本机稳定, 不能证明任意 CI 机器零抖动。
- **工作区是并发快照**: 验证期间其它流仍在修改仓库; 本报告只对开头列出的文件哈希负责, 换个 checkout 结果可能不同。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有
  `JUnitCore` 控制台汇总。Mockito inline mock maker 在 JDK 17 上自附加 agent 时会打印一行
  `Sharing is only supported for boot loader classes…`, 是 JVM 提示, 不是失败。

## 结论

- `RoutingRuleEditorTest`: **PASS** (5/5, 3 轮一致)。
- `StatsListApplierTest`: **PASS** (5/5, 3 轮一致)。
- **未发现真实 bug**: 两套件对当前工作区源码全绿, 无断言失败、无异常、无跳过; 并发读-改-写 (Mutex 串行) 在带延迟的确定性交错下也保持了全部更新。
