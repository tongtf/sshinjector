package cn.srv0.sshinjector

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 测试卫生门禁 (2026-11-30 测试审计收口)。
 *
 * 审计里反复出现的两类"假绿"是**恒真断言**与**自比较**；它们不会因为生产代码改坏而失败,
 * 但会让用例数量和报告的"通过率"产生错误的安全感。这里用源码扫描把这两类挡在 CI 外。
 *
 * 只做**无争议**的检查 (没有 allowlist), 避免规则本身变成维护负担:
 * - `assertTrue(true)` / `assertTrue( true )` (含任意空白)
 * - `assertEquals(x, x)` 同表达式自比较 (含三参数 `assertEquals(msg, x, x)`)
 * - Kotlin 裸 `assert(...)` (不是 JUnit, 依赖 `-ea`, 且失败信息不可读)
 * - `@Ignore` / `Assume.` (静默跳过 = 用例不存在)
 * - `runCatching { ... }.isSuccess` (吞掉异常, 失败路径不报错; 支持跨行)
 * - **断言面棘轮**: 全量测试源码的断言类 token (`assert*(` / `fail(` / `verify(`)
 *   总量只许上调不许下调。用例数基线 (`scripts/test-baseline.json`) 防"删用例",
 *   覆盖率棘轮防"删代码路径", 但都拦不住"**用例还在、断言被掏空**"这种假绿 ——
 *   没有断言的用例照样执行代码行 (覆盖率不掉)、照样计入用例数。
 *   2026-12-10 全量审计 (947 用例逐个提取方法体, 含表达式体/Mockito verify/异常即断言
 *   三种合法形态) 确认 0 个空用例后钉住基线; 补断言只需上调常量。
 *
 * 规则扩展前先观察误报: 条件断言 (`if (x != null) { assert… }`) 与测试方法内
 * `Thread.sleep` 需要 allowlist, 暂不纳入。
 */
class TestHygieneTest {
    private val testRoot = File("src/test/java")

    /** 断言面基线 (只升不降): 见类 KDoc; 审计口径 = 2653 (2026-12-10)。 */
    private val minAssertionSurface = 2653

    @Test
    fun `test sources contain no vacuous assertions`() {
        assertTrue(
            "working dir must be app/ (cwd=${File(".").absolutePath}), otherwise this gate silently scans nothing",
            testRoot.isDirectory,
        )
        val vacuous = Regex("assertTrue\\s*\\(\\s*true\\s*\\)")
        val bareAssert = Regex("(?<![.\\w])" + "assert" + "\\s*\\(")
        val selfCompareTwoArgs = Regex("assertEquals\\s*\\(\\s*([A-Za-z_][\\w.]*)\\s*,\\s*\\1\\s*\\)")
        val selfCompareThreeArgs = Regex("assertEquals\\s*\\([^,()]+,\\s*([A-Za-z_][\\w.]*)\\s*,\\s*\\1\\s*\\)")
        val skipped = Regex("@Ignore|Assume\\.")
        // 跨行形态: runCatching { ... } 与 .isSuccess 之间允许换行 (lambda 体内不含嵌套花括号)
        val swallowed = Regex("runCatching\\s*\\{[^{}]*\\}\\s*\\.isSuccess", RegexOption.DOT_MATCHES_ALL)
        // 单行形态 (旧规则, 必须保留): 上面的跨行正则用 [^{}] 限制 lambda 体, 遇到嵌套花括号
        // (如 runCatching { if (x) { ... } }) 就匹配不到; 单行场景用贪婪 .* 兜住。
        val swallowedSingleLine = Regex("runCatching\\s*\\{.*\\}\\s*\\.isSuccess")
        val offenders = mutableListOf<String>()

        testRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                // 扫描器自身必然包含这些规则字符串, 不参与自检 (它不是业务用例)。
                if (file.name == "TestHygieneTest.kt") return@forEach
                val text = file.readText()
                file.readLines().forEachIndexed { index, line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
                    val where = "${file.name}:${index + 1}"
                    if (vacuous.containsMatchIn(line)) offenders += "$where 恒真断言 (assert true)"
                    if (bareAssert.containsMatchIn(line)) offenders += "$where Kotlin 裸断言调用 (应使用 JUnit 断言)"
                    if (selfCompareTwoArgs.containsMatchIn(line) || selfCompareThreeArgs.containsMatchIn(line)) {
                        offenders += "$where 自比较断言 (两个参数是同一表达式)"
                    }
                    if (skipped.containsMatchIn(line)) offenders += "$where 静默跳过的用例 (@Ignore/Assume)"
                    if (swallowedSingleLine.containsMatchIn(line)) {
                        offenders += "$where runCatching.isSuccess 吞掉异常"
                    }
                }
                swallowed.findAll(text).forEach { match ->
                    val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                    if (!isCommentLine(text, match.range.first)) {
                        offenders += "${file.name}:$line runCatching.isSuccess 吞掉异常"
                    }
                }
            }

        assertTrue(
            "测试源码里存在无意义断言 (不会因生产代码改坏而失败):\n" + offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test
    fun `assertion surface must not shrink (tests hollowed out without failing)`() {
        val token = Regex("""\b(?:assert\w*|fail|verify)\s*\(""")
        var surface = 0
        testRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "TestHygieneTest.kt" }
            .sortedBy { it.path }
            .forEach { file ->
                file.readLines().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEach
                    surface += token.findAll(line).count()
                }
            }
        assertTrue(
            "断言面缩水 ($surface < $minAssertionSurface): 用例可能被掏空成假绿 " +
                "(删断言但保留用例数/覆盖率都拦不住)。补断言或显式上调 minAssertionSurface。",
            surface >= minAssertionSurface,
        )
    }

    /** 匹配起点所在行是否整行注释 (`//` 或 KDoc `*`), 避免文档示例被误报。 */
    private fun isCommentLine(
        text: String,
        offset: Int,
    ): Boolean {
        val lineStart = text.lastIndexOf('\n', offset - 1).let { if (it < 0) 0 else it + 1 }
        val lineEnd = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
        val line = text.substring(lineStart, lineEnd).trim()
        return line.startsWith("//") || line.startsWith("*")
    }
}
