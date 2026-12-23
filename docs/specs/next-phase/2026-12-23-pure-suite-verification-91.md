# 纯 JVM 套件验证 · 流 L78 (`TunWriterTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-L78`
> (`build-run.sh`、`logs/compile-main.log`、`logs/compile-test.log`、`logs/run-junit.log`、`logs/run-verbose.log`、
> `diag/CloseInProgressDiag.kt` 诊断副本)。源码快照 = 执行时刻的工作区, HEAD `391efd8`;
> `TunWriter.kt`、`TunWriterTest.kt` 与整套 DNS 子系统、`AppLogHub.kt` 都是未提交修改 ` M`, 按工作区原文编译。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`)、已安装的 Android SDK 与上次 Gradle 构建的中间产物, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 | `kotlinx-coroutines-core-jvm` (`AppLogHub` 的 Flow、`Wait.kt` 的 `withTimeout`/`delay`) | 1.10.1 |
| DNS 报文 | `dnsjava:dnsjava` (`DnsInterceptor` 的 `org.xbill.DNS.*`) | 3.6.5 |
| 注解 | `javax.inject` 1、`androidx.annotation:annotation-jvm` (`@VisibleForTesting`) | 1 / 1.9.1 |
| Android API | `platforms/android-37.0/android.jar` | compileSdk 37 |
| 旧构建产物 | `app/build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs` | 只供 `DnsInterceptor` 的 `DomainListManager` 类型引用 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`): `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, `kotlin-stdlib 2.4.20`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17` (测试趟另加 `-Xfriend-paths=<main-out>`, 因为套件访问 `internal` 成员: `AppLogHub.resetForTest`、`TunWriter.isWriterThreadAliveForTest`/`stuckJoinCountForTest`/`tagRejectedForTest`/`isAcceptingForTest`/`onBeforeOfferForTest`、`DnsInterceptor.sessionLock`、`dnsSessionGeneration`、`resetSessionState`)。

**两趟编译, 全部 exit 0, 无任何编译诊断** (`compile-main.log`/`compile-test.log` 均为 0 字节):

1. **主源码趟**: 当前工作区的 16 个真实生产文件 + 1 个 stub 源码编译到 `main-out`:
   `domain/vpn/TunWriter.kt`、`TunSink.kt`、`VpnNetwork.kt`、`DnsInterceptor.kt`、`DnsCache.kt`、`DnsDiagnostics.kt`、
   `DnsFakeIp.kt`、`DnsQueryPipeline.kt`、`DnsResponseQueue.kt`、`DnsSystemResolver.kt`、`DnsTransportPolicy.kt`、
   `LruStringMap.kt`、`domain/obs/AppLogHub.kt`、`AppMetrics.kt`、`LogLevel.kt`、`LogLine.kt`。
   DNS 子系统整套同趟编译 (`resetSessionState` 是 `DnsDiagnostics.kt` 里的扩展函数, 只编译门面会让它
   落到旧产物上; 且 `DnsInterceptor.kt` 与整套依赖互相引用 internal 名字, 全量同趟编译从结构上排除新旧混用)。
2. **测试趟**: `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TunWriterTest.kt` +
   `app/src/test/java/cn/srv0/sshinjector/testing/Wait.kt` (`awaitUntil` 的唯一实现), classpath 最前是第 1 趟的 `main-out`。

**手写 stub (全部在仓库外临时目录, 未改动任何真实文件; 没有 stub 任何被测生产类)**:

| stub | 原因 |
|---|---|
| `android.util.Log` (`stub-src/android/util/Log.java` → `stub-out`, 只做空实现) | `android.jar` 的静态方法在运行时是 `Stub!` 抛异常, 而已执行的路径 (队列满丢控制包 / 写失败 / close 超时 / 无人结算) 真的会调 `Log.w/e`。classpath 里 `stub-out` 排在 `android.jar` 之前 |
| `cn.srv0.sshinjector.domain.usecase.VpnController` (`stub-src/.../VpnController.kt` → `main-out`) | 真实 `VpnController` 是 VPN 编排大类 (Hilt/Room/Android 服务)。`TunWriter`/DNS 子系统只用到 `appLog`、`appLogThrottled`、`isFakeIp` 三个静态成员; 前两个逐字转发到**真实** `AppLogHub` (节流/审计环仍是生产语义), `isFakeIp` 委托给**真实** `VpnNetwork.isFakeIp` (同趟编译) |

`DomainListManager` 直接取旧构建产物 (只作 `DnsInterceptor.domainListManager` 可空字段的类型引用); 运行时 `-verbose:class` 复核显示它**根本没被加载** —— 用例从不设置该字段。

## Suite

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TunWriterTest` | `TunWriter.kt` (单写者队列、`write`/`writeBlocking`/`writeBlockingBatch`/`writeBlockingTagged`、`close` 排空与卡死写线程恢复、`awaitSettled` 自结算、会话代际标签、单次 `attach`), `TunSink.kt` (接口与 `tunSinkOf`) | JUnit4; 假 `OutputStream` (`GateSink`/`BlockingOnCloseSink`) + 守护线程 + CountDownLatch; 真 `AppLogHub`/`AppMetrics`/`LogLevel` (节流表隔离) 与整套 DNS 子系统 (最后一条用例); 无 Mockito、无设备 |

用例数按源码 `@Test` 注解清点 = **26**, 与 JUnit 实际执行数一致。文件里没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

覆盖: FIFO 顺序; 满队列时控制包丢弃并计数 / 数据写入保持阻塞; 数据写入等待预算耗尽按失败计数返回; 批量写保序且逐包回调; 批量中途失败与"成功前缀仍计数、失败只计一次、等待者被释放"; 流写失败不得计入成功字节; 未挂载流时控制包入队成功而数据写入失败; `close` 排空已入队数据并真正退出写线程; `close` 在写线程卡死时释放等待的数据写入; **`close` 在 join 超时后关闭输出流解阻塞卡死的写线程**; 关闭后的写入不计数; "入队后 close 已完成"竞态的单包与批量路径都必须自我结算; **"close 进行中"入队的阻塞写必须自我结算并计数**; 会话代际标签 (匹配才入队、异标签入队前拒绝且不调 `onWriteFailed`、无标签出口 fail-closed、队列满时异标签立即拒绝、同标签仍有阻塞语义、关闭后立即失败、close 释放带标签等待者); 二次 `attach` 抛 `IllegalStateException`; `resetSessionState` 在带标签写被满队列阻塞时仍能在 1s 内完成 (锁独立性)。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TunWriterTest` | OK (两趟均 exit 0, 无诊断) | 26 | 见下 | 0 | 0 | **FAIL (不稳定)** — 9 轮运行中 8 轮各失败 1 条, 1 轮 `OK (26 tests)` |

