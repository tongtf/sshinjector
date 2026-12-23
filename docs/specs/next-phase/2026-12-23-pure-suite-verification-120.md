# 纯 JVM 套件验证 · 流 120 (`HostKeyTrustWiringTest`)

> 2026-12-23, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-120`
> (`run.sh` 负责只读快照 + 两段编译 + 批量运行; `run-1.out` / `run-2.out` 是两批运行的完整输出,
> `logs/` 是每个单次运行的 JUnit 原始输出, `hashes.txt` 是源码快照哈希)。
> 本套件是流 96 (`2026-12-23-pure-suite-verification-96.md`) 曾判 FAIL 的那个类, 本次针对
> **已修复冲突用例断言** 的当前版本复核。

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
| Mock | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` / `net.bytebuddy:{byte-buddy,byte-buddy-agent}` / `org.objenesis:objenesis` | 5.12.0 / 5.4.0 / 1.14.15 / 1.14.15 / 3.3 |
| SSH | `com.github.mwiede:jsch` | 2.28.7 |
| 注解/DI (只编译) | `com.google.dagger:{dagger,hilt-core}` + `hilt-android` AAR 的 `classes.jar` + `javax.inject:javax.inject` | 2.60.1 / 2.60.1 / 2.60.1 / 1 |
| Android API stub | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | compileSdk 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、
`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`; 测试编译额外加
`-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 的可见性
(`KnownHostsManager(context)` 这个测试构造器是 `internal`)。

步骤 (两段编译 + 运行, 全部由 `run.sh` 一条命令完成):

1. **生产源编译** → `out-main/`: 当前工作树的 9 个真实生产文件 + 1 个 `VpnController` 替身, **71 个 class, 0 error**。
2. **测试源编译** → `out-test/`: `HostKeyTrustWiringTest.kt`, **8 个 class, 0 error**。
3. 整类运行: `java -cp <Log 替身:out-test:out-main:依赖> org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustWiringTest`。
4. 单方法运行: 同一 classpath 上的 `SingleRunner` (`JUnitCore().run(Request.method(clazz, "conflicting host key never saves"))`) ——
   方法名含空格, 不能靠 JUnitCore 命令行过滤。
5. 每次运行套 90s `alarm` 看门狗 (perl `exec`), 不会让一次挂死吞掉整轮。

**替身 (仅 3 处, 均不替代被测信任逻辑)**:

- `cn.srv0.sshinjector.domain.usecase.VpnController` **日志出口替身**: `class` + `companion`, 签名与生产一致
  (`appLog(message, level)` / `appLogThrottled(message, windowMs, level, throttleKey)`), 方法体为空。真实类是整片数据面的编排者
  (TUN/PacketProcessor/Room/DataStore…), 而本套件只用它的静态日志入口 (`HostKeyTrustGate.cancelAll` 的降级 WARNING、
  `KnownHostsHostKeyRepository.logRejected` 的节流 WARNING); 套件不断言日志内容。
- **运行期** `android.util.Log` 替身 (classpath 最前): `android.jar` 里的方法体全是 `throw new RuntimeException("Stub!")`,
  被测代码的 D/I/W 级日志会真的调用它们。替身全部静默返回。
- `android.jar` 本身留在运行期 classpath, 只为了让套件能 `Mockito.mock(android.content.Context::class.java)` 并 stub `filesDir`。

## Suite

| 测试类 (当前树 SHA-256 前 8 位) | 用例数 (`@Test`) | 被测生产源 (哈希前 8 位) | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustWiringTest` (`4b688b57`) | 9 | `HostKeyTrustGate` (`ad79764b`)、`HostKeyTrustCoordinator` (`22d05e44`)、`HostKeyTrustAnswer` (`8a57a391`)、`JschKnownHosts` (`6125d810`)、`KnownHostsHostKeyRepository` (`6899cfad`)、`KnownHostsMigrator` (`b65c0fa2`)、`KnownHostsV2Codec` (`7ae329db`)、`domain/vpn/HostKeyTrustDecision` (`c1e1069e`)、`domain/obs/LogLevel` (`ff86c1f6`) | JSch、Mockito + mockito-kotlin、JUnit `TemporaryFolder`、真实线程池 + 有界 `Future.get` |

