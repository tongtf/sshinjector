# 纯 JVM 套件验证 · 流 224 (ServerDeleterTest / DomainStatsStoreTest / ProxyExitRepositoryImplTest)

> 2026-12-23 安全/性能波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-4`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (与 `app/build.gradle.kts` 一致) |
| 协程测试 | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` | 1.10.1 (缓存中唯一版本) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 注入注解 | `javax.inject:javax.inject` (生产代码的 `@Inject`/`@Singleton`) | 1 |
| Room 注解 | `androidx.room:room-common-jvm` (只提供 `@Dao`/`@Entity` 等注解) | 2.8.4 |
| AndroidX 注解 | `androidx.annotation:annotation-jvm` (`@StringRes`) | 1.9.1 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`
(缺 coroutines 时编译器直接 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`)。
`kotlin-reflect 2.4.20` **不在缓存里**, 但本轮编译/运行都没有用到它。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`。
每个套件把**生产源与测试源放在同一次编译调用**里, 因此 `internal` 声明 (如
`DomainStatsStore.trimNowForTest`、`AppLogHub.resetForTest`) 天然可见, 不需要
`-Xfriend-paths`。没有使用 `-opt-in`, 三个套件都无 opt-in 需求。

## Suites

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.usecase.ServerDeleterTest` | `domain/usecase/ServerDeleter.kt`, `ServerDeletionPlan.kt`, `ServerRepository.kt` (typealias), `domain/repository/ServerStore.kt`, `LastServerStore.kt`, `domain/model/DomainModels.kt` (`ServerConfig`/`WhitelistApp`) | kotlinx-coroutines (core + test), `javax.inject`, JUnit; `DomainModels.kt` 还依赖生成的 `R` (见 stub) |
| `cn.srv0.sshinjector.domain.vpn.DomainStatsStoreTest` | `domain/vpn/DomainStatsStore.kt` (含 `CloseKind`/`DomainStatSnapshot`) | 仅 JDK + kotlinx-coroutines (core + test) + `javax.inject` + JUnit |
| `cn.srv0.sshinjector.data.repository.ProxyExitRepositoryImplTest` | `data/repository/ProxyExitRepositoryImpl.kt`, `data/local/dao/Daos.kt` (`ProxyExitDao`), `data/local/entity/Entities.kt` (`ProxyExitEntity` 等), `domain/obs/{AppLogHub,AppMetrics,LogLevel,LogLine}.kt`, `domain/repository/ProxyExitStore.kt`, `domain/vpn/exit/{ProxyExit,ExitId}.kt` | kotlinx-coroutines (core + test), Room 注解 jar, `javax.inject`, JUnit; `ProxyExitRepositoryImpl.kt` 还引用 `VpnController` (见 stub) |

最小 stub (都在仓库外的临时目录, 未改动任何真实文件):

1. `cn.srv0.sshinjector.R` — Android 资源编译器生成的类, 源码树里不存在。
   `DomainModels.kt` 的 `HealthStep`/`ConnectStage` 引用 13 个 `R.string.*` id,
   stub 只声明这 13 个 `Int` 常量。没有真实资源。
2. `cn.srv0.sshinjector.domain.usecase.VpnController` — 真实类依赖
   `VpnService`/`Context`/JSch 等 Android 面。`ProxyExitRepositoryImpl.reportExitMutationFailure`
   只用到静态 `appLogThrottled(message, windowMs, level, throttleKey)`,
   stub 只提供这个方法并**转发到真实的 `AppLogHub.appLogThrottled`** ——
   被测的节流窗口与日志环行为仍是生产代码, stub 只切断 Android 编排层。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ServerDeleterTest` | OK | 13 | 0 | 0 | 0 | PASS — `OK (13 tests)`, 0.07s |
| `DomainStatsStoreTest` | OK | 26 | 0 | 0 | 0 | PASS — `OK (26 tests)`, 0.084s |
| `ProxyExitRepositoryImplTest` | OK | 25 | 0 | 0 | 0 | PASS — `OK (25 tests)`, 0.063s |
| 合计 | 3/3 OK | 64 | 0 | 0 | 0 | 全部 PASS |

用例数按 `@Test` 注解清点 (13 / 26 / 25) 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`,
没有动态过滤, 没有跳过。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。`DomainStatsStoreTest` 的
  并发用例 (8 线程 × 200 次) 在桌面 JVM 上验证了无丢更新, 但不覆盖 armeabi-v7a 上 32 位 `long`
  撕裂等设备侧特性; Room 的 SQL 语义完全没跑。
- **最小闭包, 不是完整模块**: 只编译每个套件真正依赖的源文件, 没有 Hilt/KSP/Room 代码生成,
  `ProxyExitDao`/`ProxyExitEntity` 只对着注解 jar 编译 (测试用手写假 DAO, 不启动 Room)。
- **两个 stub 的边界**: `R` 只有 13 个 id 常量; `VpnController` 只有日志转发器。
  `ProxyExitRepositoryImplTest` 因此验证的是仓储层 + 真实 `AppLogHub` 节流, 不验证任何
  `VpnController` 编排行为。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、
  变异测试, 也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余 900+ 用例。
- 协程用 1.10.1 (项目版本; 缓存中没有 1.10.2 的 `kotlinx-coroutines-test`)。

## 结论

- `ServerDeleterTest`: **PASS** (13/13)。
- `DomainStatsStoreTest`: **PASS** (26/26)。
- `ProxyExitRepositoryImplTest`: **PASS** (25/25)。
- 本轮**未发现真实 bug**: 三个套件对当前源码全绿, 无断言失败、无异常。
