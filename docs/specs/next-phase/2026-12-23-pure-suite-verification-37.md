# 纯 JVM 套件验证 · 流 36 (ServerRepositoryTest / ProxyExitRepositoryImplTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-36`
> (`run.sh` 可复现整轮: 两次编译 + 两次 JUnit 运行)。
> 工作树是脏的 (其它流并发编辑): 本轮针对运行时刻的真实工作树编译, 未复用 `app/build` 的任何编译产物。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 (与 `app/build.gradle.kts` 一致) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mocking (仅套件 1) | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` (inline mock maker) | 5.12.0 / 5.4.0 |
| Mocking 传递依赖 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent`, `org.objenesis:objenesis`, `org.jetbrains.kotlin:kotlin-reflect` | 1.14.15 / 1.14.15, 3.3, 2.3.20 |
| 注入注解 | `javax.inject:javax.inject` (生产代码的 `@Inject`/`@Singleton`) | 1 |
| Room 注解 | `androidx.room:room-common-jvm` (只提供 `@Dao`/`@Entity` 等注解) | 2.8.4 |
| AndroidX 注解 | `androidx.annotation:annotation-jvm` (`@StringRes`) | 1.9.1 |
| Android API | `platforms/android-37.0/android.jar` (compileSdk 37, 平台 stub jar, 与 Gradle 单测同款) | 37.0 |
| 资源符号 | 上一次 AGP 构建的 `R.jar` (`app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`) | AGP 9.3.1 产物 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 13.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`。
每个套件独立编译一次 (生产源与测试源在同一次调用里, 所以 `internal` 声明天然可见, 不需要 `-Xfriend-paths`):

- 套件 1 编译退出码 **0**, 产出 **78** 个 `.class`;
- 套件 2 编译退出码 **0**, 产出 **61** 个 `.class`;
  两次编译均无 Kotlin 警告。

运行方式: `java -ea [-XX:+EnableDynamicAgentLoading] -cp <classes:libs> org.junit.runner.JUnitCore <测试类>`
(`-ea` 对齐 Gradle `Test` 默认开启断言; `-XX:+EnableDynamicAgentLoading` 是 JDK 17 上 Mockito inline mock maker
自挂 agent 所需, JVM 会打印一行 "Sharing is only supported for boot loader classes" 提示, 不是失败)。

## Suites

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.usecase.ServerRepositoryTest` | `data/repository/ServerRepositoryImpl.kt`, `domain/repository/ServerStore.kt`, `domain/usecase/ServerRepository.kt` (typealias), `domain/model/DomainModels.kt` (`ServerConfig`/`WhitelistApp`), `data/local/dao/Daos.kt` (`ServerDao`/`WhitelistDao`), `data/local/entity/Entities.kt` (`ServerEntity`/`WhitelistAppEntity`/`DnsMode`), `data/remote/ssh/CredentialCrypto.kt`, `data/remote/ssh/AesGcmCipher.kt`; 基建 `testing/MainDispatcherRule.kt` | kotlinx-coroutines (core + test), Mockito(kotlin), Room 注解, `javax.inject`, JUnit; `android.jar` 供 `org.json.JSONArray` 与 `android.security.keystore.*` 编译; `DomainModels.kt` 还依赖生成的 `R` |
| `cn.srv0.sshinjector.data.repository.ProxyExitRepositoryImplTest` | `data/repository/ProxyExitRepositoryImpl.kt`, `data/local/dao/Daos.kt` (`ProxyExitDao`), `data/local/entity/Entities.kt` (`ProxyExitEntity`), `domain/obs/{AppLogHub,AppMetrics,LogLevel,LogLine}.kt`, `domain/repository/ProxyExitStore.kt`, `domain/vpn/exit/{ProxyExit,ExitId}.kt` | kotlinx-coroutines (core + test), Room 注解, `javax.inject`, JUnit; `ProxyExitRepositoryImpl.kt` 还引用 `VpnController` (见 stub) |

最小 stub (都在仓库外的临时目录, 未改动任何真实文件):

1. `cn.srv0.sshinjector.domain.usecase.VpnController` — 真实类是 VPN 编排器 (`VpnService`/`Context`/JSch/
   `ParcelFileDescriptor`…)。`ProxyExitRepositoryImpl.reportExitMutationFailure` 只用到静态
   `appLogThrottled(message, windowMs, level, throttleKey)`, stub **只提供该日志门面** (签名与默认值逐字复制自
   真实 companion, `windowMs` 默认仍是 `AppLogHub.APP_LOG_THROTTLE_MS`) 并**转发到真实的 `AppLogHub.appLogThrottled`**。
   被测的节流窗口/静态节流键/日志环行为全部是生产代码, stub 只切断 Android 编排层。

