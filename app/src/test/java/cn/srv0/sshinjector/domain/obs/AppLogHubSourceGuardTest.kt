package cn.srv0.sshinjector.domain.obs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [AppLogHub] 的**结构守卫** (纯 JVM, 只读源码文本, 不碰行为)。
 *
 * 行为面已由 [AppLogHubTest] 覆盖 (容量淘汰 / clear / 快照一致性都跑过真代码); 这里守的是
 * "删一行照样编译, 行为用例也未必立刻红"的结构不变量:
 *
 * 1. `addLog` 里 `recordAudit(line)` 必须先于 `_logFlow.tryEmit(line)`: 普通缓冲满 (慢订阅者)
 *    导致的 emit 失败不得连带丢掉刚记下的故障证据;
 * 2. 审计环只收 WARNING/ERROR, 级别闸门必须在 `auditRing.addLast` 之前;
 * 3. `AUDIT_RING_CAPACITY` 固定 256, 满环时先淘汰最旧 → 计数 → 再入环;
 * 4. `clearLogs()` 在 `auditLock` 内清空审计环并把淘汰计数归零 (空环不得残留计数);
 * 5. `auditSnapshot()` 返回 `auditRing.toList()` 的副本, 绝不把活的 `ArrayDeque` 交出去;
 * 6. 节流表的读-判-写由 `ConcurrentHashMap.compute` 原子完成; 表级修剪与硬上限清表在
 *    `appLogThrottlePruneLock` 内, 且清表前锁内重读大小 (双重检查)。
 *
 * 断言全部按**源码下标**比较, 不依赖行号; 花括号配对跳过注释与字符串字面量。
 */
class AppLogHubSourceGuardTest {
    @Test
    fun `addLog records the audit copy before the emit attempt`() {
        val body = sourceText().functionBody("fun addLog(")
        val recordIndex = indexOfRequired(body, "recordAudit(line)")
        val emitIndex = indexOfRequired(body, "_logFlow.tryEmit(line)")

        assertTrue(
            "recordAudit 必须先于 tryEmit (慢订阅者占满缓冲时, 普通流失败不得连带丢掉故障证据): " +
                "record=$recordIndex emit=$emitIndex",
            recordIndex < emitIndex,
        )
    }

    @Test
    fun `recordAudit gates on warning or error before touching the ring`() {
        val body = sourceText().functionBody("private fun recordAudit(")
        val guardIndex =
            indexOfRequired(body, "if (line.level != LogLevel.WARNING && line.level != LogLevel.ERROR) return")
        val addIndex = indexOfRequired(body, "auditRing.addLast(line)")

        assertTrue(
            "只收 WARNING/ERROR 的闸门必须在入环之前 (判定同时含两档, 缺一档就静默漏证据): " +
                "guard=$guardIndex add=$addIndex",
            guardIndex < addIndex,
        )
    }

    @Test
    fun `audit ring capacity stays at 256`() {
        val capacity =
            Regex("""AUDIT_RING_CAPACITY\s*=\s*(\d+)""")
                .find(sourceText())
                ?.groupValues
                ?.get(1)

        assertEquals(
            "AUDIT_RING_CAPACITY 固定 256 (内存上界与真机日志判读口径都按它算): 实际 $capacity",
            "256",
            capacity,
        )
    }

    @Test
    fun `a full ring evicts the oldest line and counts it before adding`() {
        val body = sourceText().functionBody("private fun recordAudit(")
        val sizeCheck = indexOfRequired(body, "if (auditRing.size >= AUDIT_RING_CAPACITY)")
        val removeFirst = indexOfRequired(body, "auditRing.removeFirst()")
        val dropped = indexOfRequired(body, "auditDropped++")
        val addLast = indexOfRequired(body, "auditRing.addLast(line)")

        assertTrue(
            "满环判据必须先于淘汰 (先加后删会短暂越过容量上界): check=$sizeCheck remove=$removeFirst",
            sizeCheck < removeFirst,
        )
        assertTrue(
            "淘汰最旧 → 计数 → 入环, 顺序不可乱 (有界不等于静默丢): " +
                "remove=$removeFirst dropped=$dropped add=$addLast",
            removeFirst < dropped && dropped < addLast,
        )
    }

