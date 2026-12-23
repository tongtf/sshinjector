package cn.srv0.sshinjector.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * DNS 应答投递的**代际复核结构守卫** (纯 JVM, 只读源码文本)。
 *
 * 行为面由 `DnsInterceptorTest` 的 reset/代际用例覆盖; 这里守的是那些"删一行照样编译、
 * 出错只能靠真机日志倒推"的结构不变量:
 *
 * 1. delivery loop 先 `acceptForDelivery` 复核代际, 再 `writeDnsResponse` 写 TUN;
 * 2. 循环里每一处 TUN 写都落在 `if (acceptForDelivery(...))` 守卫块内 (没有第二条旁路);
 * 3. `acceptForDelivery` 在 `sessionLock` 内比对代际, 不符即 `rejectStaleDnsResponse()` 并返回 false;
 * 4. `rejectStaleDnsResponse` 只动陈旧计数, 节流 key 是静态前缀, 不复用队列满计数;
 * 5. AGENTS.md 记录"复核与入队不是原子"的残余窗口 (文档是设计意图的唯一出处);
 * 6. 复核在锁内返回判定, TUN 写留在锁外 (writeBlocking 队列满时最长等 10s)。
 *
 * 与 `TcpStateMachineSourceGuardTest` 同一套读源码方式: 兼容 cwd = `app/` 与仓库根,
 * 找不到文件就带绝对路径失败, 绝不静默跳过。
 */
class DnsDeliveryGenerationSourceGuardTest {
    @Test
    fun `delivery loop checks the generation before writing the response to TUN`() {
        val loop = deliveryLoopBody()
        val accept = indexOfRequired(loop, "acceptForDelivery(")
        val write = indexOfRequired(loop, "writeDnsResponse(")

        assertTrue(
            "dnsResponseDeliveryLoop 必须先复核代际再写 TUN (accept=$accept write=$write): $loop",
            accept < write,
        )
    }

    @Test
    fun `every TUN write in the delivery loop sits inside an acceptForDelivery guard`() {
        val loop = deliveryLoopBody()
        val guards = ifGuardBlocks(loop, "acceptForDelivery")
        assertTrue(
            "delivery loop 里必须存在 if (acceptForDelivery(...)) 守卫块: $loop",
            guards.isNotEmpty(),
        )

        val writes = Regex("""writeDnsResponse\s*\(""").findAll(loop).map { it.range.first }.toList()
        assertEquals("delivery loop 里 writeDnsResponse 调用点必须恰好 1 处: $writes", 1, writes.size)
        writes.forEach { write ->
            assertTrue(
                "writeDnsResponse@$write 必须落在 acceptForDelivery 守卫块 $guards 内 (否则未复核代际就写 TUN)",
                guards.any { write in it },
            )
        }
    }

    @Test
    fun `acceptForDelivery compares the generation under sessionLock and rejects on mismatch`() {
        val body = acceptBody()
        val lock = singleBraceBlock(body, "synchronized(sessionLock) {")
        val check = indexOfRequired(body, "resp.generation != sessionGeneration.get()")
        val reject = indexOfRequired(body, "rejectStaleDnsResponse()")
        val refused = indexOfRequired(body, "return false")

        assertTrue("代际比对必须在 synchronized(sessionLock) 内: check=$check lock=$lock", check in lock)
        assertTrue("代际不符必须调 rejectStaleDnsResponse(): reject=$reject lock=$lock", reject in lock)
        assertTrue("拒绝分支必须 return false: refused=$refused lock=$lock", refused in lock)
        assertTrue("顺序必须是 比对 → 计数 → 返回: $check,$reject,$refused", check < reject && reject < refused)
    }

    @Test
    fun `rejectStaleDnsResponse counts stale responses under its own static throttle key`() {
        val body = rejectBody()
        val increment = indexOfRequired(body, "staleDnsResponses.incrementAndGet()")
        val log = indexOfRequired(body, "appLogThrottled(")

        assertFalse(
            "陈旧应答不得计入队列满的 droppedDnsResponses (两种成因混在一起就无法判断队列是否健康): $body",
            body.contains("droppedDnsResponses"),
        )
        assertTrue(
            "节流 key 必须是静态前缀 `$STALE_THROTTLE_KEY` (动态文案每条唯一 = 节流失效): $body",
            body.contains("throttleKey = \"$STALE_THROTTLE_KEY\""),
        )
        assertTrue("先计数再写日志: increment=$increment log=$log", increment < log)
    }

