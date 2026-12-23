# 纯 JVM 套件验证 · 流 L58 (`AppUidResolverTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-76`。
> 源码快照: 2026-12-23T08:25:29Z 拷到 `src/` (HEAD `391efd8`):
> `AppUidResolver.kt` = `31c00a30…b0ebf`, `ConnectivityAppUidResolver.kt` = `ee82287d…43e25`,
> `LogLevel.kt` = `ff86c1f6…5071a`, `AppUidResolverTest.kt` = `0741a350…6a5c3`,
> `testing/Wait.kt` = `1e813c05…3a1` (验证期间仓库仍被其它流并发修改, 结果只对该快照负责)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 反射 (仅运行期, mockito-kotlin 的 `mock<T>()`/matcher 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存中最高版本) |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 1.14.15 / 3.3 |
| 注入/DI 注解 | `javax.inject:javax.inject` / `com.google.dagger:dagger` / `hilt-core` / `hilt-android` (AAR classes) | 1 / 2.60.1 / 2.60.1 / 2.60.1 |
| Android API stub | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | 对应 compileSdk 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译/运行参数 (三段, 类路径用 shell 数组拼接而非字符串拼接):

1. **生产源编译** → `out-main/`:
   `K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -classpath <LIBS> -d out-main src/main/{AppUidResolver,ConnectivityAppUidResolver,LogLevel}.kt stubs/VpnControllerLogFacade.kt`
2. **测试源编译** → `out-test/`:
   `K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -Xfriend-paths=out-main -classpath out-main:<LIBS> -d out-test src/test/{AppUidResolverTest,Wait}.kt`
   (`-Xfriend-paths` 等价于 Gradle 同模块测试对 `internal` 声明的可见性: 本套件用到 `ConnectivityAppUidResolver.resolveOnce`、`ConnectivityAppUidResolver.PendingUidRequest`、`DisableWindow` 等 `internal` 成员。)
3. **运行**:
   `java -cp runtime-stubs:out-test:out-main:<LIBS>:kotlin-reflect.jar org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.AppUidResolverTest`

**两处 stub** (不替代任何被测逻辑):

- `cn.srv0.sshinjector.domain.usecase.VpnController` **日志门面替身** (`stubs/VpnControllerLogFacade.kt`): 真实 `VpnController` 是 500+ 行的会话编排器, 闭包里拖着 DnsInterceptor/TunnelManager/Room/Hilt; 本套件只触达它的 companion `appLogThrottled(...)` (被 `ConnectivityAppUidResolver.disable()` 在 `SecurityException` 窗口首跳时调用)。替身同包、同参数名 (`message`/`windowMs`/`level`/`throttleKey`), 实现为 no-op; 套件不断言日志内容, 因此该链路只验证"可调用、不抛", 不验证文案/节流。
- **运行期** `android.os.SystemClock` 替身 (`runtime-stubs/`, classpath 最前): `android.jar` 里的方法全是 `throw new RuntimeException("Stub!")`, 而 `ConnectivityAppUidResolver` 构造时创建的 `DisableWindow` 默认时钟就是 `SystemClock.elapsedRealtime()` (在 `enqueue`/`diagnostics` 里被调用)。替身返回单调毫秒 (`System.nanoTime()/1_000_000`), 保持"墙钟回拨不影响窗口"的生产语义。
- 不需要 `Log` / `R` 替身: 被编译的 4 个源文件没有任何一处引用它们。

## Suite

