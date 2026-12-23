# 纯 JVM 套件验证 · 流 S41 (`ServerProvisionerTest` / `SshKeyManagerTest`)

> 2026-12-23 OCR-review 修复波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-s41-verify`。
> 被编译的是**工作区当前状态**: HEAD `24d0287`, 且 `ServerProvisioner.kt`、`SshKeyAuth.kt`、`ServerProvisionerTest.kt`、`SshKeyManagerTest.kt` 四个文件带未提交改动 (`git status` 为 `M`); 本报告只对下面列出的哈希负责。

被测文件 (SHA-256 前 16 位, 验证时快照):

| 文件 | 行数 | SHA-256 |
|---|---|---|
| `app/src/test/.../data/remote/config/ServerProvisionerTest.kt` | 612 | `9b9e902d54bd6646` |
| `app/src/test/.../data/remote/ssh/SshKeyManagerTest.kt` | 123 | `d3174377d780ff4e` |
| `app/src/main/.../data/remote/config/ServerProvisioner.kt` | 415 | `d1304d669debaa84` |
| `app/src/main/.../data/remote/ssh/SshKeyManager.kt` | 480 | `de2b4dad25a9fa34` |
| `app/src/main/.../data/remote/ssh/SshKeyAuth.kt` | 225 | `91ae25ce52926d0c` |
| `app/src/main/.../data/remote/ssh/SshKeyValidation.kt` | 131 | `9fbc94110c8049be` |
| `app/src/main/.../domain/obs/AppLogHub.kt` | 249 | `789d05c2ccc6b1b9` |
| `app/src/main/.../domain/model/ServerProvisioning.kt` | 112 | `74fc45dc26b6e757` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (被测代码) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与 `app/build.gradle.kts:225` 的 coroutines-android 1.10.1 同版) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| mock | `org.mockito:mockito-core` + `org.mockito.kotlin:mockito-kotlin` + `net.bytebuddy:byte-buddy{,-agent}` + `org.objenesis:objenesis` | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| 注解 (编译期) | `javax.inject:javax.inject` + `androidx.annotation:annotation-jvm` + `com.google.dagger:hilt-android` (只取 AAR 内 `classes.jar` 的 `@ApplicationContext`) | 1 / 1.9.1 / 2.60.1 |
| JSch (编译期) | `com.github.mwiede:jsch` | 2.28.7 |
| Android API | SDK `platforms/android-37.0/android.jar` (只提供编译签名; 运行期仅用来加载被 mock 的 `android.content.Context`) | compileSdk 37 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm 1.10.1` (缺 coroutines 时编译器自身启动即 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`)。这些只进编译器进程, **不进**被测代码的 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。两次测试编译都加 `-Xfriend-paths=<classes-main>` (Gradle 对同模块测试源集给的 `internal` 可见性; 本套件确实触及 `internal` 成员: `scriptLoader`、`HostKeyCollector`、`resetForTest`、`aliasPrefix`、`keyStore`、`importedKeysDir`、`requireImportableKeySize` 等)。

## Stubs (全部在产物目录, 不进仓库)

没有 stub 任何被测类。只补齐了传递依赖:

- `cn.srv0.sshinjector.domain.usecase.VpnController` (两个套件共用): 只保留 companion 的 `appLog` / `appLogThrottled` 两个转发壳, 形参名/顺序/默认值与 `VpnController.kt:305-324` 一致, 函数体转调真实 `AppLogHub`。真实 `VpnController` 是 557 行的 VPN 编排器, 本验证不覆盖它。
- `cn.srv0.sshinjector.data.remote.ssh.ExecResult`: `JschSshClient.kt:36-41` 的**逐字提取** (含 4 参 `hostKey: HostKeyPresentation? = null`)。`JschSshClient.kt` 本体拖入 JSch/Hilt/Room DAO/SshKeyManager/KnownHostsManager 整个依赖面, 而本套件只需要这个值载体。
- `cn.srv0.sshinjector.data.remote.ssh.atomicWriteText` / `atomicWriteBytes`: `JschKnownHosts.kt` 里两个 helper 的普通写替代 (真实实现还要拖入 known_hosts codec/migrator/manager 的 Hilt 闭包)。`SshKeyManagerTest` 不执行写路径, 未被触达。
- `android.util.Log`: **仅运行期** no-op 替身 (放在运行 classpath 最前), 因为 `android.jar` 的 `Log.e/w` 在 JVM 上抛 `RuntimeException("Stub!")`, 而 `ServerProvisionerTest` 的失败路径用例真的会走到它们; 编译期仍用 `android.jar` 的真实签名。`android.content.Context` 直接用 `android.jar` 的真实类并由 Mockito mock。

## Suites

### A. `cn.srv0.sshinjector.data.remote.ssh.SshKeyManagerTest` (7 用例)

生产闭包 (工作区原文件, 逐字未改) 9 个 + 2 个 stub 文件 → **19 个 class**:

- `data/remote/ssh/SshKeyManager.kt` (480 行)
- `data/remote/ssh/SshKeyAuth.kt` (`listKeyAliases` 等扩展函数在这里)
- `data/remote/ssh/SshKeyEncoding.kt`
- `data/remote/ssh/SshKeyValidation.kt` (被测的纯逻辑: `importedKeyPayloadSize` / `requireImportableKeySize` / `requirePayloadSize` / `MAX_IMPORTED_KEY_SIZE`)
- `data/remote/ssh/AndroidKeyStoreIdentity.kt`
- `domain/obs/LogLevel.kt`, `domain/obs/AppLogHub.kt`, `domain/obs/AppMetrics.kt`, `domain/obs/LogLine.kt` (VpnController stub 转发的真实日志出口)
- stubs: `VpnController.kt`, `AtomicWrite.kt`

测试源 1 个 → 1 个 class, 编译 exit 0、**0 warning**。运行期 classpath 含 `android.jar`/JSch/`javax.inject` 仅为加载 `SshKeyManager` 的签名 (Mockito inline 需要对 final 类做 retransformation); 套件实际只触达 `listKeyAliases` 读取的三个属性与 `KeyStore.aliases()`, 不构造真实 `SshKeyManager`, 也不碰 Android Keystore。

### B. `cn.srv0.sshinjector.data.remote.config.ServerProvisionerTest` (20 用例)

生产闭包 (工作区原文件, 逐字未改) 9 个 + 2 个 stub 文件 → **47 个 class**:

- `data/remote/config/ServerProvisioner.kt` (415 行, 含 `HostKeyCollector`)
- `data/remote/config/ServerProvisioningUtils.kt` (`extractSha256` / `isValidPublicKey` / `sha256`)
- `data/remote/ssh/RemoteCommandExecutor.kt` (`SshConnectionTarget` / 接口)
- `domain/model/ServerProvisioning.kt` (`ServerProvisioning` / `LoginCredential` / `ServerProvisionerContract`)
- `domain/obs/AppLogHub.kt`, `AppMetrics.kt`, `LogLevel.kt`, `LogLine.kt`
- `domain/vpn/HostKeyTrustDecision.kt` (`HostKeyPresentation`)
- stubs: `VpnController.kt`, `ExecResult.kt`

测试源 1 个 → 18 个 class (含 lambda/匿名类), 编译 exit 0、**0 warning**。运行目录 = **仓库根** (测试用相对路径 `app/src/main/assets/ssh_setup_script.sh` 读真实脚本, 与 `SETUP_SCRIPT_SHA256` 校验一致)。

命令 essence:

```bash
java -cp <compiler-embeddable:stdlib:script-runtime:daemon:trove4j:annotations-23:coroutines-1.10.1> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib[:coroutines]:android.jar:jsch:javax.inject:hilt-classes:annotation-jvm> \
  -d classes-main[-b] -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect <production+stub files>
# test compile adds junit:hamcrest:mockito-core:mockito-kotlin:byte-buddy:byte-buddy-agent:objenesis
# plus -Xfriend-paths=classes-main[-b]
java -cp <runtime deps incl. android.jar[:no-op Log first]> org.junit.runner.JUnitCore <test class>
```

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ServerProvisionerTest` | OK (exit 0, 0 warning) | 20 | 0 | 0 | 0 | **PASS** — `OK (20 tests)`, 1.3s, exit 0 (两轮一致) |
| `SshKeyManagerTest` | OK (exit 0, 0 warning) | 7 | 3 | 0 | 0 | **FAIL** — `Tests run: 7,  Failures: 3`, exit 1 |

- 用例数按 `@Test` 注解清点 (20 / 7) 与 JUnit 实际执行数一致; 无 `@Ignore`、无 `Assume.`、无动态过滤。
- `ServerProvisionerTest` 独立 JVM 跑了两轮, 均 `OK (20 tests)`。
- `SshKeyManagerTest` 里通过的 4 条是大小闸门纯逻辑用例; 失败的 3 条都是 `listKeyAliases` 的 mock 用例。

## Failures

`ServerProvisionerTest`: **无失败**, 因此不存在"首个失败"。

`SshKeyManagerTest`: **首个失败** (也是 3 条失败的共同形态):

```
1) real aliases are still listed from keystore and files(cn.srv0.sshinjector.data.remote.ssh.SshKeyManagerTest)
org.mockito.exceptions.misusing.MissingMethodInvocationException:
when() requires an argument which has to be 'a method call on a mock'.
        at cn.srv0.sshinjector.data.remote.ssh.SshKeyManagerTest.newKeyManager(SshKeyManagerTest.kt:119)
        at cn.srv0.sshinjector.data.remote.ssh.SshKeyManagerTest.real aliases are still listed from keystore and files(SshKeyManagerTest.kt:99)
```

另两条失败: `stray atomic-write temp file is not listed as a key alias`、`in-flight write is invisible until the rename lands` —— 异常与栈位置完全相同 (都在 `newKeyManager` 的 `SshKeyManagerTest.kt:119`)。

**根因 (验证过, 是测试自身的 bug, 不是生产代码 bug)**: `newKeyManager` 里的局部变量 `val keyStore = mock<KeyStore> { … }` (113 行) 遮蔽了 `mock<SshKeyManager> { … }` 隐式接收者的成员属性 `SshKeyManager.keyStore` —— Kotlin 里局部变量优先于隐式接收者成员。于是 119 行 `on { keyStore } doReturn keyStore` 实际只求值了那个局部 `KeyStore` mock, 从未在 `SshKeyManager` mock 上调用任何方法, `Mockito.when(...)` 便抛 `MissingMethodInvocationException`。

**证据**: 在产物目录里复制该测试, 只把局部变量改名为 `stubKeyStore` (`on { keyStore } doReturn stubKeyStore`), 用同一套 classpath 编译运行 → `OK (7 tests)`。也就是说 3 条失败与 mockito 版本、classpath、Android stub 都无关, 是名字解析问题; 改回仓库文件一个字都没动。修复方式: 重命名局部变量 (或用 `this@mock.keyStore` 限定)。

## Limitations

- **只证明 JVM 行为**: macOS arm64 + JDK 17.0.20.1, 不是 Android 运行时。`android.jar` 只是 API 37 编译签名; `Context` 由 Mockito mock, `Log` 在运行期是 no-op 替身。
- **不是全量模块编译**: 只编译了两个套件的闭包 (14 个不重复的真实生产源, 按套件计 9+9; 3 个不重复 stub 文件; 2 个测试源), 不代表全仓其它源码或用例; 没有 Hilt/KSP/Room 代码生成, 没有资源编译。
- **Stub 保真度**: `VpnController` 只镜像日志入口, `ExecResult` 是逐字提取, `atomicWrite*` 是普通写 (本套件未触达)。被测类本身没有 stub。
- **Mockito inline mock maker** 是 mockito-core 5.12.0 的默认配置, 也是缓存中唯一版本; `SshKeyManager` 是 final 类, 只有它是可行路径 (与 Gradle 解析到同一版本)。
- 依赖版本取自缓存而非 Gradle 解析结果; 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- **工作树是脏的**: HEAD `24d0287` + 其它流的未提交改动, 本报告只对开头的哈希负责; 源码再变化需要重跑。

## 结论

- `ServerProvisionerTest`: **PASS (20/20)**, 两轮全绿。
- `SshKeyManagerTest`: **FAIL (4/7)** — 3 条 `MissingMethodInvocationException`。
- **发现真实 bug: 是, 但只在测试里** — `SshKeyManagerTest.newKeyManager` 的局部变量 `keyStore` 遮蔽了被 mock 的 `SshKeyManager.keyStore` 属性 (`SshKeyManagerTest.kt:113-119`); 改名后 7/7 通过。生产代码 (`SshKeyManager` / `listKeyAliases` / 大小闸门) 在本次验证范围内**未发现 bug**。
