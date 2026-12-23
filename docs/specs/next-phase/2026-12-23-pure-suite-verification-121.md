# 纯 JVM 套件验证 · 流 L124 (Socks5TrafficTotalsTest · Socks5ClientReadTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-124`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 386 个未提交改动条目 (仓库被其它流并发修改), 本报告只对下表哈希负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` (解析图里另有 1.10.1 一份, 同一 API 面) | 1.10.2 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` (inline mock maker) + `org.mockito.kotlin:mockito-kotlin` (Byte Buddy 1.14.15, Byte Buddy Agent, Objenesis 3.3) | 5.12.0 / 5.4.0 |
| Android 平台 jar (编译) | `platforms/android-37.0/android.jar` (SDK, 来自 `local.properties` 的 sdk.dir) | compileSdk 37 |
| Android 平台 jar (运行) | AGP 的可 mock `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6…/transformed/android.jar`, 等价 `testOptions.unitTests.isReturnDefaultValues = true`) | AGP 9.3.1 产物 |

依赖 classpath 是上一次真实构建的 resolved debug-unit-test 依赖图重建出的 **388 条** jar/aar-classes 路径 (同一临时目录里兄弟验证流留下的快照, 本次逐条确认全部在本机存在, 无任何下载; AAR 已抽出 `classes.jar`, 编译时含 SDK `android.jar`)。编译器自身进程的 classpath 另含 `kotlin-script-runtime`、`kotlin-daemon-embeddable`、`trove4j`、`org.jetbrains:annotations`。

**手写 stub (三个, 都是 AGP 生成物或 Android 平台替身, 无任何 Hilt/Room 类替身)**:

| Stub | 为什么需要 | 保真度 |
|---|---|---|
| `android.util.Log` (Java) | `android.jar` 的 `Log` 在 JVM 上抛 `Stub!`; `Socks5ProxyServer` 顶层 `IS_DEBUG_SOCKS5` 与事件环/连接日志都会调它 | 返回默认值, 与 `isReturnDefaultValues = true` 同语义; `isLoggable` 恒 false |
| `cn.srv0.sshinjector.R` | AGP 生成的资源类; 非 UI 主源里 `TuningAdvisor.kt` / `domain/model/DomainModels.kt` 引用 `R.string.*` | 符号表来自兄弟流的缓存 `R.txt` ∪ 当前 `res/` 树, id 唯一; 资源内容不加载 |
| `cn.srv0.sshinjector.BuildConfig` | AGP 生成; `domain/obs/StrictModeReporter.kt` 引用 `BuildConfig.DEBUG` | 只保证 `DEBUG = true`, 其余字段占位 |

**步骤** (非 UI 全量主源编译 + 两条套件编译 + JUnit 运行):

1. **生产源编译** → `out/`: 工作树里全部 **202 个**非 UI `app/src/main/java/**/*.kt` (`ui/**` 与 5 个 UI 装配文件 `SshInjectorApplication`/`SshVpnService`/`VpnNotificationController`/`VpnObservers`/`BootReceiver` 除外, 与兄弟流相同过滤), `-no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -classpath <stub-classes + deps>`; **exit 0, 0 error, 2 warning** (均为 `PacketProcessor.kt:157/183` 已知的 `ParsedPacket?` 平台可空性提示), 产出 **979 个 class**。
2. **测试源编译** → `test-out/`: 2 个套件 + 2 个共享 helper (`testing/Wait.kt`、`testing/FakeTunnelChannel.kt`), `-Xfriend-paths=out` (等价 Gradle 同模块测试对 `internal` 的可见性); **exit 0, 0 error, 0 warning**, 15 个 class。
3. **运行**: `java -ea -cp <test-out:out:stub-classes:mockable android.jar:deps> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.<Suite>`。stub `Log` 位于 classpath 最前, 先于 mockable jar 生效; 每条套件连续跑 **3 次**。

## Suites

