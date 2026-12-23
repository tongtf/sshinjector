package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `TcpStateMachine` 关闭/重置路径的**结构守卫** (纯 JVM, 只读源码文本)。
 *
 * 行为面已由 [TcpEstablishedGuardTest] / [TcpCloseBannerTest] / [TcpWindowGateTest] 覆盖;
 * 这里守的是那些"少写一行照样能跑、出错只能靠真机日志倒推"的结构不变量:
 *
 * 1. map 摘除必须是 identity 形式 `remove(key, conn)` —— 1 参 `remove(key)` 会误删同五元组
 *    重建出的新连接, 后续包全成孤儿、连接永久卡死;
 * 2. `closeTcpConnection` 的幂等守卫 (`Closed` 判重 + 置位在同一临界区) 必须早于任何副作用;
 * 3. `reset()` 必须逐个走 `closeTcpConnection` (闸门上 `wait` 的回程线程靠它 notifyAll);
 * 4. `markEstablished` 必须在 `synchronized(conn)` 内复查 `Closed` 再 acquire 假 IP / 分类名额;
 * 5. 假 IP 归还必须由 `fakeIpAcquired` 闸门, 否则未 acquire 的连接也会递减计数。
 *
 * 断言按**函数体内下标**比较, 不依赖具体行号; 花括号配对是 brace-aware 的 (跳过注释与字符串)。
 */
class TcpStateMachineSourceGuardTest {
    @Test
    fun `connection map is only removed by the two-arg identity remove`() {
        val text = sourceText()
        val removeCalls =
            Regex("""tcpConnections\s*\.\s*remove\s*\(([^)]*)\)""")
                .findAll(text)
                .map { match -> match.groupValues[1].split(',').map { it.trim() } }
                .toList()

        assertEquals(
            "tcpConnections.remove 调用点必须恰好 1 处, 实际: $removeCalls",
            1,
            removeCalls.size,
        )
        assertEquals(
            "唯一调用点必须是 identity 形式 remove(key, conn) —— 1 参 remove(key) 会误删同五元组重建的新连接",
            listOf("key", "conn"),
            removeCalls.single(),
        )
    }

    @Test
    fun `closeTcpConnection claims the connection before any side effect`() {
        val body = sourceText().functionBody("internal fun closeTcpConnection(")
        val syncStart = indexOfRequired(body, "synchronized(conn) {")
        val syncOpen = indexOfRequired(body, "{", fromIndex = syncStart)
        val syncClose = matchingBrace(body, syncOpen)
        val guardIndex =
            indexOfRequired(
                body,
                "if (conn.state == TcpConnection.TcpState.Closed) return",
                fromIndex = syncStart,
            )

        assertTrue(
            "幂等守卫必须在 synchronized(conn) 内 (判重与置 Closed 同一临界区): " +
                "guard=$guardIndex block=$syncOpen..$syncClose",
            guardIndex in (syncOpen + 1) until syncClose,
        )
        val assignIndex =
            indexOfRequired(body, "conn.state = TcpConnection.TcpState.Closed", fromIndex = guardIndex)
        assertTrue(
            "置 Closed 必须紧跟守卫且仍在同一临界区 (check-then-act 会放行并发关闭): " +
                "guard=$guardIndex assign=$assignIndex",
            assignIndex in (guardIndex + 1) until syncClose,
        )
        val firstSideEffect = indexOfRequired(body, "VpnController.appLogThrottled(")
        assertTrue(
            "守卫必须早于第一个副作用 (生命周期日志/统计/map 摘除): " +
                "guard=$guardIndex sideEffect=$firstSideEffect",
            guardIndex < firstSideEffect,
        )
    }

    @Test
    fun `reset closes every entry instead of replacing that with a map clear`() {
        val body = sourceText().functionBody("fun reset()")
        val loopIndex = indexOfRequired(body, "tcpConnections.entries.toList().forEach")
        val closeIndex = indexOfRequired(body, "closeTcpConnection(key, conn, notifyBrowser = false)")

        assertTrue(
            "reset 必须在连接快照的循环里逐个关闭 (close=$closeIndex loop=$loopIndex): " +
                "只清 map 会让闸门上 wait 的回程线程永久搁浅",
            closeIndex > loopIndex,
        )
        val clearIndex = body.indexOf("tcpConnections.clear()")
        assertTrue(
            "tcpConnections.clear() 不得取代逐个关闭; 若保留为收尾, 必须排在 close 循环之后: " +
                "close=$closeIndex clear=$clearIndex",
            clearIndex < 0 || clearIndex > closeIndex,
        )
    }

