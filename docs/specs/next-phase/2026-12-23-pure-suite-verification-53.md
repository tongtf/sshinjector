# 纯 JVM 套件验证 · 流 L24 (`TunWriterTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-L24`
> (`build-run.sh`、`logs/compile-stub.log`、`logs/compile-main.log`、`logs/compile-test.log`、
> `logs/run-junit-1.log`、`logs/run-junit-2.log`、`logs/run-junit.log`、`logs/run-verbose.log`)。
> 源码快照 = 执行时刻的工作区, HEAD `391efd8`; 被测文件按工作区原文编译。`TunWriter.kt`、`TunWriterTest.kt`、
> `Wait.kt`、`AppLogHub.kt` 与整套 DNS 子系统 (`DnsInterceptor.kt`/`DnsCache.kt`/`DnsDiagnostics.kt`/
> `DnsFakeIp.kt`/`DnsQueryPipeline.kt`/`DnsResponseQueue.kt`/`DnsSystemResolver.kt`) 都是未提交修改 ` M`,
> `TunSink.kt` 干净 (`DnsTransportPolicy.kt`/`LruStringMap.kt` 无改动) —— 所以没有链接旧构建产物来替代它们。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`)、已安装的 Android SDK 与上次 Gradle 构建的中间产物, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 | `kotlinx-coroutines-core-jvm` (`Wait.kt` 的 `withTimeout`/`delay`, DNS 子系统) | 1.10.1 |
| DNS 报文 | `dnsjava:dnsjava` (`DnsInterceptor` 的 `org.xbill.DNS.*`) | 3.6.5 |
| 注解 | `javax.inject` 1、`androidx.annotation:annotation-jvm` (`@VisibleForTesting`) | 1 / 1.9.1 |
| Android API | `platforms/android-37.0/android.jar` | compileSdk 37 |
| 旧构建产物 | `app/build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs` (12-09 17:25) | 只用于 `DomainListManager`/`AdBlocker` 两个类型引用 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`): `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17` (测试趟另加 `-Xfriend-paths=<main-out>`, 因为套件访问 `internal` 成员: `AppLogHub.resetForTest`、`TunWriter.isWriterThreadAliveForTest`/`stuckJoinCountForTest`/`tagRejectedForTest`/`onBeforeOfferForTest`、`DnsInterceptor.sessionLock`、`dnsSessionGeneration`、`resetSessionState`)。

**两趟编译, 全部 exit 0, 无任何编译诊断** (`compile-stub.log`/`compile-main.log`/`compile-test.log` 均为 0 字节):

1. **主源码趟**: 当前工作区的 15 个真实生产文件 + 1 个 stub 源码编译到 `main-out`:
   `domain/vpn/TunWriter.kt`、`TunSink.kt`、`DnsInterceptor.kt`、`DnsCache.kt`、`DnsDiagnostics.kt`、
   `DnsFakeIp.kt`、`DnsQueryPipeline.kt`、`DnsResponseQueue.kt`、`DnsSystemResolver.kt`、
   `DnsTransportPolicy.kt`、`LruStringMap.kt`、`domain/obs/AppLogHub.kt`、`AppMetrics.kt`、
   `LogLevel.kt`、`LogLine.kt`。
   DNS 子系统整套同趟编译: 最后一条用例拿真 `DnsInterceptor` 的 `sessionLock`/`resetSessionState`
   证明"锁不跨 TUN 写", 只编译门面文件会让扩展函数落到旧产物上, internal 名字改挂后运行期必然
   `NoSuchMethodError`; 全量同趟编译从结构上排除这种新旧混用。
2. **测试趟**: `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TunWriterTest.kt` +
   `app/src/test/java/cn/srv0/sshinjector/testing/Wait.kt` (`awaitUntil` 的唯一实现), classpath 最前是第 1 趟的 `main-out`。

**手写 stub (全部在仓库外临时目录, 未改动任何真实文件; 没有 stub 任何被测生产类)**:

| stub | 原因 |
|---|---|
| `android.util.Log` (`stub-src/android/util/Log.java` → `stub-out`, 只做空实现) | `android.jar` 的静态方法在运行时是 `Stub!` 抛异常, 而已执行的路径 (无人结算/写失败/close 超时) 真的会调 `Log.d/w/e`。classpath 里 `stub-out` 排在 `android.jar` 之前 |
| `cn.srv0.sshinjector.domain.usecase.VpnController` (`stub-src/.../VpnController.kt` → `main-out`) | 真实 `VpnController` 是 VPN 编排大类 (Hilt/Room/Android 服务)。`TunWriter`/DNS 子系统只用到 `appLog`、`appLogThrottled`、`isFakeIp` 三个静态成员; 前两个逐字转发到**真实** `AppLogHub` (节流/审计环仍是生产语义), `isFakeIp` 按 `198.18.0.0/15` + `fd00::/8` 内联实现 |

