package cn.srv0.sshinjector.ui.screen.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * `wizard_host_key_unavailable` 的 i18n 与使用点契约 (纯 JVM: JDK DOM + JUnit, 不碰 Compose / Android)。
 *
 * 锁定:
 * - 四份 locale (`values` / `values-en` / `values-ru` / `values-zh-rCN`) 各声明该 key 恰好一次且非空白;
 * - 文案不带格式符 (`%`), 调用点也不传参数 (少传参数会让 `String.format` 运行时抛异常);
 * - `ServerWizardScreen.kt` 的每一处引用都落在 `if (result.hostKey == null)` 分支内, 不能无条件展示;
 * - 每个这样的分支恰好渲染一次, 且分支内没有内联中文兜底。
 *
 * 与 `MainViewModelFormatTest` / `HostKeyTrustDialogStringsTest` 同一套做法: 直接读真实源码与 XML,
 * 工作目录为 `app/` (Gradle 单测) 或仓库根目录 (IDE 直接运行) 都能定位。
 */
class WizardHostKeyStringsTest {
    @Test
    fun `hint is declared exactly once in every locale`() {
        LOCALES.forEach { locale ->
            val file = stringFile(locale)
            assertEquals(
                "${file.absolutePath}: <string name=\"$KEY\"> must be declared exactly once",
                1,
                stringNodes(file).count { it.getAttribute("name") == KEY },
            )
        }
    }

    @Test
    fun `hint is non blank in every locale`() {
        LOCALES.forEach { locale ->
            assertTrue(
                "${stringFile(locale).absolutePath}: <string name=\"$KEY\"> must not be blank",
                hintText(locale).isNotBlank(),
            )
        }
    }

    @Test
    fun `hint carries no format specifier in any locale`() {
        LOCALES.forEach { locale ->
            val text = hintText(locale)
            assertFalse(
                "${stringFile(locale).absolutePath}: <string name=\"$KEY\"> must not contain '%' " +
                    "(the call site passes no args, so a specifier renders literally or throws): \"$text\"",
                text.contains('%'),
            )
        }
    }

    @Test
    fun `every screen reference is a bare stringResource call`() {
        val source = screenSource()
        val references = occurrences(source, REFERENCE)
        assertTrue(
            "${screenFile().absolutePath}: R.string.$KEY must be referenced at least once",
            references.isNotEmpty(),
        )
        val bareCalls = Regex("""stringResource\(\s*R\.string\.$KEY\s*\)""").findAll(source).count()
        assertEquals(
            "${screenFile().absolutePath}: every reference must be stringResource(R.string.$KEY) with no " +
                "format arguments (a partial argument list fails at runtime)",
            references.size,
            bareCalls,
        )
    }

    @Test
    fun `every hint reference is guarded by a hostKey null branch`() {
        val source = screenSource()
        val cleaned = codeOnly(source)
        val blocks = braceBlocks(cleaned)
        val references = occurrences(cleaned, REFERENCE)
        assertTrue(
            "${screenFile().absolutePath}: expected at least one R.string.$KEY reference to inspect",
            references.isNotEmpty(),
        )
        references.forEach { index ->
            val guarded = enclosingBlocks(blocks, index).any { HOST_KEY_NULL_BRANCH.containsMatchIn(it.header) }
            assertTrue(
                "${screenFile().absolutePath}:${lineOf(source, index)}: R.string.$KEY must only be " +
                    "rendered inside an `if (…hostKey == null)` branch, never unconditionally",
                guarded,
            )
        }
    }

    @Test
    fun `each hostKey null branch renders the hint exactly once`() {
        val source = screenSource()
        val cleaned = codeOnly(source)
        val blocks = braceBlocks(cleaned)
        val guards = blocks.filter { HOST_KEY_NULL_BRANCH.containsMatchIn(it.header) }
        assertTrue(
            "${screenFile().absolutePath}: expected at least one `if (…hostKey == null)` branch",
            guards.isNotEmpty(),
        )
        val guardsWithHint =
            occurrences(cleaned, REFERENCE)
                .map { index -> requireGuardedBranch(blocks, source, index) }
                .groupingBy { it.open }
                .eachCount()
        assertEquals(
            "${screenFile().absolutePath}: every `hostKey == null` branch must render the hint, and only " +
                "those branches may render it",
            guards.map { it.open }.toSet(),
            guardsWithHint.keys,
        )
        guardsWithHint.forEach { (open, count) ->
            assertEquals(
                "${screenFile().absolutePath}:${lineOf(source, open)}: one branch must render the hint exactly once",
                1,
                count,
            )
        }
    }

    @Test
    fun `guarded hint branches contain no hardcoded Chinese fallback`() {
        val source = screenSource()
        val chineseHint = hintText("values-zh-rCN")
        assertFalse(
            "${screenFile().absolutePath}: must not inline the Chinese hint text " +
                "(render it via R.string.$KEY): \"$chineseHint\"",
            source.contains(chineseHint),
        )
        val cleaned = codeOnly(source)
        val blocks = braceBlocks(cleaned)
        occurrences(cleaned, REFERENCE).forEach { index ->
            val guard = requireGuardedBranch(blocks, source, index)
            val branchText = source.substring(guard.open, guard.close + 1)
            assertFalse(
                "${screenFile().absolutePath}:${lineOf(source, guard.open)}: guarded hint branch must not " +
                    "contain inline CJK fallback text",
                CJK.containsMatchIn(branchText),
            )
        }
    }

    // ---- 读取与解析 ----

    private fun screenFile(): File = appFile(SCREEN_PATH)

    private fun screenSource(): String = screenFile().readText()

    private fun stringFile(locale: String): File = appFile("$RES_DIR/$locale/strings.xml")

