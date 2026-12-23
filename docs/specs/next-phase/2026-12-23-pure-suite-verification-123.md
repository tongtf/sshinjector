# 纯 JVM 套件验证 · 流 L126 (`BlockedMillisTextSourceGuardTest` / `PhysicalNetworkSnapshotMapperTest` / `VpnNetworkTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l126-verify`。
> 被编译的是**工作区当前状态**: HEAD `391efd8` + 未提交改动。本流涉及的文件: `DnsInterceptor.kt` / `PhysicalNetworkSnapshotMapper.kt` / `TcpDiagnostics.kt` / `PhysicalNetworkSnapshotMapperTest.kt` / `VpnNetworkTest.kt` 相对 HEAD 已修改, `BlockedMillisTextSourceGuardTest.kt` / `TcpLockWaitDiagnosticsTest.kt` 是未跟踪新文件, `VpnNetwork.kt` / `CidrRoute.kt` / `PhysicalNetworkSelector.kt` 干净。

## Toolchain

构件全部来自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 或本地 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock 框架 | `org.mockito:mockito-core` + `org.mockito.kotlin:mockito-kotlin` (inline mock maker) | 5.12.0 / 5.4.0 |
| Mock 运行时依赖 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| Android 平台 jar | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` (提供 `android.net.NetworkCapabilities` 与 `java.*` stub, 故编译用 `-no-jdk`) | API 37 |
| 依赖 classpath | 137 项 `deps.txt`: 135 jar (取自 debug unit-test lint model) + `R.jar` + javac 生成 class 目录 + `android.jar` | 上次构建快照 |
| 生成符号 | `app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`; `app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes` | 上次构建 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-stdlib 2.4.20`、`kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm 1.10.1`; 这些只进编译器进程, 不进被测代码 classpath。

**Stub: 无。** `android.net.NetworkCapabilities` 来自真实 API 37 `android.jar` (final 类), 运行期由 Mockito inline mock maker 接管, 从不构造真实 Android 对象; JUnit/Mockito/字节码库都是缓存里的真实 jar。`R.jar` 与 javac class 目录只用于让全量主源编译解析生成的 `R`/`BuildConfig`/Hilt 符号。

## Compilation closure

主源编译 (全量, 当前工作区): **292** 个 `app/src/main/java/**/*.kt` + **5** 个 KSP 生成的 Room `.kt` + **193** 个 KSP 生成的 `.java` (只作解析) = **490** 个文件 → **退出码 0, 0 error, 2 warning, 1655 个 `.class`**。两条 warning 都是既有噪声, 与本流无关:

```
app/src/main/java/cn/srv0/sshinjector/domain/vpn/PacketProcessor.kt:157:65: warning: Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?', but 'IpPacketParser.ParsedPacket' was expected.
app/src/main/java/cn/srv0/sshinjector/domain/vpn/PacketProcessor.kt:183:65: warning: Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?', but 'IpPacketParser.ParsedPacket' was expected.
```

测试编译: 3 个测试源 → **4 个 class** (`BlockedMillisTextSourceGuardTest` + `$Companion`、`PhysicalNetworkSnapshotMapperTest`、`VpnNetworkTest`), **退出码 0, 0 error, 0 warning**。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib`; 主源编译 `-no-jdk -Xplugin=<compose-compiler-plugin-embeddable 2.4.20>`; 测试编译 `-no-jdk -Xfriend-paths=out-main` (测试访问 `internal` 声明, 与 Gradle 单测的 friend 模块语义一致)。命令 (essence):

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
KC=<compiler-embeddable:stdlib:script-runtime:daemon-embeddable:trove4j:annotations-23:coroutines-1.10.1>
DEPS=$(paste -sd: deps.txt)

# 1) 全量主源
$JAVA -Xmx5g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -classpath "$DEPS" -d out-main -jvm-target 17 \
  -opt-in=kotlin.RequiresOptIn -Xplugin="$COMPOSE" \
  $(cat srcs-main.txt srcs-ksp-kt.txt srcs-ksp-java.txt)

# 2) 三个测试
$JAVA -Xmx3g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -classpath "$DEPS:out-main" -Xfriend-paths=out-main \
  -d out-test -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  BlockedMillisTextSourceGuardTest.kt PhysicalNetworkSnapshotMapperTest.kt VpnNetworkTest.kt

# 3) 运行 (cwd = 仓库根, 源码守卫测试按相对路径读源码)
$JAVA -cp "out-test:out-main:$DEPS" org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.BlockedMillisTextSourceGuardTest \
  cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSnapshotMapperTest \
  cn.srv0.sshinjector.domain.vpn.VpnNetworkTest
```