`DomainListManager`/`AdBlocker` 直接取旧构建产物 (只作可空字段的类型引用, 用例从不实例化), 没有 stub。

## Suite

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TunWriterTest` | `TunWriter.kt` (单写者队列、`write`/`writeBlocking`/`writeBlockingBatch`/`writeBlockingTagged`、`close` 排空与卡死写线程恢复、`awaitSettled` 自结算), `TunSink.kt` (接口与 `tunSinkOf`) | JUnit4; 假 `OutputStream` (`GateSink`/`BlockingOnCloseSink`) + 守护线程 + CountDownLatch; 真 `AppLogHub`/`AppMetrics`/`LogLevel` (节流表隔离) 与整套 DNS 子系统 (最后一条用例); 无 Mockito、无设备 |

用例数按源码 `@Test` 注解清点 = **23**, 与 JUnit 实际执行数一致。文件里没有 `@Ignore`、没有 `Assume.`、没有动态过滤。含本轮新增的"写线程卡在流写上, close 关流解阻塞"恢复用例 (`close unblocks a writer stuck in a stream write by closing the stream`)。

覆盖: FIFO 顺序 (控制包 + 数据包混合 100 条); 满队列时控制包丢弃并计数 / 数据写入保持阻塞; 数据写入等待预算耗尽按失败计数返回; 批量写保序且逐包回调; 批量中途失败与"第 1 包成功前缀仍计数、失败只计一次、等待者被释放"; 流写失败不得计入成功字节; 未挂载流时控制包入队成功而数据写入失败; `close` 排空已入队数据并真正退出写线程; `close` 在写线程卡死时释放等待的数据写入; **`close` 在 join 超时后关闭输出流解阻塞卡死的写线程** (`stuckJoinCount == 1`、流只被关一次、线程最终退出、排队数据按失败结算、关闭后写入被拒); 关闭后的写入不计数; "入队后 close 已完成"竞态的单包与批量路径都必须自我结算而不是永久挂起; 会话代际标签 (匹配才入队、异标签入队前拒绝且不调 `onWriteFailed`、无标签出口 fail-closed、队列满时异标签立即拒绝、同标签仍有阻塞语义、关闭后立即失败、close 释放带标签等待者); 二次 `attach` 抛 `IllegalStateException`; `resetSessionState` 在带标签写被满队列阻塞时仍能在 1s 内完成 (锁独立性)。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TunWriterTest` | OK (两趟均 exit 0, 无诊断) | 23 | 0 | 0 | 0 | PASS — `OK (23 tests)`; 两轮独立运行 5.843s / 5.918s, 另一轮 5.883s, 三轮一致 |

`-verbose:class` 复核 (第四轮, 同样 `OK (23 tests)`, 5.883s): `TunWriter`、`TunSink`、`DnsInterceptor`、`DnsInterceptorKt`、`DnsDiagnosticsKt`、`DnsResponseQueueKt`、`LruStringMap`、`AppLogHub` 全部来自本次新编译的 `main-out`; `android.util.Log` 来自 `stub-out` (不是 `android.jar`)。

## Failures

无。23 个用例 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **hybrid 方案**: 被测面 (TunWriter/TunSink 及其全部依赖的 DNS、日志类) 全部从当前源码重编; 只有 `DomainListManager`/`AdBlocker` 两个**类型引用**链接 12-09 的旧构建产物。若它们此后改了方法签名, 本验证看不到 —— 套件实际执行的成员都不落在它们身上 (字段恒为 null)。
- **`VpnController` 是替身**: 只提供 `appLog`/`appLogThrottled`/`isFakeIp` 三个成员 (本套件编译面引用的全部)。真实的 VPN 编排逻辑不参与本验证。
- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行, 无 Robolectric、无真机。`android.util.Log` 是空实现 stub; 不经过 Android 资源/文件系统语义。
- **DNS 子系统只被"构造 + reset"触达**: 它整套从当前源码编译, 但最后一条用例只用 `DnsInterceptor()`、`sessionLock`、`resetSessionState()` 和进程级代际; 其余 DNS 代码路径不在本套件的断言面内。
- **并发/时序用例**: 全部等待有界 (CountDownLatch 200ms/300ms/5s、`awaitUntil` 5s), 在慢 CI 上仍可能因调度抖动失败; 本机三轮稳定通过 (5.8~5.9s)。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这一个套件, 不代表全仓其余用例。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数, 模块名用编译器默认值 (不是 Gradle 的 `app_debug`) —— 因为没有任何一个类是新旧两半拼起来的, internal 名字改挂不会跨产物发生。

## 结论

- `TunWriterTest`: **PASS (23/23)**, 三轮独立运行 + 一轮 `-verbose:class` 复核一致。
- 本轮**未发现真实 bug**: 当前工作区的 `TunWriter`/`TunSink` 实现 (含新增的卡死写线程恢复路径、入队与 close 竞态的自结算、会话代际标签与锁独立性) 在 23 条断言下全绿, 无失败、无异常、无跳过。
