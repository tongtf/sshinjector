# 纯 JVM 套件验证 · 流 L135 (`AppUidProbeTest` / `HostKeyTrustDecisionTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l135-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`, 工作树里有其它并发流的未提交改动 (其中的 `HostKeyTrustDecision.kt` 与其测试文件当前是未跟踪的新文件), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../domain/vpn/AppUidProbeTest.kt` | `4ac542956de88375` |
| `app/src/test/.../domain/vpn/HostKeyTrustDecisionTest.kt` | `43c760b37c261c6a` |
| `app/src/main/.../domain/vpn/AppUidProbe.kt` | `40dc22576daf63b1` |
| `app/src/main/.../domain/vpn/HostKeyTrustDecision.kt` | `c1e1069e367eef7f` |
| `app/src/main/.../domain/obs/LogLevel.kt` | `ff86c1f65030f949` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 和本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy`(+agent) / `org.objenesis:objenesis` | 5.12.0 / 1.14.15 / 3.3 |
| 注解 (生产源需要) | `javax.inject:javax.inject` | 1 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<out>` (`AppUidProbe.ownerUidMethodVisible()` 是 `internal`, 等价于 Gradle 同模块测试的可见性)。

**手写 stub (全部放在仓库外, 仅 2 个, 都不替代被测生产逻辑)**:

- `cn.srv0.sshinjector.domain.usecase.VpnController` 的日志入口替身: 只保留 `AppUidProbe.probe()` 实际调用的 companion `appLog(message, level)` / `appLogThrottled(...)` 两个 no-op (签名照抄 `domain/usecase/VpnController.kt:305/317`)。真实 `VpnController` 会拉进 Hilt/Room/Android 整套装配, 而本套件对日志内容零断言。
- `dagger.hilt.android.qualifiers.ApplicationContext` 限定符注解替身 (`@Qualifier` + `RUNTIME` 保留): 真品在 `hilt-android` AAR 里 (无 Gradle 时只剩 transforms 缓存中的 classes.jar), 它没有任何运行时语义。

除此之外没有 stub 任何 Android/Hilt 类; 没有 `android.util.Log` 替身 —— 两个被测生产文件都不调用它 (`AppUidProbe` 走 `VpnController.appLog`, 但该日志路径由上面的替身接住)。

步骤 (两段构建 + 多次运行):

1. **生产源编译** → `out/` (**13 个 class**, 退出码 0, 0 warning): `LogLevel.kt`、`HostKeyTrustDecision.kt`、`AppUidProbe.kt` + 2 个 stub。
2. **测试源编译** → `test-out/` (**2 个 class**, 退出码 0, 0 warning): 两个测试类。
3. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <out:test-out:依赖> org.junit.runner.JUnitCore <测试类>`。

命令 (essence; 完整脚本 `run.sh` 在产物目录):

```bash
java -Xmx4g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <android.jar:kotlin-stdlib:javax.inject> -d out <5 files>
java -Xmx4g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <android.jar:kotlin-stdlib:javax.inject:out:junit:mockito:byte-buddy(+agent):objenesis:hamcrest> \
  -d test-out <2 test files>
java -ea -XX:+EnableDynamicAgentLoading -cp <out:test-out:android.jar:stdlib:javax.inject:junit:hamcrest:mockito:byte-buddy(+agent):objenesis> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.AppUidProbeTest cn.srv0.sshinjector.domain.vpn.HostKeyTrustDecisionTest
```

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.AppUidProbeTest` | **4** | `AppUidProbe.kt`: `ownerUidMethodVisible()` (`getConnectionOwnerUid` 必须在公开 SDK stub 里)、`probe(vpnActive=false)` 早退为 `VPN_NOT_ACTIVE`、无系统服务时降级为 `ERROR` 且 `uidLabelResolvable=false`、`Result.dataPlane` 原样复制; `OwnerUid` | JUnit4 + `org.mockito.Mockito.mock(Context)` + `android.jar` (API 37, 只为 `Context`/`ConnectivityManager` 类型解析) + Hilt 注解 stub |
| `cn.srv0.sshinjector.domain.vpn.HostKeyTrustDecisionTest` | **21** | `HostKeyTrustDecision.kt`: `decideHostKeyTrust` 判定表逐行 (DB 钉 / 畸形行 fail closed / known_hosts 记录 / 无记录 × 确认状态 × UI 可用性 / 确认不能覆盖记录 / 空空白指纹规范化 / trim 后大小写敏感比较)、`HostKeyTrust`、`HostKeyConfirmation`、`HostKeyPresentation` | 仅 Kotlin 标准库 + JUnit4 |

