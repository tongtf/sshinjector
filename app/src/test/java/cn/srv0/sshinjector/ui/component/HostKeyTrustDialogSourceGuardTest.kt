package cn.srv0.sshinjector.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [HostKeyTrustDialog] 的**窗口保护结构守卫** (纯 JVM/JUnit, 只读源码文本)。
 *
 * `FLAG_SECURE` 是 per-window 的标志: Compose `AlertDialog` 是独立窗口, Activity 窗口上的标志
 * 不保证被继承, 所以对话框必须自己在内容 lambda 里给对话框窗口加标志 (真机逐窗口判定见
 * `docs/specs/2026-10-18-device-verification-checklist.md` 的 S53; 代码里看到标志**不能**算 PASS)。
 * 本用例守的是**重构里最容易悄悄丢掉的接线**:
 * - 标志恰好使用一次, 且走 [android.view.WindowManager.LayoutParams] 常量;
 * - 目标窗口是 `(view.parent as? DialogWindowProvider)?.window` 安全转换链, 没有 `!!` / 不安全 `as`;
 * - `LocalView.current` 在 `AlertDialog` 的 `text = { … }` 内容里读取 (外层拿到的是 Activity 视图);
 * - 生命周期归 `DisposableEffect(Unit)`, 且从不清除标志;
 * - 文案仍只引用 7 个 `host_key_trust_*` key, 没有硬编码文本。
 *
 * 与 [HostKeyTrustDialogStringsTest] 同一套做法: 工作目录必须是 `app/` (或仓库根), 找不到源码
 * 就带绝对路径失败, 绝不静默跳过。
 */
class HostKeyTrustDialogSourceGuardTest {
    @Test
    fun `flag secure is added exactly once via layout params`() {
        val code = dialogCode()

        assertEquals(
            "FLAG_SECURE 必须恰好使用一次 (多处 addFlags / 别的 API 都说明接线漂移)",
            1,
            Regex("FLAG_SECURE").findAll(code).count(),
        )
        assertEquals(
            "加标志必须走 `addFlags(WindowManager.LayoutParams.FLAG_SECURE)` (硬编码 Int 位或别的 API 不算)",
            1,
            Regex("""addFlags\(\s*WindowManager\.LayoutParams\.FLAG_SECURE\s*\)""").findAll(code).count(),
        )
        assertTrue(
            "必须 `import android.view.WindowManager` (缺 import 时上面的全限定名断言会失效)",
            code.contains("import android.view.WindowManager"),
        )
    }

    @Test
    fun `window target uses the safe cast chain`() {
        val flat = dialogCode().replace(Regex("\\s+"), " ")

        assertTrue(
            "目标窗口必须写成 `(view.parent as? DialogWindowProvider)?.window` 链 " +
                "(安全转换 + 安全调用): 外层拿到的可能不是对话框窗口",
            flat.contains("(view.parent as? DialogWindowProvider) ?.window"),
        )
        assertFalse(
            "不得使用 `!!` (parent 不是 DialogWindowProvider 时会崩, 例如外层 Activity 视图)",
            flat.contains("!!"),
        )
        assertEquals(
            "不得使用不安全的 `as DialogWindowProvider` (失败即抛 ClassCastException)",
            0,
            Regex("as\\s+DialogWindowProvider").findAll(flat).count(),
        )
    }

    @Test
    fun `local view is read inside the alert dialog text content`() {
        val code = dialogCode()
        val textMarker = indexOfRequired(code, "text = {")
        val localView = indexOfRequired(code, "LocalView.current")

        assertTrue(
            "LocalView.current 必须在 `text = {` 之后读取 (外层拿到的是 Activity 视图, parent 不是对话框窗口): " +
                "text=$textMarker localView=$localView",
            localView > textMarker,
        )
        assertEquals(
            "LocalView.current 只允许读取一次 (第二处读取会让 DisposableEffect 挂到错误的视图上)",
            1,
            Regex("LocalView\\.current").findAll(code).count(),
        )
        val content = braceBodyAfter(code, textMarker)
        assertTrue(
            "LocalView.current 必须落在 `text = { … }` 的 lambda 体内, 而不是之后别的参数里",
            content.contains("LocalView.current"),
        )
        assertTrue(
            "DisposableEffect(Unit) 必须与 LocalView 同在内容 lambda 里 (它取的是对话框窗口)",
            content.contains("DisposableEffect(Unit)"),
        )
    }

