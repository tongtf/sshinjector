# 纯 JVM 套件验证 · 流 L154 (`KeyManagerViewModelTest` / `ServerWizardViewModelTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l154-verify`。
> 被编译的是**工作区当前状态**的源码与测试: HEAD `391efd8`, 但本流的输入**不是干净树** (验证时 `git status --porcelain` 共 416 条)。其中 `data/remote/ssh/SshKeyManager.kt`、`domain/model/ServerProvisioning.kt`、`ui/screen/server/ServerWizardViewModel.kt`、`testing/MainDispatcherRule.kt` 与两个测试文件有未提交修改; `domain/vpn/HostKeyTrustDecision.kt`、`testing/ViewModelTestSupport.kt` 是未跟踪的新文件。结论只描述这份工作区内容。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与本机 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (核心/测试) | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 (与 `app/build.gradle.kts` 声明一致) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` / `net.bytebuddy:byte-buddy`(+`-agent`) / `org.objenesis:objenesis` | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| 反射 (运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 1.9.20 |
| Android 平台 (编译) | `platforms/android-37.0/android.jar` (compileSdk 37) | API 37 |
| Android 平台 (运行) | AGP 为单测生成的 mockable `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6905dd7abe8fee138eefe16aa/transformed/android.jar`) | 对应本工程 `testOptions.unitTests.isReturnDefaultValues = true` |
| ViewModel | `androidx.lifecycle:lifecycle-viewmodel-android` + `lifecycle-common-jvm` | 2.9.4 |
| Hilt 注解 | `com.google.dagger:hilt-android` (AAR 内 `classes.jar`) | 2.60.1 |
| SSH | `com.github.mwiede:jsch` | 2.28.7 |
| DataStore | `datastore-core-android` / `datastore-preferences-core-android` / `datastore-preferences-android` (各自 `classes.jar`) | 1.2.1 |
| 注解 | `androidx.annotation:annotation-jvm` / `javax.inject:javax.inject` | 1.9.1 / 1 |

Mock/反射/生命周期的版本不是猜的: 取自本工程上一次单测解析结果 `app/build/intermediates/incremental/lintAnalyzeDebugUnitTest/debug-artifact-dependencies.xml` (mockito 5.12.0、mockito-kotlin 5.4.0、byte-buddy 1.14.15、objenesis 3.3、kotlin-reflect 1.9.20、lifecycle-viewmodel-android 2.9.4、coroutines 1.10.1 都在其中)。

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-stdlib 2.4.20`、`kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm 1.10.1`; 这些只进编译器进程, 不进被测代码 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`; 测试编译额外加 `-Xfriend-paths=<classes-main>` (Gradle 单测同样是 main 的 friend module)。

**Stub (全部放在仓库外的产物目录, 不碰被测逻辑)**:

1. `cn.srv0.sshinjector.R` (Kotlin `object`) —— aapt 生成的资源类不是源码。只声明被编译源引用的 27 个 `R.string` id (`key_error_*` 4、`wizard_*` 7、`server_error_*` 3、`health_step_*` 8、`connect_stage_*` 5), 值互不相同的合成 id。
2. `cn.srv0.sshinjector.domain.usecase.VpnController` (log sink) —— 只含被 `SshKeyManager` 调用的 `appLog` / `appLogThrottled`, 参数名与默认值与真实签名一致, 打印到 stdout。
3. `cn.srv0.sshinjector.ui.component.UiMessage` (值类型) —— `sealed interface` 与 `Res`/`Text` 两个 data class 逐字复制真实文件; 真实文件里的 Compose 渲染成员 (`resolve()` 用 `stringResource`、`UiMessageSnackbar` 用 `SnackbarHostState`) 省略。原因见 Limitations: 用真实 Compose AAR 编译真实文件时, 编译器在后端内联 `remember` 一步崩溃 (`couldn't find inline method androidx/compose/runtime/ComposablesKt;.remember`), 而本流不执行任何 Compose UI。
4. `cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE` (常量) —— 真实声明在 `DnsTransportPolicy.kt`, 该文件 import 整个 `DnsInterceptor` 闭包; `SettingsDataStore` 只读取这个常量, 值取生产值 `0`。
5. `atomicWrite` / `atomicWriteText` / `atomicWriteBytes` —— 从 `JschKnownHosts.kt` (工作区版本第 37-92 行) **逐字复制**。真实文件还声明 `KnownHostsManager`, 其闭包 (`KnownHostsMigrator`/`KnownHostsV2Codec`/Hilt scope) 与本流无关; 这三个 helper 是 `SshKeyManager` 唯一用到的成员, 没有发明任何行为。