    @Test
    fun `markEstablished re-checks Closed inside the lock before acquiring`() {
        val body = sourceText().functionBody("internal fun markEstablished(")
        val syncStart = indexOfRequired(body, "synchronized(conn) {")
        val syncOpen = indexOfRequired(body, "{", fromIndex = syncStart)
        val syncClose = matchingBrace(body, syncOpen)
        val guardIndex =
            indexOfRequired(
                body,
                "if (conn.state == TcpConnection.TcpState.Closed)",
                fromIndex = syncStart,
            )

        assertTrue(
            "Closed 复查必须在 synchronized(conn) 内: guard=$guardIndex block=$syncOpen..$syncClose",
            guardIndex in (syncOpen + 1) until syncClose,
        )
        val fakeIpIndex = indexOfRequired(body, "acquireFakeIp(it)", fromIndex = guardIndex)
        assertTrue(
            "假 IP acquire 必须在 Closed 复查之后 (close 先 release 时不得再 acquire): " +
                "guard=$guardIndex acquire=$fakeIpIndex",
            fakeIpIndex in (guardIndex + 1) until syncClose,
        )
        val categoryIndex = indexOfRequired(body, "acquireCategoryPermitLocked(conn)", fromIndex = guardIndex)
        assertTrue(
            "分类名额 acquire 同样必须在 Closed 复查之后 (permit 不得永久泄漏): " +
                "guard=$guardIndex category=$categoryIndex",
            categoryIndex in (guardIndex + 1) until syncClose,
        )
    }

    @Test
    fun `fake ip release is gated by the fakeIpAcquired flag`() {
        val closeBody = sourceText().functionBody("internal fun closeTcpConnection(")
        val releaseIndex = indexOfRequired(closeBody, "releaseUnusedFakeIps(conn)")
        val syncBlocks = braceBlocks(closeBody, "synchronized(conn) {")

        assertTrue(
            "假 IP 归还必须在 closeTcpConnection 的 synchronized(conn) 内 (与 acquire 同锁配对): " +
                "release=$releaseIndex blocks=$syncBlocks",
            syncBlocks.any { releaseIndex in it },
        )

        val leaseBody = fakeIpLeaseText().functionBody("internal fun TcpStateMachine.releaseUnusedFakeIps(")
        val flagCheck = indexOfRequired(leaseBody, "if (!conn.fakeIpAcquired) return")
        val decrement = indexOfRequired(leaseBody, "fakeIpActiveConns.compute(")
        assertTrue(
            "未 acquire 的连接不得递减计数 (SYN 期/SOCKS 失败分支也会走 close): " +
                "check=$flagCheck decrement=$decrement",
            flagCheck < decrement,
        )
    }

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根, 找不到就带绝对路径失败, 绝不静默跳过。 */
    private fun sourceText(): String = readSource("src/main/java/cn/srv0/sshinjector/domain/vpn/TcpStateMachine.kt")

    private fun fakeIpLeaseText(): String = readSource("src/main/java/cn/srv0/sshinjector/domain/vpn/TcpFakeIpLease.kt")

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

    /** 从 [signature] 起的函数体文本 (含两端花括号), 用 brace-aware 配对定界。 */
    private fun String.functionBody(signature: String): String {
        val start = indexOfRequired(this, signature)
        val open = indexOfRequired(this, "{", fromIndex = start)
        val close = matchingBrace(this, open)
        return substring(open, close + 1)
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

    /** 从 [openIndex] 的 `{` 开始配对, 返回配对 `}` 的下标; 跳过注释、字符串与字符字面量。 */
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
                text.startsWith("/*", i) -> {
                    val commentEnd = text.indexOf("*/", i + 2)
                    i = if (commentEnd < 0) text.length else commentEnd + 2
                }
                text[i] == '"' -> i = skipStringLiteral(text, i)
                text[i] == '\'' -> i = skipCharLiteral(text, i)
                text[i] == '{' -> {
                    depth++
                    i++
                }
                text[i] == '}' -> {
                    depth--
                    if (depth == 0) return i
                    i++
                }
                else -> i++
            }
        }
        throw AssertionError("从 $openIndex 开始的花括号不配对")
    }

    /** 跳过整个字符串字面量 (含 `${…}` 模板: 模板内回到代码语境, 可能再嵌套字符串)。 */
    private fun skipStringLiteral(
        text: String,
        quoteIndex: Int,
    ): Int {
        var i = quoteIndex + 1
        while (i < text.length) {
            when {
                text[i] == '\\' -> i += 2
                text[i] == '$' && i + 1 < text.length && text[i + 1] == '{' -> i = matchingBrace(text, i + 1) + 1
                text[i] == '"' -> return i + 1
                else -> i++
            }
        }
        throw AssertionError("字符串字面量未闭合: 起点 $quoteIndex")
    }

    private fun skipCharLiteral(
        text: String,
        quoteIndex: Int,
    ): Int {
        var i = quoteIndex + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                '\'' -> return i + 1
                else -> i++
            }
        }
        throw AssertionError("字符字面量未闭合: 起点 $quoteIndex")
    }
}
