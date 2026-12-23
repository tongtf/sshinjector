# 纯 JVM 套件验证 · 流 L60 (`TestHygieneTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-78`。
> 被扫描与编译的是**工作区当前状态**的测试源码 (HEAD = `391efd8`, 工作树有 335 处未提交改动, 其中 `app/src/test/**` 大量文件 modified)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与 Homebrew JDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 编译器自身 classpath | `kotlin-stdlib` / `kotlin-script-runtime` / `kotlin-daemon-embeddable` 2.4.20、`org.jetbrains.intellij.deps:trove4j` 1.0.20200330、`org.jetbrains:annotations` 23.0.0、`kotlinx-coroutines-core-jvm` 1.10.2 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

**不需要 `android.jar`**: `TestHygieneTest` 只 import `org.junit.Assert.assertTrue`、`org.junit.Test` 与 `java.io.File`, 不触碰任何 Android 类型。也**不需要 `-Xfriend-paths`**: 它不引用任何生产代码的 `internal` 声明 (事实上不引用任何生产代码)。

编译参数: `-no-stdlib -no-reflect -jvm-target 17`。命令 (essence):

```bash
java -Xmx4g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -classpath <kotlin-stdlib:junit:hamcrest-core> \
  -d "$OUT/test-out" app/src/test/java/cn/srv0/sshinjector/TestHygieneTest.kt
```

**工作目录**: 测试用相对路径 `File("src/test/java")` 扫描源码, 所以必须 `cd app` 再运行 (用例自身第一条断言就是这个前提)。

- 从 `app/` 运行: **OK (2 tests)**。
- 从仓库根运行: 2 failures —— 这是**预期的负向验证** (证明 cwd 守卫有效), 不是缺陷:
  1. `working dir must be app/ (cwd=/Users/tongtengfei/workspace/sshinjector/.), otherwise this gate silently scans nothing` (`TestHygieneTest.kt:37`)
  2. `断言面缩水 (0 < 2653)` (`TestHygieneTest.kt:104`)

## Suite

| 测试类 | 被测目标 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.TestHygieneTest` (2 用例) | 测试源码卫生门禁: 扫描 `app/src/test/**/*.kt` | 仅 JUnit4 + `java.io.File` |

两个用例:

1. `test sources contain no vacuous assertions` — 源码扫描, 禁止 `assertTrue(true)`、Kotlin 裸 `assert(...)`、`assertEquals(x, x)` (两/三参数)、`@Ignore`/`Assume.`、跨行与单行的 `runCatching { ... }.isSuccess`; 跳过整行注释; 扫描器自身 (`TestHygieneTest.kt`) 不参与自检。
2. `assertion surface must not shrink (tests hollowed out without failing)` — 断言面棘轮: 全量测试源码的非注释行里 `assert*(` / `fail(` / `verify(` token 总量必须 ≥ `minAssertionSurface = 2653`。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TestHygieneTest` (cwd=`app/`) | OK (exit 0, 0 warning) | 2 | 0 | 0 | 0 | PASS — `OK (2 tests)`, exit 0, `Time: 0.357` |

- 编译: exit 0, 产出 3 个 class (`TestHygieneTest` + 两个 `sortedBy` 内联 lambda 类), 0 warning。
- 用例数按源码 `@Test` 注解清点 = **2**, 与 JUnit 实际执行数一致; 无 `@Ignore`、无 `Assume.`。
- **断言面棘轮在本波次新增之后仍然成立**: 我用与门禁同口径的独立脚本 (逐行正则 `\b(?:assert\w*|fail|verify)\s*\(`, 跳过 `//`/`*` 注释行, 排除 `TestHygieneTest.kt`) 复核: 257 个文件、**7825** 个 token, 相对基线 2653 余量 **5172**。权威判定仍是通过的 Kotlin 用例本身。

## Failures

无 (cwd=`app/` 时)。2 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

从仓库根运行时首个失败 (预期行为): `java.lang.AssertionError: working dir must be app/ ...` @ `TestHygieneTest.kt:37`。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS; 不涉及 Android 运行时 (本套件也不需要)。
- 扫描对象是**当前工作树** (HEAD `391efd8` + 335 处未提交改动), 结论只描述运行那一刻的树; 并发流继续改测试文件后断言面总量会变。
- 我的 7825 是独立 Python 复算的**近似值** (Java/Kotlin 正则与 Python 正则在边界字符上可能有细微差异); 棘轮的权威结果以通过的 Kotlin 用例为准。
- 无 JUnit XML 报告 (只有 `JUnitCore` 控制台汇总); 无覆盖率、无变异测试、无 ktlint/detekt 门禁; 未运行 Gradle `testDebugUnitTest`, 不代表全仓其余用例。
- 该门禁只检查它列出的六类假绿模式; 条件断言 (`if (x != null) { assert… }`) 与测试方法内 `Thread.sleep` 明确不在覆盖范围内 (KDoc 已声明)。

## 结论

- `TestHygieneTest`: **PASS (2/2)**, cwd 必须为 `app/` (仓库根运行 2 失败, 属预期守卫行为)。
- 断言面棘轮在本波次新增之后**仍成立** (7825 ≥ 2653)。
- 本轮**未发现真实 bug**。
