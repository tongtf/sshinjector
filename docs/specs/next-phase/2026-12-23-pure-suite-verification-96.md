# 纯 JVM 套件验证 · 流 96 (`HostKeyTrustWiringTest`)

> 2026-12-23, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-96`
> (`run.sh` 跑快照, `verify-latest.sh` 对当前树复核, `diag/` 是诊断副本)。
> **源码快照** (2026-12-23T08:4xZ 拷贝): 验证期间仓库被其它流并发修改, 下表结果只对快照哈希负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 反射 (仅运行期, mockito-kotlin) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存中最高版本) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` / `net.bytebuddy:{byte-buddy,byte-buddy-agent}` / `org.objenesis:objenesis` | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| SSH | `com.github.mwiede:jsch` | 2.28.7 |
| 注解/DI (只编译) | `com.google.dagger:{dagger,hilt-core}` + `hilt-android` AAR 的 `classes.jar` + `javax.inject:javax.inject` | 2.60.1 / 2.60.1 / 2.60.1 / 1 |
| Android API stub | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | compileSdk 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、
`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`; 测试编译额外加
`-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 的可见性
(`KnownHostsManager(context)` 这个测试构造器是 `internal`)。

步骤 (两段编译 + 运行):

1. **生产源编译** → `out-main/`: 快照里的 9 个真实生产文件 + 1 个 `VpnController` 替身, **71 个 class, 0 error**。
2. **测试源编译** → `out-test/`: `HostKeyTrustWiringTest.kt`, **5 个 class, 0 error**。
3. `java -cp <Log 替身:out-test:out-main:依赖> org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustWiringTest`。

**替身 (仅 3 处, 均不替代被测信任逻辑)**:

- `cn.srv0.sshinjector.domain.usecase.VpnController` **日志出口替身** (任务允许): `class` + `companion`, 签名与生产一致
  (`appLog(message, level)` / `appLogThrottled(message, windowMs, level, throttleKey)`), 方法体为空。真实类是整片数据面的编排者
  (TUN/PacketProcessor/Room/DataStore…), 而本套件只用它的静态日志入口 (`HostKeyTrustGate.cancelAll` 的降级 WARNING、
  `KnownHostsHostKeyRepository.logRejected` 的节流 WARNING); 套件不断言日志内容。
- **运行期** `android.util.Log` 替身 (classpath 最前): `android.jar` 里的方法体全是 `throw new RuntimeException("Stub!")`,
  被测代码的 D/I/W 级日志会真的调用它们。替身全部静默返回。
- `android.jar` 本身留在运行期 classpath, 只为了让套件能 `Mockito.mock(android.content.Context::class.java)` 并 stub `filesDir`。

**被测生产源 (快照 SHA-256 前 8 位)**: `HostKeyTrustGate.kt` (`ad79764b`)、`HostKeyTrustCoordinator.kt` (`f8b9f4e0`)、
`HostKeyTrustAnswer.kt` (`8a57a391`)、`JschKnownHosts.kt` (`6125d810`)、`KnownHostsHostKeyRepository.kt` (`6899cfad`)、
`KnownHostsMigrator.kt` (`b65c0fa2`)、`KnownHostsV2Codec.kt` (`7ae329db`)、`domain/vpn/HostKeyTrustDecision.kt` (`c1e1069e`)、
`domain/obs/LogLevel.kt` (`ff86c1f6`)。

## Suite

| 测试类 (快照 SHA-256 前 8 位) | 用例数 (`@Test`) | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustWiringTest` (`afb0bea2`) | 9 | 上列 9 个文件 (真实 `KnownHostsManager`/`KnownHostsHostKeyRepository`/`HostKeyTrustGate`/`HostKeyTrustCoordinator`) | JSch、Mockito + mockito-kotlin、JUnit `TemporaryFolder`、真实线程池 + 有界 `Future.get` |

无 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。该测试文件哈希与流 27 (07:11Z 快照, 当时全绿) 相同;
本次快照的协调器已含「冲突唤醒在途提示」语义, 见 Failures。

## Results

| 运行面 | 编译 | 用例数 | 通过 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|---|
| 快照, 整个测试类 (17 次运行) | OK | 9 | 13 次运行 | **4 次运行** | 0 | 0 | **FAIL (偶发)** |
| 快照, 只跑 `conflicting host key never saves` (10 次) | OK | 1 | 0 | **10** | 0 | 0 | **FAIL** |
| 当前树复核 (见下), 整个测试类 (5 次运行) | OK | 9 | 5 次运行 | 0 次运行 | 0 | 0 | PASS (样本小) |
| 当前树复核, 只跑该方法 (10 次) | OK | 1 | 2 | **8** | 0 | 0 | **FAIL** |

