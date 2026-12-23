# 纯 JVM 套件验证 · 流 S33 (`LastServerBootstrapTest` / `SshVpnServiceLockTest`)

> 2026-12-23 OCR-review 修复波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-s33-verify`。
> 被编译的是**工作区当前状态**, 不是 `HEAD` 的副本: HEAD `24d0287`, 工作树里有其它并发流的未提交改动 (两个测试文件与 `BootReceiver.kt`/`SshVpnService.kt` 都在其中)。

被测文件与直接相关源码 (SHA-256 前 16 位):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/test/.../vpn/LastServerBootstrapTest.kt` | `b78ae670fa473277` | 已修改 (未提交) |
| `app/src/test/.../vpn/SshVpnServiceLockTest.kt` | `2a5e02eb559414c3` | 已修改 (未提交) |
| `app/src/main/.../vpn/LastServerResolution.kt` (`LastServerResolution` / `resolveLastServerId`) | `6ae8c4ce8339afc4` | 干净 |
| `app/src/main/.../vpn/BootReceiver.kt` (`resolveLastServerById`, 第 124 行) | `f59d2ccd47fc1187` | 已修改 (未提交) |
| `app/src/main/.../vpn/SessionLock.kt` (`acquireLockBounded` / `shouldCleanupFailureSession`) | `d64fe5552dbc5409` | 干净 |
| `app/src/main/.../vpn/SshVpnService.kt` (`lockCancellingPrompts`, 第 588 行) | `f8295c194106e597` | 已修改 (未提交) |
| `app/src/main/.../data/remote/ssh/HostKeyTrustGate.kt` | `ad79764b7576f944` | 干净 |
| `app/src/main/.../ui/StatusDisplay.kt` (真实文件, 非替身) | `0591e7f9fb835e9d` | 干净 |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 和本地 Android SDK, 未联网、未启动 Gradle。依赖 classpath 复用同一工作区先前一条纯 JVM 验证流已核对过的构件清单 (394 个 module jar/AAR classes + `android.jar`, 逐条存在性已在当时的流程里核对)。

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试编译额外加 `-Xfriend-paths=out`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`LastServerResolution` / `resolveLastServerId` / `resolveLastServerById` / `acquireLockBounded` / `shouldCleanupFailureSession` / `lockCancellingPrompts` 都是 `internal`)。

**手写 stub (全部在仓库外, 只替代生成代码/Android 框架/纯 UI 装配, 不替代任何被测逻辑)**:

- `android.util.Log` (Java): `android.jar` 里方法体是 `throw new RuntimeException("Stub!")`; 替身保留真实常量, 日志方法静默返回, 对齐 AGP 单测的 `unitTests.isReturnDefaultValues = true`。
- `cn.srv0.sshinjector.R`: AGP 资源编译产物。按本次编译的全部生产源实际引用生成 **35 个字段** (34 个 `R.string.*` + `R.drawable.ic_vpn_key`)。没有任何套件读 `R` 字段, 它只为让同批生产源 (含 `StatusDisplay`/`VpnNotificationController`) 编译通过。
- `cn.srv0.sshinjector.BuildConfig`: `DEBUG` / `APPLICATION_ID` / `BUILD_TYPE` / `VERSION_NAME`。
- `cn.srv0.sshinjector.ui.MainActivity` (Java, `extends android.app.Activity`): 唯一的"UI 装配"替身。`SshVpnService` 引用 `VpnNotificationController`, 后者只为通知的 `PendingIntent` 取 `MainActivity::class.java`; 真实 `MainActivity` 是 Compose 宿主, 与本轮被测逻辑无关。该替身**在运行时从未被实例化**。

除此之外没有 stub 任何 Android/Hilt 类。`StatusDisplay.kt` 是真实生产文件 (纯 Kotlin, 无 Compose), 因此 `SshVpnService.kt` 能整文件编译 —— `lockCancellingPrompts` 是它的顶层函数, 无法脱离文件单独编译。

步骤:

1. **stub 编译** → `stub-classes/` (javac, 6 个 class: `Log`、`R`、`R$string`、`R$drawable`、`BuildConfig`、`MainActivity`)。
2. **生产源编译** → `out/`: 207 个 `.kt` (全部非 UI 生产源, 加上 `vpn/{SshVpnService,VpnNotificationController,VpnObservers,BootReceiver}.kt` 与 `ui/StatusDisplay.kt`), **1039 个 class**, 退出码 0。
3. **测试源编译** → `test-out/`: 只编译 `LastServerBootstrapTest.kt` 与 `SshVpnServiceLockTest.kt`, **20 个 class**, 退出码 0, 0 warning。
4. **运行**: `java -ea -cp <stub-classes:test-out:out:依赖> org.junit.runner.JUnitCore <测试类…>`, 每个套件单独跑 3 次, 另合并跑 1 次。

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.vpn.LastServerBootstrapTest` | **13** | `LastServerResolution.kt`: `resolveLastServerId` (null→NoOp 不写盘、0/负数→Clear、存在→Keep、悬空→Clear、只判存在性); `BootReceiver.kt`: `resolveLastServerById` (正数只单查一次 `getServerById`, 绝不读全表; null/非正数不查库) | 纯 Kotlin、`ServerStore` 手写假件 (`RecordingServerStore` 记录调用流水)、`runBlocking`、JUnit4 |
| `cn.srv0.sshinjector.vpn.SshVpnServiceLockTest` | **7** | `SessionLock.kt`: `acquireLockBounded` (空闲必得、超时不持有/不泄漏、成对 acquire/unlock 恰好归零、0 窗口不阻塞) 与 `shouldCleanupFailureSession` 的布尔判定; `SshVpnService.kt`: `lockCancellingPrompts` (等锁期间反复取消主机密钥确认); `HostKeyTrustGate` 的取消代际语义 | 真实 `kotlinx.coroutines.sync.Mutex`、`runBlocking`/`withTimeout`、守护线程 + 有界 `CountDownLatch`、`kotlinx-coroutines-test` 的 `runTest` 虚拟时间 (`runCurrent`/`currentTime`)、JUnit4 |

用例数按 `@Test` 注解清点 (13 + 7 = 20), 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。全部等待有界: 锁套件用守护线程 + `CountDownLatch.await(10s)`/`join(10s)` 与 `runBlocking` 超时, `runTest` 用虚拟时间。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `LastServerBootstrapTest` | OK (exit 0) | 13 | 0 | 0 | 0 | PASS — `OK (13 tests)` ×3 |
| `SshVpnServiceLockTest` | OK (exit 0) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)` ×3 |
| **合并一次运行** (`JUnitCore` 同时装载两类) | OK | **20** | 0 | 0 | 0 | `OK (20 tests)`, 0.486s |

