package cn.srv0.sshinjector.ui.screen.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `saveFailed` 接线的**结构守卫** (纯 JVM, 读源码文本): 错误提示常驻可见、不由屏幕自动消失,
 * 并且只在 ViewModel 的写成功路径上清除。
 *
 * 行为面由 [AdBlockSettingsViewModelTest] 覆盖 (失败置位 / 成功清除 / 取消不算失败); 这里守的是
 * **结构本身**: 把清除挪到某个写入口的成功分支、或给屏幕加一个定时清除, 行为用例都可能照样全绿,
 * 但"重复失败时错误必须一直可见"的契约已经消失 —— 只有源码文本断言能稳定拦住这种漂移。
 */
class AdBlockSettingsScreenSourceGuardTest {
    @Test
    fun `screen collects saveFailed as compose state`() {
        val screen = screenText()

        assertTrue(
            "屏幕必须用 `val saveFailed by viewModel.saveFailed.collectAsState()` 收集状态, " +
                "否则错误提示永远不显示",
            Regex("val\\s+saveFailed\\s+by\\s+viewModel\\.saveFailed\\.collectAsState\\(\\)")
                .containsMatchIn(screen),
        )
        assertEquals(
            "viewModel.saveFailed 只允许出现在收集点一处 (其它读取会绕过 Compose 状态订阅)",
            1,
            Regex("viewModel\\.saveFailed").findAll(screen).count(),
        )
    }

    @Test
    fun `save failed text is rendered inside the conditional`() {
        val screen = screenText()
        val block = saveFailedBlock(screen)

        assertTrue(
            "if (saveFailed) 块内必须以 `Text(text = stringResource(R.string.adblock_save_failed))` 渲染错误",
            Regex("""Text\s*\(\s*text\s*=\s*stringResource\(R\.string\.adblock_save_failed\)""")
                .containsMatchIn(block),
        )
        assertEquals(
            "adblock_save_failed 在屏幕里恰好引用一次 (上一条已证它在块内, 多一次即块外常驻引用)",
            1,
            Regex("R\\.string\\.adblock_save_failed").findAll(screen).count(),
        )
    }

    @Test
    fun `screen never auto dismisses the error`() {
        val screen = screenText()
        val effects = launchedEffectBodies(screen)

        assertEquals(
            "屏幕不得给 saveFailed 赋值 (自动清除会让常驻错误提示自动消失)",
            0,
            Regex("saveFailed\\s*=(?!=)").findAll(screen).count(),
        )
        assertTrue(
            "所有 LaunchedEffect 体内都不得引用 saveFailed (延迟/自动清除只会藏在这里); " +
                "找到 ${effects.size} 个 LaunchedEffect, 命中 ${effects.count { it.contains("saveFailed") }} 个",
            effects.isNotEmpty() && effects.none { it.contains("saveFailed") },
        )
    }

    @Test
    fun `adblock_save_failed is declared exactly once in every locale`() {
        // 四份 strings.xml 的目录名 (values = 默认语言)。
        for (locale in listOf("values", "values-en", "values-zh-rCN", "values-ru")) {
            val strings = sourceText("src/main/res/$locale/strings.xml")

            assertEquals(
                "$locale/strings.xml 里 adblock_save_failed 必须恰好一条 <string> " +
                    "(重复 = 后者覆盖前者, 缺失 = 回退到别的语言)",
                1,
                Regex("<string\\s+name=\"adblock_save_failed\"").findAll(strings).count(),
            )
        }
    }

    @Test
    fun `view model flags failure and clears only after a successful write`() {
        val viewModel = viewModelText()
        val launchWrite = indexOfRequired(viewModel, "private fun launchWrite")
        val writes = Regex("_saveFailed\\.value\\s*=").findAll(viewModel).toList()
        val flagWrites = Regex("_saveFailed\\.value\\s*=\\s*true").findAll(viewModel).toList()

        assertEquals(
            "_saveFailed 只允许两处写入 (失败置 true + 成功清除), 实际下标 ${writes.map { it.range.first }}",
            2,
            writes.size,
        )
        assertEquals(
            "清除必须由 block() 的成功返回值与启动票据共同把关: " +
                "需要恰好一处 `if (block() && ticket == writeSequence) _saveFailed.value = false`",
            1,
            Regex("if\\s*\\(block\\(\\)\\s*&&\\s*ticket\\s*==\\s*writeSequence\\)\\s*_saveFailed\\.value\\s*=\\s*false")
                .findAll(viewModel)
                .count(),
        )
        assertEquals(
            "置位失败标志必须同样由启动票据把关 (旧写不得覆盖最新写): " +
                "需要恰好一处 `if (ticket == writeSequence) _saveFailed.value = true`",
            1,
            Regex("if\\s*\\(ticket\\s*==\\s*writeSequence\\)\\s*_saveFailed\\.value\\s*=\\s*true")
                .findAll(viewModel)
                .count(),
        )
        assertEquals("置位失败标志只能有一处", 1, flagWrites.size)

        val exceptionCatch = indexOfRequired(viewModel, "catch (e: Exception)", fromIndex = launchWrite)
        val catchOpen = viewModel.indexOf('{', exceptionCatch)
        val catchClose = matchingBrace(viewModel, catchOpen)
        assertTrue(
            "置 true 必须落在 catch (e: Exception) 块内: " +
                "true=${flagWrites.single().range.first} catch=$catchOpen..$catchClose",
            flagWrites.single().range.first in (catchOpen + 1) until catchClose,
        )

        val cancelCatch = indexOfRequired(viewModel, "catch (e: CancellationException)", fromIndex = launchWrite)
        assertTrue(
            "取消分支必须排在通用 catch 之前并 rethrow (取消不是失败, 不能置位): " +
                "cancel=$cancelCatch catch=$exceptionCatch",
            cancelCatch < exceptionCatch && viewModel.substring(cancelCatch, exceptionCatch).contains("throw e"),
        )
    }

    // ---------------------------------------------------------------- helpers

    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun screenText(): String =
        sourceText("src/main/java/cn/srv0/sshinjector/ui/screen/settings/AdBlockSettingsScreen.kt")

    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式: 两条规则互斥
    private fun viewModelText(): String =
        sourceText("src/main/java/cn/srv0/sshinjector/ui/screen/settings/AdBlockSettingsViewModel.kt")

    /** 读源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根, 找不到就带绝对路径失败, 绝不静默跳过。 */
    private fun sourceText(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"))
        val file = candidates.firstOrNull { it.isFile }
        if (file == null) {
            throw AssertionError(
                "缺少 $relative (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { it.absolutePath },
            )
        }
        return file.readText()
    }

    /** `if (saveFailed) { … }` 的块体 (不含两端花括号)。 */
    private fun saveFailedBlock(screen: String): String {
        val ifIndex = indexOfRequired(screen, "if (saveFailed)")
        val openBrace = screen.indexOf('{', ifIndex)
        if (openBrace < 0) throw AssertionError("if (saveFailed) 后缺少块体: index=$ifIndex")
        return screen.substring(openBrace + 1, matchingBrace(screen, openBrace))
    }

    /** 每个 `LaunchedEffect(...) { … }` 的 lambda 体。 */
    private fun launchedEffectBodies(text: String): List<String> =
        Regex("LaunchedEffect\\s*\\(")
            .findAll(text)
            .map { match ->
                val openBrace = text.indexOf('{', match.range.last + 1)
                if (openBrace < 0) throw AssertionError("LaunchedEffect(...) 后缺少 lambda 体: index=${match.range.first}")
                text.substring(openBrace + 1, matchingBrace(text, openBrace))
            }.toList()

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
