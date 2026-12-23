package cn.srv0.sshinjector.ui.screen.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 服务器编辑页指纹区块三条文案 (`server_host_key_db_label` / `_conflict` / `_db_only`) 的 i18n 与使用点
 * 契约 (纯 JVM: JDK DOM + JUnit, 不碰 Compose / Android framework)。
 *
 * 锁定:
 * - 四份 locale (`values` / `values-en` / `values-ru` / `values-zh-rCN`) 各声明三条 key 一次且非空白;
 * - 三条文案都不带格式符 (`%`) —— 调用点只有 `stringResource(id)`, 不接受参数;
 * - `ServerEditSections.kt` 每处引用恰好一次, 且 `_conflict` 只落在 `TrustRecordStatus.CONFLICT` 分支、
 *   `_db_only` 只落在 `TrustRecordStatus.DB_ONLY` 分支 (按花括号结构判定, 不是看相邻行/顺序);
 * - 该区块没有内联中文兜底: 文案只能来自 `stringResource`。
 *
 * 与 `HostKeyTrustDialogStringsTest` / `WizardHostKeyStringsTest` 同一套做法: 直接读真实 XML 与源码,
 * 工作目录为 `app/` (Gradle 单测) 或仓库根目录 (IDE 直接运行) 都能定位。
 */
class ServerEditTrustStringsTest {
    @Test
    fun `all three keys are declared exactly once in every locale`() {
        LOCALES.forEach { locale ->
            val file = stringFile(locale)
            val counts = stringNodes(file).groupingBy { it.getAttribute("name") }.eachCount()
            KEYS.forEach { key ->
                assertEquals(
                    "${file.absolutePath}: <string name=\"$key\"> must be declared exactly once",
                    1,
                    counts[key] ?: 0,
                )
            }
        }
    }

    @Test
    fun `all three keys are non blank in every locale`() {
        LOCALES.forEach { locale ->
            KEYS.forEach { key ->
                assertTrue(
                    "${stringFile(locale).absolutePath}: <string name=\"$key\"> must not be blank",
                    textOf(locale, key).isNotBlank(),
                )
            }
        }
    }

    @Test
    fun `default and zh-rCN are both non blank`() {
        // 两者不要求逐字相同 (允许翻译漂移), 但都必须是可用文案。
        KEYS.forEach { key ->
            assertTrue(
                "${stringFile(DEFAULT_LOCALE).absolutePath}: <string name=\"$key\"> must not be blank",
                textOf(DEFAULT_LOCALE, key).isNotBlank(),
            )
            assertTrue(
                "${stringFile(CHINESE_LOCALE).absolutePath}: <string name=\"$key\"> must not be blank",
                textOf(CHINESE_LOCALE, key).isNotBlank(),
            )
        }
    }

    @Test
    fun `no trust label carries a format specifier`() {
        LOCALES.forEach { locale ->
            val file = stringFile(locale)
            KEYS.forEach { key ->
                val text = textOf(locale, key)
                assertFalse(
                    "${file.absolutePath}: <string name=\"$key\"> must not contain '%' " +
                        "(the call sites pass no arguments): \"$text\"",
                    text.contains('%'),
                )
                assertTrue(
                    "${file.absolutePath}: <string name=\"$key\"> must not contain a format specifier " +
                        "(e.g. %1\$s): \"$text\"",
                    SPECIFIER.findAll(text).none(),
                )
            }
        }
    }

    @Test
    fun `screen references each key exactly once`() {
        // 只看真实代码: 注释/字符串里提到 key 不算引用。
        val code = codeOnly(screenSource())
        KEYS.forEach { key ->
            assertEquals(
                "${screenFile().absolutePath}: R.string.$key must be referenced exactly once",
                1,
                occurrences(code, reference(key)).size,
            )
        }
    }

    @Test
    fun `conflict string only appears in the CONFLICT branch`() {
        val branches = whenBranches()
        assertEquals(
            "${screenFile().absolutePath}: R.string.$KEY_CONFLICT must only be rendered by the " +
                "$CONFLICT branch, never unconditionally or from another branch",
            listOf(CONFLICT),
            branches.filter { it.body.contains(reference(KEY_CONFLICT)) }.map { it.label },
        )
        assertEquals(
            "${screenFile().absolutePath}: the $CONFLICT branch must render R.string.$KEY_CONFLICT exactly once",
            1,
            occurrences(branchBody(branches, CONFLICT), reference(KEY_CONFLICT)).size,
        )
    }

    @Test
    fun `db only string only appears in the DB_ONLY branch`() {
        val branches = whenBranches()
        assertEquals(
            "${screenFile().absolutePath}: R.string.$KEY_DB_ONLY must only be rendered by the " +
                "$DB_ONLY branch, never unconditionally or from another branch",
            listOf(DB_ONLY),
            branches.filter { it.body.contains(reference(KEY_DB_ONLY)) }.map { it.label },
        )
        assertEquals(
            "${screenFile().absolutePath}: the $DB_ONLY branch must render R.string.$KEY_DB_ONLY exactly once",
            1,
            occurrences(branchBody(branches, DB_ONLY), reference(KEY_DB_ONLY)).size,
        )
    }