| 测试类 | 用例数 (`@Test` 清点 = JUnit 执行数) | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.Socks5TrafficTotalsTest` | 1 | `Socks5ProxyServer` (会话累计 `totalUpBytes`/`totalDownBytes`/`totalConnections`, `handleConnectionClosed` 的关闭时累加) + `Socks5Connection`/`Socks5Relay` 的真实中继 | JUnit, Mockito + mockito-kotlin, coroutines core, 真实 loopback socket, `testing/FakeTunnelChannel.kt` + `testing/Wait.kt`; 经主源闭包带到 `DnsInterceptor`/`SshIoDispatcher`/`VpnController` 日志 sink |
| `cn.srv0.sshinjector.domain.vpn.Socks5ClientReadTest` | 1 | `Socks5ProxyServer`/`Socks5Handshake`/`Socks5Connection` (逐字节分片下的握手/认证/CONNECT 读取) | JUnit, Mockito + mockito-kotlin, coroutines core, 真实 loopback socket, `testing/FakeTunnelChannel.kt` (`streamsAvailable = false`) |

两个测试文件里**没有** `@Ignore` / `Assume.`, 不存在被静默跳过的用例。用例内容:

- `Socks5TrafficTotalsTest`: 走真实 socket + `FakeTunnelChannel`, 上下行各灌一段 payload, 客户端断开后断言会话累计**恰好**等于 payload (`>=` 会放过重复计数/虚增), 且 `totalConnections == 1`。
- `Socks5ClientReadTest`: 握手/认证/CONNECT 三段请求都**逐字节**写入 (模拟 TCP 分段), 断言每段应答完整 (05 02 / 01 00 / 10 字节 CONNECT 成功), 锁死"单次 `read()` + 多次 `get()` 遇分片会 `BufferUnderflow` 静默断连"的回归。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `Socks5TrafficTotalsTest` | OK | 1 | 0 | 0 | 0 | PASS — `OK (1 test)`, 三次 0.772s / 3.386s / 2.493s |
| `Socks5ClientReadTest` | OK (与主源同一次编译) | 1 | 0 | 0 | 0 | PASS — `OK (1 test)`, 三次 1.448s / 2.93s / 2.497s |

每条套件连续运行 **3 次**, 6 次运行全部 `OK`, 退出码全为 0。合计 **2/2** 用例通过。耗时差异来自 JIT/类加载与 Mockito inline attach, 不是用例内 sleep (两条套件的跨线程观测都用 `Wait.kt`/`FakeTunnelChannel` 的有界等待)。

**源码快照 (SHA-256)**:

| 文件 | SHA-256 |
|---|---|
| `domain/vpn/Socks5TrafficTotalsTest.kt` (测试) | `c9c62dbf169550e87b4854ebe76d54383fd8d158aa9110c07bfb4eaf25de28e1` |
| `domain/vpn/Socks5ClientReadTest.kt` (测试) | `5f40b793266cbb1f707c25011ed42fd84439c91f6fad2f8f60bb0ae0246f1dc1` |
| `testing/FakeTunnelChannel.kt` (helper) | `f96ad2d34352f75325265bd03a701d70d3479b4e20e5013edef1d7535df016a7` |
| `testing/Wait.kt` (helper) | `1e813c05406ad9a54546960c563c78d4a2dd601f220b5b2e4d8e617c796b33a1` |
| `domain/vpn/Socks5ProxyServer.kt` | `f407d3f6e0e1dba4adf55b27bf58565511395afe8b3c9f8fa0c59ff136ec1d53` |
| `domain/vpn/Socks5Connection.kt` | `3ee5d0af933b8d7e142736547b26c73a56782a6e498480b9672f3fdef40b10c7` |
| `domain/vpn/Socks5Handshake.kt` | `6f768a9adb9e0924dcc6733a82ca4b640d9688c5c3324c1d712d092e717f4ca0` |
| `domain/vpn/Socks5Relay.kt` | `b7ea3301c1f51da49972a8b7e21b9a129540fe94c5cb29bd6a48963e2678d851` |
| `domain/vpn/Socks5TargetConnector.kt` | `b1762f6eccfe12a9700e6018645a4212109cfad14bd6850fac734007e60f4079` |
| `domain/vpn/SshIoDispatcher.kt` | `b015e130cf3746d34113de0cafbe25d006a77a021ef6a554e62c57ff8fe2c9bc` |
| `domain/vpn/DnsInterceptor.kt` | `ff9e91b1a18bfb7a9869790bf37980b82aa42ea32fed005d7292c5ac122dc34c` |
| `domain/vpn/TunnelChannel.kt` | `3d14d37d299c01285bf4bdc826e178b7761d1736953f3b21a0aeda4c8749b453` |
| `domain/vpn/ConnectionBudget.kt` | `4339b44c69114338285ded84b2711b8f5121061a47838762d0a93ac369499a22` |
| `domain/vpn/ResourceLimits.kt` | `cc55f566f38849bb9ebe9616f98f6a4ef30a5720fdded625eac7dcb7fca4a4c1` |
| `domain/usecase/VpnController.kt` (日志 sink) | `c2148a5d043010575bb38a05e1c7dc32b3bb7828bd34416d9845e977648652bb` |

## Failures

无。2 个用例全绿 (失败/错误/跳过均为 0), 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。运行用的 `android.jar` 是 AGP 的 mockable 版本 (方法体返回默认值), `android.util.Log` 另由 stub 覆盖; 没有 Robolectric、没有 instrumentation、没有真机。
- **没有 Gradle**: 依赖 classpath 是上一次构建的 resolved 图快照 (兄弟流重建, 本次逐条确认存在), 不是现场解析; 没有 KSP/Hilt/Room 代码生成 (`R` 与 `BuildConfig` 是仅有的生成物 stub); 没有 JUnit XML 报告与测试过滤; 也没有 ktlint/detekt/lint/覆盖率/变异门禁。
- **只跑了 2 条套件**: 约 950 个用例中的 2 个, 不代表全仓测试面。主源是 202 个非 UI 文件全量编译 (`ui/**` 未编译), 但只有这两条套件被运行。
- **Mockito 是 inline mock maker**: `SshChannelFactory` 是对真实接口的 mock, 只证明被测代码与它的交互契约, 不代表真实 JSch 通道行为; 真实 SSH 语义由 `FakeTunnelChannel` 的有界内存流近似。
- **时序**: 两条套件都依赖真实 loopback socket 与后台中继线程, 跨线程观测靠 `Wait.kt`/`FakeTunnelChannel` 的有界等待 (5s 上限, 不用 sleep); 连续 3 次全绿, 但不是长时间压测。
- **工作树是并发修改中的状态**: 验证期间仓库有 386 个未提交改动条目, 本报告只对上面的哈希负责; 之后的改动可能改变结论。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 只影响可见性检查, 不影响生成代码。

## 结论

- `Socks5TrafficTotalsTest`: **PASS** (1/1, 三次)。
- `Socks5ClientReadTest`: **PASS** (1/1, 三次)。
- 合计 **2/2 PASS**。**未发现真实 bug**: 无断言失败、无异常、无跳过。
