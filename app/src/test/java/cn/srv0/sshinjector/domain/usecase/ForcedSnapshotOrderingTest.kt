package cn.srv0.sshinjector.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 强制数据面快照的**取样顺序**守卫 (纯 JVM, 读源码文本)。
 *
 * 不变量 (AGENTS.md「Stats」): `emitDataPlaneSnapshot(force = true)` 是断开前那次诊断,
 * 它必须在 `resetTcpState()` / `tunnelManager.stopAll()` / `closeTunWriter()` /
 * `vpnInterface?.close()` **之前**取样 —— 这些步骤会清空 TCP 计数、拆掉隧道、关掉 TUN 流,
 * 之后再打快照拿到的是空壳, 无 adb 现场唯一观测面就失效了。
 *
 * 顺序不是靠"参数写在前面"保证的: [cn.srv0.sshinjector.domain.vpn.SessionTeardown] 的步骤序列
 * 才是执行顺序。本文件同时钉住"接线位置"和"步骤顺序"两层, 以及 disconnect / forceReset
 * 两条路径都只走共享入口 (不各自内联清理步骤)。
 *
 * 纯文本解析 (与 `SessionTeardownWiringTest` / `ServerDeleterSourceGuardTest` 同思路):
 * 这些路径依赖 Android VpnService, JVM 单测无法执行, 只能守结构。花括号配对前先做
 * 词法感知掩码 (注释/字符串/字符字面量, 含模板表达式与 raw string), 避免 KDoc 里的
 * 示例花括号把函数体边界算歪。
 */
class ForcedSnapshotOrderingTest {
    // ------------------------------------------------------------ ① 唯一性与归属

    @Test
    fun `forced snapshot is unique in main sources and lives inside runSessionTeardown`() {
        val hits =
            allMainSources().flatMap { (path, text) ->
                FORCED_SNAPSHOT.findAll(maskNonCode(text)).map { path to it.range.first }
            }
        assertEquals("主源码必须恰好一处 emitDataPlaneSnapshot(force = true) (hits=$hits)", 1, hits.size)
        val (path, index) = hits.single()
        assertEquals(
            "强制快照必须留在共享清理入口所在的 VpnSessionLifecycle.kt (实际: $path)",
            LIFECYCLE,
            path,
        )

        val text = mainSource(path)
        val body = enclosingFunctionBody(text, index)
        assertTrue(
            "强制快照必须包在 runSessionTeardown() 里 (实际声明: ${declarationText(text, body)})",
            declarationText(text, body).contains("runSessionTeardown"),
        )
        assertTrue(
            "解析出的函数体必须包含快照下标: body=${body.range} index=$index",
            index in body.range,
        )
    }

    // ------------------------------------------------------------ ② 接线位置

    @Test
    fun `forced snapshot is the emitSnapshot step, not part of a destructive lambda`() {
        val text = mainSource(LIFECYCLE)
        val masked = maskNonCode(text)
        val index = forcedSnapshotIndex(masked)
        val body = enclosingFunctionBody(text, index)
        val bodyText = masked.substring(body.range)
        val relative = index - body.openBrace

        val nearestArg =
            NAMED_LAMBDA_ARG
                .findAll(bodyText)
                .filter { it.range.last < relative }
                .maxByOrNull { it.range.last }
                ?: throw AssertionError("强制快照之前必须已有 emitSnapshot 参数接线 (relative=$relative)")
        assertEquals(
            "强制快照必须直接挂在 emitSnapshot = { ... } 里, 最近的具名 lambda 参数是 " +
                nearestArg.groupValues[1],
            "emitSnapshot",
            nearestArg.groupValues[1],
        )
        val between = bodyText.substring(nearestArg.range.last + 1, relative)
        assertFalse("强制快照不能落在已闭合的 lambda 之外: `$between`", between.contains('}'))

        for (destructive in listOf("resetTcpState =", "stopTunnels =", "closeStreams =")) {
            val argIndex = bodyText.indexOf(destructive)
            assertTrue("接线必须保留 $destructive 参数", argIndex >= 0)
            assertTrue(
                "$destructive 必须排在快照接线之后 (否则快照会被塞进破坏性 lambda): " +
                    "arg=$argIndex snapshot=$relative",
                argIndex > relative,
            )
        }
    }

