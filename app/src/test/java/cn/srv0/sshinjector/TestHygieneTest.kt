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
 * - `assertTrue(true)` / `assertTrue( true )`
 * - `assertEquals(x, x)` 同表达式自比较
 * - Kotlin 裸 `assert(...)` (不是 JUnit, 依赖 `-ea`, 且失败信息不可读)
 *
 * 规则扩展前先观察误报: 条件断言 (`if (x != null) { assert… }`) 与测试方法内
 * `Thread.sleep` 需要 allowlist, 暂不纳入。
 */
class TestHygieneTest {
    private val testRoot = File("src/test/java")

    @Test
    fun `test sources contain no vacuous assertions`() {
        assertTrue(
            "working dir must be app/ (cwd=${File(".").absolutePath}), otherwise this gate silently scans nothing",
            testRoot.isDirectory,
        )
        val vacuous = "assertTrue(" + "true)"
        val bareAssert = Regex("(?<![.\\w])" + "assert" + "\\s*\\(")
        val selfCompare = Regex("assertEquals\\(\\s*([A-Za-z_][\\w.]*)\\s*,\\s*\\1\\s*\\)")
        val offenders = mutableListOf<String>()

        testRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
                    val where = "${file.name}:${index + 1}"
                    if (line.contains(vacuous)) offenders += "$where 恒真断言 (assert true)"
                    if (bareAssert.containsMatchIn(line)) offenders += "$where Kotlin 裸断言调用 (应使用 JUnit 断言)"
                    if (selfCompare.containsMatchIn(line)) offenders += "$where 自比较断言 (两个参数是同一表达式)"
                }
            }

        assertTrue(
            "测试源码里存在无意义断言 (不会因生产代码改坏而失败):\n" + offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }
}
