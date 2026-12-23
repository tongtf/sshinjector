package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `DomainStatsStore` 的**会话代际协议**结构守卫 (纯 JVM, 只读源码文本)。
 *
 * 行为面由 `DomainStatsStoreTest` 的代际用例覆盖 (旧 sweep 不碰新表 / 新 sweep 照常淘汰 /
 * 旧完成回调不清新在途标记); 这里守的是"删一行照样编译、出错只在真机日志里表现为淘汰永久
 * 停摆或旧会话结果写进新会话"的结构不变量:
 *
 * 1. `clear()` 在 `synchronized(gate)` 内推进 `sessionEpoch`, 并在同一块内复位门控 /
 *    `trimRequested` / `trimInFlight`, 以及 `map.clear()` 与 `trimPending = false`
 *    (表清空与代际推进同临界区, 不与捕获新代际的 sweep 交错);
 * 2. `maybeTrim` 在排队临界区内捕获代际, 并把它交给 `sweepAndTrim`;
 * 3. sweep 的提交区在 `gate` 内复核代际, 之后才删除条目 / 复位 `trimPending` / 累加淘汰数;
 * 4. 完成回调的状态改写全部被捕获的代际门控;
 * 5. 旧完成回调不能补排, 也不能清掉新 sweep 的在途标记;
 * 6. `sessionEpoch` 的任何读写都在 `gate` 内 (`isCurrentEpoch` / `trimNowForTest` 也不例外)。
 *
 * 与 `TcpStateMachineSourceGuardTest` 同一套读源码方式: 兼容 cwd = `app/` 与仓库根,
 * 找不到文件就带绝对路径失败, 绝不静默跳过。
 */
class DomainStatsStoreEpochSourceGuardTest {
    @Test
    fun `clear advances the epoch inside the gate block`() {
        val body = clearBody()
        val block = singleBraceBlock(body, "synchronized(gate) {")
        val epoch = indexOfRequired(body, "sessionEpoch++")

        assertTrue(
            "clear() 必须在 synchronized(gate) 内推进 sessionEpoch (代际靠这把锁线性化): epoch=$epoch block=$block",
            epoch in block,
        )
    }

    @Test
    fun `clear resets the window, the merge flag and the in-flight marker in the same block`() {
        val body = clearBody()
        val block = singleBraceBlock(body, "synchronized(gate) {")

        listOf("nextTrimAllowedAtMs = 0L", "trimRequested = false", "trimInFlight = false").forEach { reset ->
            val at = indexOfRequired(body, reset)
            assertTrue(
                "clear() 必须在 gate 块内复位 `$reset` (否则新会话继承旧会话的门控/合并/在途状态): at=$at block=$block",
                at in block,
            )
        }
    }

    @Test
    fun `clear advances the epoch before clearing the map`() {
        val body = clearBody()
        val epoch = indexOfRequired(body, "sessionEpoch++")
        val mapClear = indexOfRequired(body, "map.clear()")

        assertTrue(
            "map.clear() 必须在推进代际之后 (落地与 clear 以代际线性化: 旧 sweep 要么先完成, 要么整轮作废): " +
                "epoch=$epoch mapClear=$mapClear",
            epoch < mapClear,
        )
    }

    @Test
    fun `maybeTrim captures the epoch at queue time, before the sweep starts`() {
        val body = maybeTrimBody()
        val capture = indexOfRequired(body, "sweepEpoch = sessionEpoch")
        val queueBlock =
            braceBlocks(body, "synchronized(gate) {").firstOrNull { block ->
                indexOfRequired(body, "trimInFlight = true") in block
            }

        assertTrue(
            "代际必须在置 trimInFlight = true 的同一个 gate 块内捕获 (排队时, 不是任务开始跑时): " +
                "capture=$capture queueBlock=$queueBlock",
            queueBlock != null && capture in queueBlock,
        )
        val launch = indexOfRequired(body, "trimScope.launch")
        assertTrue(
            "代际捕获必须早于 trimScope.launch (启动时再读会漏掉排队期间发生的 clear): capture=$capture launch=$launch",
            capture < launch,
        )
    }

    @Test
    fun `maybeTrim hands the captured epoch to the sweep`() {
        val body = maybeTrimBody()

        assertTrue(
            "sweepAndTrim 必须收到排队时捕获的 sweepEpoch (不得在任务里重新读取代际): sweepAndTrim(nowMs, sweepEpoch) 缺失",
            Regex("""sweepAndTrim\s*\(\s*nowMs\s*,\s*sweepEpoch\s*\)""").containsMatchIn(body),
        )
    }

