# 纯 JVM 套件验证 · 流 32 (MainViewModelActionsTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-34`。
> **验证对象是当时的工作树** (170 个文件有未提交改动, `ServerDeleter.kt` 与 `MainViewModelActionsTest.kt` 都在其中)。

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
生产源、测试源与 stub 放在**同一次编译调用**里 (同模块, `internal` 可见, 无需 friend-paths)。

运行参数: `java -cp out:<同一测试 classpath>:kotlin-reflect org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.viewmodel.MainViewModelActionsTest`
(`kotlin-reflect` 只在运行期需要: mockito-kotlin 的 `getArgument<T>()` 会调 `KClass.isValue`。)

## Suite

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.viewmodel.MainViewModelActionsTest` (12 个 `@Test`) | 见下 | JDK + kotlin-stdlib + coroutines(-test) + JUnit4 + Mockito(5 inline mock maker) |

真实生产源 (原文件, 未复制未改动):
`ui/viewmodel/{MainViewModel,MainViewModelNetwork,MainViewModelSession,ConnectingStatus}.kt`,
`ui/StatusDisplay.kt`, `ui/component/ByteSizeText.kt`,
`domain/model/DomainModels.kt`, `domain/obs/{LogLevel,LogLine,AppLogHub,AppMetrics}.kt`,
`domain/repository/{ServerStore,LastServerStore}.kt`, `domain/usecase/{ServerRepository,ServerDeleter,ServerDeletionPlan}.kt`。
测试侧真实源: `MainViewModelActionsTest.kt` 与 `testing/{MainDispatcherRule,TestScopeWait,ViewModelTestSupport,Wait}.kt`。

Stub (全部在仓库外, 每个都有原因; 生产文件一个都没被替换):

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

| 套件 | 编译 (当前工作树, 真实源) | 编译 (补充实验, 见 Failures) | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|---|
| `MainViewModelActionsTest` | **FAIL** — 1 个编译错误 | OK | 12 (`@Test` 清点 = JUnit 执行数) | 0 | 0 | 0 | 真实源: **未执行**; 补充实验: **PASS** `OK (12 tests)` |

**主结果 (真实源): 编译失败, 0 个用例执行。** 唯一错误见 Failures。
补充实验 (把 `ServerDeleter` 的**临时副本**改成显式 `: Unit` 返回类型后重编重跑): 12/12 全绿, 说明编译断点之后没有隐藏的运行时失败。

## Failures

首个 (也是唯一一个) 失败, 真实源编译:

```
app/src/test/java/cn/srv0/sshinjector/ui/viewmodel/MainViewModelActionsTest.kt:322:56: error: argument type mismatch: actual type is 'Unit', but 'Nothing?' was expected.
                    onBlocking { delete(1L) } doReturn Unit
                                                       ^^^^
```

**根因**: 工作树里未提交的 `domain/usecase/ServerDeleter.kt:60` 是表达式体函数 `suspend fun delete(id: Long) = ...`,
末尾表达式是 `clearFailure?.let { throw it }` (`let` 返回 `Nothing`, 可空链 → `Nothing?`), 所以 `delete` 的推断返回类型是
**`Nothing?`** 而不是 `Unit`。独立探针确认 (同一编译器/同一源):
`val asUnit: Unit = d.delete(1L)` → `initializer type mismatch: expected 'Unit', actual 'Nothing?'`。
测试用 `onBlocking { delete(1L) } doReturn Unit` 需要 `OngoingStubbing<Unit>`, 于是类型不匹配。
该行测试代码与 HEAD 一致 (HEAD 第 326 行, 现在 322 行只因删了几个 import); HEAD 的 `ServerDeleter` 以
`clearLastServerId()` 收尾 (返回 `Unit`) 所以此前能编译。**这是工作树的跨文件类型回归, 不是测试写错。**

**补充实验** (仓库未被改动): 把 `ServerDeleter.kt` 复制到产物目录, 只把
`suspend fun delete(id: Long) =` 改成 `suspend fun delete(id: Long): Unit =`, 其余逐字节相同, 再编译运行:
`OK (12 tests)`, 退出码 0, 0 失败/0 错误/0 跳过。

## Limitations

- **工作树处于波次中途**: 170 个文件有未提交改动, `ServerDeleter.kt` 与 `MainViewModelActionsTest.kt` 都在改; 本报告只代表验证时刻的状态, 不是 HEAD。
- **Android 面是手写 stub**, 不是真实 `android.jar`/mockable jar: 只能证明"在这些签名下 Mockito 交互与断言成立", 不能证明真实 Android 实现语义 (例如 `VpnService.prepare` 的真实行为)。
- `ViewModel`/`viewModelScope` 是 stub (`SupervisorJob + Dispatchers.Main.immediate`), 不是 androidx 实现; `R` 的 id 是任意但互不相同的整数, 文案断言只验证"同一个 id 前后一致", 不验证真实资源值。
- `VpnController` 被 stub: 只覆盖 MainViewModel 用到的成员; 它背后的真实编排 (连接状态机/重连) 不在本套件验证范围内。
- `kotlin-reflect` 用的是缓存里的 **2.3.20** (没有 2.4.20), 只为运行期 mockito-kotlin 的 `getArgument<T>()` 服务; 不参与生产代码。
- 未运行 Gradle `testDebugUnitTest`: 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试、ktlint/detekt/lint 门禁, 也不代表全仓其余 900+ 用例。
- Mockito 的静态 mock 是**线程作用域**的; 本套件都在 JUnit 测试线程上调用, 与真实测试环境一致。
- 补充实验编译的是**临时副本** (`ServerDeleter` 显式 `: Unit`), 不是仓库文件; 它只用于区分"一个编译断点"与"隐藏的运行时失败"。

## 结论

- `MainViewModelActionsTest` 对**当前工作树**: **FAIL** (编译失败, 0/12 执行)。
- 唯一阻塞点: `ServerDeleter.delete` 的推断返回类型是 `Nothing?` (工作树改动所致), 与测试的 `doReturn Unit` 不兼容。
- 补充实验 (临时副本显式 `: Unit`): **PASS 12/12**, 没有其它失败。
- **真实 bug: 是** (编译期类型回归, 不是运行时行为 bug): 修法应是为 `ServerDeleter.delete` 显式声明 `: Unit`
  (或让末尾表达式以 `Unit` 收尾), 而不是改测试。