没有 `android.util.Log` stub: 运行期用 AGP 的 mockable `android.jar`, 框架方法返回默认值 (`Log` no-op、`Looper.myLooper()` 为 null), 与 Gradle 单测语义一致。

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.screen.keymanager.KeyManagerViewModelTest` | **8** | `ui/screen/keymanager/KeyManagerViewModel.kt`; `SshKeyManager.kt` 的真实扩展函数 `listKeyAliases`/`getKeyAlgorithm`/`getKeyCreationDate`/`isBiometricProtected`/`deleteAllKeys` (`SshKeyAuth.kt`) | `SshKeyManager` 与 `SettingsDataStore` 用 Mockito mock, `KeyStore` 可编程 mock, `MainDispatcherRule` (虚拟时钟) + `ViewModelTestSupport` 的有界等待, `TemporaryFolder`/JUnit4 |
| `cn.srv0.sshinjector.ui.screen.server.ServerWizardViewModelTest` | **12** | `ui/screen/server/ServerWizardViewModel.kt` + `ServerFormValidator.kt`; `domain/model/ServerProvisioning.kt`、`DomainModels.kt` (`ServerConfig`)、`domain/vpn/HostKeyTrustDecision.kt` (`HostKeyPresentation`)、`domain/repository/ServerStore.kt` | `ServerRepository`/`SshKeyManager`/`ServerProvisionerContract`/`SettingsDataStore` 全为 Mockito mock, `MainDispatcherRule` (虚拟时钟), JUnit4 |

两个套件都不执行 Android 框架或 Keystore 的真实实现: 被测 ViewModel 的依赖全是 mock, 跑起来的真实逻辑是 ViewModel 自身与 `SshKeyAuth.kt` 的别名枚举/缓存查询; 文件系统只有 `TemporaryFolder` 提供的临时目录。

## Compilation closure

生产源 (工作区原文件, 逐字未改) **15 个**, 加 5 个 stub 源, 一次编译 → `classes-main`, **283 个 class**, 退出码 0, **0 error、0 warning**:

- `domain/obs/LogLevel.kt`
- `domain/vpn/HostKeyTrustDecision.kt`
- `domain/model/ServerProvisioning.kt`
- `domain/model/DomainModels.kt`
- `domain/repository/ServerStore.kt`
- `domain/usecase/ServerRepository.kt`
- `data/local/preferences/SettingsDataStore.kt`
- `data/remote/ssh/SshKeyManager.kt`
- `data/remote/ssh/SshKeyAuth.kt`
- `data/remote/ssh/SshKeyEncoding.kt`
- `data/remote/ssh/SshKeyValidation.kt`
- `data/remote/ssh/AndroidKeyStoreIdentity.kt`
- `ui/screen/keymanager/KeyManagerViewModel.kt`
- `ui/screen/server/ServerFormValidator.kt`
- `ui/screen/server/ServerWizardViewModel.kt`

测试源 **4 个** (两个套件 + 共享 helper `testing/MainDispatcherRule.kt`、`testing/ViewModelTestSupport.kt`) → `classes-test`, **41 个 class**, 退出码 0, **0 error、0 warning**。

命令 (essence, 完整脚本在产物目录 `compile-main.sh` / `compile-test.sh` / `run.sh`):

```bash
# 1) 生产闭包
java -cp <compiler-embeddable:stdlib:script-runtime:daemon:trove:annotations:coroutines> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:coroutines:javax.inject:annotation:hilt:jsch:lifecycle-viewmodel:lifecycle-common:datastore*:android.jar> \
  -d classes-main -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <15 production files + 5 stub files>
