package cn.srv0.sshinjector.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [ServerDeleter] 的**结构守卫** (纯 JVM, 读源码文本): 锁死"删行 → 提升 → finally 清 last"的契约。
 *
 * 行为面已由 [ServerDeleterTest] 覆盖 (提升失败/取消仍清 last); 这里守的是**结构本身**:
 * 把清理从 `finally` 挪回提升之后的一行顺序代码, 成功路径的行为用例照样全绿, 但
 * "提升失败/被取消时也必须清"的语义已经消失 —— 只有源码文本断言能稳定拦住这种漂移。
 */
class ServerDeleterSourceGuardTest {
    @Test
    fun `delete row happens before the try that wraps promotion`() {
        val text = sourceText()
        val deleteIndex = indexOfRequired(text, "serverRepository.deleteServer(id)")
        val tryIndex = indexOfRequired(text, "try {", fromIndex = deleteIndex)
        val promoteIndex =
            indexOfRequired(text, "serverRepository.setActiveServer(it)", fromIndex = tryIndex)
        val finallyIndex = indexOfRequired(text, "finally {", fromIndex = tryIndex)

        assertTrue(
            "删行是失败闸门, 必须排在 try 之前 (行还在时不能提升/清 last): " +
                "delete=$deleteIndex try=$tryIndex",
            deleteIndex < tryIndex,
        )
        assertTrue(
            "提升必须在 try 体内且在 finally 之前: " +
                "try=$tryIndex promote=$promoteIndex finally=$finallyIndex",
            promoteIndex > tryIndex && promoteIndex < finallyIndex,
        )
    }

    @Test
    fun `clearLastServerId is called exactly once and only inside the finally`() {
        val text = sourceText()
        val callSites = clearCallSites(text)
        val finallyBlock = finallyBlock(text)
        val tryIndex = indexOfRequired(text, "try {")

        assertEquals(
            "clearLastServerId() 必须恰好一个调用点 (found at $callSites)",
            1,
            callSites.size,
        )
        val clearIndex = callSites.single()
        assertTrue(
            "唯一调用点必须落在 finally 块内: clear=$clearIndex finally=$finallyBlock",
            clearIndex in finallyBlock,
        )
        assertTrue(
            "finally 之外不得有调用 (尤其不能在提升之后直接写一行): " +
                "clear=$clearIndex try=$tryIndex finally=$finallyBlock",
            callSites.all { it in finallyBlock },
        )
    }

    @Test
    fun `the single clear is wrapped by withContext NonCancellable inside finally`() {
        val text = sourceText()
        val finallyBlock = finallyBlock(text)
        val region = text.substring(finallyBlock.first, finallyBlock.last)

        val nonCancellableIndex = indexOfRequired(region, "withContext(NonCancellable)")
        val openBrace = region.indexOf('{', nonCancellableIndex)
        assertTrue(
            "withContext(NonCancellable) 必须带 lambda 体: index=$nonCancellableIndex",
            openBrace > nonCancellableIndex,
        )
        val closeBrace = matchingBrace(region, openBrace)
        val clearIndex = indexOfRequired(region, "clearLastServerId()")

        assertTrue(
            "清 last 必须在 NonCancellable 的 lambda 体内: " +
                "clear=$clearIndex block=$openBrace..$closeBrace",
            clearIndex in (openBrace + 1) until closeBrace,
        )
    }

    @Test
    fun `kdoc documents the order and why the clear lives in finally`() {
        val text = sourceText()
        val kdoc = text.substring(0, indexOfRequired(text, "@Singleton"))
        val orderStart = indexOfRequired(kdoc, "执行顺序")
        val rationaleStart = indexOfRequired(kdoc, "为什么是这个顺序", fromIndex = orderStart)
        val order = kdoc.substring(orderStart, rationaleStart)

        val deletePos = indexOfRequired(order, "2. 删行")
        val promotePos = indexOfRequired(order, "3. 提升默认")
        val clearPos = indexOfRequired(order, "4. 清 `lastServerId`")
        val finallyPos = indexOfRequired(order, "finally", fromIndex = clearPos)

        assertTrue(
            "KDoc 顺序列表必须写清 删行 → 提升 → 清 last → finally: " +
                "indices $deletePos,$promotePos,$clearPos,$finallyPos",
            deletePos < promotePos && promotePos < clearPos && clearPos < finallyPos,
        )

        val rationale = kdoc.substring(rationaleStart)
        assertTrue(
            "KDoc 必须解释清理为什么放在 finally (而不是提升之后的一行顺序代码)",
            rationale.contains("finally"),
        )
        assertTrue(
            "KDoc 必须说明 lastServerId 悬空 (dangling) 的后果",
            rationale.contains("悬空") || rationale.contains("dangling"),
        )
    }

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根, 找不到就带绝对路径失败, 绝不静默跳过。 */
    private fun sourceText(): String {
        val relative = "src/main/java/cn/srv0/sshinjector/domain/usecase/ServerDeleter.kt"
        val candidates = listOf(File(relative), File("app/$relative"))
        val file = candidates.firstOrNull { it.isFile }
        if (file == null) {
            throw AssertionError(
                "缺少 ServerDeleter.kt (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { it.absolutePath },
            )
        }
        return file.readText()
    }

    /** 找标记并返回下标; 找不到直接失败 (返回 -1 继续比较只会得到无意义的断言)。 */
    private fun indexOfRequired(
        text: String,
        marker: String,
        fromIndex: Int = 0,
    ): Int {
        val index = text.indexOf(marker, fromIndex)
        assertTrue("源码里缺少标记 `$marker` (from=$fromIndex)", index >= 0)
        return index
    }

    /**
     * `finally { … }` 的花括号区间 (含两端花括号) 的绝对下标范围。
     *
     * 不用"找下一个 `}`"的朴素做法: 提升与清理之间还有 `if` / `withContext` 两层嵌套。
     */
    private fun finallyBlock(text: String): IntRange {
        val finallyIndex = indexOfRequired(text, "finally {")
        val openBrace = text.indexOf('{', finallyIndex)
        return openBrace..matchingBrace(text, openBrace)
    }

    /** 所有 `clearLastServerId(` 调用的下标 (允许标识符与括号之间有空白)。 */
    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun clearCallSites(text: String): List<Int> =
        Regex("clearLastServerId\\s*\\(").findAll(text).map { it.range.first }.toList()

    /** 从 [openIndex] 的 `{` 开始配对, 返回配对 `}` 的下标; 跳过行注释与字符串字面量。 */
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
            when {
                text.startsWith("//", i) -> {
                    val lineEnd = text.indexOf('\n', i)
                    i = if (lineEnd < 0) text.length else lineEnd
                }
                text[i] == '"' -> {
                    i++
                    while (i < text.length && text[i] != '"') {
                        if (text[i] == '\\') i++
                        i++
                    }
                }
                text[i] == '{' -> depth++
                text[i] == '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        throw AssertionError("从 $openIndex 开始的花括号不配对")
    }
}
