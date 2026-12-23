package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `回程闸门阻塞` 渲染的结构守卫 (纯 JVM, 只读源码文本)。
 *
 * 行为值已由 [TcpLockWaitDiagnosticsTest] 的边界用例覆盖; 这里守的是"改一行照样能编译、出错只能
 * 靠真机日志判读"的结构不变量:
 *
 * 1. `diagnostics()` 只经 `blockedMillisText(flowBlockedMillis.get())` 渲染原始毫秒值, 恰好一次;
 * 2. 渲染前不得先把原始值除以 1000 (毫秒级真值被整秒截断, 1.9s 与 1.0s 再也分不开);
 * 3. 三档分支 (`<= 0` / `< 1000` / else) 齐全且顺序固定;
 * 4. 全程整数运算, 不用 `String.format` / 浮点 (小数点会跟 locale 变成逗号);
 * 5. 十分位是**截断** (`(millis % 1000) / 100`) 而不是四舍五入 (1999 → 1.9s, 不是 2.0s);
 * 6. 边界用例本身覆盖每个档位边界与负值, 并钉住截断后的期望文案。
 *
 * 与 [TcpStateMachineSourceGuardTest] 同一套读源码方式: 兼容 cwd = `app/` 与仓库根,
 * 找不到文件就带绝对路径失败, 绝不静默跳过。
 */
class BlockedMillisTextSourceGuardTest {
    @Test
    fun `diagnostics renders the raw counter through blockedMillisText exactly once`() {
        val body = diagnosticsBody()
        val calls = Regex("""blockedMillisText\s*\(""").findAll(body).toList()
        assertEquals("diagnostics() 里 blockedMillisText 必须恰好一个调用点: $body", 1, calls.size)
        val rawCalls = Regex("""blockedMillisText\s*\(\s*flowBlockedMillis\.get\(\)\s*\)""").findAll(body).toList()
        assertEquals(
            "唯一调用必须直接消费 flowBlockedMillis.get() (不得先换算/截断): $body",
            1,
            rawCalls.size,
        )
        val label = indexOfRequired(body, "回程闸门阻塞")
        assertTrue(
            "调用必须跟在 `回程闸门阻塞` 标签之后 (字段语义靠标签判读): " +
                "label=$label call=${calls.single().range.first}",
            label < calls.single().range.first,
        )
        val fileCode = codeOnly(readSource(TCP_DIAGNOSTICS))
        val fileCalls = Regex("""(?<!fun )blockedMillisText\s*\(""").findAll(fileCode).toList()
        assertEquals("blockedMillisText 在定义之外只应有这一个调用点: $fileCalls", 1, fileCalls.size)
    }

    @Test
    fun `diagnostics never divides the raw millis by a thousand before rendering`() {
        val code = codeOnly(readSource(TCP_DIAGNOSTICS))
        assertFalse(
            "不得含 `flowBlockedMillis.get() / 1000`: 先截成整秒会丢掉毫秒级真值",
            code.contains("flowBlockedMillis.get() / 1000"),
        )
        val divisions = Regex("""flowBlockedMillis\.get\(\)\s*/""").findAll(code).map { it.value }.toList()
        assertFalse("不得对原始计数做任何除法 (空白变体也算): $divisions", divisions.isNotEmpty())
    }

    @Test
    fun `blockedMillisText keeps the three magnitude branches in a fixed order`() {
        val body = blockedMillisTextBody()
        val nonPositive = indexOfRequired(body, "millis <= 0")
        val subSecond = indexOfRequired(body, "millis < 1000")
        val seconds = indexOfRequired(body, "else ->")
        assertTrue(
            "三档必须按 `<= 0` → `< 1000` → else 排列: indices $nonPositive,$subSecond,$seconds",
            nonPositive < subSecond && subSecond < seconds,
        )
        assertTrue("非正档必须渲染成 `0ms` (负值也按 0, 不扩散成 -1ms): $body", body.contains("\"0ms\""))
        assertTrue("亚秒档必须保留 ms 单位: $body", body.contains("\"\${millis}ms\""))
    }

    @Test
    fun `blockedMillisText is integer-only and locale independent`() {
        val body = blockedMillisTextBody()
        assertTrue("整秒必须来自整数除法: $body", body.contains("millis / 1000"))
        assertTrue("十分位必须来自取余: $body", body.contains("millis % 1000"))
        val forbidden =
            listOf(
                "String.format",
                ".format(",
                "toDouble",
                "toFloat",
                "NumberFormat",
                "Math.round",
                "roundToInt",
                "roundToLong",
            )
        val hits = forbidden.filter { body.contains(it) }
        assertEquals("不得用浮点/locale 格式化 (小数点跟着 locale 走): hits=$hits body=$body", emptyList<String>(), hits)
    }

    @Test
    fun `tenths are truncated from the remainder instead of rounded`() {
        val body = blockedMillisTextBody()
        val elseBranch = body.substring(indexOfRequired(body, "else ->"))
        assertTrue(
            "十分位必须写成 `(millis % 1000) / 100` (截断): $elseBranch",
            Regex("""\$\{\s*\(\s*millis\s*%\s*1000\s*\)\s*/\s*100\s*\}""").containsMatchIn(elseBranch),
        )
        assertTrue(
            "整秒与十分位必须以字面量 `.` 拼成 `X.Ys`: $elseBranch",
            Regex("""\$\{\s*millis\s*/\s*1000\s*\}\.\$\{""").containsMatchIn(elseBranch),
        )
        assertFalse(
            "不得给余数加半再除 (1999 必须渲染成 1.9s, 不是 2.0s): $elseBranch",
            Regex("""%\s*1000\s*\+\s*\d""").containsMatchIn(elseBranch),
        )
    }