    @Test
    fun `clearLogs empties the audit ring and resets the dropped counter under the audit lock`() {
        val body = sourceText().functionBody("fun clearLogs()")
        val lock = body.blockAfter("synchronized(auditLock)")
        val ringClear = indexOfRequired(body, "auditRing.clear()")
        val droppedReset = indexOfRequired(body, "auditDropped = 0")

        assertTrue(
            "清审计环必须在 synchronized(auditLock) 内 (ArrayDeque 非线程安全): " +
                "clear=$ringClear lock=${lock.first}..${lock.last}",
            ringClear in (lock.first + 1) until lock.last,
        )
        assertTrue(
            "淘汰计数归零必须与清环同一临界区 (空环不得残留旧计数): " +
                "reset=$droppedReset lock=${lock.first}..${lock.last}",
            droppedReset in (lock.first + 1) until lock.last,
        )
    }

    @Test
    fun `auditSnapshot hands out a locked copy instead of the live deque`() {
        val text = sourceText()
        val signature = indexOfRequired(text, "fun auditSnapshot(")
        val lock = text.blockAfter("synchronized(auditLock)", fromIndex = signature)
        val copyIndex = indexOfRequired(text, "auditRing.toList()", fromIndex = signature)
        val region = text.substring(signature, lock.last + 1)

        assertTrue(
            "快照必须在锁内复制 (锁外读 size/isNotEmpty 会与淘汰交错): " +
                "copy=$copyIndex lock=${lock.first}..${lock.last}",
            copyIndex in (lock.first + 1) until lock.last,
        )
        assertEquals(
            "快照只能经 toList() 复制: 声明区内不得有第二个 auditRing 引用 (否则可能交出活 deque): $region",
            1,
            Regex("auditRing").findAll(region).count(),
        )
    }

    @Test
    fun `throttle table writes go through ConcurrentHashMap compute`() {
        val text = sourceText()
        val body = text.functionBody("fun appLogThrottled(")
        val computeIndex = indexOfRequired(body, "appLogThrottleMap.compute(throttleKey)")
        val gateIndex = indexOfRequired(body, "if (!emit) return")

        assertTrue(
            "节流表必须是 ConcurrentHashMap: " +
                "private val appLogThrottleMap = ConcurrentHashMap<String, Long>()",
            text.contains("private val appLogThrottleMap = ConcurrentHashMap<String, Long>()"),
        )
        assertTrue(
            "查旧值-判定-写新值必须由 compute 原子完成, 且放行判定只在 compute 之后使用: " +
                "compute=$computeIndex gate=$gateIndex",
            computeIndex < gateIndex,
        )
    }

    @Test
    fun `table pruning and hard cap clear run under the prune lock with a locked re-check`() {
        val body = sourceText().functionBody("private fun pruneThrottleTableIfNeeded(")
        val lock = body.blockAfter("synchronized(appLogThrottlePruneLock)")
        val pruneIndex = indexOfRequired(body, "appLogThrottleMap.entries.removeIf")
        val clearIndex = indexOfRequired(body, "appLogThrottleMap.clear()")

        assertTrue(
            "修剪过期窗口与硬上限清表都必须在 appLogThrottlePruneLock 内 " +
                "(锁外 clear 会抹掉别的线程刚写入的窗口): " +
                "prune=$pruneIndex clear=$clearIndex lock=${lock.first}..${lock.last}",
            pruneIndex in (lock.first + 1) until lock.last && clearIndex in (lock.first + 1) until lock.last,
        )
        val sizeCheck = indexOfRequired(body, "appLogThrottleMap.size > 2048", fromIndex = lock.first)
        assertTrue(
            "清表前必须锁内重读表大小 (双重检查, 不能凭锁外过期快照决定 clear): " +
                "size=$sizeCheck clear=$clearIndex",
            sizeCheck < clearIndex,
        )
    }

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根, 找不到就带绝对路径失败, 绝不静默跳过。 */
    private fun sourceText(): String {
        val relative = "src/main/java/cn/srv0/sshinjector/domain/obs/AppLogHub.kt"
        val candidates = listOf(File(relative), File("app/$relative"))
        val file = candidates.firstOrNull { it.isFile }
        if (file == null) {
            throw AssertionError(
                "缺少 AppLogHub.kt (cwd=${File(".").absolutePath}); 已尝试: " +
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

    /** [marker] 之后的第一个 `{…}` 区间 (含两端花括号)。 */
    private fun String.blockAfter(
        marker: String,
        fromIndex: Int = 0,
    ): IntRange {
        val markerIndex = indexOfRequired(this, marker, fromIndex)
        val open = indexOfRequired(this, "{", fromIndex = markerIndex)
        return open..matchingBrace(this, open)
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
