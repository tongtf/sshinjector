# 纯 JVM 套件验证 · 流 L13 (`KnownHostsManagerTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-L13`
> (`build-run.sh`、`logs/compile-main.log`、`logs/compile-test.log`、`logs/run-junit.log`、`logs/run-verbose.log`)。
> 源码快照 = 执行时刻的工作区, HEAD `391efd8`; 被测文件均按工作区原文编译 (`JschKnownHosts.kt` 与
> `KnownHostsManagerTest.kt` 为未提交修改 ` M`, `KnownHostsMigrator.kt`/`KnownHostsV2Codec.kt`/
`KnownHostsHostKeyRepository.kt`/`HostKeyTrustDecision.kt` 为未跟踪新文件 `??`)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`)、已安装的 Android SDK 与上次 Gradle 构建的中间产物, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` (byte-buddy + agent 1.14.15, objenesis 3.3, 默认 inline mock maker) | 5.12.0 / 5.4.0 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| SSH | `com.github.mwiede:jsch` | 2.28.7 |
| 注解/DI | `javax.inject` 1, `com.google.dagger:dagger` 2.60.1, `hilt-core` 2.60.1, `hilt-android` 2.60.1 (从 AAR 取 `classes.jar`) | — |
| Android API | `platforms/android-37.0/android.jar` | compileSdk 37 |
| 协作者类 | 上次 Gradle 构建的 debug 主源码输出 `app/build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs` | 12-23 15:24 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`): `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17` (测试趟另加 `-Xfriend-paths=<main-out>`, 因为套件访问 `internal` 成员)。

**两趟编译, 全部 exit 0, 无任何编译诊断**:

1. **主源码趟**: 当前工作区的 6 个真实生产文件编译到 `main-out`:
   `data/remote/ssh/JschKnownHosts.kt`、`KnownHostsMigrator.kt`、`KnownHostsV2Codec.kt`、`KnownHostsHostKeyRepository.kt`、
   `domain/obs/LogLevel.kt`、`domain/vpn/HostKeyTrustDecision.kt`。
   最后一个不是被测对象, 而是依赖: 上次构建产物里的 `decideHostKeyTrust` 是 `internal`, 跨模块不可见, 所以按当前源码同趟编译 (纯 Kotlin, 无 Android/JSch 依赖)。
2. **测试趟**: `app/src/test/java/cn/srv0/sshinjector/data/remote/ssh/KnownHostsManagerTest.kt`, classpath 最前是第 1 趟的 `main-out`。

**手写 stub (全部在仓库外临时目录, 未改动任何真实文件; 没有 stub 任何被测生产类)**:

| stub | 原因 |
|---|---|
| `android.util.Log` (`stub-src/android/util/Log.java` → `stub-out`) | `android.jar` 的静态方法在运行时是 `Stub!` 抛异常, 而已执行的路径 (保存/删除/迁移) 真的会调 `Log.d/w/i`。classpath 里 `stub-out` 排在 `android.jar` 之前 |

`Context` 直接来自 `android.jar` (抽象类, 由套件自己 `Mockito.mock`, `filesDir` 被 stub 到 `TemporaryFolder`); `javax.inject`/`dagger`/`hilt` 用缓存里的真实 jar。

## Suite

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.KnownHostsManagerTest` | `JschKnownHosts.kt` (`KnownHostsManager`、`StoredFingerprint`、`atomicWrite[Text/Bytes]`、`fingerprintMatches`…), `KnownHostsMigrator.kt` (v1→v2 迁移器 + 迁移 scope 模块), `KnownHostsV2Codec.kt` (v2 编解码), `KnownHostsHostKeyRepository.kt` (`check()` 的 TOFU/CHANGED 判定), `domain/vpn/HostKeyTrustDecision.kt` (`decideHostKeyTrust`) | JUnit4 + Mockito(kotlin) + `kotlinx-coroutines-test` (`StandardTestDispatcher`/`TestCoroutineScheduler` 虚拟时间) + 真 `jsch` `HostKey`/`HostKeyRepository`; 其余协作者 (`VpnController` 日志出口、`HostKeyTrustCoordinator` 等) 链接上次 Gradle 构建输出 |

用例数按源码 `@Test` 注解清点 = **60**, 与 JUnit 实际执行数一致。文件里没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

覆盖: TOFU 记录的保存/读取/删除与 host:port 隔离; 指纹标准公式与旧版非标公式的兼容; 损坏行 fail closed (返回 CHANGED, 原样保留, 不触发 TOFU); `chost` 归一化 (`[host]:port` 剥壳 / IPv6 / 裸 `host:port` 按字面); v1→v2 迁移 (备份逐字节等于原文、二次读取幂等、坏行原样保留、重复行 last-wins、类型旁路表只增不删、迁移失败保留 v1 并重试、正文内嵌 v2 头/CR/NUL 行保留); 原子写 (注入失败目标字节不变且无临时文件、`ATOMIC_MOVE` 回退、UTF-8/二进制路径、并发读写只观察到完整载荷); 迁移后台化 (scope 原样使用、请求合并成一次任务、并发写复查放弃本轮、失败后重试); known_hosts 不可读时构造不抛、读路径 fail closed、恢复后可读后迁移成功。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `KnownHostsManagerTest` | OK (两趟均 exit 0, 无诊断) | 60 | 0 | 0 | 0 | PASS — `OK (60 tests)`; 两轮独立运行 1.044s / 1.187s 一致 |

`-verbose:class` 复核 (第三轮, 同样 `OK (60 tests)`, 1.203s): `KnownHostsManager`、`KnownHostsHostKeyRepository`、`KnownHostsMigrator`、`KnownHostsV2Codec` 全部来自本次新编译的 `main-out`, `android.util.Log` 来自 `stub-out` (不是 `android.jar`)。

## Failures

无。60 个用例 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **hybrid 方案**: 被测面 6 个生产文件从当前源码重编; 协作者 (`VpnController` 日志出口、`HostKeyTrustCoordinator`/`HostKeyTrustOutcome`/`HostKeyRejectReason`…) 链接的是 12-23 15:24 的构建产物, 不是当前源码。若它们在 15:24 之后改了签名, 本验证看不到; 套件实际执行的成员都落在重编文件里, 协作者只在 `check()` 的默认参数/日志分支上被引用。
- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行, 无 Robolectric、无真机。`Context` 是 `android.jar` 抽象类上的 Mockito mock, `android.util.Log` 是空实现 stub; 不经过 Android 资源/文件系统语义 (只依赖普通 JVM `File`/NIO)。
- **迁移 scope 的真实绑定未验证**: 生产是 Hilt 注入的进程级单例 (`KnownHostsMigrationScope` = `SupervisorJob() + Dispatchers.IO.limitedParallelism(1)`), 套件只注入测试 scope/调度器; 单例绑定本身由 Hilt 生成代码保证, 不在本套件的断言面内。
- **Mockito inline mock maker** 打印一行 "Sharing is only supported for boot loader classes…" 的 JVM 提示, 不是失败。
- 只读目录用例 (`saveHostKey failure leaves the old file byte identical and no temp files`) 依赖非 root 的文件权限语义; 在 root 下会按设计提前返回 (由同路径的注入失败用例覆盖同一分支)。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这一个套件, 不代表全仓其余用例。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数。

## 结论

- `KnownHostsManagerTest`: **PASS (60/60)**, 两轮独立运行 + 一轮 `-verbose:class` 复核一致。
- 本轮**未发现真实 bug**: 当前工作区的 known_hosts 存储/迁移/编解码/主机密钥判定实现在 60 条断言下全绿, 无失败、无异常、无跳过。