## Suites

| 测试类 | 被测生产源 | 依赖面 | 用例数 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.BlockedMillisTextSourceGuardTest` | 不链接任何生产 class; 运行期只读源码文本 `TcpDiagnostics.kt` 与 `TcpLockWaitDiagnosticsTest.kt` | JUnit4, `java.io.File` | 7 |
| `cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSnapshotMapperTest` | `PhysicalNetworkSnapshotMapper.kt` (`NetworkFacts.toSnapshot`/`physicalNetworkSnapshot`) + `PhysicalNetworkSelector.kt` (`PhysicalNetworkSnapshot`) | JUnit4, Mockito (inline), `android.net.NetworkCapabilities` (android.jar) | 16 |
| `cn.srv0.sshinjector.domain.vpn.VpnNetworkTest` | `VpnNetwork.kt` + `CidrRoute.kt`; `DnsInterceptor.FAKE_IPV6_BASE` 是 `const val`, 编译期内联, 运行期不加载 `DnsInterceptor` | JUnit4, `java.net.InetAddress` | 9 |

三个套件无协程、无 sleep、无线程; `PhysicalNetworkSnapshotMapperTest` 后半段用 Mockito inline mock 出的 final `NetworkCapabilities` 显式 stub 五个方法, 不触真实 Android 方法。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `BlockedMillisTextSourceGuardTest` | OK (exit 0, 0 warning) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)` |
| `PhysicalNetworkSnapshotMapperTest` | OK (exit 0, 0 warning) | 16 | 0 | 0 | 0 | PASS — `OK (16 tests)` |
| `VpnNetworkTest` | OK (exit 0, 0 warning) | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)` |
| **合并一次运行** (`JUnitCore` 同时装载三类) | OK | **32** | 0 | 0 | 0 | `OK (32 tests)` |

- 用例数按 `@Test` 注解清点 (7 + 16 + 9 = 32) 与 JUnit 实际执行数逐一相符; 三个文件无 `@Ignore`、无 `Assume.`、无动态过滤。
- 合并运行共执行 **4 次** (1 次首跑 + 3 次稳定性复跑): 均 `OK (32 tests)`, 无抖动。
- 每个套件另单独运行一次, 计数见上表。

## Failures

无。32 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。`PhysicalNetworkSnapshotMapperTest` 里的 `NetworkCapabilities` 是 API 37 `android.jar` 的平台 stub (方法体是 `throw new RuntimeException("Stub!")`), 运行期五个方法全部被 Mockito inline mock maker 拦截, 所以没有真实 Android 方法被执行; 这验证的是映射逻辑, 不是设备上的网络回调行为。
- **不是全量测试运行**: 只编译并运行了这三个套件 (3 个测试源), 不代表其余测试。主源编译虽然是全量, 但 KSP/Hilt/Room 的生成源是上次构建的只读快照 (5 `.kt` + 193 `.java`), 依赖 classpath 也取自 debug unit-test lint model 而非 Gradle 现场解析。
- **主源编译是全工作区快照**: 它包含其它流未提交的改动, 本次运行时刻全部编译通过 (exit 0); 这是"此刻"的结论, 不保证并发编辑之后仍成立。
- **源码守卫测试的判据是运行时刻的工作区文本**: `BlockedMillisTextSourceGuardTest` 直接读 `TcpDiagnostics.kt` / `TcpLockWaitDiagnosticsTest.kt` 的文件内容; 若这两个文件在别处被继续编辑, 结论需要重跑。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- Mockito inline mock maker 在 JDK 17 上以自挂载方式工作 (运行时打印 `Sharing is only supported for boot loader classes` 警告, 属 JDK 说明性输出, 不影响结果)。

## 结论

- `BlockedMillisTextSourceGuardTest`: **PASS (7/7)**
- `PhysicalNetworkSnapshotMapperTest`: **PASS (16/16)**
- `VpnNetworkTest`: **PASS (9/9)**
- 合并运行: **PASS (32/32)**, 4 次运行全绿。
- 本轮**未发现真实 bug**: 当前工作区源码下, `blockedMillisText` 的结构不变量 (唯一调用点、先取原始毫秒、三档顺序、纯整数、十分位截断、边界用例钉死期望文案)、`NetworkFacts`/`physicalNetworkSnapshot` 的字段映射 (VPN/Wi-Fi/蜂窝/INTERNET/VALIDATED 各自独立、DNS 原样且防御性拷贝、null capabilities 回退)、以及 `VpnNetwork` 的假 IP 判据与 TUN 拓扑常量自洽全部符合套件断言, 无断言失败、无异常、无跳过。