9 个用例: 批准落盘一次 / 拒绝零写 / **冲突零写** / 超时零写 / 取消零写 / UI 不可见不弹不写 / DB 指纹命中不弹 / 损坏行不弹且原样保留 /
无闸门 fail closed。无 `@Ignore`/`Assume.`, 不存在被静默跳过的用例。

与流 96 的快照 (`afb0bea2`) 相比, 本版本 (`4b688b57`) 就是修复后的冲突用例: 第 178 行现在只调
`gate.approve(pending.requestId)` 而**不再断言其返回 true** (注释明确接受 true/false 两种交错), 仍断言
`second`/`first` 均为 `NOT_INCLUDED`、`saves == 0`、`savedLines().isEmpty()` 且提示最终清空
(`awaitNoPending()`, 5s 有界)。生产信任源码除协调器外与流 96 快照一致; 协调器为当前树 `22d05e44`
(含「冲突时完成取消信号」语义)。

## Results

两批独立运行 (每批都重新快照 + 重新编译; 两批的源码哈希完全相同):

| 运行面 | 编译 | 用例数 | 通过 | 失败 | 错误 | 跳过 |
|---|---|---|---|---|---|---|
| 第 1 批, 整个测试类 (12 次运行) | OK | 9 | **12 次运行** | 0 | 0 | 0 |
| 第 1 批, 只跑 `conflicting host key never saves` (12 次) | OK | 1 | **12** | 0 | 0 | 0 |
| 第 2 批, 整个测试类 (15 次运行) | OK | 9 | **15 次运行** | 0 | 0 | 0 |
| 第 2 批, 只跑该方法 (25 次) | OK | 1 | **25** | 0 | 0 | 0 |
| **合计** | OK | — | **整类 27/27 次运行 · 单方法 37/37** | **0** | 0 | 0 |

- 整类通过的运行统一是 `OK (9 tests)`, 实测 2–6s; 单方法统一的 `runs=1 failures=0`, 1–3s。
- 折算下来 `conflicting host key never saves` 一共被执行 **27 × 1 + 37 = 64 次** (整类运行里它每轮一次), 0 次失败。
  其余 8 个用例在 27 次整类运行中 216 次执行, 0 次失败。
- 对照: 同一个类在修复前 (`afb0bea2`) 是整类 17 次里失败 4 次、单方法隔离 10 次全失败 (流 96)。修复后
  同样的单方法隔离形态 37/37 通过, 与该竞态的消除一致 (断言不再依赖 `approve` 与冲突取消谁先赢)。

## Failures

无。两批共 64 次运行 (27 次整类 + 37 次单方法), 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub,
  运行期仅用于让 `Context` 可被 mock; 若被测代码运行期触碰未替身的 Android 类会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: 只编译该套件闭包里的 9 个真实文件; UI、数据面、Hilt/KSP/Room 代码生成都不在其中;
  `VpnController` 是日志出口替身, 不与真实 `AppLogHub` 接线。
- **`kotlin-reflect` 版本是近似**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20; 本次没有出现不兼容。
  `-Xfriend-paths` 也只是对 Gradle `internal` 可见性的近似。
- **时序依赖, 只能证伪不能证明**: 套件用真实线程池、真实 `HostKeyTrustGate`/`HostKeyTrustCoordinator`、
  Mockito inline agent 与有界 `Future.get`/`withTimeout`。64 次全绿把"残留失败率"压到很低
  (若仍有 1% 的单次失败率, 64 次全绿概率约 0.53; 若 5%, 约 0.04), 但这是采样结论, 不是证明;
  重 IO 的 CI 机器上仍可能有与产品逻辑无关的调度抖动。
- **并发修改**: 仓库正被其它流同时修改。本次结果只对 `run.sh` 打印的源码哈希负责; 运行结束后已复核,
  上述 10 个文件的哈希未变, 但后续改动不在覆盖范围内。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 不代表全仓其余用例。

## 结论

- **`HostKeyTrustWiringTest`: PASS**。编译通过 (主源 71 class / 测试 8 class, 0 error), 用例清点正常
  (9 个, 0 跳过); 整类 27/27 次运行通过, `conflicting host key never saves` 单独 37/37 通过。
- **是否发现真实 bug**: 没有。信任源码 (Gate/Coordinator/known_hosts/codec/migrator) 未发现生产缺陷;
  流 96 报告的那个缺陷在测试侧, 当前测试文件已修复, 本次运行证实修复后该竞态不再造成失败。