    private fun hintText(locale: String): String {
        val file = stringFile(locale)
        val text = stringNodes(file).firstOrNull { it.getAttribute("name") == KEY }?.textContent
        if (text == null) {
            throw AssertionError("${file.absolutePath}: <string name=\"$KEY\"> is missing")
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
        val found = candidates.firstOrNull { it.isFile }
        if (found == null) {
            throw AssertionError(
                "cannot locate $relative (cwd=${File(".").absolutePath}); tried " +
                    candidates.joinToString { it.absolutePath },
            )
        }
        return found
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

    private fun lineOf(
        source: String,
        index: Int,
    ): Int = source.substring(0, index).count { it == '\n' } + 1

    // ---- 花括号结构 (守卫分支) ----

    private data class Block(
        val open: Int,
        val close: Int,
        val header: String,
    )

    /** 所有 `{ … }` 块 (按下标), header = 该 `{` 之前、上一个 `{`/`}` 之后的代码片段。 */
    private fun braceBlocks(cleaned: String): List<Block> {
        val blocks = mutableListOf<Block>()
        val open = ArrayDeque<Pair<Int, String>>()
        var segmentStart = 0
        cleaned.forEachIndexed { index, c ->
            when (c) {
                '{' -> {
                    open.addLast(index to cleaned.substring(segmentStart, index).trim())
                    segmentStart = index + 1
                }
                '}' -> {
                    val entry = open.removeLastOrNull()
                    if (entry == null) {
                        throw AssertionError("${screenFile().absolutePath}: unbalanced '}' at $index")
                    }
                    val (start, header) = entry
                    blocks += Block(start, index, header)
                    segmentStart = index + 1
                }
            }
        }
        if (open.isNotEmpty()) {
            throw AssertionError("${screenFile().absolutePath}: ${open.size} unclosed '{'")
        }
        return blocks
    }

    private fun enclosingBlocks(
        blocks: List<Block>,
        index: Int,
    ): List<Block> = blocks.filter { it.open < index && index < it.close }.sortedByDescending { it.open }

    /** 包住该引用的 `hostKey == null` 分支; 没有则显式失败 (带绝对路径与行号)。 */
    private fun requireGuardedBranch(
        blocks: List<Block>,
        source: String,
        index: Int,
    ): Block {
        val guard =
            enclosingBlocks(blocks, index)
                .firstOrNull { HOST_KEY_NULL_BRANCH.containsMatchIn(it.header) }
        if (guard == null) {
            throw AssertionError("${screenFile().absolutePath}:${lineOf(source, index)}: unguarded hint reference")
        }
        return guard
    }

    /**
     * 注释与字符串/字符字面量替换成空格 (换行保留, 长度不变), 让花括号配对只看真实代码。
     * Kotlin 块注释可嵌套; 原始字符串 (`\"\"\"`) 整体屏蔽。
     */
    private fun codeOnly(source: String): String {
        val masked = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            val next = source.getOrNull(i + 1)
            when {
                c == '/' && next == '/' -> {
                    val end = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                    masked.mask(source, i, end)
                    i = end
                }
                c == '/' && next == '*' -> {
                    var depth = 1
                    var end = i + 2
                    while (end < source.length && depth > 0) {
                        if (source.startsWith("/*", end)) {
                            depth++
                            end += 2
                        } else if (source.startsWith("*/", end)) {
                            depth--
                            end += 2
                        } else {
                            end++
                        }
                    }
                    masked.mask(source, i, end)
                    i = end
                }
                c == '"' && source.startsWith("\"\"\"", i) -> {
                    val close = source.indexOf("\"\"\"", i + 3)
                    val end = if (close < 0) source.length else close + 3
                    masked.mask(source, i, end)
                    i = end
                }
                c == '"' -> {
                    var end = i + 1
                    while (end < source.length && source[end] != '"') {
                        if (source[end] == '\\') end++
                        end++
                    }
                    end = (end + 1).coerceAtMost(source.length)
                    masked.mask(source, i, end)
                    i = end
                }
                c == '\'' -> {
                    var end = i + 1
                    while (end < source.length && source[end] != '\'') {
                        if (source[end] == '\\') end++
                        end++
                    }
                    end = (end + 1).coerceAtMost(source.length)
                    masked.mask(source, i, end)
                    i = end
                }
                else -> {
                    masked.append(c)
                    i++
                }
            }
        }
        return masked.toString()
    }

    private fun StringBuilder.mask(
        source: String,
        from: Int,
        to: Int,
    ) {
        for (index in from until to) {
            append(if (source[index] == '\n') '\n' else ' ')
        }
    }

    private companion object {
        private const val KEY = "wizard_host_key_unavailable"
        private const val RES_DIR = "src/main/res"
        private const val SCREEN_PATH =
            "src/main/java/cn/srv0/sshinjector/ui/screen/server/ServerWizardScreen.kt"

        /** 四份 locale 都必须声明同一条提示。 */
        private val LOCALES = listOf("values", "values-en", "values-ru", "values-zh-rCN")

        /** 源码里的引用字面量。 */
        private val REFERENCE = "R.string.$KEY"

        /**
         * 守卫分支 header 的结尾: 只认 `if (…hostKey == null)`, 不认 `!= null`。
         * header 从上一次花括号边界开始, 所以 `if` 之前可能还有同块内的普通代码, 用结尾锚点而不是开头锚点。
         */
        private val HOST_KEY_NULL_BRANCH = Regex("""\bif\s*\([^{}]*\bhostKey\s*==\s*null\b[^{}]*\)\s*$""")

        /** CJK 统一表意文字: 用来证明分支里没有内联中文兜底。 */
        private val CJK = Regex("[\\u4e00-\\u9fff]")
    }
}