用例数按 `@Test` 注解清点 (4 + 21 = 25), 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `AppUidProbeTest` | OK (exit 0, 0 warning) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, 0.462s |
| `HostKeyTrustDecisionTest` | OK (exit 0, 0 warning) | 21 | 0 | 0 | 0 | PASS — `OK (21 tests)`, 0.016s |
| **合并一次运行** (`JUnitCore` 同时装载两类) | OK | **25** | 0 | 0 | 0 | `OK (25 tests)` |

- 合并运行另复跑 **2 次**, 均 `OK (25 tests)` (共 3 次, 0.576s / 0.629s / 0.947s, 无抖动)。
- 每次运行 JVM 都打印一条无害提示 `Sharing is only supported for boot loader classes because bootstrap classpath has been appended` (Mockito inline mock maker 在 JDK 17 上自附加 agent), 无失败。

**变异自检** (只在产物目录的 `mut-src` 副本上做, 不碰仓库; 只重编译被变异的那个文件, 其余源码重新编到 `mut-out/`):

| 变异 | 结果 |
|---|---|
| `HostKeyTrustDecision.kt` 把 `!uiAvailable -> REJECTED` 挪到 `hasRecord -> TRUSTED` 之前 | `Tests run: 25, Failures: 1` — 唯一红的是 `matching record is trusted for every confirmation state even without ui` (`HostKeyTrustDecisionTest.kt:158`, `confirmation=APPROVED ui=false expected:<TRUSTED> but was:<REJECTED>`); `AppUidProbeTest` 仍全绿 |

变异被精确捕获, 说明 `HostKeyTrustDecisionTest` 对"无 UI 不能推翻已有记录"这条不变量确有判定力, 且失败能归到单个套件, 不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; `AppUidProbeTest` 里 `Context` 是 Mockito mock, `getSystemService`/`packageManager` 都返回 null, 所以 `probe(vpnActive=true)` 在碰平台之前就落到 `ERROR` 分支, `android.os.Process.myUid()` 在这些路径上从未被调用。**`getConnectionOwnerUid` 的设备侧真实行为 (返回真实 uid / -1 / SecurityException) 没有被复现** —— 本套件按设计只钉"公开 API 前提 + 降级不崩 + 数据面计数原样复制"这一半, 另一半由真机探针 (`AppUidProbe`, 统计页顶栏 `i`) 回答。
- **`VpnController` 是日志替身**: 两个套件都不断言日志内容, 但真实 `AppLogHub` 落盘路径没有被执行。`ApplicationContext` 注解也是替身 (无运行时语义)。
- **不是全量模块编译**: 只编译了这两个套件的闭包 (5 个文件: 3 个真实生产源 + 2 个 stub); `ui/**`、Hilt 装配、真正的 `VpnController` 都未编译。
- **工作树是脏的**: HEAD `391efd8`; `HostKeyTrustDecision.kt` 与其测试文件是并发流新增的未跟踪文件, `AppUidProbe.kt`/`AppUidProbeTest.kt`/`LogLevel.kt` 是已跟踪未改动文件。结论只描述编译那一刻的树 (哈希见上); 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表一处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总; 也不代表全仓其余用例。

## 结论

- `AppUidProbeTest`: **PASS (4/4)**。
- `HostKeyTrustDecisionTest`: **PASS (21/21)**。
- 合并运行: **PASS (25/25)**, 3 次全绿; 关键变异被捕获且归因到正确套件。
- 本轮**未发现真实 bug**: 当前源码下, 探针的 "公开 SDK 可见 / 未连接不误判 / 无服务降级不崩 / 数据面计数透传" 与判定核心的 "已有记录永不进确认 / 确认不能覆盖记录 / 无 UI 优先于确认 / 畸形行先于 DB / 空空白指纹规范化 / trim 后大小写敏感" 全部符合套件断言, 无断言失败、无异常、无跳过。
