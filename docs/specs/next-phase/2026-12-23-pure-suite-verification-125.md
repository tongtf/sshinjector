# 纯 JVM 套件验证 · 流 L128 (`Socks5RelayExitTest` / `MultiExitCallbackTest`)

> 2026-12-23 resource-leak 波次, **只读验证流**: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l128-verify`。
> 被验证的是**工作区当前状态**: HEAD `391efd8`, 工作区相对 HEAD 有未提交改动 (387 条 `git status` 条目), 两个测试文件与涉及的数据面生产源均在其中; 没有改动任何一个被编译的文件。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测/测试代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (主依赖) / `kotlinx-coroutines-test-jvm` (测试依赖) | 1.10.1 / 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` + `org.mockito:mockito-core` + `net.bytebuddy:byte-buddy(-agent)` + `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| 运行期反射 | `org.jetbrains.kotlin:kotlin-reflect` | 1.9.20 (mockito-kotlin 5.4.0 声明的传递依赖) |
| Android 平台 (仅编译) | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | API 37 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2` 与 `org.jetbrains:annotations 23.0.0`; 这些只进编译器进程, **不进**被测代码/测试的 classpath。

主源码的依赖 classpath 不是手抄的: 直接从上次 Gradle 构建留下的 `app/build/kspCaches/debug/classpath-entries.bin` 中提取 (91 条 jar/aar 条目, 含 `R.jar`), 即那次构建真实使用的编译期 classpath。测试依赖按 `app/build.gradle.kts` 的 `testImplementation` 声明在缓存中逐个定位。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect -module-name app`; 跨"本次新编译 ↔ 上次构建产物"的 `internal` 可见性用 `-Xfriend-paths` 复刻 Gradle 的同模块语义。

**Stub (只有 1 个)**: `android.util.Log` (最小 Java stub, 全部方法 no-op)。原因: 没有 Gradle 就拿不到 AGP 的 mockable android jar, 而真 `android.jar` 的方法在 JVM 上会抛 `RuntimeException("Stub!")`, 被测数据面大量调用 `Log.*`。不需要 `R` stub (`R.jar` 来自上次构建, 两个套件都不触碰资源)。

## Compilation approach

不重启全模块编译: 主源码依赖 Hilt/KSP/Compose/Room 的**生成源码**, 没有 Gradle 无法重新生成。做法是以上次 Gradle 构建的编译产物为底座, 只把"自那以后改过的文件"从当前工作区源码重新编译:

- 上次构建产物 (`app/build/intermediates/built_in_kotlinc/`): main classes 与 test classes 均写于 2026-12-23 16:43, 是一次全量编译 (1653 / 1576 个 class)。
- 按 mtime 比对, 主源码中只有 **7 个文件**在该构建之后被修改 (其余改动/新增文件都早于构建): `domain/vpn/{DomainStatsStore,Socks5ProxyServer,SshIoDispatcher,TcpDownlink,TcpHandshake,TcpStateMachine,TunWriter}.kt`。这 7 个文件一起重新编译 → `fresh-main` (37 个 class, exit 0, **0 error / 0 warning**)。
- 每个套件再连同其测试辅助源单独编译 (均来自当前工作区):
  - `Socks5RelayExitTest.kt` + `testing/{FakeTunnelChannel,Wait}.kt` → `fresh-test-Socks5RelayExitTest` (11 个 class, exit 0, 0 error / 0 warning)
  - `MultiExitCallbackTest.kt` + `testing/{TcpStateMachineFixture,FakeTunSink,Wait}.kt` + `domain/vpn/FakeTunnelFixtures.kt` → `fresh-test-MultiExitCallbackTest` (14 个 class, exit 0, 0 error / 0 warning)
- 运行期 classpath 顺序: `stubs` → `fresh-test` → `fresh-main` → 上次构建的 test classes → 上次构建的 main classes → 测试依赖 → 主依赖。用 `-Xlog:class+load` 复核过实际装载来源: `Socks5ProxyServer` / `TcpStateMachine` / `SshIoDispatcher` / `DomainStatsStore` 均来自 `fresh-main` (即当前工作区源码), 未被同名旧 class 顶替。

命令 (essence):

```bash
# 1) 7 个当前工作区主源
java -cp <compiler-embeddable:stdlib:script-runtime:coroutines-1.10.2:annotations-23> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <main-deps>:<app/build/.../compileDebugKotlin/classes> -d fresh-main \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect -module-name app \
  -Xfriend-paths=<app/build/.../compileDebugKotlin/classes> <7 production files>
# 2) 单个套件 + 辅助源 (两个套件各一次)
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <main-deps>:<test-deps>:fresh-main:<stale main>:<stale test> \
  -d fresh-test-<Suite> -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect -module-name app \
  -Xfriend-paths=fresh-main,<stale main>,<stale test> <helpers> <Suite>.kt