`R.jar` 不是 stub: 它是上一次 AGP 构建真实生成的资源类, 只为 `DomainModels.kt` 里 13 个 `@StringRes` id 参与编译
(无资源处理步骤, 可能相对当前 `res/` 陈旧, 与两个套件的断言无关)。
`android.jar` 是平台空壳: 运行期没有任何真实 Android API 被调用 —— 套件 1 的 DAO 与 `CredentialCrypto` 都是 Mockito mock
(其构造函数里的 Android Keystore 访问从不执行), 套件 2 完全不用 Mockito, 用手写假 DAO。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ServerRepositoryTest` | OK (exit 0) | 18 | 0 | 0 | 0 | PASS — `OK (18 tests)`, 1.376s; 复跑 3 次全绿 (1.267s / 1.114s / 1.273s) |
| `ProxyExitRepositoryImplTest` | OK (exit 0) | 25 | 0 | 0 | 0 | PASS — `OK (25 tests)`, 0.106s; 复跑 3 次全绿 (0.18s / 0.187s / 0.205s) |
| 合计 | 2/2 OK | 43 | 0 | 0 | 0 | 全部 PASS (每个套件 4/4 轮全绿) |

用例数按 `@Test` 注解清点 (18 / 25) 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有跳过。

## Failures

无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

(过程记录: 本轮第一次运行时套件 1 的 18 个用例全部在 `setUp` 报
`MockitoInitializationException: Could not initialize inline Byte Buddy mock maker … NoClassDefFoundError: net/bytebuddy/agent/ByteBuddyAgent`
—— 这是我手工拼的运行期 classpath 漏了 `byte-buddy-agent`, 属于装配错误, 不是被测代码或测试失败; 补上后 18/18 通过。
套件 2 在第一次运行时就 25/25 通过。)

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。`android.jar` 只是平台空壳,
  没有 Robolectric; 任何真实 Android API 调用都会抛 `Stub!`, 本轮没有任何路径触达它们。
- **最小闭包, 不是完整模块**: 只编译每个套件真正依赖的源文件 (上表), 没有 Hilt/KSP/Room 代码生成;
  `ServerDao`/`WhitelistDao`/`ProxyExitDao` 只对着注解 jar 编译, 测试用 Mockito mock 或手写假 DAO, 不启动 Room,
  因此 **不验证 SQL 语义** (变量上限切批之外的一切, 如唯一索引/外键级联/ORDER BY, 由 instrumented 回归负责)。
- **唯一 stub 的边界**: `VpnController` 只有日志转发器; 本轮验证的是仓储层 + 真实 `AppLogHub` 节流,
  不验证任何 `VpnController` 编排行为。
- **`R.jar` 是旧的构建产物**, 不是从当前 `res/` 重新生成 (没有 aapt2 步骤); 它只服务 `DomainModels.kt` 的注解常量。
- **`kotlin-reflect` 版本错位**: 缓存里只有 2.3.20 而 stdlib 是 2.4.20。它是 Mockito/Kotlin 机制运行时所需,
  实测全绿, 但这不是 Gradle 实际解析出的组合。
- **Mockito inline mock maker** 靠 JDK 17 的动态 agent 自附加; 换 JDK (21+) 或换成 subclass mock maker 都需要重新验证。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试,
  也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余 900+ 用例。
- 两个套件都不是并发压力测试 (套件 1 的 `runTest` 走虚拟时钟, 生产代码的 `Dispatchers.IO` 是真线程);
  4 轮全绿是稳定性证据, 不是无偶发性的证明。
- 工作树是脏的且其它流在并发编辑; 本结论只对应本轮运行时刻的文件内容
  (`ServerRepositoryTest.kt` 12:46、`ServerRepositoryImpl.kt` 12-22 23:39、`ProxyExitRepositoryImpl.kt` 12-22 22:49 的版本)。

## 结论

- `ServerRepositoryTest`: **PASS** (18/18, 4/4 轮)。
- `ProxyExitRepositoryImplTest`: **PASS** (25/25, 4/4 轮)。
- 本轮**未发现真实 bug**: 两个套件对当前工作树源码全绿, 无断言失败、无异常。