    @Test
    fun `the sweep commit re-checks the epoch before removing entries`() {
        val body = sweepBody()
        val commit = singleBraceBlock(body, "synchronized(gate) {")
        val check = indexOfRequired(body, "sessionEpoch != epoch")

        assertTrue("提交区必须在 gate 内复核 sessionEpoch != epoch: check=$check commit=$commit", check in commit)

        val removals = Regex("""map\.remove\s*\(""").findAll(body).map { it.range.first }.toList()
        assertTrue("sweepAndTrim 必须真的删除条目 (至少一处 map.remove): $removals", removals.isNotEmpty())
        removals.forEach { at ->
            assertTrue(
                "map.remove@$at 必须在代际复核 ($check) 之后的 gate 块内 (收集阶段可能跑过了 clear): commit=$commit",
                at in commit && at > check,
            )
        }

        val fileRemovals = Regex("""map\.remove\s*\(""").findAll(storeCode()).map { it.range.first }.toList()
        assertEquals(
            "map.remove 只允许出现在 sweepAndTrim 的代际提交区, 别处的删除没有代际保护: file=$fileRemovals sweep=$removals",
            removals.size,
            fileRemovals.size,
        )
    }

    @Test
    fun `the sweep commit re-checks the epoch before touching the pending flag and the total`() {
        val body = sweepBody()
        val commit = singleBraceBlock(body, "synchronized(gate) {")
        val check = indexOfRequired(body, "sessionEpoch != epoch")

        val pendingReset = indexOfRequired(body, "trimPending = false")
        assertTrue(
            "trimPending 复位必须在代际复核之后的 gate 块内 (旧 sweep 不得清掉新会话的待淘汰标志): " +
                "reset=$pendingReset check=$check commit=$commit",
            pendingReset in commit && pendingReset > check,
        )
        val total = indexOfRequired(body, "trimmedTotalCount.addAndGet(")
        assertTrue(
            "淘汰计数必须在代际复核之后的 gate 块内 (旧 sweep 不得把淘汰数记到新会话): " +
                "total=$total check=$check commit=$commit",
            total in commit && total > check,
        )
    }

    @Test
    fun `the completion handler is gated by the captured epoch`() {
        val completion = completionBody()
        val guard = epochGuard(completion)
        val lock = singleBraceBlock(completion, "synchronized(gate) {")

        assertTrue(
            "代际守卫必须在 synchronized(gate) 内 (代际只在 gate 内读): guard=$guard lock=$lock",
            guard.first in lock,
        )

        val maybeTrim = maybeTrimBody()
        val resets = Regex("""trimInFlight\s*=\s*false""").findAll(maybeTrim).map { it.range.first }.toList()
        assertTrue("maybeTrim 必须有 trimInFlight 复位点 (否则在途标记永不清): $resets", resets.isNotEmpty())
        val guards = ifGuardBlocks(maybeTrim, "sweepEpoch == sessionEpoch")
        val ungated = resets.filter { reset -> guards.none { reset in it } }
        assertTrue(
            "trimInFlight 复位必须全部被代际复核门控 (调度拒绝分支与完成回调; 旧回调不得清新标记): " +
                "ungated=$ungated guards=$guards",
            ungated.isEmpty(),
        )

        val windowWrites = Regex("""nextTrimAllowedAtMs\s*=""").findAll(completion).map { it.range.first }.toList()
        assertTrue("完成回调必须有门控窗口写点: $windowWrites", windowWrites.isNotEmpty())
        val ungatedWrites = windowWrites.filter { at -> at !in guard }
        assertTrue(
            "完成回调对门控窗口的所有写入都必须在代际守卫内 (旧回调不得推后新会话的窗口): ungated=$ungatedWrites",
            ungatedWrites.isEmpty(),
        )
    }

    @Test
    fun `a stale completion cannot re-arm a follow-up`() {
        val completion = completionBody()
        val guard = epochGuard(completion)

        val followUpSet = indexOfRequired(completion, "followUp = true")
        assertTrue(
            "followUp 只能在代际守卫内置位 (旧会话的待办不得带进新会话): set=$followUpSet guard=$guard",
            followUpSet in guard,
        )
        assertTrue(
            "补排调用必须由 followUp 标志门控 (`if (followUp) maybeTrim(followUpAtMs)`), 不是无条件调用: $completion",
            Regex("""if\s*\(\s*followUp\s*\)\s*maybeTrim\s*\(\s*followUpAtMs\s*\)""").containsMatchIn(completion),
        )
    }

