# 纯 JVM 套件验证 · 流 L147 (`ServerProvisionerTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-147`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 其它流的未提交改动, 本报告只对下列哈希负责。

被测的测试文件, 生产源与真实输入 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../data/remote/config/ServerProvisionerTest.kt` (573 行) | `186be1f6b2ea611b` |
| `app/src/main/.../data/remote/config/ServerProvisioner.kt` (407 行) | `1347b9266a98b8c1` |
| `app/src/main/.../data/remote/config/ServerProvisioningUtils.kt` | `8ded4ea9bc38e24c` |
| `app/src/main/.../data/remote/ssh/RemoteCommandExecutor.kt` | `50c6f85e1c6512f6` |
| `app/src/main/.../domain/model/ServerProvisioning.kt` | `74fc45dc26b6e757` |
| `app/src/main/.../domain/obs/AppLogHub.kt` | `789d05c2ccc6b1b9` |
| `app/src/main/.../domain/obs/AppMetrics.kt` | `ca5846dc14fd3ec1` |
| `app/src/main/.../domain/obs/LogLevel.kt` | `ff86c1f65030f949` |
| `app/src/main/.../domain/obs/LogLine.kt` | `ae65978780189a0d` |
| `app/src/main/.../domain/vpn/HostKeyTrustDecision.kt` | `c1e1069e367eef7f` |
| `app/src/main/assets/ssh_setup_script.sh` | `970fa22c82197baf` (`970fa22c…ff84976`, 与 `ServerProvisioning.SETUP_SCRIPT_SHA256` 逐字一致) |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与 `app/build.gradle.kts:217` 的 coroutines-android 1.10.1 同版) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| mock | `org.mockito:mockito-core` + `org.mockito.kotlin:mockito-kotlin` + `net.bytebuddy:byte-buddy{,-agent}` + `org.objenesis:objenesis` | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| 注解 | `com.google.dagger:hilt-android` (只取 AAR 内 `classes.jar` 的 `@ApplicationContext`) + `javax.inject` + `androidx.annotation:annotation-jvm` | 2.60.1 / 1 / 1.9.1 |
| Android API | SDK `platforms/android-37.0/android.jar` (提供 `android.content.Context` / `android.util.Log` 的编译签名) | 37.0 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:coroutines:junit:hamcrest:mockito:mockito-kotlin:byte-buddy:byte-buddy-agent:objenesis:javax.inject:annotation:android.jar:hilt-classes> -d classes`。
生产源、测试源与替身**同一次编译** (同一模块 → `internal` 的 `appLogThrottleMap`/`APP_LOG_THROTTLE_MS`/`HostKeyCollector`/`isValidPublicKey` 等直接可见, 不需要 `-Xfriend-paths`)。

**替身清单 (全部在产物目录, 不进仓库)**:

- `ExecResult`: `JschSshClient.kt:36-41` 的 **逐字提取** (同包同形态)。`JschSshClient.kt` 本体拖入 JSch/Hilt/Room DAO/SshKeyManager/KnownHostsManager 整个依赖面, 而本套件只需要这个值载体。
- `VpnController`: 只保留 `appLog`/`appLogThrottled` 两个转发壳, 语义与 `VpnController.kt:305-324` 的 companion **逐字一致** (转发到真实 `AppLogHub`)。真实 `VpnController` 是 557 行编排器, 本套件只触达这两个日志入口。
- `android.util.Log`: **仅运行期** no-op 替身 (放在 classpath 最前), 因为 `android.jar` 的 `Log.e/w` 在 JVM 上抛 `RuntimeException("Stub!")` 而失败路径用例真的会走到它们; 编译期仍用 `android.jar` 的真实签名。`android.content.Context` 直接用 `android.jar` 的真实类并由 Mockito mock (测试只把它当构造参数, `assets` 从不被访问)。

## Suite

