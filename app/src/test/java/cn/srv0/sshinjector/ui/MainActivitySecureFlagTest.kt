package cn.srv0.sshinjector.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `FLAG_SECURE` 源码守卫 (威胁模型 TM-18 / 真机验收清单 S53)。
 *
 * 窗口标志本身只能在真机上判定: S53 要求逐窗口记录截屏/录屏/最近任务缩略图的结果, 并明确
 * `FLAG_SECURE` 是 **per-window** 的 (Compose `AlertDialog`、Toast、通知栏都是独立窗口,
 * 不保证继承 Activity 的标志), adb (可调试构建)、root、另一台设备拍屏都是预期绕过。
 * JVM 单测碰不到窗口, 所以这里锁的是**源码机制**: 恰好一次、在 `setContent` 之前、无条件、
 * 不清除, 且 KDoc 保留残余风险说明。行为判定只认 S53, 不许拿本文件当 PASS 依据。
 */
class MainActivitySecureFlagTest {
    private val relativePath = "cn/srv0/sshinjector/ui/MainActivity.kt"

    /** 工作目录是 `app/` (Gradle 单测) 或仓库根 (IDE), 两种都接受; 找不到必须大声失败。 */
    private fun sourceFile(relative: String = relativePath): File {
        val candidates =
            listOf(
                File("src/main/java/$relative"),
                File("app/src/main/java/$relative"),
            )
        return candidates.firstOrNull { it.isFile }
            ?: error(
                "找不到源码 $relative; 候选绝对路径: ${candidates.map { it.absolutePath }} " +
                    "(cwd=${System.getProperty("user.dir")})",
            )
    }

    private fun sourceText(): String = sourceFile().readText()

    /** 只留代码行: KDoc/注释里提到 `FLAG_SECURE` 不算一次用法。 */
    private fun codeOnly(text: String): String =
        text
            .lines()
            .filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")
            }.joinToString("\n")

    /** MainActivity 的类 KDoc (类声明之前最近的一块)。 */
    private fun classKdoc(text: String): String {
        val classDecl = text.indexOf("class MainActivity")
        assertTrue("MainActivity 类声明必须存在", classDecl >= 0)
        val start = text.lastIndexOf("/**", classDecl)
        assertTrue("MainActivity 必须有类 KDoc", start >= 0)
        val end = text.indexOf("*/", start)
        assertTrue("类 KDoc 必须闭合", end > start)
        return text.substring(start, end)
    }

    @Test
    fun `FLAG_SECURE is set exactly once through the canonical window call`() {
        val code = codeOnly(sourceText())
        assertEquals(
            "FLAG_SECURE 只允许设置一次 (所有页面共享同一个 Activity 窗口标志)",
            1,
            Regex("FLAG_SECURE").findAll(code).count(),
        )
        assertTrue(
            "唯一用法必须是 window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)",
            code.contains("window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)"),
        )
    }

    @Test
    fun `FLAG_SECURE is applied before setContent inside onCreate`() {
        val code = codeOnly(sourceText())
        val onCreateStart = code.indexOf("override fun onCreate(")
        assertTrue("onCreate 必须存在", onCreateStart >= 0)
        val flagIndex = code.indexOf("window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)", onCreateStart)
        assertTrue("FLAG_SECURE 必须在 onCreate 内设置", flagIndex > onCreateStart)
        val setContentIndex = code.indexOf("setContent {", onCreateStart)
        assertTrue(
            "FLAG_SECURE ($flagIndex) 必须在 setContent ($setContentIndex) 之前, 首帧组合时即生效",
            setContentIndex > flagIndex,
        )
    }

    @Test
    fun `WindowManager is imported for the flag`() {
        val imports = sourceText().lines().map { it.trim() }
        assertTrue(
            "必须直接 import android.view.WindowManager, 而不是别的同名常量",
            imports.contains("import android.view.WindowManager"),
        )
    }

    @Test
    fun `FLAG_SECURE is unconditional and never cleared`() {
        val code = codeOnly(sourceText())
        val callIndex = code.indexOf("window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)")
        assertTrue("FLAG_SECURE 调用必须存在", callIndex >= 0)
        val lineStart = code.lastIndexOf('\n', callIndex) + 1
        val lineEnd = code.indexOf('\n', callIndex).let { if (it < 0) code.length else it }
        val statement = code.substring(lineStart, lineEnd).trim()
        val onCreateStart = code.indexOf("override fun onCreate(")
        assertTrue("onCreate 必须存在", onCreateStart >= 0)
        val beforeStatement = code.substring(onCreateStart, callIndex)
        assertFalse(
            "FLAG_SECURE 不得被 if/when 包住 (安全标志不能有条件)",
            Regex("\\bif\\b|\\bwhen\\b").containsMatchIn(beforeStatement),
        )
        assertFalse(
            "FLAG_SECURE 语句不得带条件或回退: $statement",
            Regex("\\bif\\b|\\bwhen\\b|\\?:|&&|\\|\\|").containsMatchIn(statement),
        )
        assertFalse(
            "FLAG_SECURE 不得由设置项开关 (用户可选关闭 = 默认不设防): $statement",
            listOf("setting", "prefs", "getBoolean", "datastore").any { statement.contains(it, ignoreCase = true) },
        )
        assertFalse(
            "全文件不得 clearFlags(FLAG_SECURE)",
            Regex("clearFlags\\s*\\([^)]*FLAG_SECURE").containsMatchIn(code),
        )
    }

    @Test
    fun `KDoc keeps the documented residual limits`() {
        val kdoc = classKdoc(sourceText())
        assertTrue(
            "KDoc 必须保留 adb/root 绕过说明 (残余风险, 不是已防护): $kdoc",
            kdoc.contains("adb") && kdoc.contains("root"),
        )
        assertTrue(
            "KDoc 必须保留窗口级作用域说明 (只作用于本 Activity 窗口的系统通道; " +
                "per-window 继承与逐窗口 PASS 由 S53 在真机上判定; 缩略图由系统抹除): $kdoc",
            kdoc.contains("窗口") && kdoc.contains("系统") && kdoc.contains("缩略图"),
        )
        assertTrue(
            "KDoc 必须写明 FLAG_SECURE 是 per-window 的: AlertDialog/Toast/通知栏是独立窗口, 不保证继承: $kdoc",
            kdoc.contains("per-window") &&
                kdoc.contains("AlertDialog") &&
                kdoc.contains("Toast") &&
                kdoc.contains("通知栏") &&
                kdoc.contains("不保证继承"),
        )
        assertTrue(
            "KDoc 必须把逐窗口 PASS/FAIL 指向真机清单 S53 (读代码不算 PASS): $kdoc",
            kdoc.contains("S53") && kdoc.contains("PASS"),
        )
    }

    @Test
    fun `missing source fails with the resolved absolute path instead of skipping`() {
        val missing = "cn/srv0/sshinjector/ui/DoesNotExist.kt"
        val failure = assertThrows(IllegalStateException::class.java) { sourceFile(missing) }
        val message = failure.message.orEmpty()
        assertTrue("失败信息必须带解析后的绝对路径: $message", message.contains("src/main/java/$missing"))
        assertTrue("失败信息必须带 cwd: $message", message.contains("cwd="))
    }
}
