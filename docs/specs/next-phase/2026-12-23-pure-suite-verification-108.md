# 纯 JVM 套件验证 · 流 L104 (`TunWriterTest` / `TunWriterSettlementBoundTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-108`
> (`build-run.sh`、`rounds.sh`、`src-main/`、`src-test/`、`stub-src/`、`out-main/`、`out-test/`、`stub-out/`、`logs/`)。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 378 个未提交改动 (仓库被其它流并发修改); 本报告只对下方哈希表负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (与 `app/build.gradle.kts` 的 1.10.1 一致) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| DNS 报文 | `dnsjava:dnsjava` (`DnsInterceptor` 的 `org.xbill.DNS.*`) | 3.6.5 |
| 注解 | `javax.inject:javax.inject` / `androidx.annotation:annotation-jvm` | 1 / 1.9.1 |
| Android API | `platforms/android-37.0/android.jar` (compileSdk 37) | android-37.0 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm 1.10.1` (2.4.20 编译器进程本身引用 `kotlinx.coroutines.CoroutineScope`, 缺它直接 `NoClassDefFoundError`)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`; 测试趟额外 `-Xfriend-paths=<out-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (本套件用到 `AppLogHub.resetForTest`、`TunWriter` 的 `isWriterThreadAliveForTest`/`stuckJoinCountForTest`/`tagRejectedForTest`/`isAcceptingForTest`/`onBeforeOfferForTest`/`abandonedSettleCountForTest`、`DnsInterceptor.sessionLock`、`dnsSessionGeneration`、`resetSessionState`)。

两趟编译, 全部 exit 0, 无任何编译诊断 (`logs/compile-main.log` / `logs/compile-test.log` 均为 0 字节):

1. **主源码趟** → `out-main/`: 18 个真实生产文件 + 1 个 Kotlin stub + 1 个 Java stub, **46 个 class**。
2. **测试趟** → `out-test/`: `TunWriterTest.kt`、`TunWriterSettlementBoundTest.kt`、`testing/Wait.kt` (`awaitUntil` 的唯一实现), **12 个 class**。

**手写 stub (全部在仓库外临时目录, 未改动任何真实文件; 没有 stub 任何被测生产类)**:

| stub | 原因 |
|---|---|
| `android.util.Log` (`stub-src/android/util/Log.java`, javac 编译到 `stub-out`) | `android.jar` 的静态方法在运行时是 `Stub!` 抛异常, 而已执行路径 (队列满丢控制包 / 写失败 / close 超时 / 无人结算) 真的会调 `Log.w/e`。classpath 与运行时均 `stub-out` 在前 |
| `cn.srv0.sshinjector.domain.usecase.VpnController` (`stub-src/.../VpnController.kt`, 随主源码趟编译) | 真实 `VpnController` 是 VPN 编排大类 (Hilt/Room/Android Service)。本次闭包只用它的 `appLog`、`appLogThrottled`、`isFakeIp`: 前两个**逐字转发真实** `AppLogHub` (节流/审计环仍是生产语义), `isFakeIp` 委托**真实** `VpnNetwork.isFakeIp` |

**唯一的旧构建产物引用 (不是 stub)**: `StageCounters` (及同文件的 `StageSignals`) 与 `DomainListManager` 两个类型来自既有 release 产物 `app/build/intermediates/classes/release/transformReleaseClassesWithAsm/dirs`, 只在**编译期**作为类型引用 (`DnsQueryPipeline.kt:569` 的 `StageCounters.onDnsError()`、`DnsInterceptor.kt:169-197` 的 `domainListManager?.matches(...)`)。它们**不在运行时 classpath 上**, 且 `-verbose:class` 复核确认两者**从未被加载** (grep 命中 0)。做对照编译 (去掉该产物目录) 时, 剩余未解析引用**恰好只有**这两类, 说明没有别的类从旧产物里被偷偷借用:

```
2  unresolved reference 'DomainListManager'.
1  unresolved reference 'StageCounters'.
(+ 两条由上述未解析类型派生的级联错误: 'data' / String 与 Regex 的 matches 不匹配)
```

**源码快照 (SHA-256, 全量)**:

| 文件 | SHA-256 |
|---|---|
| `domain/vpn/TunWriter.kt` | `c3a8f17fe4d03cfdcbd19edad8aa32e66dd9e927f0338f00251b868c35172e67` |
| `domain/vpn/TunSink.kt` | `bf5514eb592172fd4a985f7afdb8c01680d8ead40f77d690559794b93f869f97` |
| `domain/vpn/VpnNetwork.kt` | `5944ea87e0eefe64bb2ad6cb5f93e1fedc804917c1bb02f329b94ec3e670d913` |
| `domain/vpn/DnsInterceptor.kt` | `ff9e91b1a18bfb7a9869790bf37980b82aa42ea32fed005d7292c5ac122dc34c` |
| `domain/vpn/DnsCache.kt` | `293ef7ae04bf788df5e73ba5b7a47244cf3e06edb2387cfe769432e62c12ec8b` |
| `domain/vpn/DnsDiagnostics.kt` | `678c80f62bbe2c4aa9d2f9e3a5d46c160d2f6c74b5cbd2fa0eb06efe71812e87` |
| `domain/vpn/DnsFakeIp.kt` | `4422da4acceb2e8e9524ed57434225ffcb8a6b3b04cdf9544176c70c0830db83` |
| `domain/vpn/DnsQueryPipeline.kt` | `0709a18f700686fe731aad0fa397f005908134e180ddef184e074cb8541739e3` |
| `domain/vpn/DnsResponseQueue.kt` | `1a3b364c7b993d9f149e13f926d5fe31d58d5c27cf62ea9bbdde794060164dc5` |
| `domain/vpn/DnsSystemResolver.kt` | `e9c5e7facce57fbfb3223874b71367711788ecea05a82c3b35466db1f761f1ef` |
| `domain/vpn/DnsTransportPolicy.kt` | `168ab2cde68438ae7708562f640650573a664c82fa225994d1c7214b850a4a59` |
| `domain/vpn/LruStringMap.kt` | `c3ed950d7072d53d8e7adbe67f4f5bfc4c6aa457b496d6e8ea31076748d350cc` |
| `domain/vpn/AdBlocker.kt` | `bc2df45c6a1710cd150e42d4e2cf08ec0f387bd5cacf096c4afd143edac95ec4` |
| `domain/vpn/GfwListMatcher.kt` | `d157e00a2216c93228a7c3329a463c2e3836df3fac828b3333addce6231b8028` |
| `domain/obs/AppLogHub.kt` | `789d05c2ccc6b1b9d8d1ae34fdebfeffe5be4a46916940d5d53230508b858ae4` |
| `domain/obs/AppMetrics.kt` | `ca5846dc14fd3ec1b2d42c83ea438a0c74819fdee4b28e0d2721e62382c67854` |
| `domain/obs/LogLevel.kt` | `ff86c1f65030f9492a7609d9bca3e9ac09a7d94878e83afd5c43c812dc25071a` |
| `domain/obs/LogLine.kt` | `ae65978780189a0da0c2775f92f7eadb599c6241eb89672356cf347498331437` |
| `domain/vpn/TunWriterTest.kt` (测试) | `9a028d1214b6bbedbddd89d590b292c69a0e4c1282eee50bf4250f47df7987e5` |
| `domain/vpn/TunWriterSettlementBoundTest.kt` (测试) | `c9480545744b6c439abd7e557b4ead4f9f8275275a5afbac28b533061d8c2516` |
| `testing/Wait.kt` (测试工具) | `1e813c05406ad9a54546960c563c78d4a2dd601f220b5b2e4d8e617c796b33a1` |

`AppLogHub.kt` 的哈希与流 L95 报告 (`2026-12-23-pure-suite-verification-101.md`) 记录的 `789d05c2…ae4` 相同, 说明该文件在两次验证之间没有变化。

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TunWriterTest` | 26 (`@Test` 清点 = JUnit 执行数) | `TunWriter.kt` (单写者队列、`write`/`writeBlocking`/`writeBlockingBatch`/`writeBlockingTagged`、`close` 排空与卡死写线程恢复、`awaitSettled` 自结算、会话代际标签、单次 `attach`), `TunSink.kt` (接口与 `tunSinkOf`) | JUnit4; 假 `OutputStream` (`GateSink`/`BlockingOnCloseSink`) + 守护线程 + `CountDownLatch`; 真 `AppLogHub`/`AppMetrics`/`LogLevel` (节流表隔离) 与整套 DNS 子系统 (最后一条用例); 无 Mockito、无设备 |
| `cn.srv0.sshinjector.domain.vpn.TunWriterSettlementBoundTest` | 4 (`@Test` 清点 = JUnit 执行数) | `TunWriter.kt` (有界结算/有界放弃: `awaitSettled` + `abandonWait` + `abandonedSettles`) | JUnit4; 假 `OutputStream` (`StuckForeverSink`/`GateSink`) + 守护线程 + `CountDownLatch`; `awaitUntil` |

