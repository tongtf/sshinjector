# 纯 JVM 套件验证 · 流 90 (`KnownHostsHostKeyRepositoryTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-90`
> (编译输出、stub、`run.sh`、`full.log` 都在那里)。工作树基线: `391efd8` + 本波次未提交改动。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock 框架 | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mock 运行时 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| SSH | `com.github.mwiede:jsch` | 2.28.7 |
| 注解 | `com.google.dagger:dagger` / `hilt-core` / `javax.inject:javax.inject` | 2.60.1 / 2.60.1 / 1 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <…> -d <out>`, 分两趟 (同一编译器):
1. **stub 趟** = 手写 stub + 真实 `domain/obs` 源码 (`LogLevel.kt` / `LogLine.kt` / `AppMetrics.kt` / `AppLogHub.kt`);
2. **主趟** = 7 个真实主源码文件 + 测试源 (classpath 最前是第 1 趟的输出, 使 stub 覆盖同名类)。

两趟编译退出码均为 0, **无任何编译警告**。

运行方式:
```
java -cp <main-classes:stub-classes:依赖…> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.data.remote.ssh.KnownHostsHostKeyRepositoryTest
```
(测试全部基于 `TemporaryFolder`, 不依赖 cwd。)

### Stubs (全部最小化, 只存在于仓库外临时目录)

| Stub | 原因 |
|---|---|
| `android.util.Log` (d/i/w/e 的 `(tag,msg)` 与 `(tag,msg,throwable)` 重载, 全部 no-op) | Android 框架类不在 JVM 上; 被测代码只在迁移/原子写回退/类型旁路表等路径写 logcat |
| `android.content.Context` (仅 `abstract val filesDir: File`) | 测试用 Mockito mock 它并把 `filesDir` 打桩到 `TemporaryFolder`; 不需要真实 Android 运行时 |
| `dagger.hilt.android.qualifiers.ApplicationContext` (注解) | 真实定义在 hilt-android AAR 里; 只是构造参数的限定符 |
| `cn.srv0.sshinjector.domain.usecase.VpnController` (仅 companion 的 `appLog` / `appLogThrottled`) | 真实类是 Android/Hilt 编排层; 这里只用到静态日志出口。stub **转发到真实的 `AppLogHub`** (节流窗口/审计环仍是生产代码), 其余成员不在本验证范围 |

`dagger.Module` / `dagger.Provides` / `dagger.hilt.InstallIn` / `dagger.hilt.components.SingletonComponent` /
`javax.inject.Qualifier` 没有手写 stub, 直接用缓存里的真实 `dagger-2.60.1.jar` / `hilt-core-2.60.1.jar` /
`javax.inject-1.jar`。

### 迁移 scope 的处理 (本轮源码现状)

`KnownHostsManager` 的 `@Inject` 构造现在要求 `@KnownHostsMigrationScope CoroutineScope`
(`KnownHostsMigrator.kt` 里的 Hilt 模块提供进程级单例)。测试没有 Hilt 运行时, 因此用的是源码里
**特意保留的 internal 测试构造**:

- `internal constructor(context: Context)` — 本套件用的就是这个 (`KnownHostsManager(context)`),
  内部包一个 `CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)`, 迁移同步执行, 与迁移前行为一致;
- `internal constructor(context: Context, migrationDispatcher: CoroutineDispatcher)` — 给需要虚拟时间的测试
  (本套件未用)。

`KnownHostsMigrator` 本身**不创建** scope (只使用传入的), 所以这些测试构造只是测试夹具, 不是被测生产路径;
真正"Hilt 注入的进程级单例"接线 (Hilt 模块) 不在本 JVM 验证范围内。

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.KnownHostsHostKeyRepositoryTest` | `KnownHostsHostKeyRepository.kt` (JSch `HostKeyRepository` 适配器: check 返回值矩阵 / 首连确认 / DB↔文件回填 heal 归因 / 并发回填) | JUnit4 + `TemporaryFolder`, Mockito(-Kotlin), kotlinx-coroutines (core + test), JSch, `javax.inject`, 以及被测的真实协作类 |

