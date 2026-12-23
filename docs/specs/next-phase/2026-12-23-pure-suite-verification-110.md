# 纯 JVM 套件验证 · 流 L107 (Icmpv6ResponderTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-107`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 372 个未提交改动 (仓库被其它流并发修改), 本报告只对下列哈希负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`, 以及 `kotlin-stdlib 2.4.20` (编译器启动时自身需要 stdlib; 首次尝试漏掉它时在任何源码被编译之前就报 `NoClassDefFoundError: kotlin/jvm/internal/markers/KMappedMarker`, 补上后正常)。
**不需要 android.jar**; 唯一的手写替身是 `android.util.Log` (见下)。

**手写 stub (已记录, 仅一个)**: `android.util.Log`。`Icmpv6Responder.kt` import 了它, 且文件级 `IS_DEBUG = Log.isLoggable("PacketProcessor", Log.DEBUG)` 在类加载时就会执行; `android.jar` 里的方法体是 `throw new RuntimeException("Stub!")`, 直接用会炸。替身是 12 行 Java no-op (保留 `DEBUG` 等常量, `isLoggable` 返回 `false`, `d/i/w/e/v` 的 `(tag,msg)` 与 `(tag,msg,throwable)` 重载全部返回 0, `getStackTraceString` 返回空串), 用 `javac` 编译进 `stub-classes/`, 在编译与运行 classpath 上均排最前。没有替身任何其它 Android/Hilt/Room 类。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <libs> -d <out>`; 测试编译额外加 `-Xfriend-paths=<out-main>` (等价 Gradle 同模块测试对 `internal` 的可见性; 本套件未用到 `internal`, 加上只是保持同一口径)。

步骤 (两段编译 + JUnitCore 运行):

1. **生产源编译** → `out-main/`: 4 个真实 `.kt` (`domain/vpn/Icmpv6Responder.kt`、`domain/vpn/VpnNetwork.kt`、`domain/vpn/ChecksumCalculator.kt`、`domain/vpn/TunSink.kt`), **10 个 class, 0 error, 0 warning**。
2. **测试源编译** → `out-test/`: `Icmpv6ResponderTest.kt`, **1 个 class, 0 error, 0 warning**。
3. `java -cp <out-test:out-main:libs:stub-classes> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.Icmpv6ResponderTest`。

**源码快照 (SHA-256)**:

| 文件 | SHA-256 |
|---|---|
| `domain/vpn/Icmpv6Responder.kt` | `f2bf3e07e16c070d9bc427d6ddc9697f7fa933b3f13207708bd5f0e2c04c6d3c` |
| `domain/vpn/VpnNetwork.kt` | `5944ea87e0eefe64bb2ad6cb5f93e1fedc804917c1bb02f329b94ec3e670d913` |
| `domain/vpn/ChecksumCalculator.kt` | `47f5e32d3c7cb54fa8ce3c1b40eb08e5d37f379f1a84a23cf3fbcc1c0f0e4e81` |
| `domain/vpn/TunSink.kt` | `bf5514eb592172fd4a985f7afdb8c01680d8ead40f77d690559794b93f869f97` |
| `domain/vpn/Icmpv6ResponderTest.kt` (测试) | `f27e672c0f4e2a6fb3292160e106f624c94f46b9064ce34fb29cef86cd658f1d` |

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.Icmpv6ResponderTest` | 5 (`@Test` 清点 = JUnit 执行数) | `Icmpv6Responder.kt`、`VpnNetwork.kt`、`ChecksumCalculator.kt`、`TunSink.kt` | JUnit 4, `android.util.Log` 替身 |

文件内没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。五条用例分别是: 假 IP (`fd00::2`) 的 NS 得到合法 NA (72B, 字段逐项: 版本/负载长度/next header/Hop Limit 255/源=目标假 IP/目的=客户端/Type 136/S=1 O=1/保留 3 字节/Target/目标链路层地址选项/校验和); `fd00::/8` 之外的 NS (`2400:cb00::1`) 被拒且不发包; 截断 NS (4B、20B) 被拒; RS 得到 RA (64B, Hop Limit 255, Type 134, Cur Hop Limit 64, Router Lifetime 1800, 源链路层地址选项, 校验和); 未知 ICMPv6 类型被丢弃。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `Icmpv6ResponderTest` | OK | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, JUnit 计时 0.02s |

共运行 4 次, 全部 `OK (5 tests)`。套件纯内存、单线程、无随机量, 结果确定可复现。

## Failures

无。5 个用例全绿, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 本闭包不含真实的 Android 框架调用, 所以这一点影响很小。
- **`android.util.Log` 是 no-op 替身**: 日志路径不产生真实输出; 本套件不断言日志内容。替身的 `isLoggable` 恒为 `false`, 所以 `IS_DEBUG` 为假, 被测代码的 `Log.d` 分支在本次运行中一次都没执行。
- **工作树是并发修改中的状态**: 仓库当时有 372 个未提交改动, 结果只对表中哈希负责; 之后的改动可能改变结论。
- **校验和断言与实现自洽**: `assertChecksumValid` 用生产同一个 `ChecksumCalculator.icmpv6Checksum` 复算, 若伪头部有系统性错误会被同时抵消; 但包结构 (长度、偏移、Hop Limit、地址、flags、类型) 都是测试独立逐字节断言的, 强度高于纯属性自洽。
- **`-Xfriend-paths` 是对 Gradle `internal` 可见性的近似**, 只影响可见性检查。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 只有 `JUnitCore` 控制台汇总, 不代表全仓其余用例。
- 本套件不触资源 (无线程池/文件/socket), 不是资源泄漏矩阵的替代品。

## 结论

- **`Icmpv6ResponderTest`: PASS (5/5)**。
- **未发现真实 bug**: 当前 `Icmpv6Responder` 的 NS/RS 组包在字段布局 (含 NS target 的 +8 偏移、NA 的 1+3 保留字节、Hop Limit 255)、`fd00::/8` 目标判定与截断/未知类型拒绝上都通过全部五条用例, ICMPv6 校验和 (含伪头部) 也可被验证为 0。
