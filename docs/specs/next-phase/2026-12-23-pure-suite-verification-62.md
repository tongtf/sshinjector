# 纯 JVM 套件验证 · 流 L36 (MainViewModelActionsTest)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-62`。
> **验证对象是当前工作树, 不是 HEAD** (`git status --porcelain` 在验证时共 314 项: 174 `M` / 1 `D` / 139 `??`)。
> 被测闭包共 21 个源文件, 编译前与运行后的 md5 逐一比对完全一致 (见「Limitations」), 所以本报告代表同一个验证时刻。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock 框架 | `org.mockito:mockito-core` + `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mock 运行时 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| 注解 | `javax.inject:javax.inject` | 1 |
| 测试运行期反射 | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存里没有 2.4.20) |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:coroutines:junit:hamcrest:mockito:mockito-kotlin:byte-buddy:byte-buddy-agent:objenesis:inject> -d <out>`。
生产源、测试源与 stub 放在**同一次编译调用**里 (同模块, `internal` 可见, 无需 friend-paths), 分三阶段:
① `android.content.Context` Kotlin stub; ② `android.net.VpnService` Java stub (依赖 ①);
③ 其余全部源文件。**退出码 0, 编译日志 0 字节, 无任何警告**, 产出 152 个 `.class`。

运行参数: `java -cp out-real:<同一测试 classpath>:kotlin-reflect org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.viewmodel.MainViewModelActionsTest`
(`kotlin-reflect` 只在运行期需要: mockito-kotlin 的 `getArgument<T>()` 会调 `KClass.isValue`。)

