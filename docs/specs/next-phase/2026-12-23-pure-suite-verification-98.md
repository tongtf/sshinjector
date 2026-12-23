# 纯 JVM 套件验证 · 流 L90 (`SessionCleanupRegistryTest` / `HostKeyCaptureTest` / `JschTunnelChannelTest` / `RoundTripProbeTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle/gradlew, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l90-verify`。
> 被编译的是**工作区当前状态** (HEAD `391efd8` + 并发流的未提交改动; `SshSessionPool.kt` / `RemoteCommandRunner.kt` /
> `JschKnownHosts.kt` 等为 `M`, `HostKeyCaptureTest.kt` 等为新增未跟踪文件), 不是某个 commit 的副本。
> 源码快照 SHA-256 前 12 位 (验证开始与落笔前两次一致):

| 文件 | SHA-256 前 12 位 |
|---|---|
| `test/.../ssh/SessionCleanupRegistryTest.kt` | `0ea0318fe8a2` |
| `test/.../ssh/HostKeyCaptureTest.kt` | `8b53cc9eaac1` |
| `test/.../ssh/JschTunnelChannelTest.kt` | `ae965db9a31c` |
| `test/.../ssh/RoundTripProbeTest.kt` | `27f5ca73e7bc` |
| `main/.../ssh/SshSessionPool.kt` | `dffb8505c72d` |
| `main/.../ssh/RemoteCommandRunner.kt` | `634a2c17f64f` |
| `main/.../ssh/JschKnownHosts.kt` | `6125d81011ed` |
| `main/.../ssh/JschTunnelChannel.kt` | `c19050eeaa1e` |
| `main/.../ssh/RoundTripProbe.kt` | `a954d1854d35` |
| `main/.../domain/vpn/HostKeyTrustDecision.kt` | `c1e1069e367e` |
| `main/.../domain/vpn/TunnelChannel.kt` | `3d14d37d299c` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (入口 `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| SSH 库 | `com.github.mwiede:jsch` | 2.28.7 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` → `org.mockito:mockito-core` / `net.bytebuddy:{byte-buddy,byte-buddy-agent}` / `org.objenesis:objenesis` (inline mock maker) | 5.4.0 → 5.12.0 / 1.14.15 / 3.3 |
| Mock 反射支持 | `org.jetbrains.kotlin:kotlin-reflect` (缓存中最高版本, 无 2.4.20) | 2.3.20 |
| DI 注解 | `javax.inject:javax.inject` / `com.google.dagger:{dagger,hilt-core,hilt-android}` (AAR 的 `classes.jar`) | 1 / 2.60.1 |
| Room 注解 | `androidx.room:room-common-jvm` | 2.8.4 |
| AndroidX | `androidx.annotation:annotation-jvm` | 1.9.1 |
| DNS | `dnsjava:dnsjava` | 3.6.5 |
| Android API stub | `platforms/android-37.0/android.jar` (本地 SDK) | API 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2`、`org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`;
测试编译额外加 `-Xfriend-paths=<classes-main>`, 同源等价于 Gradle 同模块测试对 `internal` 声明的可见性
(本套件要用到 `internal class SessionCleanupRegistry`、`internal fun hostKeyPresentationOf`、`internal object RoundTripProbe`)。

**Stub 清单** (全部在 `stubs-src/`, 都是"生成代码 / Android 框架"的替身, 不替代任何被测生产逻辑):

- `android/util/Log.java` (javac 编进 `stubs/`) — `android.jar` 里的真实方法体全是 `throw new RuntimeException("Stub!")`;
  替身把 `v/d/i/w/e/wtf/isLoggable/getStackTraceString` 实现为静默返回。编译与运行都解析到它 (排在 `android.jar` 之前)。
  生产闭包里只用到了 `Log.d/i/w/e`。本套件不断言日志内容。
- `cn.srv0.sshinjector.R` (Kotlin) — aapt 生成的资源类 (不是源码), 只含被编译源码实际引用的 13 个 `R.string` id
  (`health_step_*` 8 个 / `connect_stage_*` 5 个)。
- `cn.srv0.sshinjector.domain.usecase.VpnController` (Kotlin) — 只给日志汇: `appLog` / `appLogThrottled` /
  `isNetworkSwitchWindow`, 参数名与真实类逐字一致 (调用点用了具名实参)。真实 `VpnController` 是 Hilt 管理的 VPN 运行时门面,
  与被测语义无关。

其它 Android/Hilt 类型**没有**再做运行期替身: `Context`、`ApplicationContext` 只作为类型签名由 `android.jar`/`hilt-android` 提供,
4 个被测套件运行时都不触碰它们。

命令 (逐字; `env.sh` 从缓存拼出全部 classpath; 在仓库根目录执行以让相对路径生效):

```bash
WORK=/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l90-verify
# 0) java stub
javac -source 17 -target 17 -d "$WORK/stubs" stubs-src/android/util/Log.java
# 1) 生产源编译 → classes-main (39 个真实 .kt + R/VpnController 两个 Kotlin stub)
java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath "$MAIN_CP" -d "$WORK/classes-main" @"$WORK/sources-main.txt" \
  "$WORK/stubs-src/cn/srv0/sshinjector/R.kt" \
  "$WORK/stubs-src/cn/srv0/sshinjector/domain/usecase/VpnController.kt"
# 2) 测试源编译 → classes-test (4 个文件)
java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -Xfriend-paths="$WORK/classes-main" -classpath "$WORK/classes-main:$TEST_CP" \
  -d "$WORK/classes-test" @"$WORK/test-sources.txt"
# 3) 运行 (-ea 对齐 Gradle Test 默认开断言; JDK 17 上 Mockito inline mock maker 需要允许动态挂 agent)
java -ea -XX:+EnableDynamicAgentLoading -cp "$RUNTIME_CP" org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.data.remote.ssh.<Suite>
```

## Suites

生产闭包 = `data/remote/ssh/` **整个包 29 个文件** (被测的 5 个文件都在其中: `SshSessionPool.kt`、`RemoteCommandRunner.kt`、
`JschKnownHosts.kt`、`JschTunnelChannel.kt`、`RoundTripProbe.kt`) + 支撑闭包 10 个:
`domain/obs/LogLevel.kt`、`domain/model/{DomainModels,ResourceProfile}.kt`、`domain/vpn/{ResourceLimits,TunnelChannel,RemoteDomainResolver,HostKeyTrustDecision,SshIoDispatcher}.kt`、
`data/local/dao/Daos.kt`、`data/local/entity/Entities.kt`。

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.SessionCleanupRegistryTest` | 3 | `SshSessionPool.kt` 的 `SessionCleanupRegistry` (`track`/`commit`/`releaseUncommitted`) | JUnit4 + JDK (`CopyOnWriteArrayList`) |
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyCaptureTest` | 3 | `RemoteCommandRunner.kt` 的 `hostKeyPresentationOf` + `JschKnownHosts.kt` 的 `computeFingerprint` (经 `keyBlobOf`/`fingerprintOfBlob`) + `domain/vpn/HostKeyTrustDecision.kt` 的 `HostKeyPresentation` | jsch `HostKey` (真实对象) + JUnit4 + JDK (`MessageDigest`/`Base64`) |
| `cn.srv0.sshinjector.data.remote.ssh.JschTunnelChannelTest` | 8 | `JschTunnelChannel.kt` (`connect`/`transportAlive`/`disconnect`/流缓存) + `domain/vpn/TunnelChannel.kt` | jsch `ChannelDirectTCPIP`/`Session` (Mockito mock)、mockito-kotlin、JUnit4 |
| `cn.srv0.sshinjector.data.remote.ssh.RoundTripProbeTest` | 6 | `RoundTripProbe.kt` 的 `isBlackHole` (阈值边界 + timeout 文案) | 纯 Kotlin/JUnit4 |

用例清单 (按源码 `@Test` 注解, 无 `@Ignore`/`Assume.`):

- `SessionCleanupRegistryTest` (3): `committed sessions are never released` · `only uncommitted sessions are released` ·
  `releaseUncommitted releases every pending session exactly once`
- `HostKeyCaptureTest` (3): `ed25519 host key maps to openssh standard fingerprint` · `rsa host key keeps ssh-rsa type` ·
  `missing host key maps to null`
- `JschTunnelChannelTest` (8): `connect returns immediately when channel is already connected` · `connect delegates and reports the post connect state` ·
  `connect failure is folded into false` · `transport alive follows the ssh session not the channel state` ·
  `transport alive defaults to true when the session is gone` · `disconnect always runs the close hook exactly once` ·
  `disconnect swallows channel errors but still closes locally` · `cached streams are returned as is`
- `RoundTripProbeTest` (6): `elapsed exactly at the threshold is a black hole` · `just below the threshold without a timeout message is not a black hole` ·
  `fast channel-open failure is exec unavailable not a black hole` · `timeout message is a black hole even when fast` ·
  `slow failure with a non-timeout message is still a black hole` · `custom threshold is honored`

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 (39 个真实 `.kt` + 2 个 Kotlin stub = 41 个文件) | **OK** — 183 个 class, 退出码 0, 0 error, 0 warning (日志为空) |
| 测试源编译 (4 个文件) | **OK** — 5 个 class, 退出码 0, 0 error, 0 warning (日志为空) |

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `SessionCleanupRegistryTest` | OK | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, 0.015s |
| `HostKeyCaptureTest` | OK | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, 0.032s |
| `JschTunnelChannelTest` | OK | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)`, 1.094s |
| `RoundTripProbeTest` | OK | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)`, 0.023s |

合计 **20 个用例, 20 通过**。每个套件的用例数按源码 `@Test` 注解清点与 JUnit 实际执行数一致; 没有跳过。
4 个套件各跑了 4 轮 (首轮 + 3 轮复跑), 每轮结果完全相同, 未观察到抖动。

## Failures

无。4 个套件 × 4 轮全部 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

唯一的非断言输出是 JVM 的无害提示: `OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes
because bootstrap classpath has been appended` (Mockito inline mock maker 在运行期挂 byte-buddy agent 导致 CDS 失效),
只出现在 `JschTunnelChannelTest` (唯一用 Mockito 的套件), 不影响结果。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行时只有
  `android.util.Log` 被替身。本次 4 个套件都不触碰其它 Android API。
- **不是全量主源编译**: 编译的只是本套件需要的 49 个生产文件闭包 (整个 ssh 包 + 10 个支撑文件), UI 层与 Hilt/Room 装配不在其中;
  没有 Hilt/KSP/Room 代码生成, 注解只对着 `hilt-core`/`hilt-android`/`room-common-jvm` 等 jar 编译。
- **没有走 Gradle/AGP 的真实构建管线**: 编译参数与 `jvmTarget` 已对齐, `internal` 可见性由 `-Xfriend-paths` 近似;
  `R`/`VpnController`/`Log` 是手写 stub。若 CI 的 classpath 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- **`kotlin-reflect` 版本是近似**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20; 本次只在运行期供 mockito-kotlin 使用, 未出现不兼容。
- **只跑了这 4 个套件**: 同包其它用例 (如 `KnownHostsV2CodecTest`、`RemoteCommandRunnerTest`) 不在本流范围内;
  也无 XML 报告、覆盖率 (JaCoCo)、变异测试, 不覆盖 ktlint/detekt/lint 门禁。
- **没有做变异验证**: 用例对当前实现全绿只说明"不失败", 不构成"删掉该逻辑必红"的证明 (那由仓库的 `scripts/mutation_smoke.py` 负责)。
- 验证期间仓库被其它流并发修改; 本报告只对开头哈希列出的快照负责 (落笔前复核哈希未变)。

## 结论

- `SessionCleanupRegistryTest`: **PASS** (3/3)
- `HostKeyCaptureTest`: **PASS** (3/3)
- `JschTunnelChannelTest`: **PASS** (8/8)
- `RoundTripProbeTest`: **PASS** (6/6)
- **未发现真实 bug**: 4 个套件对当前真实生产源全部通过, 无断言失败、无异常、无跳过。