    @Test
    fun `screen has no hardcoded Chinese fallback`() {
        val source = screenSource()
        val withoutComments = commentsOnly(source)
        KEYS.forEach { key ->
            val chinese = textOf(DEFAULT_LOCALE, key)
            assertFalse(
                "${screenFile().absolutePath}: must not inline the Chinese text of $key " +
                    "(render it via R.string.$key): \"$chinese\"",
                withoutComments.contains(chinese),
            )
        }
        val body = functionBody(codeOnly(source), "internal fun ServerKeySection(")
        val han = CJK.find(withoutComments.substring(body))
        assertNull(
            "${screenFile().absolutePath}: ServerKeySection 代码里出现硬编码中文 " +
                "\"${han?.value}\" (offset ${han?.range?.first?.let { body.first + it }}): " +
                "用户可见文案必须走 stringResource",
            han,
        )
    }

    // ---- 读取与解析 ----

    private fun screenFile(): File = appFile(SCREEN_PATH)

    private fun screenSource(): String = screenFile().readText()

    private fun stringFile(locale: String): File = appFile("$RES_DIR/$locale/strings.xml")

    private fun textOf(
        locale: String,
        key: String,
    ): String {
        val file = stringFile(locale)
        val text = stringNodes(file).firstOrNull { it.getAttribute("name") == key }?.textContent
        if (text == null) {
            throw AssertionError("${file.absolutePath}: <string name=\"$key\"> is missing")
        }
        return text
    }