## Suite

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.viewmodel.MainViewModelActionsTest` (12 个 `@Test`, JUnit 实际执行 12) | 见下 | JDK + kotlin-stdlib + coroutines(-test) + JUnit4 + Mockito (5.x inline mock maker) |

真实生产源 (原文件, 未复制未改动, 共 16 个):
`ui/viewmodel/{MainViewModel,MainViewModelNetwork,MainViewModelSession,ConnectingStatus}.kt`,
`ui/StatusDisplay.kt`, `ui/component/ByteSizeText.kt`,
`domain/model/DomainModels.kt`, `domain/obs/{LogLevel,LogLine,AppLogHub,AppMetrics}.kt`,
`domain/repository/{ServerStore,LastServerStore}.kt`, `domain/usecase/{ServerRepository,ServerDeleter,ServerDeletionPlan}.kt`。
测试侧真实源 (5 个): `MainViewModelActionsTest.kt` 与 `testing/{MainDispatcherRule,TestScopeWait,ViewModelTestSupport,Wait}.kt`。

Stub (全部在仓库外, 每个都有原因; 生产文件一个都没被替换, 共 18 个文件 = 17 Kotlin + 1 Java):

| Stub | 代替 | 原因 |
|---|---|---|
| `android.content.{Context,Intent,ComponentName}` / `android.net.{ConnectivityManager,Network,NetworkCapabilities,VpnService}` / `android.net.wifi.{WifiManager,WifiInfo}` / `android.os.{Build,Debug,SystemClock,Process}` / `android.util.Log` | Android SDK 类 | 纯 JVM 环境没有 Android 运行时; 被 Mockito mock 的只有实例方法 |
| `androidx.lifecycle.ViewModel` + `viewModelScope` | androidx lifecycle-viewmodel(-ktx) | 只依赖 `SupervisorJob + Dispatchers.Main.immediate`, 每个实例缓存一个 scope (与真实语义一致) |
| `androidx.annotation.StringRes`, `dagger.hilt.android.lifecycle.HiltViewModel`, `dagger.hilt.android.qualifiers.ApplicationContext` | 注解 | 编译期标记, 无行为 |
| `cn.srv0.sshinjector.R` | 生成资源类 | 只含闭包引用的 27 个 `R.string` id, 互不相同 |
| `cn.srv0.sshinjector.BuildConfig` | 生成构建配置 | `DEBUG = false` |
| `domain.vpn.DNS_MODE_{REMOTE,SYSTEM,WHITELIST,DOMAIN_SPLIT,COUNT}` | `DnsTransportPolicy.kt` 顶部常量 | 该文件还引用 `DnsInterceptor`, 与 MainViewModel 无关 |
| `domain.usecase.VpnController` | 真实控制器 | 测试只 mock 它; companion 日志壳**逐字转发到真实 `AppLogHub`** (与生产转发体相同), 所以日志断言走真实管道 |
| `data.local.preferences.SettingsDataStore` | 真实 DataStore 类 | 只保留 `dnsMode: Flow<Int>` 与 `setDnsMode` |
| `data.remote.ssh.{PendingHostKeyTrust,HostKeyTrustGate}` | 主机密钥信任闸门 | 本套件不触达, 只保留 MainViewModel 委托的 4 个方法 |
| `vpn.SshVpnService` | 真实前台服务 | 只保留 5 个 action/extra 常量 (值与生产一致) 与 `Class` token |
| `vpn.VpnNetworkMonitor` | 服务侧网络监听 | 只保留 companion 的 `physicalNetworkState: StateFlow` |

`VpnService` 的 stub 特意写成 **Java** 类 (其余是 Kotlin): Kotlin companion `@JvmStatic` 的调用点编译成
`invokevirtual VpnService$Companion.prepare`, 而真实 SDK 是 `invokestatic`; 只有真静态方法才能被
`Mockito.mockStatic` 拦截 (Kotlin stub 下该用例必红, 属 harness 假阴性, 已排除)。

## Results

| 套件 | 编译 (当前工作树, 真实源) | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `MainViewModelActionsTest` | **OK** (exit 0, 无警告) | 12 | 0 | 0 | 0 | **PASS** — `OK (12 tests)`, 连跑两次 (2.359s / 2.183s) 均 exit 0 |

- 用例数按 `@Test` 注解清点 = **12**, JUnit 实际执行数同样是 12 (无 `@Ignore`、无 `Assume.`, 输出里没有 `S` 标记)。
- 两次运行都是同样的 12 个点 (`.`), 没有 `F`/`E`。
- 运行日志里唯一的额外输出是 JVM 的
  `OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes ...`,
  由 appended boot classpath 引起, 与被测代码无关。

## Failures

无。12 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

对照: 上一份报告 (#34) 记录的唯一阻塞点
`MainViewModelActionsTest.kt:322:56: error: argument type mismatch: actual type is 'Unit', but 'Nothing?' was expected.`
在当前工作树**已不复现**。该行 (`onBlocking { delete(1L) } doReturn Unit`) 本身未变, 变的是 `ServerDeleter.delete`:
现在是块体 `suspend fun delete(id: Long) { ... }` → 推断返回类型 `Unit` (不再是末尾 `Nothing?` 表达式体)。

## Limitations

- **工作树处于波次中途**: 验证时 `git status --porcelain` = 314 项 (174 `M` / 1 `D` / 139 `??`)。本报告只代表验证时刻的工作树, 不是 HEAD。
  为证明"同一时刻", 21 个闭包文件在编译前记录 md5、在测试运行后重新比对, 完全一致 (期间没有别的流改动它们)。
- **Android 面是手写 stub**, 不是真实 `android.jar`/mockable jar: 只能证明"在这些签名下 Mockito 交互与断言成立", 不能证明真实 Android 实现语义 (例如 `VpnService.prepare` 的真实行为)。
- `ViewModel`/`viewModelScope` 是 stub (`SupervisorJob + Dispatchers.Main.immediate`), 不是 androidx 实现; `R` 的 id 是任意但互不相同的整数, 文案断言只验证"同一个 id 前后一致", 不验证真实资源值。
- `VpnController` 被 stub: 只覆盖 MainViewModel 用到的成员; 它背后的真实编排 (连接状态机/重连) 不在本套件验证范围内。
- `kotlin-reflect` 用的是缓存里的 **2.3.20** (没有 2.4.20), 只为运行期 mockito-kotlin 的 `getArgument<T>()` 服务; 不参与生产代码。
- 未运行 Gradle `testDebugUnitTest`: 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试、ktlint/detekt/lint 门禁, 也不代表全仓其余 900+ 用例。
- Mockito 的静态 mock 是**线程作用域**的; 本套件都在 JUnit 测试线程上调用, 与真实测试环境一致。
- 编译器是 `K2JVMCompiler` 直接调用 (非 Gradle 增量编译), 未启用项目里的全部编译参数。

## Supersedes

**是, 本报告取代 #34 (`docs/specs/next-phase/2026-12-23-pure-suite-verification-34.md`)。**

理由: #34 的结论 (FAIL · 0/12) 完全建立在当时工作树的 `ServerDeleter.delete` 推断返回类型为 `Nothing?` 之上;
#34 自己也给出了补充实验 (`: Unit` 临时副本 → 12/12 全绿)。之后 `ServerDeleter.kt` (mtime 15:31, #34 写于 15:19)
把该函数改成块体 `suspend fun delete(id: Long) { ... }`, 返回类型因此是 `Unit`:
真实源现在能编译, 12/12 全绿。所以 #34 的"未执行 + 潜在运行时失败未知"这一缺口已被本报告关闭;
它记录的编译错误对当时的工作树仍然准确, 但不再是当前结论。

## 结论

- `MainViewModelActionsTest` 对**当前工作树**: **PASS 12/12** (exit 0, 0 失败/0 错误/0 跳过, 连跑两次一致)。
- 编译成功, 无警告; 没有 stub 之外的源码改动, 没有跳过的用例。
- **未发现真实 bug**: #34 指出的 `ServerDeleter.delete` 返回类型回归在当前工作树已消失 (现为 `Unit`), 本套件没有暴露其它问题。