    @Test
    fun `disposable effect owns the flag and never clears it`() {
        val code = dialogCode()
        val effect = indexOfRequired(code, "DisposableEffect(Unit)")

        assertEquals(
            "DisposableEffect(Unit) 必须恰好一个 (标志的生命周期由它独占)",
            1,
            Regex("DisposableEffect\\s*\\(\\s*Unit\\s*\\)").findAll(code).count(),
        )
        assertTrue(
            "addFlags 必须写在 DisposableEffect(Unit) 体内 (由它负责挂标志的生命周期)",
            braceBodyAfter(code, effect).contains("addFlags"),
        )
        assertEquals(
            "不得 clearFlags: 窗口归对话框所有并随其销毁, 没有复用场景; 清除只会打开泄露窗口",
            0,
            Regex("clearFlags").findAll(code).count(),
        )
    }

    @Test
    fun `dialog references exactly the seven host key trust strings`() {
        val source = dialogText()
        val referenced =
            Regex("""R\.string\.(host_key_trust_\w+)""")
                .findAll(source)
                .map { it.groupValues[1] }
                .toSet()

        assertEquals(
            "host_key_trust_* 引用集合漂移: 新增/删除文案必须同步本用例 " +
                "(与 HostKeyTrustDialogStringsTest 锁定的 7 个 key 一致)",
            EXPECTED_KEYS,
            referenced,
        )
        assertEquals(
            "不得出现硬编码文案 `Text(\"…\")`: 所有用户可见文字必须走 stringResource",
            0,
            Regex("Text\\(\\s*\"").findAll(source).count(),
        )
    }

    @Test
    fun `comment explains per window inheritance`() {
        val source = dialogText()

        assertTrue(
            "源码注释必须说明 FLAG_SECURE 是 per-window 的 " +
                "(否则下一个人会以为 Activity 的一条 addFlags 覆盖所有弹窗)",
            source.contains("per-window"),
        )
        assertTrue(
            "注释必须点明「不继承」: 只写 per-window 不足以解释为什么对话框里要再加一次",
            source.contains("不继承"),
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun dialogText(): String = sourceText(DIALOG_PATH)

    /** 去掉注释后的代码: 注释里的 FLAG_SECURE / per-window 是文档, 不参与结构断言。 */
    private fun dialogCode(): String = stripComments(dialogText())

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

    /** 删除 `//` 行注释与块注释 (KDoc 含在内), 字符串字面量原样保留。 */
    private fun stripComments(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> {
                    while (i < text.length && text[i] != '\n') i++
                }
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2)
                    if (end < 0) throw AssertionError("块注释未闭合: index=$i")
                    out.append(' ')
                    i = end + 2
                }
                text[i] == '"' -> {
                    out.append(text[i])
                    i++
                    while (i < text.length && text[i] != '"') {
                        if (text[i] == '\\') {
                            out.append(text[i])
                            i++
                        }
                        if (i < text.length) {
                            out.append(text[i])
                            i++
                        }
                    }
                    if (i < text.length) {
                        out.append(text[i])
                        i++
                    }
                }
                else -> {
                    out.append(text[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    /** 找标记并返回下标; 找不到直接失败 (返回 -1 继续比较只会得到无意义的断言)。 */
    private fun indexOfRequired(
        text: String,
        marker: String,
    ): Int {
        val index = text.indexOf(marker)
        if (index < 0) throw AssertionError("源码里缺少标记 `$marker` ($DIALOG_PATH)")
        return index
    }

    /** [fromIndex] 之后第一个 `{` 起的配对块体 (不含两端花括号), 跳过字符串字面量。 */
    private fun braceBodyAfter(
        text: String,
        fromIndex: Int,
    ): String {
        val open = text.indexOf('{', fromIndex)
        if (open < 0) throw AssertionError("`{` 缺失: from=$fromIndex ($DIALOG_PATH)")
        var depth = 0
        var i = open
        while (i < text.length) {
            when {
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
                    if (depth == 0) return text.substring(open + 1, i)
                }
            }
            i++
        }
        throw AssertionError("从 $open 开始的花括号不配对 ($DIALOG_PATH)")
    }

    private companion object {
        private const val DIALOG_PATH = "src/main/java/cn/srv0/sshinjector/ui/component/HostKeyTrustDialog.kt"

        /** 对话框引用的 7 个 key, 与 `HostKeyTrustDialogStringsTest.EXPECTED_KEYS` 同一集合。 */
        private val EXPECTED_KEYS =
            setOf(
                "host_key_trust_title",
                "host_key_trust_host",
                "host_key_trust_key_type",
                "host_key_trust_fingerprint_label",
                "host_key_trust_hint",
                "host_key_trust_confirm",
                "host_key_trust_cancel",
            )
    }
}
