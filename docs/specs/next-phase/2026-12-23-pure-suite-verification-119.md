# 纯 JVM 套件验证 · 流 L122 (`Socks5AuthTest` / `Socks5HandshakeTest` / `Socks5ReplyRaceTest` / `Socks5TargetConnectorRejectTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-119`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 其它流的未提交改动, 本报告只对下列哈希负责。

被测的四个测试文件与共享 harness (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../domain/vpn/Socks5AuthTest.kt` | `077d6377d51b4b75` |
| `app/src/test/.../domain/vpn/Socks5HandshakeTest.kt` | `dc36a15ab357cddc` |
| `app/src/test/.../domain/vpn/Socks5ReplyRaceTest.kt` | `145572a91d8ae363` |
| `app/src/test/.../domain/vpn/Socks5TargetConnectorRejectTest.kt` | `7ccb6d26e35e7bf0` |
| `app/src/test/.../testing/FakeTunnelChannel.kt` | `f96ad2d34352f753` |
| `app/src/test/.../testing/Wait.kt` | `1e813c05406ad9a5` |

被测生产源 (同一快照, 前 16 位): `Socks5Connection.kt` `3ee5d0af933b8d7e` / `Socks5Handshake.kt` `6f768a9adb9e0924` / `Socks5ProxyServer.kt` `f407d3f6e0e1dba4` / `Socks5Relay.kt` `b7ea3301c1f51da4` / `Socks5TargetConnector.kt` `b1762f6eccfe12a9`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与 `app/build.gradle.kts:217` 声明的 1.10.1 一致) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` + `org.mockito.kotlin:mockito-kotlin` + `net.bytebuddy:byte-buddy{,-agent}` + `org.objenesis:objenesis` | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| DNS | `dnsjava:dnsjava` | 3.6.5 |
| 注解 | `javax.inject:javax.inject` / `androidx.annotation:annotation-jvm` | 1 / 1.9.1 |
| 仅运行期 | `org.jetbrains.kotlin:kotlin-reflect` (缓存里没有 2.4.20 版本; Mockito 5 的 inline mock maker 处理 Kotlin 元数据时需要) | 2.3.20 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stubs:libs> -d classes`。
主源、共享 harness 与测试源**同一次编译** (同一模块 → `internal` 直接可见, 不需要 `-Xfriend-paths`)。

## Suites

| 测试类 | 用例数 | 覆盖的生产面 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.Socks5AuthTest` | **7** | `Socks5ProxyServer` + `Socks5Connection` + `Socks5Handshake` (方法协商 / RFC 1929 认证 / 半包重组), 以及建连后的 `Socks5TargetConnector` + `Socks5Relay` 写路径; 真 loopback socket + `FakeTunnelChannel` | JUnit、协程、Mockito、`DnsInterceptor`、`SshIoDispatcher` |
| `cn.srv0.sshinjector.domain.vpn.Socks5HandshakeTest` | **36** | `Socks5Connection` + `Socks5Handshake`: 方法协商 / 认证 / CONNECT 解析 (domain/IPv4/IPv6) / 应答构造与写出路径 | JUnit、Mockito (假 `SocketChannel`/`SelectionKey`/`Selector`)、`SshIoDispatcher` |
| `cn.srv0.sshinjector.domain.vpn.Socks5ReplyRaceTest` | **1** | `Socks5ProxyServer` 事件环 + `Socks5Relay` 的 `sendReply` vs `handleWrite` 竞态 (P1-9); 真 loopback socket、10k 个下行块、整条用例 30s 硬 deadline | JUnit、协程、Mockito、`FakeTunnelChannel` |
| `cn.srv0.sshinjector.domain.vpn.Socks5TargetConnectorRejectTest` | **6** | `Socks5TargetConnector.connectToTarget` 的拒绝矩阵 (池饱和 0x05 且不建通道 / 假 IP 无映射 0x03 秒拒 / `connect` false 或抛异常时 0x05 且恰好 `disconnect` 一次 / 成功登记 `targetTunnel` 并回 0x00) | JUnit、Mockito、`FakeTunnelChannel`、`AppLogHub`、`AppMetrics`、`ServerConfig` |

用例数按 `@Test` 注解清点 (7 / 36 / 1 / 6 = **50**), 与 JUnit 实际执行数逐一相符; 四个文件里都没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。

### 编译的生产源 (全部来自工作树, 未做切片)

```
domain/obs/{LogLevel,LogLine,AppLogHub,AppMetrics}.kt
domain/model/{DomainModels,ResourceProfile}.kt
domain/vpn/{Socks5ProxyServer,Socks5Connection,Socks5Handshake,Socks5Relay,Socks5TargetConnector}.kt
domain/vpn/{SshIoDispatcher,DnsInterceptor,DnsFakeIp,DnsCache,DnsSystemResolver,DnsQueryPipeline,
             DnsResponseQueue,DnsDiagnostics,LruStringMap,TunnelChannel,BackpressureGate,
             ConnectionBudget,ResourceLimits,VpnNetwork,AdBlocker,GfwListMatcher,
             StageCounters,StageHealthEvaluator}.kt
domain/vpn/tunnel/{TunnelPlugin,TunnelConfig}.kt
```

### 替身 (仅四处, 均已记录)

1. **`android.util.Log` (`stubs/android/util/Log.java`)**: Android 框架类。静态 `v/d/i/w/e` (varargs, 兼容两参/三参调用) 全部 no-op, `isLoggable` 恒 false (于是 `IS_DEBUG_SOCKS5 = false`), 常量与真机一致。用例不断言 logcat 文案。
2. **`cn.srv0.sshinjector.R` (`stubs/cn/srv0/sshinjector/R.java`)**: AGP 生成的资源类, 不在仓库里。只含 `DomainModels.kt` 引用的 13 个 `R.string` id (`health_step_*` 8 个 + `connect_stage_*` 5 个), 数值任意且互不相同。
3. **`cn.srv0.sshinjector.domain.usecase.VpnController` (`stubs/VpnControllerStub.kt`)**: 只保留数据面用到的日志出口 `appLog` / `appLogThrottled` (签名与生产 companion 相同, 逐字委托给真实 `AppLogHub`), 以及 `isFakeIp` (委托真实 `VpnNetwork.isFakeIp`, 与生产 `VpnController.kt:342` 同义)。真实 `VpnController` 会拖进 Hilt/Room/UI 整图, 无法纯 JVM 编译。
4. **`cn.srv0.sshinjector.data.local.DomainListManager` (`stubs/DomainListManagerStub.kt`)**: `DnsInterceptor` 只把它当可空成员并调用 `matches(String)`; 替身返回 false、不含逻辑。真实类依赖 `android.content.Context` / `SettingsDataStore` / Hilt 限定符, 纯 JVM 无法编译。本波四个套件都不依赖域名匹配。

## Results

单次编译 (31 个真实生产源 + 2 个共享 harness + 4 个测试源 + 4 个替身, 另 `javac` 产出 2 个 Java 替身 class): **退出码 0, 0 error, 0 warning** (`compile.log` 为空)。

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `Socks5AuthTest` | OK (同上) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 1.637s / 1.719s (两轮), 退出码 0 |
| `Socks5HandshakeTest` | OK (同上) | 36 | 0 | 0 | 0 | PASS — `OK (36 tests)`, 2.244s / 1.569s, 退出码 0 |
| `Socks5ReplyRaceTest` | OK (同上) | 1 | 0 | 0 | 0 | PASS — `OK (1 test)`, 1.441s / 1.359s, 退出码 0 |
| `Socks5TargetConnectorRejectTest` | OK (同上) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)`, 1.434s / 1.188s, 退出码 0 |
| **合计** | OK | **50** | **0** | **0** | **0** | **PASS** |

两轮 (各自独立 JVM、独立 JUnitCore) 结果完全一致; 每个套件都在其自身的临时目录外运行, 无端口/目录依赖。

**变异自检** (只在产物目录的副本上做, 不碰仓库; 每个变异单独重编译):

| 变异 | 结果 |
|---|---|
| `Socks5TargetConnector.kt:71` `sendErrorReplyAndClose(0x03)` → `(0x05)` (假 IP 无映射分支) | `Socks5TargetConnectorRejectTest`: `Tests run: 6, Failures: 1` — 首个失败: `fake ip without a domain mapping is rejected fast with 0x03` |
| `Socks5Handshake.kt:84` `if (!ok)` → `if (false)` (忽略认证结果) | `Socks5HandshakeTest`: `Tests run: 36, Failures: 2` — 首个失败: `auth rejects wrong password`, 另 `auth rejects wrong username`; `Socks5AuthTest`: `Tests run: 7, Failures: 1` — `wrong password is rejected with auth status 0x01` |

`Socks5ReplyRaceTest` 没有做变异自检: 它验证的是概率性竞态, 变异后的失败不可确定性复现, 一次通过也只能说明 10k 回合两轮都没有丢应答, 不能证明竞态不可能。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 没有 ART/Android framework。
- **不是全量主源编译**: 只编译上表依赖闭包里的 31 个真实生产文件; 没有 Hilt/KSP/Room 代码生成、没有资源编译 (无 AAPT2 → 无真实 `R`), 也不代表全仓其它用例。
- **`Log` 是 no-op 替身**: 用例不检查日志输出, 日志分级/节流行为没有被这些套件覆盖。
- **`VpnController` 是局部替身**: 日志出口与 `isFakeIp` 之外的 VPN 编排 (连接/断开/路由) 完全没有参与; `DomainListManager` 替身让 DNS 名单匹配路径恒不命中。
- **`kotlin-reflect` 是运行期补丁**: 缓存里只有 2.3.20 (项目 Kotlin 是 2.4.20), Mockito 5 的 inline mock maker 需要它; 编译本身仍是 `-no-reflect`。这是 harness 的版本妥协, 不是生产依赖。
- **`Socks5ReplyRaceTest` 是压力测试而非证明**: 10k 块、30s deadline, 两轮均 ~1.4s 通过; 概率性用例的绿灯不等于竞态已不可能。
- **工作树是脏的**: HEAD `391efd8` + 其它流的未提交改动; 本报告只对开头列出的哈希负责, 源码再变化需要重跑。
- **无覆盖率、无 ktlint/detekt/lint、无 `testDebugUnitTest`**: 只有 `JUnitCore` 控制台汇总; 变异自检仅上表两处, 是可靠性佐证而不是完整变异测试。

## 结论

- `Socks5AuthTest`: **PASS** (7/7)
- `Socks5HandshakeTest`: **PASS** (36/36)
- `Socks5ReplyRaceTest`: **PASS** (1/1)
- `Socks5TargetConnectorRejectTest`: **PASS** (6/6)

合计 **50/50 PASS**, 两轮结果一致, 两处定点变异均被对应用例捕获。**未发现真实 bug** (在上述 JVM 范围内)。