# 3) 运行
java -cp <kotlin-reflect>:stubs:fresh-test-<Suite>:fresh-main:<stale test>:<stale main>:<test-deps>:<main-deps> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.<Suite>
```

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.Socks5RelayExitTest` (1 用例) | `Socks5ProxyServer` + `Socks5Relay` (回程中继的"两次迭代之间会话掉线"退出分支) + `Socks5Connection` / `Socks5Handshake` | mock `SshChannelFactory`, 真 `FakeTunnelChannel` (`transportAlive = false`)、真 `DnsInterceptor`、真 `SshIoDispatcher`、真 loopback SOCKS5 服务端; coroutines `runBlocking` + JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.MultiExitCallbackTest` (1 用例) | `TcpStateMachine` (+ `TcpHandshake` / `TcpConnection` 的回调注册与摘除) | `TcpStateMachineFixture` (mock `TunnelManager`、`FakeTunSink`、真 `DomainStatsStore`/`SshIoDispatcher`)、`FakeSocksServer` / `FakeSocksPlugin`; Mockito + JUnit4 |

两个用例都是并发/时序相关的确定性用例: 所有等待都是有界 (`awaitCount` / `awaitUntil` / `CountDownLatch.await(500ms)`), 没有 sleep 赌时序。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `Socks5RelayExitTest` | OK (exit 0, 0 warning, 11 class) | 1 | 0 | 0 | 0 | PASS — `OK (1 test)`, 1.316s |
| `MultiExitCallbackTest` | OK (exit 0, 0 warning, 14 class) | 1 | 0 | 0 | 0 | PASS — `OK (1 test)`, 0.573s |
| **合并一次运行** (`JUnitCore` 同时装载两类) | OK | **2** | 0 | 0 | 0 | `OK (2 tests)`, exit 0 |

- 用例数按 `@Test` 注解清点 (各 1 个) 与 JUnit 实际执行数逐一相符; 无 `@Ignore`、无 `Assume.`、无动态过滤。
- 合并运行共执行 **3 次**: 均 `OK (2 tests)`, 用时 1.407s / 1.179s / 1.244s (含真实 socket 与 500ms 反向等待窗口, 故不是纯逻辑套件那样的毫秒级)。
- 每个套件另用各自的编译产物单独运行一次, 计数见上表。

## Failures

无。2 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

装配期出现过一次**非套件**失败, 是工具链问题而非代码问题: 第一次运行 `Socks5RelayExitTest` 时, 运行期 classpath 缺 `kotlin-reflect`, `mock<SshChannelFactory>()` 内联展开里的 `KClass.isValue` 抛 `KotlinReflectionNotSupportedError` (堆栈落在 `setUp`), 随后 `tearDown` 因 `lateinit server` 未初始化又报一条 `UninitializedPropertyAccessException`。补上 mockito-kotlin 5.4.0 自己声明的传递依赖 `kotlin-reflect 1.9.20` 后即 `OK (1 test)`。源码与测试文件未做任何改动。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。Android 框架方法由最小 `Log` stub 承担; 两个套件都不依赖真实 Android 行为。
- **不是全量模块编译**: 只有 7 个"上次构建之后被修改"的主源文件是从当前工作区重新编译的; 其余生产类来自上次 Gradle 构建的编译产物。其正确性前提是 mtime 判据 (这些文件自构建后未再改动) —— 若某文件内容变了却没更新 mtime, 本验证看不到。生成源码 (Hilt/KSP/R) 同样来自那次构建。
- 7 文件主源编译以旧产物为依赖 (`-Xfriend-paths`), `internal` 可见性与 Gradle 单模块编译一致, 但不是一次干净的独立编译。
- 依赖版本取自 Gradle 缓存而非 Gradle 的解析结果; `kotlin-reflect` 版本 (1.9.20) 取 mockito-kotlin 的声明值, 缓存中没有与 stdlib 2.4.20 对齐的版本。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 结论只描述编译那一刻的树: HEAD `391efd8` + 工作区未提交改动。

## 结论

- `Socks5RelayExitTest`: **PASS (1/1)**
- `MultiExitCallbackTest`: **PASS (1/1)**
- 合并运行: **PASS (2/2)**, 3 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下 ① 回程中继在"两次迭代之间会话掉线"时 (`while (isConnected && Relaying)` 条件直接为 false) 会补报一次 `TargetEof.SESSION_LOST`, 恰好一次 (remove-and-invoke 的原子性成立, 500ms 内无第二次回调), 不会挂到 300s 或伪造成 `REMOTE_CLEAN`/`LOCAL_ABORT`; ② 关闭一条连接只摘除**它自己那条出口**的回调, 另一条出口的回调保持注册, 直到第二条连接关闭才摘除 (不是旧实现的机器级单字段)。两个套件均无断言失败、无异常、无跳过。