    // ------------------------------------------------------------ ③ 同一函数体内的取样顺序

    @Test
    fun `inside the shared teardown body the forced snapshot precedes resetTcpState and stopAll`() {
        val text = mainSource(LIFECYCLE)
        val masked = maskNonCode(text)
        val index = forcedSnapshotIndex(masked)
        val body = enclosingFunctionBody(text, index)

        for (marker in listOf("packetProcessor.resetTcpState(", "tunnelManager.stopAll(")) {
            val markerIndex = masked.indexOf(marker, body.openBrace)
            assertTrue("共享清理入口必须包含 $marker (body=${body.range})", markerIndex in body.range)
            assertTrue(
                "强制快照必须在 $marker 之前取样 (之后计数已清空/隧道已拆): " +
                    "snapshot=$index marker=$markerIndex",
                index < markerIndex,
            )
        }

        val bodyText = masked.substring(body.range)
        assertFalse(
            "closeTunWriter( 不得直接出现在共享清理入口 (只经 closeAllStreamsSafely 委托)",
            bodyText.contains("closeTunWriter("),
        )
        assertFalse(
            "vpnInterface?.close() 不属于共享清理段 (由 VpnInterfaceFactory.closeInterface 负责)",
            bodyText.contains("vpnInterface?.close()"),
        )
    }

    // ------------------------------------------------------------ ④ 执行顺序 (SessionTeardown)

    @Test
    fun `SessionTeardown runs the snapshot step before resetTcp, stopTunnels and closeStreams`() {
        val text = mainSource(TEARDOWN)
        val masked = maskNonCode(text)
        val emitStep = masked.indexOf("runStep(STEP_EMIT_SNAPSHOT)")
        assertTrue("SessionTeardown 必须包含快照步骤", emitStep >= 0)
        val body = enclosingFunctionBody(text, emitStep)

        // 注意锚点是 `runStep(STEP_`: 局部函数声明 `fun runStep(` 排在第一处调用之前
        val firstStep = masked.indexOf("runStep(STEP_", body.openBrace)
        assertEquals(
            "快照必须是清理链的第一步 (取样早于任何复位/拆除): first=$firstStep emit=$emitStep",
            firstStep,
            emitStep,
        )

        for (step in listOf("STEP_RESET_TCP", "STEP_STOP_TUNNELS", "STEP_CLOSE_STREAMS")) {
            val stepIndex = masked.indexOf("runStep($step)", body.openBrace)
            assertTrue("清理链必须包含 $step (body=${body.range})", stepIndex in body.range)
            assertTrue(
                "快照步骤必须先于 $step 执行: snapshot=$emitStep step=$stepIndex",
                emitStep < stepIndex,
            )
        }

        assertEquals(
            "emitSnapshot() 只允许被快照步骤调用一次",
            1,
            Regex("""emitSnapshot\(\)""").findAll(masked.substring(body.range)).count(),
        )
    }

    // ------------------------------------------------------------ ⑤ closeTunWriter 的委托链

    @Test
    fun `closeTunWriter is reached through the closeStreams step after the snapshot`() {
        val text = mainSource(LIFECYCLE)
        val masked = maskNonCode(text)
        val index = forcedSnapshotIndex(masked)
        val body = enclosingFunctionBody(text, index)

        val closeStreamsArg = masked.indexOf("closeStreams =", body.openBrace)
        assertTrue("共享清理入口必须接线 closeStreams (body=${body.range})", closeStreamsArg in body.range)
        assertTrue(
            "强制快照必须接线在 closeStreams 之前: snapshot=$index closeStreams=$closeStreamsArg",
            index < closeStreamsArg,
        )
        val helperCall = masked.indexOf("closeAllStreamsSafely()", closeStreamsArg)
        assertTrue("closeStreams 必须委托 closeAllStreamsSafely()", helperCall > closeStreamsArg)

        val helperDeclaration = masked.indexOf("fun VpnController.closeAllStreamsSafely(")
        assertTrue("必须存在 closeAllStreamsSafely 声明", helperDeclaration >= 0)
        val helperBody = functionBodyAt(masked, helperDeclaration)
        val writerCall = masked.indexOf("closeTunWriter()", helperDeclaration)
        assertTrue(
            "closeTunWriter() 必须由 closeAllStreamsSafely 调用 (helper=$helperBody)",
            writerCall in helperBody,
        )

        // 自包含地复核步骤顺序: closeStreams 对应的 STEP_CLOSE_STREAMS 在快照之后
        val teardownMasked = maskNonCode(mainSource(TEARDOWN))
        val emitStep = teardownMasked.indexOf("runStep(STEP_EMIT_SNAPSHOT)")
        val closeStep = teardownMasked.indexOf("runStep(STEP_CLOSE_STREAMS)")
        assertTrue("快照步骤必须存在", emitStep >= 0)
        assertTrue(
            "STEP_CLOSE_STREAMS 必须排在快照步骤之后: emit=$emitStep close=$closeStep",
            emitStep < closeStep,
        )
    }

