# 纯 JVM 套件验证 · 流 38 (ProbeUrlValidatorTest + IpPacketParserTest)

> 2026-12-23 OCR 复核修复波次, 只读验证流 S38: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-38`
> (`logs/cp.env`、`logs/compile-probe.log`、`logs/run-probe.log`、`logs/compile-ipparser.log`、`logs/run-ipparser.log`; 类输出 `out-probe/`、`out-ipparser/`)。
> 源码快照 = 执行时刻的工作区, HEAD `24d0287`; 四个相关文件在工作区均有未提交修改 (`git status` 全为 ` M`)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 注解 | `org.jetbrains:annotations` | 23.0.0 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进编译器进程的 `java -cp`, 不进被测代码 classpath):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`,
`kotlinx-coroutines-core-jvm 1.10.1` (缺它时 `K2JVMCompiler` 直接 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`)。

**被测代码 classpath 只有 4 个 jar**: `kotlin-stdlib 2.4.20` + `annotations 23.0.0` + `junit 4.13.2` + `hamcrest-core 1.3`。
**没有 android.jar, 也没有任何 Android 替身/stub** —— 两个生产源 (`ProbeUrlValidator.kt`、`IpPacketParser.kt`) 只 import
`java.net.{URI,URISyntaxException,InetAddress}`、`java.nio.{ByteBuffer,ByteOrder}`、`java.util.concurrent.atomic.AtomicLong`,
两个测试只 import `org.junit.*` 与 `java.*`, 不触碰任何 Android API。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:annotations:junit:hamcrest> -d <out>`。
每个套件把**被测生产源与测试源放在同一次编译调用**里, 因此 `internal` 声明
(`IpPacketParser.newParseTarget`、`ParsedPacket` 的 `internal constructor` / `reset` / `invalidate`) 对测试天然可见。

## Suites

| 测试类 | 被测生产源 (当前工作区原文) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.ProbeUrlValidatorTest` | `domain/vpn/ProbeUrlValidator.kt` | JUnit 4 + JDK `java.net.URI`; 纯 JVM, 无替身 |
| `cn.srv0.sshinjector.domain.vpn.IpPacketParserTest` | `domain/vpn/IpPacketParser.kt` | JUnit 4 + JDK `java.net.InetAddress` / `java.nio` / `java.util.concurrent`; 纯 JVM, 无替身 |

用例数按源码 `@Test` 注解清点: `ProbeUrlValidatorTest` = **24**, `IpPacketParserTest` = **29**,
与 JUnit 实际执行数逐一相符; 无 `@Ignore`、无 `Assume.`、无动态过滤。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ProbeUrlValidatorTest` | OK (exit 0, 0 诊断) | 24 | 0 | 0 | 0 | PASS — `OK (24 tests)` |
| `IpPacketParserTest` | OK (exit 0, 0 诊断) | 29 | 0 | 0 | 0 | PASS — `OK (29 tests)` |

各自独立运行 3 轮, 全部一致、无抖动:
`ProbeUrlValidatorTest` 0.015s / 0.013s / 0.013s; `IpPacketParserTest` 0.054s / 0.041s / 0.039s。

## Failures

无。0 失败、0 错误、0 跳过, 因此**不存在"首个失败"**。

## Limitations

- **JVM, 不是 Android**: 在 macOS JDK 17.0.20.1 上运行。两个套件都是纯 JVM 逻辑, 不需要 Robolectric / android.jar / 任何
  Android stub (本次一个都没用); 也因此不覆盖真机行为。
- **并发用例依赖机器调度**: `IpPacketParserTest` 的四线程复用目标用例用有界闩 (启动闩 + 10s 结束闩 + 每线程 1s join),
  本机 3/3 全绿, 不能证明任意 CI 机器零抖动。
- **并发工作区快照**: 验证的是执行时刻的工作区, 不是某个 commit。快照哈希 (sha256 前 16 位):
  `ProbeUrlValidator cf32e20923668207` / `ProbeUrlValidatorTest a3afdf7370d8b63d` /
  `IpPacketParser 69ce2d8ca7965ac8` / `IpPacketParserTest 5b3a50f8d750d901`。换个 checkout 结果可能不同。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试,
  也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余用例。

## 结论

- `ProbeUrlValidatorTest`: **PASS** (24/24, 3 轮一致)。
- `IpPacketParserTest`: **PASS** (29/29, 3 轮一致)。
- **未发现真实 bug**: 两个套件对当前工作区源码全绿, 无断言失败、无异常、无跳过。
