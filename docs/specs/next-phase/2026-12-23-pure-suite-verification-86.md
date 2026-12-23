# 纯 JVM 套件验证 · 流 L71 (`BackpressureGateTest` / `VpnControllerTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l71-verify`
> (`build-run.sh`、`make-deps.sh`、`deps.txt`、`compiler-cp.txt`、`logs/`、`stubs-src/`、`runtime-stubs/`、`bc-out/`、`main-out/`、`test-out/`)。
> 源码快照 = 执行时刻的工作区, HEAD `391efd8`:
> - `domain/vpn/BackpressureGate.kt` sha256 `aa5a3426…c4abc8` (94 行), git 干净;
> - `domain/vpn/BackpressureGateTest.kt` sha256 `b315be86…173801`, git 干净;
> - `domain/usecase/VpnController.kt` sha256 `c2148a5d…8652bb` (599 行), **未提交修改 ` M`** (相对 HEAD +42 行 / −0 行, 纯新增: 主机密钥信任成员与一个 `@VisibleForTesting` 复位函数, 不触碰被测纯函数);
> - `VpnControllerTest.kt` sha256 `088739e1…fb2e5e`, git 干净。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`)、Android SDK 与仓库已有的构建中间产物, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` (缓存内最高版; 工程经 `coroutines-android` 钉 1.10.1) | 1.10.2 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Android 类型 | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | SDK 37.0 |
| 资源符号 | `app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar` (12-23 14:05 生成) | debug 变体 |
| `BuildConfig` | `app/build/generated/source/buildConfig/debug/…/BuildConfig.java`, 本流用 `javac` 编到 `bc-out/` | debug 变体 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`。这些只进编译器进程, 不进被测代码的 classpath。

依赖 classpath 的组装方式与既往验证流一致: 每个 artifact 取缓存中最高版本, 再追加 transforms 里已解包的 AAR `classes.jar` (共 **1233** 个 jar), 不是 Gradle 实际解析结果。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`。测试趟额外加 `-Xfriend-paths=<main-out>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`BackpressureGate` 本身与 `VpnController` companion 的三个纯函数都是 `internal`)。

## Compilation closure

**主源码趟** (退出码 0, **0 error、0 warning**, 975 个 class, 约 40s): `app/src/main/java` 下 **201 个 `.kt`** = 全部源码去掉 `ui/**` (85 个) 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`、`vpn/SshVpnService.kt`、`vpn/VpnNotificationController.kt`、`vpn/VpnObservers.kt`、`vpn/BootReceiver.kt`), 加上 `javac` 编译的 debug `BuildConfig.class`。两个套件的被测闭包都在其中: `BackpressureGate.kt`; `VpnController.kt` 及其 companion 依赖的 `VpnNetwork.kt`、`CidrRoute.kt`、`DnsInterceptor.kt` (`DnsTransport` 枚举)。KSP 生成的 Hilt/Room 源码未参与编译 (与既往流相同, 本套件不需要)。

**测试趟** (退出码 0, 无诊断, 4 个 class): 工作区原文的 `app/src/test/java/cn/srv0/sshinjector/domain/vpn/BackpressureGateTest.kt` 与 `app/src/test/java/cn/srv0/sshinjector/VpnControllerTest.kt`, classpath = 主代码输出 + 依赖 + `android.jar` + `R.jar`。

**运行期 stub (1 个, 已记录)**: `android/util/Log.java` (javac 编译到 `runtime-stubs/`, classpath 在 `android.jar` 之前) —— 无操作 `d/e/w/i/v/wtf/isLoggable=false`, 等价 Gradle 的 `isReturnDefaultValues=true`。事后对照运行 (去掉该 stub) 同样 `OK (8 tests)`, 说明这两个套件实际上不加载 `android.util.Log`, 它不是本验证结果的关键依赖。没有其它 stub。

命令 (essence):

```bash
# 1) 主源码
java -cp <compiler:stdlib:script-runtime:daemon:trove4j:annotations:coroutines> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <deps>:android.jar:R.jar:bc-out -d main-out \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect <201 .kt>
# 2) 测试
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <deps>:android.jar:R.jar:main-out:bc-out -d test-out \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  -Xfriend-paths=main-out BackpressureGateTest.kt VpnControllerTest.kt
# 3) 运行
java -cp runtime-stubs:test-out:main-out:bc-out:<deps>:android.jar:R.jar \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.BackpressureGateTest \
  cn.srv0.sshinjector.VpnControllerTest
```

## Suites

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.BackpressureGateTest` (2 用例) | `domain/vpn/BackpressureGate.kt` —— `Channel` 出向队列 + 锁内单槽 `pending`/后备 `backlog`、`enqueue` 双检 `trySend`、`resumeIfSpace` FIFO 回填、`onBlocked`/`onResumed` 只在状态翻转时触发 | kotlinx-coroutines (`runBlocking`); 无 Mockito、无假件、无设备 |
| `cn.srv0.sshinjector.VpnControllerTest` (6 用例) | `domain/usecase/VpnController.kt` companion 的三个纯函数 `computeShouldBypassTcp` / `isFakeIp` / `fakeIpOrNull`, 以及它们调用的真实 `VpnNetwork.isFakeIp`、`CidrRoute.parse/matches`、`DnsInterceptor.DnsTransport` 枚举 | JUnit4; 无 mock、无协程、无 Android 类型参与运行 |

用例数按源码 `@Test` 注解清点 = 2 + 6 = **8**, 与 JUnit 实际执行数一致; 无 `@Ignore`、无 `Assume.`、无动态过滤。

覆盖语义:

- `BackpressureGateTest`: ① capacity=1 时 A 进 Channel、B 进单槽、C 进后备队列 (旧实现会在这一步覆盖 B), `onBlocked` 恰好 1 次; 依次 `resumeIfSpace` 后严格按 A→B→C 出队, 排空后 `onResumed` 恰好 1 次。② 后备队列仍有数据时 `resumeIfSpace` 不得提前恢复读 (capacity 1 回填一条后 `resumed` 仍为 0), 真正排空才恢复。
- `VpnControllerTest`: 排除路由在**所有** transport 模式下强制直连; 路由命中优先于假 IP (DOMAIN_SPLIT); DOMAIN_SPLIT 下真实 IP 直连、假 IPv4/IPv6 仍走隧道; 其余三种模式无排除路由时不直连; `isFakeIp` 覆盖 `198.18.0.0/15` 两端与 `fd00::/8`, 并拒绝 `198.20.0.1`、公网 IPv4、`2400:cb00::2048`; `fakeIpOrNull` 对假 IP 返回 `hostAddress` 字符串、对真实 IP 返回 null。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `BackpressureGateTest` | OK (exit 0, 无诊断) | 2 | 0 | 0 | 0 | PASS — `OK (2 tests)` |
| `VpnControllerTest` | OK (同一次测试编译, 无诊断) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` |
| **合并一次运行** (`JUnitCore` 同时装载两类) | OK | **8** | 0 | 0 | 0 | `OK (8 tests)`, exit 0 |

- 合并运行: `Time: 0.087`; 去掉 Log stub 的对照合并运行 `Time: 0.146`, 均 `OK (8 tests)`。
- 每个套件另单独运行 **3 轮** (每轮独立 JVM): `BackpressureGateTest` 0.042s / 0.046s / 0.047s, `VpnControllerTest` 0.03s / 0.04s / 0.052s, 6 轮全部 `OK`, 无 flake。
- 两个套件都是确定性纯逻辑断言 (无并发生产者、无 `Dispatchers.Default`、无 sleep 赌时序), 重复运行只为排除偶发。

## Failures

无。8 个用例 0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`android.util.Log` 提供了 no-op stub, 但对照运行证明这两个套件并不加载它。
- **不是全量模块编译**: 只编译了非 UI 主源码闭包 (201 个文件, 不含 `ui/**` 与 5 个依赖 UI 的装配文件) 与 2 个测试文件; 不代表全仓其它源码或用例。KSP 生成的 Hilt/Room 源码未编译 (本套件不需要)。
- **`VpnControllerTest` 只覆盖 companion 的纯谓词**: `VpnController` 的整体编排 (连接生命周期、Android/Hilt 运行时、日志节流) 不在本验证范围; 本报告只证明这三个纯函数在真实源码上的行为。
- **classpath 是"缓存里每个 artifact 取最高版本"的拼装**, 不是 Gradle 实际的依赖解析结果 (例: coroutines-core 1.10.2 而工程钉 1.10.1)。两个套件零 Android 依赖, 版本组合对结果的影响可忽略, 但严格版本组合未核对。
- **工作树在并发改动中**: 本报告锁定执行时刻的快照。`VpnController.kt` 有未提交修改 (+42/−0, 纯新增, 未触碰被测函数); 其它流随后可能继续改动该文件。
- 无 Gradle: 没有 JUnit XML / `testLogging` 输出形态, 无覆盖率、无变异测试, 不覆盖 ktlint/detekt/lint 门禁。

## 结论

- `BackpressureGateTest`: **PASS (2/2)**, 3 轮独立运行一致。
- `VpnControllerTest`: **PASS (6/6)**, 3 轮独立运行一致。
- 合并运行: **PASS (8/8)**。
- 本轮**未发现真实 bug**: 当前工作区源码下, `BackpressureGate` (双检 `trySend` + 锁内单槽/后备队列, FIFO 回填, 挂起期间不丢不覆盖不乱序) 与 `VpnController` 的三个纯谓词 (排除路由优先、DOMAIN_SPLIT 只对真实 IP 直连、假 IP 双地址族判定、`fakeIpOrNull` 只收假 IP) 的行为与套件锁定的全部不变量一致, 无断言失败、无异常、无跳过。
