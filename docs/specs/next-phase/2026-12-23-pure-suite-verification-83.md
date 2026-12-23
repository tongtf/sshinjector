# 纯 JVM 套件验证 · 流 L68 (ServerFormValidatorTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream68-verify`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, **不进**被测代码/测试的 classpath, 因此不可能掩盖被测代码的问题):
`kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn`, `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>` (与 Gradle 同模块测试配置一致; 本套件的声明全部是 `public`, 实际不依赖它)。

步骤 (两段编译 + 一次运行):
1. 编译生产源 → `classes-main` (2 个 class: `ServerFormError`、`ServerFormValidator`, 无诊断输出);
2. 编译测试类 → `classes-test` (1 个 class, 无诊断输出);
3. `java -cp <stdlib:junit:hamcrest:classes-main:classes-test> org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.screen.server.ServerFormValidatorTest`。

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.screen.server.ServerFormValidatorTest` | `app/src/main/java/cn/srv0/sshinjector/ui/screen/server/ServerFormValidator.kt` (含 `ServerFormError` enum 与 `ServerFormValidator` object) | Kotlin 标准库 (`Regex`) + JDK (`java.net.InetAddress`) + JUnit |

生产文件只 import JDK/Kotlin 标准库 (无 Android、无 Hilt、无 Room), 测试只用 `org.junit.Assert`/`org.junit.Test`, 所以**没有使用任何 stub**。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ServerFormValidatorTest` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 用时 0.015s |

用例数按 `@Test` 注解清点 (`grep -c '@Test'` = 9) 与 JUnit 实际执行数 (9) 逐一相符, 无遗漏、无动态过滤。

覆盖点 (逐用例): 主机名/IPv4/IPv6 合法输入; 畸形 IPv6 字面量 (`:::`, 9 组, 中间 `::`, 双 `::`, 超长组) 必须由 `InetAddress` 严格解析拒绝; 空白/控制字符/非法主机格式; 名称规则 (允许内部空格, 65 字符超长); 端口 1-65535; SOCKS 端口 1024-65535; MTU 576-1500 与 keepAlive 0-3600; 用户名空白/控制字符; 密钥别名必填。

## Failures

无。9 用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 这次在 JDK 17.0.20.1 上跑, 不是 Android 运行时。IPv6 校验依赖 `java.net.InetAddress.getByName` 的解析严格性, 设备上是 libcore 的另一份实现; 本验证证明源码在标准 JVM 语义下正确, 不证明 Android 13 (minSdk 33) 的解析实现逐字节一致 (两者都遵循 RFC 4291 的严格解析, 但没有真机证据)。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余 900+ 用例。
- 编译器进程的 coroutines/annotations jar 不在测试 Classpath 上, 所以测试结果不受它们影响。
- 未运行 Gradle 的 `testDebugUnitTest`, 因此 JUnit 报告 XML / `testLogging` 输出形态与 CI 不同 (这里只有控制台汇总)。

## 结论

- `ServerFormValidatorTest`: **PASS** (9/9)。
- 本轮**未发现真实 bug**: 该套件对当前源码全绿, 无断言失败、无异常。
