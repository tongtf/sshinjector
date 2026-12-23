# 纯 JVM 套件验证 · 流 62 (KnownHostsV2CodecTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream62`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (入口 `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

JUnit 版本与 `app/build.gradle.kts` 一致 (JUnit 4.13.2)。

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的 classpath, 因此不可能掩盖被测代码的问题):
`kotlin-script-runtime 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`, `org.jetbrains:annotations 13.0`, `kotlinx-coroutines-core-jvm 1.10.1`。

编译参数: `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出), 未显式传 `-jvm-target` (编译器默认值), 产物在 JDK 17 上运行正常。
主源 `KnownHostsV2Codec.kt` 与测试源 `KnownHostsV2CodecTest.kt` 在**同一次编译器调用**里编译 (同一模块), 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`KnownHostsV2Codec`/`V2Entry`/`V2Issue`/`V2DecodeResult`/`V2IssueKind` 均为 `internal`), 不需要 `-Xfriend-paths`。
**没有使用任何 stub, 也不需要**: 被测源是纯 JVM (只依赖 `java.io` / `java.security.MessageDigest` / `java.util.Base64`, 无 Android/Hilt/Context/JSch), 测试只用 `java.util.Base64`、`MessageDigest`、`ByteArrayOutputStream`/`DataOutputStream`、`kotlin.random.Random` 与 JUnit, 直接编译真实源码。

步骤 (独立输出目录 `stream62/classes`):
1. `K2JVMCompiler` 编译 "`KnownHostsV2Codec.kt` + `KnownHostsV2CodecTest.kt`" → `classes` (无诊断输出, 退出码 0);
2. `java -cp <classes:stdlib:junit:hamcrest> org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.KnownHostsV2CodecTest`。

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.KnownHostsV2CodecTest` | `data/remote/ssh/KnownHostsV2Codec.kt` (含同文件的 `V2Entry`/`V2Issue`/`V2DecodeResult`/`V2IssueKind`) | 仅 JDK (`java.io`/`java.security`/`java.util.Base64`) + Kotlin 标准库 + JUnit |

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `KnownHostsV2CodecTest` | OK | 45 | 0 | 0 | 0 | PASS (`OK (45 tests)`, 0.25s) |

用例数按源码 `@Test` 注解清点 (`grep -c '@Test'` = 45) 与 JUnit 实际执行数 (45) 相符, 无遗漏、无动态过滤。
该套件全部随机用例都使用**固定种子** (`Random(0x5EED_2026)` / `0xC0FFEE` / `0xDEC0DE` / `0xBAD_F00D` / `1000L + round` / `2000L + round`), 因此是确定性的; 仍额外重复运行 2 次, 3 次运行全部 `OK (45 tests)`, 未观察到抖动。

## Failures

无。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。被测源不调用 Android API, 所以这个差异风险很低, 但仍不等于真机/Instrumentation 结果。
- **没有走 Gradle/AGP/Hilt/KSP 的真实构建管线**: 编译参数、`internal` 可见性由"主源+测试源同一次编译"近似, 若 CI 的编译 Classpath 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- 只有 JUnit 控制台汇总: 无 XML 报告、无覆盖率 (JaCoCo)、无变异测试, 也不覆盖 ktlint/detekt/lint 门禁或全仓其余用例。
- 随机/属性用例 (500 轮随机 blob、200 轮随机文本、200 轮 decode→encode 全性、100 轮篡改指纹) 虽是固定种子的确定性采样, 也只覆盖种子展开的那部分输入空间, 不是穷举证明。
- `KnownHostsManagerTest` (落盘/原子写/迁移) 不在本流范围: 本套件只验证纯 codec 层。

## 结论

- `KnownHostsV2CodecTest`: **PASS** (45/45, 重复 3 次全绿)。
- 本轮**未发现真实 bug**: 该套件对当前源码全绿, 无断言失败、无异常。