    @Test
    fun `every sessionEpoch access sits inside a gate block`() {
        val code = storeCode()
        val gateBlocks = braceBlocks(code, "synchronized(gate) {")
        val declaration = indexOfRequired(code, "private var sessionEpoch: Long = 0L") + "private var ".length
        val accesses = Regex("""\bsessionEpoch\b""").findAll(code).map { it.range.first }.toList()

        assertTrue("必须找到 sessionEpoch 的声明与使用点: $accesses", accesses.contains(declaration))
        val outside = accesses.filter { at -> at != declaration && gateBlocks.none { at in it } }
        assertTrue(
            "sessionEpoch 只能在 gate 内读写 (含 isCurrentEpoch / trimNowForTest), 锁外访问: $outside",
            outside.isEmpty(),
        )
    }

    private fun clearBody(): String = functionBody(storeCode(), "fun clear()")

    private fun maybeTrimBody(): String = functionBody(storeCode(), "fun maybeTrim(")

    private fun sweepBody(): String = functionBody(storeCode(), "private fun sweepAndTrim(")

    private fun completionBody(): String = functionBody(storeCode(), "job.invokeOnCompletion")

    /** 完成回调里唯一的代际守卫块 (`if (sweepEpoch == sessionEpoch) { ... }`)。 */
    private fun epochGuard(completion: String): IntRange {
        val guards = ifGuardBlocks(completion, "sweepEpoch == sessionEpoch")
        if (guards.size != 1) {
            throw AssertionError("完成回调必须恰好有一个代际守卫 `if (sweepEpoch == sessionEpoch)`: $guards")
        }
        return guards.single()
    }

    private fun storeCode(): String = codeOnly(readSource(DOMAIN_STATS_STORE))

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根。 */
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
     * KDoc 里会提到 `sessionEpoch` / `trimInFlight` 这类被守卫的标记, 直接在原文上搜索会产生
     * 假命中; 字符串必须保留, 否则 `synchronized(gate) {` 之外的标记匹配会失真。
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

    /** 条件里含 [conditionMarker] 的每个 `if (...)` 所带 `{...}` 块 (区间含两端花括号)。 */
    private fun ifGuardBlocks(
        text: String,
        conditionMarker: String,
    ): List<IntRange> {
        val blocks = mutableListOf<IntRange>()
        var from = 0
        while (true) {
            val ifIndex = text.indexOf("if (", from)
            if (ifIndex < 0) break
            val openParen = ifIndex + "if ".length
            val closeParen = matchingParen(text, openParen)
            if (text.substring(openParen + 1, closeParen).contains(conditionMarker)) {
                val brace = indexOfRequired(text, "{", fromIndex = closeParen)
                blocks += brace..matchingBrace(text, brace)
            }
            from = ifIndex + 2
        }
        return blocks
    }

    /** 从 [openIndex] 的 `(` 开始配对, 返回配对 `)` 的下标。 */
    private fun matchingParen(
        text: String,
        openIndex: Int,
    ): Int {
        if (openIndex !in text.indices || text[openIndex] != '(') {
            throw AssertionError("matchingParen 需要 `(` 作为起点: index=$openIndex")
        }
        var depth = 0
        var i = openIndex
        while (i < text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        throw AssertionError("从 $openIndex 开始的圆括号不配对")
    }

    /** [marker] (必须以 `{` 结尾) 每一处出现对应的花括号区间, 区间含两端花括号。 */
    private fun braceBlocks(
        text: String,
        marker: String,
    ): List<IntRange> {
        val blocks = mutableListOf<IntRange>()
        var markerIndex = text.indexOf(marker)
        while (markerIndex >= 0) {
            val open = markerIndex + marker.length - 1
            val block = open..matchingBrace(text, open)
            blocks += block
            markerIndex = text.indexOf(marker, block.last + 1)
        }
        return blocks
    }

    /** [marker] 必须恰好带一个花括号块; 返回该区间 (含两端花括号)。 */
    private fun singleBraceBlock(
        text: String,
        marker: String,
    ): IntRange {
        val blocks = braceBlocks(text, marker)
        if (blocks.size != 1) {
            throw AssertionError("`$marker` 必须恰好出现 1 次 (带花括号), 实际 ${blocks.size}: $text")
        }
        return blocks.single()
    }

    /**
     * 从 [openIndex] 的 `{` 开始配对, 返回配对 `}` 的下标; 跳过字符串字面量。
     *
     * 被守卫的源码里没有 `${...}` 模板嵌套花括号, 所以这里不需要完整的模板解析。
     */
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
        const val DOMAIN_STATS_STORE = "src/main/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStore.kt"
    }
}