    // ------------------------------------------------------------ ⑥ 两条路径共用入口

    @Test
    fun `disconnect and forceReset delegate to runSessionTeardown exactly once`() {
        val text = mainSource(CONTROLLER)
        val masked = maskNonCode(text)

        for (signature in listOf("suspend fun disconnect(", "suspend fun forceReset()")) {
            val signatureIndex = masked.indexOf(signature)
            assertTrue("VpnController 必须声明 $signature", signatureIndex >= 0)
            val bodyText = masked.substring(functionBodyAt(masked, signatureIndex))
            assertEquals(
                "$signature 必须恰好调用一次 runSessionTeardown()",
                1,
                TEARDOWN_CALL.findAll(bodyText).count(),
            )
            val inlinedSteps =
                listOf("resetTcpState(", "tunnelManager.stopAll(", "closeTunWriter(", "vpnInterface?.close()")
            for (inlined in inlinedSteps) {
                assertFalse(
                    "$signature 不得内联清理步骤 $inlined (两条路径只允许走共享入口)",
                    bodyText.contains(inlined),
                )
            }
        }
    }

    @Test
    fun `the forced snapshot is reached from both disconnect and forceReset`() {
        val text = mainSource(CONTROLLER)
        val masked = maskNonCode(text)
        assertEquals(
            "VpnController 不得自带强制快照 (它必须只在共享清理入口里)",
            0,
            FORCED_SNAPSHOT.findAll(masked).count(),
        )

        val calls = TEARDOWN_CALL.findAll(masked).toList()
        assertEquals(
            "VpnController 里 runSessionTeardown() 恰好两条调用 (disconnect + forceReset)",
            2,
            calls.size,
        )
        val paths = calls.map { call -> declarationText(text, enclosingFunctionBody(text, call.range.first)) }
        assertTrue("disconnect 路径必须走共享清理 (实际: $paths)", paths.any { it.contains("disconnect") })
        assertTrue("forceReset 路径必须走共享清理 (实际: $paths)", paths.any { it.contains("forceReset") })
    }

    // ------------------------------------------------------------ ⑦ 清理开始后不得再取样

    @Test
    fun `no forced snapshot appears after teardown begins and the periodic path stays forced-off`() {
        val text = mainSource(CONTROLLER)
        val masked = maskNonCode(text)
        for (signature in listOf("suspend fun disconnect(", "suspend fun forceReset()")) {
            val body = functionBodyAt(masked, masked.indexOf(signature))
            val teardown = masked.indexOf("runSessionTeardown()", body.first)
            assertTrue("$signature 必须调用 runSessionTeardown()", teardown in body)
            val afterTeardown = masked.substring(teardown, body.last + 1)
            assertFalse(
                "清理开始后不得再打快照 (计数已复位, 拿到的是空壳): $signature",
                SNAPSHOT_CALL.containsMatchIn(afterTeardown),
            )
        }

        val lifecycle = mainSource(LIFECYCLE)
        val lifecycleMasked = maskNonCode(lifecycle)
        val index = forcedSnapshotIndex(lifecycleMasked)
        val body = enclosingFunctionBody(lifecycle, index)
        val runInvocation = lifecycleMasked.indexOf(").run()", body.openBrace)
        assertTrue(
            "共享清理入口必须以 ...).run() 执行步骤 (body=${body.range})",
            runInvocation in body.range,
        )
        assertTrue(
            "强制快照必须作为构造参数接线在 .run() 之前: snapshot=$index run=$runInvocation",
            index < runInvocation,
        )

        val stats = mainSource(STATS)
        val statsCalls = Regex("""emitDataPlaneSnapshot\s*\(\s*force\s*=\s*(true|false)\s*\)""").findAll(stats).toList()
        assertEquals("VpnStatsPublisher 里应恰好一个具名 force 调用", 1, statsCalls.size)
        assertEquals("60s 周期路径必须是 force = false", "false", statsCalls.single().groupValues[1])
    }