两个文件都没有 `@Ignore`、`Assume.` 或动态过滤, 不存在被静默跳过的用例。

覆盖要点:
- `TunWriterTest`: FIFO 顺序; 满队列丢控制包并计数 / 阻塞数据写; 入队预算耗尽计失败; 批量保序且逐包回调; 批量中途失败"成功前缀计数 + 失败只计一次 + 等待者释放"; 流失败不得计成功字节; 未挂载流时控制包入队成功而数据写失败; `close` 排空并退出写线程; 写线程卡死时 `close` 释放等待者; `close` join 超时后关流解阻塞; 关闭后写入不计数且幂等; "close 已开始"时控制包被拒; "close 之前接受"的控制包仍被排空; 入队后 close 已完成 / close 进行中的阻塞写必须自我结算; 代际标签全套; 二次 attach 抛 `IllegalStateException`; `resetSessionState` 不被满队列的 TUN 写阻塞。
- `TunWriterSettlementBoundTest`: 条目被写线程取走且永久卡在写上时, 等待者在预算内放弃并计一次失败 (`abandonedSettleCountForTest == 1`, 迟到完成不得重复结算); 正常结算走闩锁快路径 (settleTimeout 很大也立即返回); `close` 仍结算队列里的阻塞写 (不是"放弃"); 出口健康时慢写永不放弃。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TunWriterTest` | OK (两趟 exit 0, 无诊断) | 26 | 0 | 0 | 0 | **PASS** — 8/8 轮 `OK (26 tests)` |
| `TunWriterSettlementBoundTest` | OK (两趟 exit 0, 无诊断) | 4 | 0 | 0 | 0 | **PASS** — 3/3 轮 `OK (4 tests)` |

每轮都是独立 JVM 进程, 顺序执行 (两个套件不重叠, 避免并发争抢 CPU 影响时序用例):

- `TunWriterTest` 8 轮耗时: 6.586 / 6.600 / 6.503 / 6.359 / 6.524 / 6.286 / 6.399 / 6.563 s;
- `TunWriterSettlementBoundTest` 3 轮耗时: 1.067 / 1.101 / 1.150 s。

`-verbose:class` 复核 (最终构建): `TunWriter`、`DnsInterceptor`、`VpnController` (stub) 全部来自本次新编译的 `out-main/`, `android.util.Log` 来自 `stub-out/` (不是 `android.jar`); `StageCounters` 与 `DomainListManager` 从未加载。

## Failures

无。两个套件 11 轮运行全部通过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: macOS 上的 JDK 17.0.20.1, 不是 Android 运行时; 无 Robolectric、无真机。`OutputStream` 是假实现, 不经过真实 TUN/内核写语义。
- **`VpnController` 是替身**: 只提供本闭包引用的 `appLog`/`appLogThrottled`/`isFakeIp` (前两者逐字转发真实 `AppLogHub`); 真实 VPN 编排不参与验证。`android.util.Log` 是空实现 stub。
- **两个类型来自旧构建产物**: `StageCounters`/`StageSignals` 与 `DomainListManager` 在编译期从既有 release 产物解析 (运行时不在 classpath, `-verbose:class` 证明未加载)。若它们的签名此后改变, 本验证看不到; 其余 18 个生产文件全部从当前工作区原文重编。
- **DNS 子系统只被"构造 + reset"触达**: 整套从当前源码编译, 但最后一条用例只用 `DnsInterceptor()`、`sessionLock`、`resetSessionState()` 与进程级代际; 其余 DNS 代码路径不在本套件的断言面内。
- **并发/时序用例**: 所有等待都有界 (`CountDownLatch` 200ms/300ms/5s、`awaitUntil` 5s、settle 预算 100ms), 但结果仍依赖真实线程调度。8 轮全过不是"绝不再 flaky"的证明; 可对照的是流 L78 报告 (`2026-12-23-pure-suite-verification-91.md`) 曾记录同一 `TunWriterTest` 在旧版同步协议下 9 轮 8 败, 当前版本加了 `inEnqueue` 闩锁协议后本轮 8/8 通过。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这两个套件。
- 编译器是直接调用的 `K2JVMCompiler` (非 Gradle 增量编译), 未启用项目里的全部编译参数; `-Xfriend-paths` 是对 Gradle `internal` 可见性的近似。
- 工作树是并发修改中的状态 (378 个未提交改动), 结果只对上方哈希表负责。

## 结论

- **`TunWriterTest`: PASS (26/26, 8 轮)**。
- **`TunWriterSettlementBoundTest`: PASS (4/4, 3 轮)**。
- **未发现真实 bug**: 单写者队列、满队列两类写入语义、批量前缀计数、close 排空/卡死恢复/有界结算与有界放弃、会话代际标签都符合文档; 历史上不稳定的 "close 进行中入队" 用例在当前同步协议下 8 轮全绿。