- 通过的运行统一是 `OK (9 tests)`, 约 2–3.5s。
- 失败的运行统一是 `Tests run: 9, Failures: 1` (`FAILURES!!!`), 永远是同一个用例、同一行。
- **当前树复核**: 快照之后仓库仍在被并发修改, `HostKeyTrustCoordinator.kt` 已从快照的 `f8b9f4e0…` 变为 `22d05e44…`
  (测试文件仍 `afb0bea2…`, Gate 仍 `ad79764b…`)。`verify-latest.sh` 用当前文件重跑了上表最后两行:
  冲突路径仍会完成取消信号 (当前源码第 189 行), 竞态依旧存在, 只是不同运行形态下时序不同
  (整类跑时主线程常赢, 单方法跑时取消常赢)。

## Failures

首个失败 (整个测试类):

```
1) conflicting host key never saves(cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustWiringTest)
java.lang.AssertionError
	at org.junit.Assert.fail(Assert.java:87)
	at org.junit.Assert.assertTrue(Assert.java:42)
	at org.junit.Assert.assertTrue(Assert.java:53)
	at cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustWiringTest.conflicting host key never saves(HostKeyTrustWiringTest.kt:171)
```

`HostKeyTrustWiringTest.kt:171` 是:

```kotlin
// 在途提示仍在; 批准它也不能把冲突组翻成信任 (结果已由冲突完成)
assertTrue(gate.approve(pending.requestId))
```

**根因 (已用插桩副本证实, 不是猜测)**: 冲突路径会主动结束在途提示, 所以 `approve` 可能已经没有可作答的提示:

1. `HostKeyTrustCoordinator.request(第二把密钥)` 在锁内判定冲突, 摘除该组 (快照第 176-181 行);
2. 锁外 `it.result.complete(Rejected(CONFLICT))` 且 **`it.cancelled.complete(Unit)`** (快照第 188-191 行);
3. `prompt()` 的 `select { group.cancelled.onAwait { null }; uiAnswer.onAwait { it } }` 返回 `null` (取消子句在前),
   随后 `uiAnswer.cancel()` (快照第 259-264 行);
4. 取消打进 `HostKeyTrustGate.confirm` 的 `answer.await()`, `finally` 里 `clearIfCurrent` 把 `current`/`pending` 清空;
5. 主线程再调 `gate.approve(pending.requestId)` → `answer()` 找不到 `current` → 返回 **false**。

插桩输出同时抓到两种时序: 主线程先赢时先打印 `[GATE] answer(1) APPROVED -> true` (用例通过); 取消先赢时打印
`[COORD] select raced=null cancelled=true` → `[GATE] finally clearIfCurrent` (用例失败)。同一 JVM 内 40 次循环即可复现两种。

**判定: 测试侧断言过时 (真实缺陷在测试, 不在信任源码)。** 第 171 行的注释「在途提示仍在」描述的是旧协调器行为;
`HostKeyTrustCoordinatorTest` 的 `conflict wakes the in-flight prompt instead of leaving it until the timeout` 明确锁定
新语义 (「冲突后提示必须被叫醒, 而不是等用户作答或 120s 超时」)。`HostKeyTrustGate.approve` 对已作废提示返回
false 也正是它 KDoc 写明的行为 (「上一轮弹窗的迟到答案一律返回 false」)。建议把该断言改成与竞态无关的形式
(例如接受 true/false, 但仍断言 `saves == 0`、`savedLines().isEmpty()` 且 `pending` 最终为 null)。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub,
  运行期仅用于让 `Context` 可被 mock; 若被测代码运行期触碰未替身的 Android 类会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: 只编译该套件闭包里的 9 个真实文件 (UI、数据面、Hilt/KSP/Room 代码生成都不在其中);
  `VpnController` 是日志出口替身, 不与真实 `AppLogHub` 接线。
- **`kotlin-reflect` 版本是近似**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20; 本次没有出现不兼容。
  `-Xfriend-paths` 也只是对 Gradle `internal` 可见性的近似。
- **时序依赖**: 套件用真实线程池、真实 `HostKeyTrustGate`/`HostKeyTrustCoordinator` 与有界 `Future.get`/`withTimeout`。
  失败率随机器负载与运行形态变化 (整类 ~24% 运行失败; 单方法隔离 10/10 失败; 当前树单方法 8/10 失败),
  但失败不是"慢机器超时", 而是确定的断言竞态。其余 8 个用例在所有运行里都是绿的。
- **只对快照负责**: 验证期间其它流持续修改源码 (快照后 `HostKeyTrustCoordinator.kt` 已再变); 当前树复核只覆盖
  整类 5 次 + 单方法 10 次, 不能替代对最新版本的完整回归。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`。

## 结论

- **`HostKeyTrustWiringTest`: FAIL (偶发)**。编译通过与用例清点均正常 (9 个用例, 0 跳过), 但
  `conflicting host key never saves` 在 `HostKeyTrustWiringTest.kt:171` 上依赖线程时序, 可稳定复现失败;
  其余 8 个用例全绿。
- **是否发现真实 bug**: 信任源码 (Gate/Coordinator/known_hosts/codec/migrator) 中**未发现生产 bug**;
  发现的是**测试套件的真实缺陷** —— 第 171 行断言的是旧协调器行为, 与「冲突唤醒在途提示」的现行语义相矛盾。
