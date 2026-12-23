# 纯 JVM 套件验证 · 流 S40 (`KnownHostsManagerTest` + `KnownHostsHostKeyRepositoryTest`)

> 2026-12-23 OCR-review 修复波次 (S5 改了 issue 归属与迁移调度), 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-169`
> (`build.sh`、`jars.env`、stub 源码、`compile-stub.log`、`compile-test.log`、`run.log`、`run-verbose.log`)。工作树基线: `24d0287` + 本波次未提交改动 (`JschKnownHosts.kt` / `KnownHostsMigrator.kt` / 两个测试文件均为 ` M`)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock 框架 | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mock 运行时 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| SSH | `com.github.mwiede:jsch` | 2.28.7 |
| 注解/DI | `com.google.dagger:dagger` / `hilt-core` / `javax.inject:javax.inject` | 2.60.1 / 2.60.1 / 1 |

编译器**自身**运行所需的附加 jar (只进编译器进程): `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`、`kotlin-stdlib 2.4.20`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <…> -d <out>`, 同一编译器分两趟:

1. **stub 趟** = 4 个手写 stub + 真实 `domain/obs` 源码 (`LogLevel.kt` / `LogLine.kt` / `AppMetrics.kt` / `AppLogHub.kt`) → `stub-out`;
2. **主趟** = 7 个真实主源码文件 + 2 个测试源 → `main-out` (classpath 最前是 `stub-out`, 使 stub 覆盖同名类)。

两趟退出码均为 0, 两份编译日志都是 **0 字节** (无任何编译诊断)。

运行方式:

```
java -cp <main-out:stub-out:依赖…> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.data.remote.ssh.KnownHostsManagerTest \
  cn.srv0.sshinjector.data.remote.ssh.KnownHostsHostKeyRepositoryTest
```

### Stubs (全部最小化, 只存在于仓库外临时目录)

| Stub | 原因 |
|---|---|
| `android.util.Log` (`object`, `@JvmStatic` 的 d/i/w/e `(tag,msg)` 与 `(tag,msg,throwable)` 重载, 全部 no-op) | Android 框架类不在 JVM 上; 已执行路径真的会调 `Log.d/i/w`。`KnownHostsManagerTest` 还 `Mockito.mockStatic(Log::class.java)` 断言 WARNING 文案, 所以必须是有静态方法的真实类。`-verbose:class` 确认它来自 `stub-out` 而不是某个 jar |
| `android.content.Context` (仅 `abstract val filesDir: File`) | 两个套件都 `Mockito.mock` 它并把 `filesDir` 打桩到 `TemporaryFolder`; 不需要真实 Android 运行时 |
| `dagger.hilt.android.qualifiers.ApplicationContext` (注解) | 真实定义在 hilt-android AAR 里; 这里只是构造参数的限定符 |
| `cn.srv0.sshinjector.domain.usecase.VpnController` (仅 companion 的 `appLog` / `appLogThrottled`) | 真实类是 Android/Hilt 编排层; 这里只用到静态日志出口。stub **转发到真实的 `AppLogHub`** (节流窗口/审计环仍是生产代码) |

`dagger.Module` / `dagger.Provides` / `dagger.hilt.InstallIn` / `dagger.hilt.components.SingletonComponent` / `javax.inject.Qualifier` / `Singleton` / `Inject` 没有手写 stub, 直接用缓存里的真实 `dagger-2.60.1.jar` / `hilt-core-2.60.1.jar` / `javax.inject-1.jar`。

## Suites

参与编译的真实源码 (7 个主文件 + 4 个 obs 文件 + 2 个测试文件):