参与编译的真实源码 (7 个主文件 + 4 个 obs 文件 + 1 个测试文件):

- `data/remote/ssh/KnownHostsHostKeyRepository.kt`
- `data/remote/ssh/JschKnownHosts.kt` (`KnownHostsManager` / `StoredFingerprint` / 原子写 / 标准+旧版指纹)
- `data/remote/ssh/KnownHostsMigrator.kt` (`KnownHostsMigrator` / Hilt 迁移模块 / v1→v2 解析)
- `data/remote/ssh/KnownHostsV2Codec.kt`
- `data/remote/ssh/HostKeyTrustCoordinator.kt` + `HostKeyTrustAnswer.kt`
- `domain/vpn/HostKeyTrustDecision.kt` (`decideHostKeyTrust` 判定核心)
- `domain/obs/LogLevel.kt` / `LogLine.kt` / `AppMetrics.kt` / `AppLogHub.kt`
- `app/src/test/java/…/KnownHostsHostKeyRepositoryTest.kt`

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `KnownHostsHostKeyRepositoryTest` | OK (两趟均 exit 0, 无警告) | 31 | 0 | 0 | 0 | PASS — `OK (31 tests)` |

- 首跑 (冷): 1.931s; 复跑 3 次: 1.335s / 1.261s / 1.349s, **四次全是 `OK (31 tests)`**。
- 用例数按 `@Test` 注解清点 = 31, 与 JUnit 实际执行数 (31 个点, 无 `S`/`F`/`E` 标记) 一致。
  文件里没有 `@Ignore`、没有 `Assume.`。
- 覆盖点包括: check 的 OK/CHANGED/NOT_INCLUDED 矩阵、旧版非标指纹兼容、v1 存量记录不重新 TOFU、
  标准指纹格式、host:port 绑定、空 `getHostKey`、首次信任日志、不可读文件 fail closed、
  heal 的各归因分支 (不同指纹 / 损坏行 / 仍未写入 / 同指纹带填充 / 同指纹带空白 / 重查失败)、
  以及并发 heal (两个 check 同时回填, 文件锁内只写一次、只记一条 INFO)。
- 唯一 stderr 输出是 Mockito inline mock maker 在 JDK 17 上自附加 agent 的
  `OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes…`, 不影响结果。

## Failures

无。31 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 macOS JDK 17.0.20.1 上运行, 不是 Android 运行时; `android.util.Log` 是 no-op stub,
  `Context` 是 stub 且被 Mockito mock。Android 平台的 `File`/`Files.move(ATOMIC_MOVE)` 语义差异不在本轮覆盖内。
- **迁移 scope 的 Hilt 接线未验证**: 测试走 `KnownHostsManager(context)` 的 internal 测试构造
  (Unconfined, 迁移同步执行); 生产 `@KnownHostsMigrationScope` 进程级单例的注入、生命周期与
  "刻意不取消"语义只由 `KnownHostsMigrationScopeSourceGuardTest` / `KnownHostsManagerTest` 等其它套件覆盖,
  本套件不涉及。
- **`VpnController` 是 stub**: 只保留日志出口两个签名 (转发真实 `AppLogHub`); 真实 `VpnController` 的
  Android/Hilt 编排、日志默认参数以外的行为均未编译/未验证。
- **只验证这一个套件**: 不代表全仓其余用例; 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging`
  输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁。
- 并发 heal 用例靠 mock 闩锁钉住交错 (有界 10s 等待), 不是压力测试; 真正的并发回归仍需 Gradle 全量跑。
- `heal write failure …` 用例在 root 环境下会提前返回 (无法注入写失败); 本轮以非 root 运行, 断言全部执行。

## 结论

- `KnownHostsHostKeyRepositoryTest`: **PASS (31/31)**, 四次运行全部通过。
- 本轮**未发现真实 bug**: 被测的 known_hosts 仓库/回填/并发路径在当前源码 (含迁移 scope 改造) 上全绿,
  无断言失败、无异常。