    @Test
    fun `AGENTS documents the closed window and remaining limits`() {
        val text = agentsText()
        listOf(
            "入队处按出口身份把关 (窗口已关)",
            "`sessionTag`",
            "`writeBlockingTagged`",
            "`tagRejected`",
            "`DNS 应答代际不符`",
            "同会话内重建接口",
            "`queueWaitTimeoutMs`",
            "DNS 旁路 (`VpnPacketRouting.forward`)",
            "R1 依赖 `DnsResponse.generation`",
        ).forEach { marker ->
            assertTrue("AGENTS.md 的 DNS 条目必须记录残余窗口, 缺 `$marker`", text.contains(marker))
        }
        assertTrue(
            "残余窗口说明必须点名 acceptForDelivery 与 sessionLock 的取舍",
            text.contains("`acceptForDelivery`") && text.contains("`sessionLock`"),
        )
    }

    @Test
    fun `the generation check returns before the TUN write so the lock is never held across it`() {
        val body = acceptBody()
        val lock = singleBraceBlock(body, "synchronized(sessionLock) {")
        val allowed = indexOfRequired(body, "return true")
        assertTrue(
            "return true 必须在 sessionLock 之外 (锁只包比对, 不带进调用方): return=$allowed lock=$lock",
            allowed !in lock,
        )

        val loop = deliveryLoopBody()
        val loopLocks = braceBlocks(loop, "synchronized(sessionLock) {")
        assertTrue(
            "delivery loop 不得自己持 sessionLock (writeBlocking 最长等 10s, 持锁会卡住断开路径): $loopLocks",
            loopLocks.isEmpty(),
        )
    }

    @Test
    fun `writeDnsResponse has no second call site outside the guarded loop`() {
        val code = codeOnly(readSource(VPN_TUN_IO))
        val calls = Regex("""(?<![\w.])writeDnsResponse\s*\(""").findAll(code).map { it.value }.toList()
        assertEquals(
            "writeDnsResponse 只允许 delivery loop 这一个调用点 (定义 VpnController.writeDnsResponse 已排除): $calls",
            1,
            calls.size,
        )
    }

    private fun deliveryLoopBody(): String = functionBody(codeOnly(readSource(VPN_TUN_IO)), DELIVERY_LOOP_SIGNATURE)

    private fun acceptBody(): String = functionBody(codeOnly(readSource(DNS_RESPONSE_QUEUE)), ACCEPT_SIGNATURE)

    private fun rejectBody(): String = functionBody(codeOnly(readSource(DNS_RESPONSE_QUEUE)), REJECT_SIGNATURE)

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根。 */
    private fun readSource(relative: String): String = readFirstExisting(listOf(relative, "app/$relative"))

    /** AGENTS.md 在仓库根: cwd = 仓库根时是 `AGENTS.md`, cwd = `app/` 时是 `../AGENTS.md`。 */
    private fun agentsText(): String = readFirstExisting(listOf("AGENTS.md", "../AGENTS.md"))

    private fun readFirstExisting(candidates: List<String>): String {
        val file = candidates.map(::File).firstOrNull { it.isFile }
        if (file == null) {
            throw AssertionError(
                "缺少源码文件 (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { File(it).absolutePath },
            )
        }
        return file.readText()
    }

    /**
     * 去掉注释、保留字符串原文的代码视图。
     *
     * KDoc 里会提到 `acceptForDelivery` / `writeDnsResponse` 这类被守卫的标记, 直接在原文上
     * 搜索会产生假命中; 字符串必须保留 (断言要匹配 `throttleKey = "DNS 陈旧应答丢弃"`)。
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
        const val VPN_TUN_IO = "src/main/java/cn/srv0/sshinjector/domain/usecase/VpnTunIo.kt"
        const val DNS_RESPONSE_QUEUE = "src/main/java/cn/srv0/sshinjector/domain/vpn/DnsResponseQueue.kt"
        const val DELIVERY_LOOP_SIGNATURE = "internal suspend fun VpnController.dnsResponseDeliveryLoop("
        const val ACCEPT_SIGNATURE = "internal fun DnsInterceptor.acceptForDelivery("
        const val REJECT_SIGNATURE = "internal fun DnsInterceptor.rejectStaleDnsResponse("
        const val STALE_THROTTLE_KEY = "DNS 陈旧应答丢弃"
    }
}
