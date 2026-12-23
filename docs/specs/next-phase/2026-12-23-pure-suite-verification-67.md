# 纯 JVM 套件验证 · 流 L46 (`UdpRelayTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-67`。
> 被编译的是**工作区当前状态**的源码与测试文件 (HEAD = `391efd8`; `UdpRelay.kt`、`UdpRelayTest.kt`、`PacketWriter.kt`、`ChecksumCalculator.kt` 在工作树中均为 clean)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 注解 (`@VisibleForTesting`) | `androidx.annotation:annotation-jvm` (缓存里的真实 jar, 非 stub) | 1.9.1 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2` (编译器运行时依赖; 被测代码与测试本身都不引用协程)。

**真实生产源 (4 个文件, 全部来自工作区)**:

- `domain/vpn/UdpRelay.kt` (被测类)
- `domain/vpn/PacketWriter.kt` + `domain/vpn/ChecksumCalculator.kt` (`buildUdpResponsePacket` 经 `PacketWriter.writeIpHeader`/`writeIpv4HeaderChecksum` 间接用到; 两者都是纯 JVM 无状态对象, 没有 Android 依赖)
- `domain/obs/LogLevel.kt` (纯枚举)

**最小 stub (3 个, 全部在仓库外手写)**:

| stub | 内容 | 为什么 |
|---|---|---|
| `android.util.Log` | `isLoggable` 恒 `false` (= 非 debug 构建, `IS_DEBUG` 为 false) + `d`/`w`/`e` | Android 框架类, 运行时不存在 |
| `cn.srv0.sshinjector.domain.usecase.VpnController` | 仅 companion 日志门面 `appLog`/`appLogThrottled` (no-op) | 真实 `VpnController` 是 Android/Hilt 编排器, 纯 JVM 下不可编译; UdpRelay 只调这两个静态日志函数 |
| `cn.srv0.sshinjector.domain.vpn.DnsInterceptor` | 仅 `class DnsInterceptor { fun processDnsQuery(...): Boolean = false }` | 真实 `DnsInterceptor` 是整个 DNS 数据面 (dnsjava、DomainListManager、线程池、VpnController…); 本套件**从不**调用 `setDnsInterceptor()`, 只用到它的类型与 `null` 检查 |

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect`。测试编译额外加 `-Xfriend-paths=<out>`, 等价于 Gradle 同模块测试对 `internal` 声明 (`udpChecksumV6`/`droppedByDstPortForTest`) 的可见性。

步骤 (两段编译 + 四次运行):

1. **生产源编译** → `out/` (退出码 0, 无 warning, **10 个 class**): 上述 4 个真实源 + 3 个 stub。
2. **测试源编译** → `test-out/` (退出码 0, 无 warning): `domain/vpn/UdpRelayTest.kt` (2 个 class, 含 companion)。
3. **运行**: `java -ea -cp <test-out:out:stdlib:junit:hamcrest> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.UdpRelayTest`。

命令 (essence):

```bash
java -Xmx2g -cp <compiler jars + coroutines> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -classpath <stdlib:annotation-jvm> \
  -d out \
  app/src/main/java/cn/srv0/sshinjector/domain/vpn/{UdpRelay,PacketWriter,ChecksumCalculator}.kt \
  app/src/main/java/cn/srv0/sshinjector/domain/obs/LogLevel.kt \
  <stubs: android/util/Log.kt, DnsInterceptor.kt, VpnController.kt>
java -Xmx2g -cp <compiler jars + coroutines> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -Xfriend-paths=out \
  -classpath <out:stdlib:junit:hamcrest:annotation-jvm> \
  -d test-out app/src/test/java/cn/srv0/sshinjector/domain/vpn/UdpRelayTest.kt
java -ea -cp <test-out:out:stdlib:junit:hamcrest> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.UdpRelayTest
```

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.UdpRelayTest` (4 用例) | `UdpRelay` 的 DNS 回程组包 (`buildUdpResponsePacket`/`udpChecksumV6`) 与非 DNS UDP 丢弃归因 (`processUdpPacket`/`droppedByDstPortForTest`) | JUnit4、JDK `java.net.InetAddress`、`java.nio.ByteBuffer/ByteOrder`; 无 Android 运行时、无 Mockito、无协程、无 Robolectric |

覆盖的语义: IPv6 UDP 校验和原始值 0 必须写 `0xFFFF` (RFC 8200 §8.1, 暴力搜索 65536 种高 16 位负载字找到 raw==0 的那一个); IPv6 DNS 应答包长度 = 40 + 8 + payload 且校验和非 0; 非 53 UDP 被消费 (返回 true) 且按**目的端口**归因 (QUIC=443), 同端口重复丢弃累加而不是覆盖; 53 端口 (双向) 走 DNS 拦截分支, **不**计入 UDP 丢弃分布。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `UdpRelayTest` | OK (main exit 0, 无 warning; test exit 0, 无 warning) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, exit 0 |

- 生产源编译: exit 0, 10 个 class, 无 warning。
- 测试源编译: exit 0, 无 warning。
- 用例数按源码 `@Test` 注解清点 = **4**, 与 JUnit 实际执行数 (4) 一致; 文件里没有 `@Ignore`、没有 `Assume.`。
- 连续 4 次运行全绿: `Time: 0.051` / `0.053` / `0.048` / `0.033` 秒 (最后一次直接捕获退出码 = 0)。
- 无 JVM 额外提示输出 (本套件不加载 Mockito/agent)。

## Failures

无。4 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时; 本套件不依赖 Android 框架语义 (Log stub 只在非断言路径被调用), 但没有在 ART 上执行过。
- **stub 边界**: ① `android.util.Log.isLoggable` 恒 false → `IS_DEBUG` 分支 (debug 日志) 未被覆盖; ② `VpnController` 日志门面是 no-op → 丢弃告警的文案/节流行为未被覆盖 (套件不断言日志); ③ `DnsInterceptor` 是最小 stub 且从未注入 → 53 端口只覆盖真实 `UdpRelay` 的"interceptor 为 null"分支; 真实 `DnsInterceptor.processDnsQuery` 的拦截/失败语义由其它流验证。
- 依赖 classpath 只有 `kotlin-stdlib 2.4.20`、`junit 4.13.2`、`hamcrest-core 1.3`、`annotation-jvm 1.9.1`, 不存在版本拼装歧义; 编译器进程用的 coroutines 1.10.2 只是编译器的运行时依赖, 不进入被测代码。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置, 只影响可见性检查。
- 校验和用例是暴力搜索后的单点验证: 它证明"找到的那个 raw==0 负载被写成 0xFFFF", 不是对任意负载的穷尽证明 (但映射逻辑 `raw == 0 → 0xFFFF` 是单分支, 覆盖面足够)。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 不代表全仓其余用例。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。

## 结论

- `UdpRelayTest`: **PASS (4/4)**, 4 次运行全绿。
- 本轮**未发现真实 bug**: 当前源码下 IPv6 UDP 校验和 0→0xFFFF 的规范化、IPv6 DNS 应答包长度/非零校验和、非 DNS UDP 按目的端口归因 (含累加), 以及 53 端口不污染丢弃分布, 全部符合套件断言, 无断言失败、无异常、无跳过。
