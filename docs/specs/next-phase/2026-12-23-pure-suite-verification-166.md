# 纯 JVM 套件验证 · 流 S37/166 (`TunWriterTest`)

> 2026-12-23 OCR-review 修复波, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-166`
> (`build-run.sh`、`logs/compile-{stub,main,test}.log`、`logs/run-1.log` … `logs/run-15.log`、`logs/run-verbose.log`)。
> 源码 = 执行时刻的工作区, HEAD `24d0287`; `TunWriter.kt`/`TunSink.kt`/`TunWriterTest.kt` 均已提交 (非脏文件), 按原文编译:
> `TunWriter.kt` sha256 `38be01fad0d27090…`、`TunSink.kt` `bf5514eb592172fd…`、`TunWriterTest.kt` `5729ae4dae1fba2e…`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 协程 | `kotlinx-coroutines-core-jvm` (`AppLogHub` 的 Flow、`Wait.kt` 的 `withTimeout`/`delay`) | 1.10.1 |
| DNS 报文 | `dnsjava:dnsjava` (`DnsInterceptor` 的 `org.xbill.DNS.*`) | 3.6.5 |
| 注解 | `javax.inject` 1、`androidx.annotation:annotation-jvm` | 1 / 1.9.1 |
| Android API | `platforms/android-37.0/android.jar` | compileSdk 37 |
| 旧构建产物 | `app/build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs` | 只供 `DnsInterceptor` 的 `DomainListManager` 类型引用 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`): `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, `kotlin-stdlib 2.4.20`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17` (测试趟另加 `-Xfriend-paths=<main-out>`, 因为套件访问 `internal` 成员: `AppLogHub.resetForTest`、`TunWriter.isWriterThreadAliveForTest`/`stuckJoinCountForTest`/`tagRejectedForTest`/`isAcceptingForTest`/`onBeforeOfferForTest`、`DnsInterceptor.sessionLock`、`dnsSessionGeneration`、`resetSessionState`)。

**三趟编译, 全部 exit 0, 无任何编译诊断** (`compile-stub.log`/`compile-main.log`/`compile-test.log` 均为 0 字节):

1. **Android stub 趟** (`javac`): `stub-src/android/util/Log.java` → `stub-out` (空实现, 覆盖 `d/w/e/i` 的 `(String,String)` 与 `(String,String,Throwable)` 重载)。
2. **主源码趟**: 当前工作区的 16 个真实生产文件 + 1 个 stub 源码编译到 `main-out`:
   `domain/vpn/TunWriter.kt`、`TunSink.kt`、`VpnNetwork.kt`、`DnsInterceptor.kt`、`DnsCache.kt`、`DnsDiagnostics.kt`、
   `DnsFakeIp.kt`、`DnsQueryPipeline.kt`、`DnsResponseQueue.kt`、`DnsSystemResolver.kt`、`DnsTransportPolicy.kt`、
   `LruStringMap.kt`、`domain/obs/AppLogHub.kt`、`AppMetrics.kt`、`LogLevel.kt`、`LogLine.kt`。
   整套 DNS 子系统同趟编译 (`resetSessionState` 是 `DnsDiagnostics.kt` 里的扩展函数, 只编译门面会落到旧产物上)。
3. **测试趟**: `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TunWriterTest.kt` +
   `app/src/test/java/cn/srv0/sshinjector/testing/Wait.kt` (`awaitUntil` 的唯一实现), classpath 最前是第 2 趟的 `main-out`。

**手写 stub (全部在仓库外临时目录, 未改动任何真实文件; 没有 stub 任何被测生产类)**:

| stub | 原因 |
|---|---|
| `android.util.Log` (`stub-src/android/util/Log.java` → `stub-out`, 只做空实现) | `android.jar` 的静态方法在运行时是 `Stub!` 抛异常, 而已执行的路径 (队列满丢控制包 / 写失败 / close 超时 / 无人结算) 真的会调 `Log.w/e/d`。classpath 里 `stub-out` 排在 `android.jar` 之前 |
| `cn.srv0.sshinjector.domain.usecase.VpnController` (`stub-src/.../VpnController.kt` → `main-out`) | 真实 `VpnController` 是 VPN 编排大类 (Hilt/Room/Android 服务)。`TunWriter`/DNS 子系统只用到 `appLog`、`appLogThrottled`、`isFakeIp` 三个静态成员; 前两个逐字转发到**真实** `AppLogHub` (节流/审计环仍是生产语义), `isFakeIp` 委托给**真实** `VpnNetwork.isFakeIp` (同趟编译) |

`DomainListManager` 只取旧构建产物作类型引用 (`DnsInterceptor.domainListManager` 可空字段); 运行时 `-verbose:class` 复核显示它**根本没被加载** —— 用例从不设置该字段。

