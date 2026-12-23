package cn.srv0.sshinjector.domain.vpn.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `TunnelManager` 失败出口状态的**结构守卫** (纯 JVM, 只读源码文本)。
 *
 * 行为面由 `TunnelManagerExitTest` 覆盖 (失败仍可见 / 同 id 重建 / stopExit / stopAll);
 * 这里守的是"删一行照样编译、出错只在真机上表现为 Failed 永不消失或死插件被长期引用"的结构不变量:
 *
 * 1. `FailedExit` 是 private data class, 且不持有 `plugin` (失败插件已在失败分支当场断开);
 * 2. 失败分支只在 `synchronized(stateLock)` 内、且通过 identity 复查
 *    `exits.remove(id, entry)` 之后才登记 `failedExits` (只按 id 删会摘错同 id 重建出的新条目);
 * 3. `publishExits()` 在同一临界区内读 `exits` 与 `failedExits`, 失败条目映射为 `ExitHealth.Failed`;
 * 4. `stopExit` 两张表都摘; `stopAll` 在同一临界区内清两张表后才发布空快照;
 * 5. `exit(id)` / `exitsSnapshot()` 只读活动表 (选路与健康巡检看不到失败记录);
 * 6. 缺文件时带**绝对候选路径**失败, 绝不静默跳过。
 *
 * 与 `DomainStatsStoreEpochSourceGuardTest` 同一套读源码方式: 兼容 cwd = `app/` 与仓库根,
 * 断言按函数体内下标比较, 花括号配对是 brace-aware 的 (跳过字符串)。
 */
class TunnelManagerExitStateSourceGuardTest {
    @Test
    fun `FailedExit is private and holds no plugin reference`() {
        val code = managerCode()
        val start = indexOfRequired(code, "private data class FailedExit(")
        val region = classRegion(code, start)

        assertTrue(
            "FailedExit 必须是 private data class (失败记录只在本类内可见): ${region.take(60)}",
            region.startsWith("private data class FailedExit("),
        )
        assertTrue(
            "FailedExit 不得持有 plugin/TunnelPlugin (失败插件当场断开, 记录只留值字段): $region",
            !region.contains("TunnelPlugin") && !Regex("""\bplugin\b""").containsMatchIn(region),
        )
    }

    @Test
    fun `the failure branch registers a FailedExit only inside the state lock`() {
        val body = startExitBody()
        val registrations = Regex("""failedExits\s*\[[^\]]*]\s*=""").findAll(body).map { it.range.first }.toList()

        assertEquals(
            "startExit 里 failedExits 只能有一个登记点 (多一个就绕过了守卫): $registrations",
            1,
            registrations.size,
        )
        val registration = registrations.single()
        val locks = braceBlocks(body, "synchronized(stateLock) {").filter { registration in it }
        assertEquals(
            "failedExits 登记必须恰好落在一个 synchronized(stateLock) 块内: " +
                "registration=$registration locks=$locks",
            1,
            locks.size,
        )
    }

    @Test
    fun `the failure branch registers only after the identity-checked remove`() {
        val body = startExitBody()
        val registration = indexOfRequired(body, "failedExits[id] =")
        val guardMarker = "if (exits.remove(id, entry)) {"
        val guards = braceBlocks(body, guardMarker).filter { registration in it }

        assertEquals(
            "failedExits 登记必须恰好被一个 `$guardMarker ... }` 块包住 (identity 复查; " +
                "只按 id 删会摘错同 id 重建出的新条目): registration=$registration guards=$guards",
            1,
            guards.size,
        )
        val guardStart = guards.single().first - (guardMarker.length - 1)
        val remove = indexOfRequired(body, "exits.remove(id, entry)", fromIndex = guardStart)
        assertTrue(
            "登记必须晚于双参 remove (先摘活动条目, 再登记失败记录): remove=$remove registration=$registration",
            remove < registration,
        )
    }

    @Test
    fun `publishExits reads both maps under the state lock and publishes failures as Failed`() {
        val body = functionBody(managerCode(), "private fun publishExits()")
        val lock = singleBraceBlock(body, "synchronized(stateLock) {")
        val failedRead = indexOfRequired(body, "failedExits.values")
        val exitsRead = indexOfRequired(body, "exits.values")

        assertTrue(
            "publishExits 必须在 stateLock 内读 failedExits (与 exits 同一临界区): failed=$failedRead lock=$lock",
            failedRead in lock,
        )
        assertTrue(
            "publishExits 必须在 stateLock 内读 exits: exits=$exitsRead lock=$lock",
            exitsRead in lock,
        )
        val mappings = Regex("""\.map\s*\{\s*it\.toSnapshot\(\)\s*\}""").findAll(body).map { it.range.first }.toList()
        assertEquals("活动与失败两张表必须各映射一次 it.toSnapshot: $mappings", 2, mappings.size)
        assertTrue(
            "失败表的映射必须紧跟 failedExits.values、在 exits.values 之前 (两张表不得混用): " +
                "failed=$failedRead exits=$exitsRead mappings=$mappings",
            mappings[0] > failedRead && mappings[0] < exitsRead && mappings[1] > exitsRead,
        )
        assertTrue(
            "失败条目必须追加在活动快照之后 (`+ failed`): ${body.take(400)}",
            indexOfRequired(body, "+ failed") > exitsRead,
        )
        val failedClass = failedExitRegion()
        assertTrue(
            "FailedExit.toSnapshot 必须把 health 设为 ExitHealth.Failed (UI chip 只读快照): $failedClass",
            failedClass.contains("health = ExitHealth.Failed"),
        )
    }