    private fun stringNodes(file: File): List<Element> {
        val nodes =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(file)
                .getElementsByTagName("string")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    /**
     * 相对路径按两种工作目录解析: `app/` (Gradle 单测) 与仓库根目录 (IDE 直接运行)。
     * 都找不到时把试过的绝对路径写进失败信息。
     */
    private fun appFile(relative: String): File {
        val candidates = listOf(File(relative), File("app", relative))
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError(
                "cannot locate $relative (cwd=${File(".").absolutePath}); tried " +
                    candidates.joinToString { it.absolutePath },
            )
    }

    private fun occurrences(
        source: String,
        needle: String,
    ): List<Int> {
        val found = mutableListOf<Int>()
        var index = source.indexOf(needle)
        while (index >= 0) {
            found += index
            index = source.indexOf(needle, index + needle.length)
        }
        return found
    }

    private fun reference(key: String): String = "R.string.$key"

    // ---- 花括号结构 (when 分支) ----

    private data class Label(
        val name: String,
        val start: Int,
        val arrowEnd: Int,
    )

    private data class Branch(
        val label: String,
        val body: String,
    )

    /**
     * `when (storedFingerprint.trustStatus) { … }` 的分支 (label → 分支体)。
     * 括号/分支位置在 [codeOnly] 屏蔽后的文本上定位, 分支体取 [commentsOnly] (注释已屏蔽),
     * 引用计数不会被注释里的 key 名带偏。
     */
    private fun whenBranches(): List<Branch> {
        val source = screenSource()
        val code = codeOnly(source)
        val text = commentsOnly(source)
        val anchor = "when (storedFingerprint.trustStatus)"
        val anchorIndex = code.indexOf(anchor)
        if (anchorIndex < 0) {
            fail("${screenFile().absolutePath}: cannot find `$anchor`")
        }
        val open = code.indexOf('{', anchorIndex)
        if (open < 0) {
            fail("${screenFile().absolutePath}: cannot find the body of `$anchor`")
        }
        val close = matchingBrace(code, open)
        val labels = branchLabels(code, open + 1, close)
        if (labels.isEmpty()) {
            fail("${screenFile().absolutePath}: `$anchor` has no branches")
        }
        return labels.mapIndexed { index, label ->
            val end = labels.getOrNull(index + 1)?.start ?: close
            Branch(label.name, text.substring(label.arrowEnd, end))
        }
    }

    /** 花括号深度为 0 的分支标签 (`TrustRecordStatus.X ->` / `else ->`)。 */
    private fun branchLabels(
        code: String,
        from: Int,
        to: Int,
    ): List<Label> {
        val depths = IntArray(to - from)
        var depth = 0
        for (i in from until to) {
            depths[i - from] = depth
            when (code[i]) {
                '{' -> depth++
                '}' -> depth--
            }
        }
        return LABEL
            .findAll(code, from)
            .filter { it.range.first < to && depths[it.range.first - from] == 0 }
            .map { Label(it.value.substringBefore("->").trim(), it.range.first, it.range.last + 1) }
            .toList()
    }

    private fun branchBody(
        branches: List<Branch>,
        label: String,
    ): String =
        branches.firstOrNull { it.label == label }?.body
            ?: throw AssertionError(
                "${screenFile().absolutePath}: `when (storedFingerprint.trustStatus)` has no $label branch " +
                    "(found: ${branches.map { it.label }})",
            )

    private fun matchingBrace(
        code: String,
        open: Int,
    ): Int {
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        throw AssertionError("${screenFile().absolutePath}: unbalanced '{' at $open")
    }

    /** `signature` 对应函数体的下标区间 (含首尾花括号)。 */
    private fun functionBody(
        code: String,
        signature: String,
    ): IntRange {
        val start = code.indexOf(signature)
        if (start < 0) {
            throw AssertionError("${screenFile().absolutePath}: cannot find `$signature`")
        }
        val open = code.indexOf('{', start)
        if (open < 0) {
            throw AssertionError("${screenFile().absolutePath}: cannot find the body of `$signature`")
        }
        return open..matchingBrace(code, open)
    }

    // ---- 源码屏蔽 ----

    /** 注释与字符串/字符字面量都替换成空格 (换行保留, 长度不变), 供括号/分支定位。 */
    private fun codeOnly(source: String): String = mask(source, maskStrings = true)

    /** 只屏蔽注释, 字符串字面量原样保留, 供"硬编码中文"检查。 */
    private fun commentsOnly(source: String): String = mask(source, maskStrings = false)

    private fun mask(
        source: String,
        maskStrings: Boolean,
    ): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            val next = source.getOrNull(i + 1)
            val end: Int
            val maskThis: Boolean
            when {
                c == '/' && next == '/' -> {
                    end = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                    maskThis = true
                }
                c == '/' && next == '*' -> {
                    end = blockCommentEnd(source, i)
                    maskThis = true
                }
                c == '"' -> {
                    end = stringEnd(source, i)
                    maskThis = maskStrings
                }
                c == '\'' -> {
                    end = charEnd(source, i)
                    maskThis = maskStrings
                }
                else -> {
                    end = i + 1
                    maskThis = false
                }
            }
            if (maskThis) {
                for (k in i until end) out.append(if (source[k] == '\n') '\n' else ' ')
            } else {
                out.append(source, i, end)
            }
            i = end
        }
        return out.toString()
    }

    /** Kotlin 块注释可嵌套。 */
    private fun blockCommentEnd(
        source: String,
        start: Int,
    ): Int {
        var depth = 0
        var i = start
        while (i < source.length) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    i += 2
                    if (depth == 0) return i
                }
                else -> i++
            }
        }
        return source.length
    }

    private fun stringEnd(
        source: String,
        start: Int,
    ): Int {
        if (source.startsWith("\"\"\"", start)) {
            val close = source.indexOf("\"\"\"", start + 3)
            return if (close < 0) source.length else close + 3
        }
        var i = start + 1
        var escaped = false
        while (i < source.length) {
            val c = source[i]
            if (c == '\n') return i
            if (!escaped && c == '"') return i + 1
            escaped = !escaped && c == '\\'
            i++
        }
        return source.length
    }

    private fun charEnd(
        source: String,
        start: Int,
    ): Int {
        var i = start + 1
        var escaped = false
        while (i < source.length) {
            val c = source[i]
            if (c == '\n') return i
            if (!escaped && c == '\'') return i + 1
            escaped = !escaped && c == '\\'
            i++
        }
        return source.length
    }

    private companion object {
        private const val KEY_DB_LABEL = "server_host_key_db_label"
        private const val KEY_CONFLICT = "server_host_key_conflict"
        private const val KEY_DB_ONLY = "server_host_key_db_only"
        private val KEYS = listOf(KEY_DB_LABEL, KEY_CONFLICT, KEY_DB_ONLY)

        private const val DEFAULT_LOCALE = "values"
        private const val CHINESE_LOCALE = "values-zh-rCN"
        private val LOCALES = listOf(DEFAULT_LOCALE, "values-en", "values-ru", CHINESE_LOCALE)

        private const val RES_DIR = "src/main/res"
        private const val SCREEN_PATH =
            "src/main/java/cn/srv0/sshinjector/ui/screen/server/ServerEditSections.kt"

        private const val CONFLICT = "TrustRecordStatus.CONFLICT"
        private const val DB_ONLY = "TrustRecordStatus.DB_ONLY"

        /** Java/Android 格式符 (位置参数可选, 允许 flags/宽度/精度)。 */
        private val SPECIFIER = Regex("""%(?:\d+[$])?[-#+ 0,(<]*\d*(?:\.\d+)?[a-zA-Z%]""")

        /** `when` 的分支标签: 枚举分支或 `else`。 */
        private val LABEL = Regex("""(?:TrustRecordStatus\.\w+|else)\s*->""")

        /** CJK 统一表意文字: 用来证明代码里没有内联中文兜底。 */
        private val CJK = Regex("[\\u4e00-\\u9fff]")
    }
}