- 每个套件单独运行 **3 次**, 6 次全部 `OK` (无抖动); 合并运行 1 次 `OK (20 tests)`。
- 生产源编译只有 2 条**既有**平台类型可空性 warning (`domain/vpn/PacketProcessor.kt:157/183`, `IpPacketParser.ParsedPacket?` vs `ParsedPacket`), 与这两个套件无关; 测试源编译 0 warning。
- 运行时无 Mockito 自附加 agent (本轮两个套件都不用 mock), 无其它 JVM 提示。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 变异文件单独编译后放在 classpath 最前):

| 变异 | 结果 |
|---|---|
| `LastServerResolution.kt` 的 `storedId <= 0L` 分支改为 `NoOp` (不清脏值) | `Tests run: 13, Failures: 3` — `zero id is cleared without connecting` / `negative id is cleared without connecting` / `boot never touches the store for a missing or dirty id` 红 |
| `BootReceiver.kt` 的 `resolveLastServerById` 改为 `getAllServers().map { it.id }.toSet()` (读全表) | `Tests run: 13, Failures: 2` — `boot keeps an existing id with a single lookup` / `boot validates a dangling id with a single lookup` 红 |
| `SessionLock.kt` 的 `shouldCleanupFailureSession` 去掉 `!isReconnecting` | `Tests run: 7, Failures: 1` — `failure observer skips when reconnect pending or reconnecting` 红 |
| `SessionLock.kt` 的 `acquireLockBounded` 超时分支改成先 `mutex.lock()` 再 `return false` (复刻旧的"拿到锁却没被告知"泄漏形态) | `Tests run: 7, Failures: 1` — `acquire returns false and does not hold the lock on timeout` 红 |
| `SshVpnService.kt` 的 `lockCancellingPrompts` 把 `delay` 提到 `cancelPrompts()` 之前 (取消晚一个窗口) | `Tests run: 7, Failures: 1` — `late confirm after disconnect request is cancelled in the lock wait and a later connect prompts again` 红 |

五条变异全部被对应套件抓住 (5/5), 每个套件至少一条: 这两个套件不是恒绿, 分别锁着"脏值必须清除/开机校验只许单查"与"超时不得泄漏锁/重连中不得拆会话/晚到确认必须在等锁期间被反复取消"。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.jar` 只是 API 37 的编译/类型解析 stub; 运行期唯一被替身的 Android 类是 `android.util.Log` (以及不参与断言的 `R`/`BuildConfig` 生成物与从未实例化的 `MainActivity` 替身), 若被测代码触碰其它 Android 框架方法会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量模块编译**: 只编译了 207 个生产 `.kt`; `ui/**` 除 `StatusDisplay.kt` 外未编译, `SshInjectorApplication.kt` 未编译; `app/src/test` 里其余用例未编译、未运行。
- **工作树是脏的**: HEAD `24d0287`, 并发流仍在改文件 (上表哈希即编译那一刻的内容)。结论只描述那一棵树; 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- 依赖 classpath 是从 Gradle 缓存按构件清单拼装的, 不是 Gradle 依赖图解析; 构件版本偏差这里不会发现。
- `android.util.Log` 是替身, 日志路径不产生真实输出; 两个套件都不依赖日志内容。
- 无 Robolectric、无 instrumentation、无 Hilt; `VpnNotificationController` 只为让 `SshVpnService.kt` 编译而进入源码集, 并未被任何用例执行。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表五处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- `SshVpnServiceLockTest` 涉及真实线程/并发, 在极慢的机器上理论上可能因超时抖动; 本次 3 次连跑全绿。

## 结论

- `LastServerBootstrapTest`: **PASS (13/13)**。
- `SshVpnServiceLockTest`: **PASS (7/7)**。
- 合并运行: **PASS (20/20)**; 每个套件单独 3 次全绿; 5 条关键变异全部被捕获。
- 本轮**未发现真实 bug**: 当前源码下, lastServerId 的"只按存在性判定 + 单次查询 + 脏值自愈"与锁的"返回 false 时一定未持有 + 重连期间不拆会话 + 晚到的主机密钥确认在等锁期间被反复取消"全部符合套件断言, 无断言失败、无异常、无跳过。