| 测试类 (快照 SHA-256 前 8 位) | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.AppUidResolverTest` (`0741a350`) | 11 | `domain/vpn/AppUidResolver.kt` (接口/`NONE`/`UidRequest`/地址复制校验)、`domain/vpn/ConnectivityAppUidResolver.kt` (`PendingUidRequest`、`DisableWindow`、有界单线程池、拒绝窗口)、`domain/obs/LogLevel.kt` | `testing/Wait.kt` (`awaitUntil`)、Mockito + mockito-kotlin、kotlinx-coroutines (`runBlocking`)、JUnit 4、`android.jar` (`Context`/`ConnectivityManager` 仅作 mock 类型) |

11 个用例 (快照内逐一清点, 无 `@Ignore`/`Assume.`): 无平台服务时 `resolveOnce` 返回 null / `lookup` 不抛且同步计数查询 / `NONE` 静默 no-op / `SecurityException` 计数并进入暂停窗口 / 拒绝窗口到期自动恢复 (注入时钟, 完全确定性) / 无平台能力时句柄也必定完成 (`NO_UID`) / 平台应答时 `onComplete` 收到 uid / 已完成句柄的 `await` / `await` 有界且超时给 `NO_UID` / 后完成的 `onComplete` / 先完成后注册 `onComplete` 立即回调。

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 (3 个真实 `.kt` + 1 个 stub) | **OK** — 18 个 class, 0 error, 0 warning |
| 测试源编译 (2 个文件: 测试类 + `testing/Wait.kt`) | **OK** — 7 个 class, 0 error, 0 warning |
| `AppUidResolverTest` 运行 | **PASS** — `OK (11 tests)`, 1.199s (复跑两次 1.192s / 1.577s, 均 `OK (11 tests)`) |

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `AppUidResolverTest` | OK | 11 | 0 | 0 | 0 | PASS — `OK (11 tests)` |

用例数按 `@Test` 注解清点 (11), 与 JUnit 实际执行数一致; 没有跳过。

## Failures

最终运行: **无失败、无错误、无跳过**, 因此不存在"首个失败"。

过程中没有出现源码/工具链层面的阻碍。一次排查记录仅供参考: 类路径字符串拼接在 zsh 里踩到参数展开修饰符 (`$VAR:l` 被当成小写修饰), 把 `android.jar` 与后一项粘成不存在的路径, 表现为 `NoClassDefFoundError: android/net/ConnectivityManager`; 改用数组 `IFS=:` 拼接后即正常。这是验证脚本的构造问题, 不是仓库或产品缺陷。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 编译 stub; 运行期 `SystemClock` 是替身, `Context`/`ConnectivityManager` 是 Mockito mock。
- **`VpnController` 是替身**: 拒绝窗口里那条 WARNING 日志的文案/节流 (`appLogThrottled`) 未被验证 (套件本身也不断言日志)。`DisableWindow` 状态机、`PendingUidRequest`、有界队列/拒绝计数都是**真实生产代码**。
- **平台调用是 Java 层 mock**: `ConnectivityManager.getConnectionOwnerUid` 的真实 binder 行为 (返回 -1 / 抛 `SecurityException`) 没有被复现; 设备侧的真实性由 `AppUidProbe` (统计页顶栏 `i`) 回答, 不在本套件范围。
- **不是全量主源编译**: 只编译了这 3 个生产文件 + 1 个 stub; 没有 Hilt/KSP/Room 代码生成, 注解只对着 `hilt-core`/`hilt-android`/`dagger` jar 编译。
- **`kotlin-reflect` 版本是近似**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20。它在运行期是必需的 (去掉后 3 个用例失败: `KotlinReflectionNotSupportedError` / `InvalidUseOfMatchersException`), 本次运行没有出现不兼容。
- Mockito 在 JDK 17 上以 inline mock maker 自附加 agent 运行 (JVM 打印 "Sharing is only supported for boot loader classes" 提示, 无失败); 无 Robolectric、无 instrumentation、无 Hilt。
- 3 个用例涉及真实线程与有界等待 (`awaitUntil` 5s、latch 2s、`await` 30ms 超时), 全部有界; 连续 3 次运行全绿, 但极慢机器上仍可能有与产品逻辑无关的时序抖动。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总, 不代表全仓其余用例。
- 验证期间仓库被其它流并发修改; 本报告只对开头列出的快照哈希负责。

## 结论

- `AppUidResolverTest`: **PASS** (11/11, 连续 3 次)。
- **未发现真实 bug**: 降级 (无服务/被拒/超时) 全部静默且有界, 拒绝窗口在注入时钟下到期自动恢复, 句柄"一定完成"的契约由真实实现满足。