# 2) 测试
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <main cp:classes-main:junit:hamcrest:coroutines-test:mockito-kotlin:mockito-core> \
  -Xfriend-paths=classes-main -d classes-test \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  <KeyManagerViewModelTest.kt ServerWizardViewModelTest.kt MainDispatcherRule.kt ViewModelTestSupport.kt>
# 3) 运行 (cwd = 产物目录)
java -XX:+EnableDynamicAgentLoading -ea \
  -cp <classes-main:classes-test:<mockable android.jar>:stdlib:coroutines:coroutines-test:...:junit:hamcrest:mockito*:byte-buddy*:objenesis:kotlin-reflect> \
  org.junit.runner.JUnitCore <suite classes>
```

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `KeyManagerViewModelTest` | OK (exit 0, 0 warning) | 8 | 0 | 0 | 0 | **PASS** — `OK (8 tests)` (1.119s) |
| `ServerWizardViewModelTest` | OK (exit 0, 0 warning) | 12 | 0 | 0 | 0 | **PASS** — `OK (12 tests)` (0.99s) |
| **合并运行** (两个类同一次装载) | OK | **20** | 0 | 0 | 0 | `OK (20 tests)`, exit 0 |

- 用例数按 `@Test` 注解清点 (8 + 12 = 20) 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。
- 合并运行共执行 **4 次** (1 次首跑 + 3 次稳定性复跑): 全部 `OK (20 tests)`, 用时 1.138s / 1.229s / 1.733s。
- 每个套件另单独运行一次, 计数见上表。
- 运行期 JVM 打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 不影响结果。

## Failures

无。20 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

装配期只出现过一次**非套件**问题: 最初尝试用真实 Compose AAR (`material3-android` / `runtime-android` / `ui-android` 的 `classes.jar`) 编译真实的 `UiMessage.kt`, 编译器在 JVM 后端内联 `remember` 时崩溃 (`couldn't find inline method androidx/compose/runtime/ComposablesKt;.remember`)。换成值类型 stub 后两次编译均 0 error 0 warning。源码与测试文件未做任何改动。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。编译用 SDK `android.jar`, 运行用 AGP 的 mockable `android.jar` (方法返回默认值): `Log` 不输出、`Looper.myLooper()` 为 null (于是 `ServerWizardViewModel.isMainThread()` 为 false, 清理密钥走"非主线程就地执行"分支, 与单测注释的意图一致)。
- **不是全量模块编译**: 只编译了这两个套件闭包里的 15 个生产源 + 5 个 stub + 4 个测试源, 不代表全仓其它源码或用例。
- **有 5 个文档化的 stub** (R、VpnController log sink、UiMessage 值类型、`DNS_MODE_REMOTE` 常量、从 `JschKnownHosts.kt` 逐字复制的 `atomicWrite*`); 被测的 ViewModel 逻辑、`SshKeyAuth.kt` 扩展函数与 `SshKeyManager`/`SettingsDataStore` 类本身都是真实源码。
- `R` 是合成 id: 相同资源引用在同一个 JVM 里相等, 但资源内容从不加载。
- 依赖版本取自缓存与上一次解析结果, 不是实时 Gradle 解析; AAR 只取 `classes.jar` 中被引用的符号。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 两个套件的等待都是墙钟有界的 (5s `withTimeout`, 围绕真实的 `Dispatchers.IO`/`Default` 工作), 按设计如此; 本次全部通过, 但慢机器上理论上会更久而不是假失败 (超时带描述)。
- 结论只描述编译那一刻的工作区: HEAD `391efd8` + 上述未提交修改/未跟踪文件, 不代表任何已提交版本。

## 结论

- `KeyManagerViewModelTest`: **PASS (8/8)**
- `ServerWizardViewModelTest`: **PASS (12/12)**
- 合并运行: **PASS (20/20)**, 4 次运行全绿。
- 本轮**未发现真实 bug**: 在当前工作区源码下, 两个 ViewModel 的列表映射/容错、当前密钥生命周期、生成/导入/删除动作链与错误信号, 以及向导的状态推进、凭证校验、provisioning 结果分支、主机指纹端点复核和保存路径, 全部符合套件断言, 无断言失败、无异常、无跳过。