    // ------------------------------------------------------------ ⑧ 接口关闭晚于清理

    @Test
    fun `vpnInterface close follows the controller teardown at every service call site`() {
        val text = mainSource(SERVICE)
        val masked = maskNonCode(text)
        val closeCalls = Regex("""interfaces\.closeInterface\(\)""").findAll(masked).map { it.range.first }.toList()
        assertEquals(
            "SshVpnService 的 closeInterface() 调用点数变了, " +
                "需重新核对它仍在强制快照之后 (found=$closeCalls)",
            4,
            closeCalls.size,
        )
        for (call in closeCalls) {
            val body = enclosingFunctionBody(text, call)
            val teardowns =
                listOf("vpnController.disconnect(", "vpnController.forceReset(")
                    .map { masked.indexOf(it, body.openBrace) }
                    .filter { it in body.openBrace..call }
            assertTrue(
                "closeInterface() (index=$call, body=${body.range}) 前必须有 " +
                    "controller 清理调用 (disconnect/forceReset)",
                teardowns.isNotEmpty(),
            )
            assertTrue(
                "controller 清理必须在 closeInterface() 之前: teardown=${teardowns.max()} close=$call",
                teardowns.max() < call,
            )
        }

        val directCloses =
            allMainSources().flatMap { (path, source) ->
                Regex("""vpnInterface\?\.close\(\)""").findAll(maskNonCode(source)).map { path to it.range.first }
            }
        assertEquals("vpnInterface?.close() 全仓只允许一处 (found=$directCloses)", 1, directCloses.size)
        val (path, directClose) = directCloses.single()
        assertEquals("vpnInterface?.close() 必须收在 VpnInterfaceFactory (实际: $path)", INTERFACE_FACTORY, path)
        val factory = mainSource(path)
        val closeBody = enclosingFunctionBody(factory, directClose)
        assertTrue(
            "vpnInterface?.close() 必须收在 closeInterface() 里 (实际: ${declarationText(factory, closeBody)})",
            declarationText(factory, closeBody).contains("fun closeInterface("),
        )
    }

    // ------------------------------------------------------------ 源码定位

    private fun mainRoot(): File {
        val candidates = listOf(File("src/main/java"), File("app/src/main/java"))
        return candidates.firstOrNull { it.isDirectory }
            ?: throw AssertionError(
                "找不到 main 源码目录 (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { it.absolutePath },
            )
    }

    private fun mainSource(relative: String): String {
        val file = File(mainRoot(), relative)
        if (!file.isFile) throw AssertionError("缺少源码 $relative (resolved=${file.absolutePath})")
        return file.readText()
    }

    private fun allMainSources(): Map<String, String> {
        val root = mainRoot()
        return root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
    }

    private fun forcedSnapshotIndex(masked: String): Int =
        FORCED_SNAPSHOT.find(masked)?.range?.first
            ?: throw AssertionError("找不到 emitDataPlaneSnapshot(force = true)")

    // ------------------------------------------------------------ 词法感知的括号配对