## Suite

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TunWriterTest` | `TunWriter.kt` (单写者队列、`write`/`writeBlocking`/`writeBlockingBatch`/`writeBlockingTagged`、`close` 排空与卡死写线程恢复、`awaitSettled` 自结算、会话代际标签、单次 `attach`), `TunSink.kt` (接口与 `tunSinkOf`) | JUnit4; 假 `OutputStream` (`GateSink`/`BlockingOnCloseSink`) + 守护线程 + CountDownLatch; 真 `AppLogHub`/`AppMetrics`/`LogLevel` (节流表隔离) 与整套 DNS 子系统 (最后一条锁独立性用例); 无 Mockito、无设备 |

用例数按源码 `@Test` 注解清点 = **27** (`grep -c "@Test"` = 27), 与 JUnit 实际执行数一致。文件里没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

覆盖: FIFO 顺序; 满队列时控制包丢弃并计数 / 数据写入保持阻塞; 数据写入等待预算耗尽按失败计数返回; 批量写保序且逐包回调; 批量中途失败与"成功前缀仍计数、失败只计一次、等待者被释放"; 流写失败不得计入成功字节; 未挂载流时控制包入队成功而数据写入失败; `close` 排空已入队数据并真正退出写线程; `close` 在写线程卡死时释放等待的数据写入; **`close` 在 join 超时后关闭输出流解阻塞卡死的写线程**; **被中断的 `close` 仍必须关流并回收卡死写线程**; 关闭后的写入不计数; "入队后 close 已完成"竞态的单包与批量路径都必须自我结算; **"close 进行中"入队的阻塞写必须自我结算并计数** (带 `inEnqueue` 闩锁的同步协议); 会话代际标签 (匹配才入队、异标签入队前拒绝且不调 `onWriteFailed`、无标签出口 fail-closed、队列满时异标签立即拒绝、同标签仍有阻塞语义、关闭后立即失败、close 释放带标签等待者); 二次 `attach` 抛 `IllegalStateException`; `resetSessionState` 在带标签写被满队列阻塞时仍能在 1s 内完成 (锁独立性)。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TunWriterTest` | OK (三趟均 exit 0, 无诊断) | 27 | 0 | 0 | 0 | **PASS** |

16 轮独立运行 (顺序执行, 单轮约 6s, 不并行以免 CPU 争用干扰时序用例), 每轮都是 `OK (27 tests)`:

| 轮次 | 结果 | 轮次 | 结果 |
|---|---|---|---|
| run-1 | OK (27 tests) | run-9 | OK (27 tests) |
| run-2 | OK (27 tests) | run-10 | OK (27 tests) |
| run-3 | OK (27 tests) | run-11 | OK (27 tests) |
| run-4 | OK (27 tests) | run-12 | OK (27 tests) |
| run-5 | OK (27 tests) | run-13 | OK (27 tests) |
| run-6 | OK (27 tests) | run-14 | OK (27 tests) |
| run-7 | OK (27 tests) | run-15 | OK (27 tests) |
| run-8 | OK (27 tests) | run-verbose | OK (27 tests) |

`-verbose:class` 复核 (run-verbose): `TunWriterTest` 来自 `out/test-out`, `TunWriter`、`AppLogHub`、`VpnController` (stub) 来自 `out/main-out`, `android.util.Log` 来自 `out/stub-out` (不是 `android.jar`), `DomainListManager` 从未出现在加载列表里。

注: 前一份同系列报告 (`2026-12-23-pure-suite-verification-91.md`, L78) 在**旧版本**的 `TunWriterTest.kt` (26 条用例) 上记录 `a data write enqueued while close is in progress settles instead of hanging` 9 轮 8 败。当前版本在该用例里加了 `inEnqueue` 闩锁: 先等"写入已通过入口检查并进入 enqueue", 再启动 close。本次 16/16 全绿, 没有复现该竞态; 这只是一个 16 轮的样本, 不能形式上证明它永不 flaky。

## Failures

无。

- 27 条用例在 16 轮里全部通过, 没有失败、错误或跳过; 没有可摘录的首个失败。
- 没有观察到 L78 记录过的那条竞态, 也没有观察到任何"挂起 / 超时"形态 (每轮都在正常时间内结束, 没有任何 `awaitUntil 超时` 或 JUnit 超时迹象)。

## Limitations

- **`VpnController` 是替身**: 只提供 `appLog`/`appLogThrottled`/`isFakeIp` 三个成员 (本套件编译面引用的全部); 真实 VPN 编排逻辑不参与本验证。`android.util.Log` 是空实现 stub。
- **hybrid 方案**: 被测面 (TunWriter/TunSink 及其依赖的 DNS、日志类) 全部从当前源码重编; 只有 `DomainListManager` 一个**类型引用**链接旧构建产物, 且运行时复核确认它从未被加载。若它此后改了方法签名, 本验证看不到。
- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行, 无 Robolectric、无真机。不经过 Android 资源/文件系统语义; `android.util.Log` 的真实行为也不参与。
- **DNS 子系统只被"构造 + reset"触达**: 它整套从当前源码编译, 但最后一条用例只用 `DnsInterceptor()`、`sessionLock`、`resetSessionState()` 和进程级代际; 其余 DNS 代码路径不在本套件的断言面内。
- **并发/时序用例**: 全部等待有界 (CountDownLatch 200ms/300ms/5s、`awaitUntil` 5s), 但结果仍与机器负载相关; 16 轮全绿只是本机样本, 慢/负载高的 runner 上仍需以 CI 结果为准。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这一个套件。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数, 模块名用编译器默认值; internal 名字通过 `-Xfriend-paths` 打通。

## 结论

- `TunWriterTest`: **PASS** —— 编译 OK, 27 条用例在 16 轮独立运行中全部通过, 0 失败 / 0 错误 / 0 跳过。
- **未发现真实 bug**: `TunWriter`/`TunSink` 的行为与文档及套件断言一致; L78 记录的 flaky 用例在当前版本的 `inEnqueue` 同步协议下 16 轮均未复现。