    @Test
    fun `boundary test covers every regime including negatives`() {
        val body = boundaryTestBody()
        listOf(
            "blockedMillisText(0)",
            "blockedMillisText(999)",
            "blockedMillisText(1000)",
            "blockedMillisText(1500)",
            "blockedMillisText(1999)",
            "blockedMillisText(60_000)",
        ).forEach { call ->
            assertTrue("边界用例必须包含 $call: $body", body.contains(call))
        }
        assertTrue(
            "边界用例必须包含负值 (异常累计只按 0 显示): $body",
            Regex("""blockedMillisText\(-\d""").containsMatchIn(body),
        )
    }

    @Test
    fun `boundary test pins the truncated expected text at every boundary`() {
        val body = boundaryTestBody()
        listOf(
            "\"0ms\", blockedMillisText(0)",
            "\"999ms\", blockedMillisText(999)",
            "\"1.0s\", blockedMillisText(1000)",
            "\"1.5s\", blockedMillisText(1500)",
            "\"1.9s\", blockedMillisText(1999)",
            "\"60.0s\", blockedMillisText(60_000)",
            "\"0ms\", blockedMillisText(-1)",
        ).forEach { expected ->
            assertTrue("边界断言必须钉住 `assertEquals($expected)`: $body", body.contains(expected))
        }
    }

    private fun diagnosticsBody(): String = expressionBody(codeOnly(readSource(TCP_DIAGNOSTICS)), DIAGNOSTICS_SIGNATURE)

    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun blockedMillisTextBody(): String =
        functionBody(codeOnly(readSource(TCP_DIAGNOSTICS)), BLOCKED_MILLIS_SIGNATURE)

    private fun boundaryTestBody(): String = functionBody(codeOnly(readSource(LOCK_WAIT_TEST)), BOUNDARY_TEST_SIGNATURE)

    /** 读生产/测试源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根, 找不到就带绝对路径失败。 */
    private fun readSource(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"))
        val file = candidates.firstOrNull { it.isFile }
        if (file == null) {
            throw AssertionError(
                "缺少源码文件 $relative (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { it.absolutePath },
            )
        }
        return file.readText()
    }

    /**
     * 去掉注释、保留字符串原文的代码视图。
     *
     * KDoc 里会提到 `String.format` / `1999 → 1.9s` 这类被守卫的标记, 直接在原文上搜
     * 会产生假命中; 字符串必须保留 (断言要匹配 `"0ms"` / `"1.9s"` 这些渲染结果)。
     */
    private fun codeOnly(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> {
                    val end = text.indexOf('\n', i)
                    i = if (end < 0) text.length else end
                }
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                }
                text[i] == '"' -> {
                    val start = i
                    i++
                    while (i < text.length && text[i] != '"') {
                        i += if (text[i] == '\\') 2 else 1
                    }
                    if (i < text.length) i++ // 跳过收尾引号
                    out.append(text, start, i)
                }
                else -> {
                    out.append(text[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    /**
     * 表达式体函数: 从签名到下一个空行 (本仓库文件风格)。
     *
     * 体内若出现空行会被提前截断, 后续断言因缺标记而显式失败 (不会静默通过) —— 这是刻意
     * 选择"失败可见"而不是写一套完整的 Kotlin 表达式解析。
     */
    private fun expressionBody(
        text: String,
        signature: String,
    ): String {
        val start = indexOfRequired(text, signature)
        val end = text.indexOf("\n\n", start)
        if (end < 0) throw AssertionError("表达式体未以空行结束: `$signature`")
        return text.substring(start, end)
    }

    /** 从 [signature] 起的函数体 (含两端花括号), 用 brace-aware 配对定界。 */
    private fun functionBody(
        text: String,
        signature: String,
    ): String {
        val start = indexOfRequired(text, signature)
        val open = indexOfRequired(text, "{", fromIndex = start)
        val close = matchingBrace(text, open)
        return text.substring(open, close + 1)
    }

    /** 找标记并返回下标; 找不到直接失败 (返回 -1 继续比较只会得到无意义的断言)。 */
    private fun indexOfRequired(
        text: String,
        marker: String,
        fromIndex: Int = 0,
    ): Int {
        val index = text.indexOf(marker, fromIndex)
        if (index < 0) throw AssertionError("源码里缺少标记 `$marker` (from=$fromIndex)")
        return index
    }

    /** 从 [openIndex] 的 `{` 开始配对, 返回配对 `}` 的下标; 跳过字符串字面量。 */
    private fun matchingBrace(
        text: String,
        openIndex: Int,
    ): Int {
        if (openIndex !in text.indices || text[openIndex] != '{') {
            throw AssertionError("matchingBrace 需要 `{` 作为起点: index=$openIndex")
        }
        var depth = 0
        var i = openIndex
        while (i < text.length) {
            when (text[i]) {
                '"' -> {
                    i++
                    while (i < text.length && text[i] != '"') {
                        i += if (text[i] == '\\') 2 else 1
                    }
                }
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        throw AssertionError("从 $openIndex 开始的花括号不配对")
    }

    private companion object {
        const val TCP_DIAGNOSTICS = "src/main/java/cn/srv0/sshinjector/domain/vpn/TcpDiagnostics.kt"
        const val LOCK_WAIT_TEST = "src/test/java/cn/srv0/sshinjector/domain/vpn/TcpLockWaitDiagnosticsTest.kt"
        const val DIAGNOSTICS_SIGNATURE = "fun TcpStateMachine.diagnostics(): String ="
        const val BLOCKED_MILLIS_SIGNATURE = "internal fun blockedMillisText(millis: Long): String ="
        const val BOUNDARY_TEST_SIGNATURE = "blocked millis text keeps milliseconds below one second"
    }
}
