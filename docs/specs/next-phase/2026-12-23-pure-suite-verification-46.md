# 纯 JVM 套件验证 · 流 50 (`LogViewModelTest`)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-50`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 反射 (仅运行期) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存中最高版本; mockito-kotlin 的 `any()` 需要, 缺失即 `KotlinReflectionNotSupportedError`) |
| DI 注解 | `javax.inject:javax.inject` | 1 |
| Lifecycle | `androidx.lifecycle:lifecycle-viewmodel` (AAR 里的 `classes.jar`, 真实 `ViewModel`/`viewModelScope`) / `lifecycle-common-jvm` | 2.9.4 / 2.9.4 |
| Android 类型 | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | SDK 37.0 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程): `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、
`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`、`kotlin-stdlib 2.4.20`。

**源码与 classpath 组成** (共 32 个源文件, 单趟编译):

| 来源 | 说明 |
|---|---|
| 26 个真实生产源文件 (**现编译**) | 被测主体 `ui/screen/settings/LogViewModel.kt` + 它引用到的同模块源码: `ui/screen/settings/LogRedaction.kt`; `domain/obs/{LogLine,LogLevel}.kt`; `domain/model/ResourceProfile.kt`; `domain/vpn/{ResourceLimits,CidrRoute,AppUidResolver}.kt`; `domain/vpn/routing/{RoutingRuleEditor,RoutingTextStore,RoutingTableStore,RoutingTableSource,RoutingSnapshotSource,RoutingTable,RoutingRuleText,ExitRuleParser,ExitRule,ExitRuleText,RouteTarget,SimpleRoutingPolicy,RoutingApplyFeedback,LogDomainParser}.kt`; `domain/vpn/exit/{ExitId,ProxyExit}.kt`; `domain/repository/ProxyExitStore.kt`; `domain/usecase/ProxyExitRepository.kt` |
| 2 个真实测试源文件 (**现编译**) | `app/src/test/java/cn/srv0/sshinjector/ui/screen/settings/LogViewModelTest.kt`、`app/src/test/java/cn/srv0/sshinjector/testing/MainDispatcherRule.kt` |
| 4 个最小 stub | `cn.srv0.sshinjector.R` (只有 `R.string.settings_logs`); `dagger.hilt.android.lifecycle.HiltViewModel` (注解); `cn.srv0.sshinjector.domain.usecase.VpnController` (**log sink**: `logFlow` / `clearLogs()` / companion `appLog` / `appLogThrottled`); `cn.srv0.sshinjector.data.local.preferences.SettingsDataStore` (只有 `multiExitEnabled`) |
| 平台/库 jar | `android.jar` (只提供 `android.content.*` / `android.os.*` / `android.provider.*` 的编译签名与类), `lifecycle-viewmodel 2.9.4` 的 `classes.jar` |

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <上述依赖 + android.jar> -d <tmp>/out`。
**单趟编译, 退出码 0, 无任何编译警告**, 产出 106 个 class 文件 (696KB)。

命令 (essence):

```bash
java -Xmx2g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -classpath <kotlin-stdlib:coroutines:coroutines-test:junit:hamcrest:mockito-kotlin:mockito-core:byte-buddy(+agent):objenesis:javax.inject:lifecycle-viewmodel:lifecycle-common:kotlin-reflect:android.jar> \
  -d /private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-50/out \
  <26 个生产源文件> <2 个测试源文件> <4 个 stub>
```

运行方式 (cwd = 仓库根):