| 测试类 | 用例数 | 覆盖的生产面 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.config.ServerProvisionerTest` | **19** | `ServerProvisioner` 编排: root 全成功 / dropbear marker 验证 / sudo 免密与**密码 stdin 探测** / 无 root-sudo → `LocalOnly`; 失败归因: 脚本上传失败 ≠ 篡改、公钥上传失败先于执行、远端哈希不符 → `TamperDetected`、verify 失败; 非法公钥拒于上传前; 密码永不出现在命令参数; T-01 同一 run 内 setup/pubkey 临时路径唯一且 sha256sum 与 sh 一致、路径无 `$$`/`$RANDOM`/mktemp; 主机密钥折叠 (`HostKeyCollector`): 一致透传、冲突不钉且 WARNING 可审计、缺失不钉且有 WARNING、同指纹不同类型算冲突、conflict 后永不复原 | JUnit、Mockito/mockito-kotlin、coroutines、真实 `AppLogHub`/`AppMetrics`/`ServerProvisioningUtils`, 真实 asset 脚本 |

用例数按 `@Test` 注解清点 = **19**, 与 JUnit 实际执行数一致; 文件里没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。

**运行目录 = 仓库根**: 测试用相对路径 `app/src/main/assets/ssh_setup_script.sh` 读取脚本 (与 `SETUP_SCRIPT_SHA256` 校验一致), 这是完整成功路径用例能通过的前提。

## Results

单次编译 (9 个真实生产源 + 2 个替身 + 1 个测试源): **退出码 0, 0 error, 0 warning** (`compile.log` 为空, 0 行)。

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ServerProvisionerTest` | OK (同上) | 19 | 0 | 0 | 0 | PASS — `OK (19 tests)`, 0.617s, 退出码 0 |
| **合计** | OK | **19** | **0** | **0** | **0** | **PASS** |

第二轮独立 JVM 重跑结果一致 (`OK (19 tests)`, 0.548s, 退出码 0)。

**变异自检** (只在产物目录的副本上做, 不碰仓库):

| 变异 | 结果 |
|---|---|
| 副本 `ServerProvisioner.kt:402`: `HostKeyCollector.observe` 的冲突判据删掉 `current.keyType != next.keyType` (只比指纹) | `Tests run: 19, Failures: 1` — 首个 (唯一) 失败: `collector treats a different key type as conflict even with the same fingerprint`, `AssertionError: expected null, but was:<HostKeyPresentation(host=example.com, port=22, keyType=ssh-ed25519, fingerprintSha256=SHA256:same)>` (`ServerProvisionerTest.kt:539`, `assertNull`) |

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **不是全量主源编译**: 只编译了上表 9 个真实生产源; 没有 Hilt/KSP/Room 代码生成、没有资源编译, 也没有编译 `JschSshClient.kt` 本体。
- **`ExecResult` 是逐字提取而非从原文件编译**, `VpnController` 只有日志转发壳, 运行期 `android.util.Log` 是 no-op 替身: 本套件不覆盖 `JschSshClient` 的 SSH 执行与 `VpnController` 的编排, 只覆盖 `ServerProvisioner` + `HostKeyCollector` + 真实的 `AppLogHub`/`AppMetrics`/`ServerProvisioningUtils`。
- **`android.content.Context` 是 Mockito mock** (基于 `android.jar`), 没有真实 assets/资源; 脚本内容由测试从真实 asset 文件读出并注入 `scriptLoader`。
- **工作树是脏的**: HEAD `391efd8` + 其它流的未提交改动; 本报告只对开头列出的哈希负责, 源码再变化需要重跑。
- **无覆盖率、无 ktlint/detekt/lint、无 `testDebugUnitTest`**: 只有 `JUnitCore` 控制台汇总; 变异自检仅上表一处, 是可靠性佐证而不是完整变异测试。
- 用例跑在真实 `Dispatchers.IO` 线程上 (无虚拟时间), 两次运行均 19/19, 但这不构成对极端调度抖动的证明。

## 结论

- `ServerProvisionerTest`: **PASS** (19/19, 两轮一致, 定点变异被对应用例捕获)。

**未发现真实 bug** (在上述 JVM 范围内)。