    /**
     * 把注释/字符串/字符字面量替换成空格 (保留换行与下标)。
     *
     * 之后的花括号配对只看真实代码; 模板表达式与 raw string 由 [stringEnd] 整体跳过,
     * 它们在字符串内部本来也是配平的, 整段掩掉不会影响外层结构。
     */
    private fun maskNonCode(text: String): String {
        val masked = StringBuilder(text)
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> {
                    val end = lineCommentEnd(text, i)
                    blank(masked, i, end)
                    i = end + 1
                }
                text.startsWith("/*", i) -> {
                    val end = blockCommentEnd(text, i)
                    blank(masked, i, end)
                    i = end + 1
                }
                text[i] == '"' -> {
                    val end = stringEnd(text, i)
                    blank(masked, i, end)
                    i = end + 1
                }
                text[i] == '\'' -> {
                    val end = charLiteralEnd(text, i)
                    blank(masked, i, end)
                    i = end + 1
                }
                else -> i++
            }
        }
        return masked.toString()
    }

    private fun blank(
        masked: StringBuilder,
        from: Int,
        to: Int,
    ) {
        for (i in from..to) {
            if (masked[i] != '\n' && masked[i] != '\r') masked.setCharAt(i, ' ')
        }
    }

    private fun lineCommentEnd(
        text: String,
        start: Int,
    ): Int {
        val newline = text.indexOf('\n', start)
        return if (newline < 0) text.length - 1 else newline
    }

    /** Kotlin 块注释可嵌套: `/* /* */ */`. @return 末尾 `/` 的下标 */
    private fun blockCommentEnd(
        text: String,
        start: Int,
    ): Int {
        var depth = 1
        var i = start + 2
        while (i < text.length) {
            when {
                text.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }
                text.startsWith("*/", i) -> {
                    depth--
                    i += 2
                    if (depth == 0) return i - 1
                }
                else -> i++
            }
        }
        throw AssertionError("块注释未闭合: start=$start")
    }

    private fun stringEnd(
        text: String,
        start: Int,
    ): Int {
        if (text.startsWith("\"\"\"", start)) return rawStringEnd(text, start)
        var i = start + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                '"' -> return i
                '$' -> i = skipDollar(text, i)
                else -> i++
            }
        }
        throw AssertionError("字符串未闭合: start=$start")
    }

    private fun rawStringEnd(
        text: String,
        start: Int,
    ): Int {
        var i = start + 3
        while (i < text.length) {
            when {
                text.startsWith("\"\"\"", i) -> return i + 2
                text[i] == '$' -> i = skipDollar(text, i)
                else -> i++
            }
        }
        throw AssertionError("raw string 未闭合: start=$start")
    }

    /** `$` 后若是 `${` 就跳过模板表达式, 否则前进一个字符。@return 下一个扫描下标 */
    private fun skipDollar(
        text: String,
        dollarIndex: Int,
    ): Int =
        if (dollarIndex + 1 < text.length && text[dollarIndex + 1] == '{') {
            templateExpressionEnd(text, dollarIndex + 2) + 1
        } else {
            dollarIndex + 1
        }

    /** 跳过 `${ ... }` 表达式 (内部可再嵌套字符串/花括号)。@return 配对 `}` 的下标 */
    private fun templateExpressionEnd(
        text: String,
        start: Int,
    ): Int {
        var depth = 1
        var i = start
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> i = lineCommentEnd(text, i) + 1
                text.startsWith("/*", i) -> i = blockCommentEnd(text, i) + 1
                text[i] == '"' -> i = stringEnd(text, i) + 1
                text[i] == '\'' -> i = charLiteralEnd(text, i) + 1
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
        throw AssertionError("模板表达式未闭合: start=$start")
    }

    private fun charLiteralEnd(
        text: String,
        start: Int,
    ): Int {
        var i = start + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                '\'' -> return i
                else -> i++
            }
        }
        throw AssertionError("字符字面量未闭合: start=$start")
    }

    private fun matchingBrace(
        masked: String,
        openIndex: Int,
    ): Int {
        if (openIndex !in masked.indices || masked[openIndex] != '{') {
            throw AssertionError("括号配对需要 `{` 作为起点: index=$openIndex")
        }
        var depth = 0
        for (i in openIndex until masked.length) {
            when (masked[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        throw AssertionError("从 $openIndex 开始的花括号不配对")
    }

    private class FunctionBody(
        val declarationStart: Int,
        val openBrace: Int,
        val closeBrace: Int,
    ) {
        val range: IntRange get() = openBrace..closeBrace
    }

    /**
     * 包含 [callIndex] 的最内层**块体**函数。
     *
     * 表达式体 (`= ...`) 一律跳过: 它的边界不是花括号, 硬套会把它后面第一个块体函数
     * 当成自己的体 (曾经把 `= loadAdBlockRules()` 的声明误判成 runSessionTeardown)。
     * 若调用点真的落进表达式体, 这里会找不到并失败 (fail closed), 而不是给出错误归属。
     */
    private fun enclosingFunctionBody(
        text: String,
        callIndex: Int,
    ): FunctionBody {
        val masked = maskNonCode(text)
        var best: FunctionBody? = null
        FUN_KEYWORD
            .findAll(masked)
            .takeWhile { it.range.first <= callIndex }
            .forEach { match ->
                val open = blockBodyBrace(masked, match.range.last + 1) ?: return@forEach
                if (open > callIndex) return@forEach
                val close = matchingBrace(masked, open)
                if (callIndex !in open..close) return@forEach
                val candidate = FunctionBody(match.range.first, open, close)
                if (best == null || candidate.closeBrace - candidate.openBrace < best.closeBrace - best.openBrace) {
                    best = candidate
                }
            }
        return best
            ?: throw AssertionError("找不到包含下标 $callIndex 的块体函数 (cwd=${File(".").absolutePath})")
    }

    /** 从某个声明下标出发, 取它后面那个函数的块体。 */
    private fun functionBodyAt(
        masked: String,
        declarationIndex: Int,
    ): IntRange {
        val funIndex = masked.indexOf("fun", declarationIndex)
        if (funIndex < 0) throw AssertionError("不是函数声明: index=$declarationIndex")
        val open =
            blockBodyBrace(masked, funIndex + "fun".length)
                ?: throw AssertionError("函数没有块体, 无法做静态顺序断言: index=$funIndex")
        return open..matchingBrace(masked, open)
    }

    /**
     * 从 `fun` 关键字之后扫到顶层的 `{` (块体) 或 `=` (表达式体)。
     *
     * 只数圆括号深度, 所以参数默认值里的 `{}`/`=` 不会干扰; 泛型尖括号不参与配对
     * (签名里它们从不包住 `{`/`=`)。顶层先遇到 `}` 说明声明没有体 (抽象/接口方法)。
     *
     * @return 块体 `{` 的下标; 表达式体或无体返回 null
     */
    private fun blockBodyBrace(
        masked: String,
        from: Int,
    ): Int? {
        var parens = 0
        var i = from
        while (i < masked.length) {
            when (masked[i]) {
                '(' -> parens++
                ')' -> parens--
                '{' -> if (parens == 0) return i
                '}' -> if (parens == 0) return null
                '=' -> if (parens == 0) return null
                else -> Unit
            }
            i++
        }
        return null
    }

    private fun declarationText(
        text: String,
        body: FunctionBody,
    ): String = text.substring(body.declarationStart, body.openBrace).replace(Regex("\\s+"), " ")

    private companion object {
        const val LIFECYCLE = "cn/srv0/sshinjector/domain/usecase/VpnSessionLifecycle.kt"
        const val CONTROLLER = "cn/srv0/sshinjector/domain/usecase/VpnController.kt"
        const val STATS = "cn/srv0/sshinjector/domain/usecase/VpnStatsPublisher.kt"
        const val TEARDOWN = "cn/srv0/sshinjector/domain/vpn/SessionTeardown.kt"
        const val SERVICE = "cn/srv0/sshinjector/vpn/SshVpnService.kt"
        const val INTERFACE_FACTORY = "cn/srv0/sshinjector/vpn/VpnInterfaceFactory.kt"

        val FORCED_SNAPSHOT = Regex("""emitDataPlaneSnapshot\s*\(\s*force\s*=\s*true\s*\)""")
        val SNAPSHOT_CALL = Regex("""emitDataPlaneSnapshot\s*\(""")
        val TEARDOWN_CALL = Regex("""runSessionTeardown\(\)""")
        val FUN_KEYWORD = Regex("\\bfun\\b")
        val NAMED_LAMBDA_ARG = Regex("""\b(\w+)\s*=\s*\{""")
    }
}