```bash
java -cp <tmp>/out:<同一组依赖 jar> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.screen.settings.LogViewModelTest
```

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.screen.settings.LogViewModelTest` | `ui/screen/settings/LogViewModel.kt` 的**纯 ViewModel 状态机**: 环形缓冲 / clear 截止线 / 一键路由结果映射 / 撤销失败恢复 | JUnit4 + kotlinx-coroutines (core + test) + Mockito (mockito-kotlin) + 真实 `MainDispatcherRule`; Android 类型只出现在签名里 (未被调用) |

6 个用例 (按 `@Test` 清点, 与文件 KDoc 的分组一致):

1. **环形缓冲**: 恰好等于上限不淘汰; 超限只淘汰队首且保持 newest-last; 已发布快照是不可变副本;
2. **clear 截止线**: clear 立即清空并调 `vpnController.clearLogs()`; 时间戳早于 clear 的"存量再到达"被丢弃; 新条目保留原级别, `id` 跨 clear 继续单调;
3. **路由结果映射**: `APPLIED` / `APPLIED_DISABLED` / `UNCHANGED` 三种 sentinel; 总开关镜像跟随结果; 无改写不置撤销; 同 outcome 连续两次 `token` 必须递增 (防 StateFlow 去重);
4. **应用失败**: `upsertDomain` 抛异常 → `FAILED` + 目标域名 + 无撤销;
5. **撤销失败/成功**: 回写失败必须把撤销机会还回去 (`FAILED`), 第二次成功后清空, 之后 `undo()` 不再回写;
6. **域名 upsert 委托**: `trim` 后恰好一次 `upsertDomain(domain, exit)`, 空白域名是 no-op 且不产生消息。

全部用例跑在 `MainDispatcherRule` 的 `StandardTestDispatcher` 上 (`runTest(mainRule.testDispatcher)` 共享同一 scheduler), 日志流由 `MutableSharedFlow` 手动灌入, 无真实线程/等待; 无 `@Ignore`、无 `Assume.`。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `LogViewModelTest` | OK (exit 0, 无警告) | 6 | 0 | 0 | 0 | **PASS** — `OK (6 tests)`, 三次连跑 1.092s / 1.101s / 1.14s |

用例数按 `@Test` 注解清点 = **6**, 与任务说明的预期 (6) 和 JUnit 实际执行数 (6 个点, 无 `S`/`F`/`E` 标记) 一致。
三次运行全部 `OK (6 tests)`, 无 flake。

旁证 (只读, 未替代本轮运行): 仓库里已有今日 Gradle 的 JUnit XML
`app/build/test-results/testDebugUnitTest/TEST-cn.srv0.sshinjector.ui.screen.settings.LogViewModelTest.xml`
(2026-12-23 15:27) 记录 `tests="6" skipped="0" failures="0" errors="0"`; 本套件相关的四个源文件 (LogViewModel 11:42 / LogRedaction 13:45 /
LogViewModelTest 10:01 / MainDispatcherRule 13:09) 都比它旧, 因此与本轮现编译源码的结论一致。

## Failures

最终运行**无失败** (0 失败、0 错误、0 跳过), 因此不存在"首个失败"。

首次尝试时手搭的运行期 classpath 缺 `kotlin-reflect`, 出现 2 个**环境性**失败 (不是断言失败, 也不是产品缺陷):

1. 首个失败 (精确原文):

   ```
   1) applyDomain maps decision outcomes to sentinels and repeated outcomes bump the token(cn.srv0.sshinjector.ui.screen.settings.LogViewModelTest)
   kotlin.jvm.KotlinReflectionNotSupportedError: Kotlin reflection implementation is not found at runtime. Make sure you have kotlin-reflect.jar in the classpath
   ```

   栈顶落在 `LogViewModelTest.kt:191` 的 `verify(editor, never()).undo(any())`: mockito-kotlin 的 reified `any()` 内联了 `KClass.isValue`, 没有 `kotlin-reflect` 时直接抛错;
2. 随后 `setUp` 报 `org.mockito.exceptions.misusing.UnfinishedVerificationException` (第 1 个用例在建立 matcher 时抛错留下的 Mockito 线程状态, 级联失败)。

把缓存里已有的 `kotlin-reflect 2.3.20` 加进运行期 classpath 后, 两个失败全部消失, 三次运行全绿。

## Limitations

- **4 个 stub 的边界**: `VpnController` 只是 log sink (`logFlow`/`clearLogs`/`appLog`/`appLogThrottled`), `SettingsDataStore` 只有 `multiExitEnabled`, `HiltViewModel` 只是注解, `R` 只有 `settings_logs`。真实 `VpnController` 依赖整个 Android/Hilt/Room/JSch 图, 真实 `SettingsDataStore` 依赖 DataStore + Android `Context`; 两者在本套件里本来就是 Mockito mock, 从不执行真实实现。`LogViewModel` 及它用到的领域逻辑 (路由文本编辑、资源上限、日志脱敏等) 都是真实源码现编译。
- **Android 类型来自 `android.jar`**: 其中的方法在运行期会抛 `RuntimeException("Stub!")`; 本套件从不调用剪贴板/导出等 Android API (`Context` 只作为 mock 的构造面出现), 所以不影响结果。
- **`kotlin-reflect` 版本是近似**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20; 它只服务 mockito-kotlin 的运行期反射。项目本身没有声明 `kotlin-reflect`, 缓存里也没有 2.4.x 版本; Gradle 运行期如何提供反射未在本轮核对 (上文的 Gradle XML 只证明该环境下套件通过)。
- **只证明 JVM 行为**: JDK 17.0.20.1 + Mockito inline mock maker (运行期动态 attach agent, JVM 打印了一条 CDS sharing 警告), 不是 Android 运行时 (无 ART / Robolectric)。
- **只验证这一个套件**: 未运行 Gradle `testDebugUnitTest`, 没有 `testLogging`/JUnit XML 形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余用例。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数。

## 结论

- `LogViewModelTest`: **PASS (6/6)**, 三次运行稳定。
- 本轮**未发现真实 bug**: 当前 `LogViewModel.kt` 的行为与套件锁定的全部不变量一致 —— 环形缓冲按上限逐条淘汰队首且发布不可变快照、clear 截止线丢弃存量并保持 id 单调、路由结果三分支映射 + 同 outcome token 递增、应用失败清撤销、撤销失败恢复撤销机会、`trim` 后单次委托与空白 no-op。