- `data/remote/ssh/JschKnownHosts.kt` (`KnownHostsManager` / `StoredFingerprint` / 原子写 / 标准+旧版指纹 / 行归属 `lineBelongsTo`)
- `data/remote/ssh/KnownHostsMigrator.kt` (`KnownHostsMigrator` / Hilt 迁移模块 / v1→v2 解析)
- `data/remote/ssh/KnownHostsV2Codec.kt`
- `data/remote/ssh/KnownHostsHostKeyRepository.kt`
- `data/remote/ssh/HostKeyTrustCoordinator.kt` + `HostKeyTrustAnswer.kt`
- `domain/vpn/HostKeyTrustDecision.kt`
- `domain/obs/LogLevel.kt` / `LogLine.kt` / `AppMetrics.kt` / `AppLogHub.kt`
- `app/src/test/java/…/KnownHostsManagerTest.kt`
- `app/src/test/java/…/KnownHostsHostKeyRepositoryTest.kt`

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.KnownHostsManagerTest` | 存储/迁移主路径: TOFU 记录增删读、v1→v2 迁移 (备份/幂等/坏行保留/重复行 last-wins/类型旁路)、原子写、迁移后台化与 scope 共享、不可读文件的构造与读路径语义 | JUnit4 + `TemporaryFolder`, Mockito(-Kotlin) (含 `mockStatic(Log)`), kotlinx-coroutines (core + test, 虚拟时间 `StandardTestDispatcher`/`TestCoroutineScheduler`), 真 JSch `HostKey`, 以及被测的真实协作类 |
| `cn.srv0.sshinjector.data.remote.ssh.KnownHostsHostKeyRepositoryTest` | `check()` 返回值矩阵 (OK/CHANGED/NOT_INCLUDED)、首连确认、DB↔文件回填 heal 的各归因分支、并发回填 | 同上 + `runTest`/`runBlocking`/`Dispatchers.Default`, `HostKeyTrustCoordinator` |

用例数按源码 `@Test` 注解清点: `KnownHostsManagerTest` = **65**, `KnownHostsHostKeyRepositoryTest` = **32**。两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `KnownHostsManagerTest` | OK (两趟均 exit 0, 无诊断) | 65 | 0 | 0 | 0 | PASS — `OK (65 tests)` |
| `KnownHostsHostKeyRepositoryTest` | OK (同上) | 32 | 0 | 0 | 0 | PASS — `OK (32 tests)` |

- 合并运行 (两个类一次交给 JUnitCore): `OK (97 tests)`, Time 0.788s。
- 分别运行 3 轮: `KnownHostsManagerTest` 3 × `OK (65 tests)` (其中一轮 0.658s), `KnownHostsHostKeyRepositoryTest` 3 × `OK (32 tests)` (其中一轮 0.586s) —— 含并发/多线程用例, 无一抖动。
- 执行数与注解清点数完全一致 (65 / 32), 无 `S`/`F`/`E` 标记。
- `-verbose:class` 复核: `KnownHostsManager` / `KnownHostsHostKeyRepository` / `KnownHostsMigrator` / `KnownHostsV2Codec` 全部来自本次新编译的 `main-out`, `android.util.Log` 来自 `stub-out`。
- 唯一 stderr 输出是 Mockito inline mock maker 在 JDK 17 上自附加 agent 的 `OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes…`, 不影响结果。

## Failures

无。97 个用例 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **只证明 JVM 行为**: 在 macOS JDK 17.0.20.1 上运行, 不是 Android 运行时。`android.util.Log` 是 no-op stub (仅被 mockStatic 拦截), `Context` 是被 Mockito mock 的 stub; Android 平台的 `File`/`Files.move(ATOMIC_MOVE)` 语义差异不在本轮覆盖内。
- **迁移 scope 的 Hilt 接线未验证**: 测试走 `KnownHostsManager(context)` / `KnownHostsManager(context, dispatcher)` / 注入测试 scope 的 internal 测试构造, 生产 `@KnownHostsMigrationScope` 进程级单例的注入与「刻意不取消」语义只由 Hilt 生成代码与其它守卫套件保证, 本套件不涉及。
- **`VpnController` 是 stub**: 只保留日志出口两个签名 (转发真实 `AppLogHub`); 真实 `VpnController` 的 Android/Hilt 编排未编译/未验证。
- 只读目录用例 (`saveHostKey failure …` / `heal write failure …`) 在 root 下会按设计提前返回; 本轮以非 root 运行, 断言全部执行。
- 并发用例靠 mock 闩锁/有界等待钉住交错 (非压力测试), 3 轮全绿是证据不是证明; 真正的并发回归仍需 Gradle 全量跑。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 只代表这两个套件, 不代表全仓其余用例。

## 结论

- `KnownHostsManagerTest`: **PASS (65/65)**。
- `KnownHostsHostKeyRepositoryTest`: **PASS (32/32)**。
- 本轮**未发现真实 bug**: S5 改动后的 known_hosts 存储/迁移/编解码/主机密钥判定与仓库适配器在当前工作区源码上全绿, 无断言失败、无异常。S5 涉及的「issue 行归属 (`lineBelongsTo` 按 trim 后首字段)」与「迁移调度 (请求合并、失败重试、scope 共享、拒绝/取消不卡 `scheduled` 标志)」都有对应用例执行并通过。