    @Test
    fun `stopExit removes the id from both maps under the lock`() {
        val body = functionBody(managerCode(), "suspend fun stopExit(")
        val lock = singleBraceBlock(body, "synchronized(stateLock) {")
        val failedRemove = indexOfRequired(body, "failedExits.remove(id)")
        val activeRemove = indexOfRequired(body, "exits.remove(id)")
        val disconnect = indexOfRequired(body, "exit.plugin.disconnect()")

        assertTrue(
            "stopExit 必须在 stateLock 内摘失败记录 (否则 Failed 永远留在快照里): at=$failedRemove lock=$lock",
            failedRemove in lock,
        )
        assertTrue("stopExit 必须在 stateLock 内摘活动条目: at=$activeRemove lock=$lock", activeRemove in lock)
        assertTrue(
            "只有失败记录时也必须发布 (否则 chip 停在 Failed): $body",
            body.contains("if (failedRemoved) publishExits()"),
        )
        assertTrue(
            "disconnect 必须在锁外 (锁不得跨阻塞调用持有): disconnect=$disconnect lock=$lock",
            disconnect > lock.last,
        )
    }

    @Test
    fun `stopAll clears both maps in the same critical section before publishing`() {
        val body = functionBody(managerCode(), "suspend fun stopAll()")
        val lock = singleBraceBlock(body, "synchronized(stateLock) {")
        val activeClear = indexOfRequired(body, "exits.clear()")
        val failedClear = indexOfRequired(body, "failedExits.clear()")
        val publish = indexOfRequired(body, "publishExits()")

        assertTrue(
            "stopAll 必须在同一 stateLock 块内清活动表: clear=$activeClear lock=$lock",
            activeClear in lock,
        )
        assertTrue(
            "stopAll 必须在同一 stateLock 块内清失败记录: clear=$failedClear lock=$lock",
            failedClear in lock,
        )
        assertTrue(
            "两张表必须都清完再发布空快照 (否则新会话带着上一会话的 Failed): " +
                "active=$activeClear failed=$failedClear publish=$publish",
            activeClear < publish && failedClear < publish,
        )
        assertTrue(
            "发布必须在临界区内 (读全表→赋值是多步操作): publish=$publish lock=$lock",
            publish in lock,
        )
    }

    @Test
    fun `exit and exitsSnapshot read only the active map`() {
        val code = managerCode()
        val exitLine = expressionLine(code, "fun exit(id: String): ActiveExit?")
        val snapshotLine = expressionLine(code, "fun exitsSnapshot(): List<ActiveExit>")

        assertTrue(
            "exit(id) 只能读活动表 (失败记录不持插件, 选路不得看到它): $exitLine",
            exitLine.contains("exits[id]") && !exitLine.contains("failedExits"),
        )
        assertTrue(
            "exitsSnapshot() 只能读活动表 (健康巡检不得碰失败记录): $snapshotLine",
            snapshotLine.contains("exits.values") && !snapshotLine.contains("failedExits"),
        )
    }

    @Test
    fun `missing source fails with the resolved absolute candidate paths`() {
        val relative = "src/main/java/cn/srv0/sshinjector/domain/vpn/tunnel/DoesNotExist.kt"
        val error = runCatching { readSource(relative) }.exceptionOrNull()

        assertTrue("缺文件必须显式失败 (绝不静默跳过): $error", error is AssertionError)
        val message = error?.message.orEmpty()
        listOf(File(relative), File("app/$relative")).forEach { candidate ->
            val absolute = candidate.absolutePath
            assertTrue(
                "失败信息必须包含已尝试的绝对路径 $absolute: $message",
                message.contains(absolute),
            )
        }
    }

    private fun managerCode(): String = codeOnly(readSource(TUNNEL_MANAGER))

    private fun startExitBody(): String = functionBody(managerCode(), "suspend fun startExit(")

    private fun failedExitRegion(): String {
        val code = managerCode()
        return classRegion(code, indexOfRequired(code, FAILED_EXIT))
    }

    /** 从 [declarationStart] 的类声明起, 取构造参数 + 类体 (含两端花括号) 的完整区域。 */
    private fun classRegion(
        text: String,
        declarationStart: Int,
    ): String {
        val openParen = indexOfRequired(text, "(", fromIndex = declarationStart)
        val closeParen = matchingParen(text, openParen)
        val openBrace = indexOfRequired(text, "{", fromIndex = closeParen)
        return text.substring(declarationStart, matchingBrace(text, openBrace) + 1)
    }

    /** 单行表达式体 (如 `fun exit(id: String): ActiveExit? = exits[id]`): 从签名到行尾。 */
    private fun expressionLine(
        text: String,
        signature: String,
    ): String {
        val start = indexOfRequired(text, signature)
        val end = text.indexOf('\n', start)
        return text.substring(start, if (end < 0) text.length else end)
    }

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
     * KDoc 里会提到 `插件`/`plugin`/`failedExits` 这类被守卫的标记, 直接在原文上搜索会产生
     * 假命中; 字符串必须保留, 否则 `synchronized(stateLock) {` 之外的标记匹配会失真。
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
        const val TUNNEL_MANAGER = "src/main/java/cn/srv0/sshinjector/domain/vpn/tunnel/TunnelManager.kt"
        const val FAILED_EXIT = "private data class FailedExit("
    }
}