9 轮独立运行的分布 (单轮约 6.1~6.5s, 首轮 6.111s、verbose 轮 6.515s):

- 8 轮: `Tests run: 26, Failures: 1` — 永远是同一条
  `a data write enqueued while close is in progress settles instead of hanging`;
- 1 轮: `OK (26 tests)`。

其余 25 条用例 9 轮全部通过, 无错误、无跳过。

`-verbose:class` 复核: `TunWriter`、`DnsInterceptor`、`AppLogHub`、`VpnController` (stub) 全部来自本次新编译的 `main-out`, `WaitKt` 来自 `test-out`, `android.util.Log` 来自 `stub-out` (不是 `android.jar`)。

## Failures

首个 (也是唯一一个) 失败, 原样摘录:

```
1) a data write enqueued while close is in progress settles instead of hanging(cn.srv0.sshinjector.domain.vpn.TunWriterTest)
java.lang.AssertionError: 失败必须计数 (可观测), 不能静默消失
	at org.junit.Assert.fail(Assert.java:89)
	at org.junit.Assert.assertTrue(Assert.java:42)
	at cn.srv0.sshinjector.domain.vpn.TunWriterTest.a data write enqueued while close is in progress settles instead of hanging(TunWriterTest.kt:532)
```

**成因 (测试自身的竞态, 不是生产 bug)**: 该用例想验证"close **进行中** (已占位但未完成) 时入队的阻塞写必须被自我结算并计数", 它靠 `onBeforeOfferForTest` 钩子等到 `!accepting` 才放行 `offer`。但钩子只在 `enqueue` **内部**才被调用: 如果 `close()` 线程的 `accepting.compareAndSet(true, false)` 抢在写线程通过 `writeBlocking` 入口检查 `if (!accepting.get()) return false` (`TunWriter.kt:192`) 之前完成, 这次写根本进不了 `enqueue`, 会直接静默返回 false。这正是实现文档写明的行为 (`TunWriter.kt:263` "会话已关闭: 静默返回 (不是数据面故障, 不计数)"), 且另有一条用例 `writes after close are rejected without being counted as data plane failures` 专门钉住"关闭后的写不计数"。用例的 `assertFalse(result)` 在两种交错下都成立, 只有 `failures >= 1` 暴露了这次竞态; 它没有断言钩子是否真的跑过。

**验证**: 在仓库外用测试原文的副本 (只加观测, 不改断言) 循环 100 次: `hookRan=0 silentFalse=100 countedFalse=0 writtenTrue=0` —— 100/100 次都是 close 先占位、写入在入口被静默拒绝, 钩子一次都没跑。需要让"写入已进入 enqueue"先于 close 启动 (例如钩子内先置一个 latch, 主线程等它再启动 close), 该用例才能确定性地测到它想测的窗口。

## Limitations

- **`VpnController` 是替身**: 只提供 `appLog`/`appLogThrottled`/`isFakeIp` 三个成员 (本套件编译面引用的全部); 真实 VPN 编排逻辑不参与本验证。`android.util.Log` 是空实现 stub。
- **hybrid 方案**: 被测面 (TunWriter/TunSink 及其全部依赖的 DNS、日志类) 全部从当前源码重编; 只有 `DomainListManager` 一个**类型引用**链接旧构建产物, 且运行时复核确认它从未被加载。若它此后改了方法签名, 本验证看不到。
- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行, 无 Robolectric、无真机。不经过 Android 资源/文件系统语义。
- **DNS 子系统只被"构造 + reset"触达**: 它整套从当前源码编译, 但最后一条用例只用 `DnsInterceptor()`、`sessionLock`、`resetSessionState()` 和进程级代际; 其余 DNS 代码路径不在本套件的断言面内。
- **并发/时序用例**: 全部等待有界 (CountDownLatch 200ms/300ms/5s、`awaitUntil` 5s), 但上面那条新用例的同步协议本身有竞态, 在慢/快机器上表现不同 (本机 9 轮 8 败 1 胜)。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这一个套件。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数, 模块名用编译器默认值; internal 名字通过 `-Xfriend-paths` 打通。

## 结论

- `TunWriterTest`: **FAIL (不稳定)** —— 26 条用例中 25 条稳定通过; `a data write enqueued while close is in progress settles instead of hanging` 在 9 轮里失败 8 轮 (断言 `TunWriterTest.kt:532`)。
- **未发现生产 bug**: `TunWriter`/`TunSink` 的实现行为与文档一致; 失败源于该新用例自身的竞态 (close 先占位 → 写入在入口被静默拒绝, 用例却要求失败计数)。它是**测试缺陷 (flaky test)**, 需要修同步协议, 不需要改生产代码。
