package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * planner 时钟接线的结构守卫: 纯 JVM, 只读源码文本。
 *
 * 行为面 (默认时钟的读数落在 `System.nanoTime()` 区间内) 已由 [ChannelOpenPlannerTest] 覆盖;
 * 这里守的是"哪个时钟接到哪里"这条接线:
 *
 * 1. `JschSshClient.createDirectChannel` 构造 [ChannelOpenPlanner] 时**不得注入墙钟**,
 *    只能省略 `clock` (用生产默认值) 或显式传 `DEFAULT_PLANNER_CLOCK`;
 * 2. 构造参数默认值必须是 `DEFAULT_PLANNER_CLOCK`, 且它委托 `monotonicNowMs()`;
 * 3. `monotonicNowMs()` 的来源是 `System.nanoTime()`;
 * 4. 迟滞后置 (`isRecentlyStalled` / `lastOpenStallAtMs`) 刻意保留墙钟语义,
 *    该分离必须写在 KDoc 里。
 *
 * 读不到源码时带解析后的绝对候选路径失败, 绝不静默跳过。
 */
class JschPlannerClockSourceGuardTest {
    @Test
    fun `planner construction never injects a wall clock`() {
        val call = balancedCall(codeOnly(readSource(JSCH_CLIENT)), "ChannelOpenPlanner(")

        assertFalse(
            "ChannelOpenPlanner 构造不得注入墙钟 (currentTimeMillis 只属于迟滞/排序, " +
                "预算必须走单调时钟): $call",
            call.contains("currentTimeMillis"),
        )
        val clockArgs =
            Regex("""clock\s*=\s*([^,\n)]+)""")
                .findAll(call)
                .map { it.groupValues[1].trim() }
                .toList()
        assertTrue(
            "clock= 只允许省略 (用默认值) 或显式 DEFAULT_PLANNER_CLOCK, 实际: $clockArgs",
            clockArgs.all { it == "DEFAULT_PLANNER_CLOCK" },
        )
    }

    @Test
    fun `constructor default delegates to the monotonic clock`() {
        val code = codeOnly(readSource(PLANNER))

        assertTrue(
            "clock 构造参数的默认值必须是 DEFAULT_PLANNER_CLOCK (可观测常量): $code",
            Regex("""clock:\s*\(\)\s*->\s*Long\s*=\s*DEFAULT_PLANNER_CLOCK""").containsMatchIn(code),
        )
        assertTrue(
            "DEFAULT_PLANNER_CLOCK 必须委托 monotonicNowMs(), 不得内联时钟: $code",
            Regex("""DEFAULT_PLANNER_CLOCK[^\n=]*=\s*\{\s*monotonicNowMs\(\)\s*\}""").containsMatchIn(code),
        )
    }

    @Test
    fun `monotonicNowMs reads the nanoTime source`() {
        val code = codeOnly(readSource(PLANNER))

        assertTrue(
            "monotonicNowMs 必须读 System.nanoTime() (墙钟会被 NTP 校时前跳/回跳): $code",
            Regex("""fun monotonicNowMs\(\)\s*:\s*Long\s*=\s*System\.nanoTime\(\)""").containsMatchIn(code),
        )
    }

    @Test
    fun `stall demotion stays wall clock and the separation is documented`() {
        val text = readSource(PLANNER)
        val missing = listOf("isRecentlyStalled", "lastOpenStallAtMs", "墙钟").filterNot { text.contains(it) }

        assertTrue(
            "KDoc 必须记录迟滞判据的墙钟语义 (与 planner 单调时钟刻意分离), 缺少: $missing",
            missing.isEmpty(),
        )
        val ordering = readSource(ORDERING)
        assertTrue(
            "候选排序必须继续把墙钟 nowMs 交给 isRecentlyStalled: $ordering",
            ordering.contains("ChannelOpenBudget.isRecentlyStalled(it.lastOpenStallAtMs, nowMs)"),
        )
    }

    @Test
    fun `missing source fails with the absolute candidate paths`() {
        val relative = "src/main/java/cn/srv0/sshinjector/data/remote/ssh/DoesNotExist.kt"
        val expected = listOf(File(relative).absolutePath, File("app/$relative").absolutePath)
        val failure = assertThrows(AssertionError::class.java) { readSource(relative) }
        val message = failure.message.orEmpty()
        val missing = expected.filterNot { message.contains(it) }

        assertTrue(
            "缺少源码必须带全部绝对候选路径 $expected 失败: $message",
            missing.isEmpty(),
        )
    }

    /** 读源码; 兼容 cwd = `app/` (Gradle) 与仓库根, 找不到就带绝对候选路径失败。 */
    private fun readSource(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"))
        val file =
            candidates.firstOrNull { it.isFile }
                ?: throw AssertionError(
                    "缺少源码文件 $relative (cwd=${File(".").absolutePath}); 已尝试: " +
                        candidates.joinToString { it.absolutePath },
                )
        return file.readText()
    }

    /** 去掉整行注释/KDoc: 文档里提到某个标记不算一次真实用法。 */
    private fun codeOnly(text: String): String =
        text
            .lines()
            .filterNot { line ->
                val trimmed = line.trimStart()
                trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")
            }.joinToString("\n")

    /** 从 `marker` (以 `(` 结尾) 起到配对 `)` 的完整调用文本。 */
    private fun balancedCall(
        text: String,
        marker: String,
    ): String {
        val start = indexOfRequired(text, marker)
        var depth = 0
        var index = start + marker.length - 1
        while (index < text.length) {
            when (text[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return text.substring(start, index + 1)
                }
            }
            index++
        }
        throw AssertionError("`$marker` 的括号不配对: start=$start")
    }

    /** 找标记并返回下标; 找不到直接失败 (继续比较 -1 只会得到无意义的断言)。 */
    private fun indexOfRequired(
        text: String,
        marker: String,
        fromIndex: Int = 0,
    ): Int {
        val index = text.indexOf(marker, fromIndex)
        assertTrue("源码里缺少标记 `$marker` (from=$fromIndex)", index >= 0)
        return index
    }

    private companion object {
        private const val JSCH_CLIENT = "src/main/java/cn/srv0/sshinjector/data/remote/ssh/JschSshClient.kt"
        private const val PLANNER = "src/main/java/cn/srv0/sshinjector/data/remote/ssh/ChannelOpenPlanner.kt"
        private const val ORDERING = "src/main/java/cn/srv0/sshinjector/data/remote/ssh/ChannelCandidateOrdering.kt"
    }
}
