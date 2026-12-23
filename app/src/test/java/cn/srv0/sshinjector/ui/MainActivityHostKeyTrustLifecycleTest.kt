package cn.srv0.sshinjector.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 主机密钥确认闸门的 **Activity 生命周期接线守卫**: 纯 JVM, 只读源码文本。
 *
 * 行为面由 `data/remote/ssh/HostKeyTrustGateTest` 覆盖; 这里锁的是接线:
 * - 闸门默认**不可见** (fail closed): 只有 `onStart` 能打开, 后台/开机自连在它之前快速失败;
 * - `onStart` 恰好恢复一次可见性 (`true`);
 * - `onStop` 恰好关闭一次 (`false`), 且必须在 `if (!isChangingConfigurations)` 块内
 *   (配置变更后立刻重建并 onStart, 那不是"用户看不到");
 * - `MainViewModel.setHostKeyTrustUiAvailable` 只做 null 安全转发;
 * - 生产代码里没有第二个 `setUiAvailable` 调用点;
 * - `onDestroy` 不碰它 (销毁期的语义是断开, 由 cancelAll 负责)。
 *
 * 读不到源码时带解析后的绝对路径失败, 绝不静默跳过。
 */
class MainActivityHostKeyTrustLifecycleTest {
    @Test
    fun `gate starts closed so only the activity onStart can open it`() {
        // 行为面无法在纯 JVM 里实例化 Activity: 这里锁住"默认不可见"这个前提本身。
        val text = codeOnly(source(HOST_KEY_TRUST_GATE))

        assertTrue(
            "闸门必须默认不可见 (fail closed): 后台/开机自连在 Activity onStart 之前不得占住 " +
                "KEX 线程等提示: $text",
            Regex("private\\s+var\\s+uiAvailable\\s*=\\s*false").containsMatchIn(text),
        )
        assertFalse(
            "不得把默认改回可见: 那会让未启动的 Activity 也弹窗并等满超时: $text",
            Regex("private\\s+var\\s+uiAvailable\\s*=\\s*true").containsMatchIn(text),
        )
    }

    @Test
    fun `onStart marks the host key trust ui available exactly once`() {
        val body = activityFunction("onStart")

        assertEquals(
            "onStart 必须恰好恢复一次可见性 (true): Activity 回来后待确认请求要能重新展示: $body",
            1,
            calls(body, available = true),
        )
        assertEquals(
            "onStart 不得关闭可见性 (false 只属于 onStop): $body",
            0,
            calls(body, available = false),
        )
    }

    @Test
    fun `onStop hides the host key trust ui exactly once`() {
        val body = activityFunction("onStop")

        assertEquals(
            "onStop 必须恰好关闭一次可见性 (false): 不可见时确认框点不到, 新请求要快速失败: $body",
            1,
            calls(body, available = false),
        )
        assertEquals(
            "onStop 不得恢复可见性 (true 只属于 onStart): $body",
            0,
            calls(body, available = true),
        )
    }

    @Test
    fun `onStop hides the ui only inside the configuration change guard`() {
        val body = activityFunction("onStop")
        val guard = indexOfRequired(body, "if (!isChangingConfigurations)")
        val open = indexOfRequired(body, "{", fromIndex = guard)
        val close = matchingBrace(body, open)
        val call = callIndex(body, available = false)

        assertTrue(
            "onStop 的 setHostKeyTrustUiAvailable(false) 必须在 if (!isChangingConfigurations) 块内 " +
                "(旋转/深色模式/语言切换会立刻重建并 onStart, 待确认请求要在重建后重新弹出): " +
                "call=$call block=${open + 1}..$close",
            call in (open + 1) until close,
        )
    }

    @Test
    fun `MainViewModel forwards the flag to the gate null safely`() {
        val text = source(MAIN_VIEW_MODEL)
        val body = functionBody(codeOnly(text), "fun setHostKeyTrustUiAvailable(available: Boolean)")
        val forward =
            Regex(
                "vpnController\\s*\\.\\s*hostKeyTrustGate\\s*\\?\\s*\\.\\s*setUiAvailable\\s*\\(\\s*available\\s*\\)",
            )

        assertTrue(
            "必须原样转发 available 到闸门 (不能取反/写死): $body",
            forward.containsMatchIn(body),
        )
        assertFalse(
            "闸门为 null (未接线/单测装配) 时必须安全 no-op, 不得 !!: $body",
            "hostKeyTrustGate!!" in body,
        )
        assertFalse(
            "不得 fail-open (?: true): 未知主机默认拒绝: $body",
            "?: true" in body,
        )
    }

    @Test
    fun `no production call site of setUiAvailable outside the gate and its forwarding layer`() {
        val filesWithCall = filesContaining("setUiAvailable(")

        assertTrue(
            "setUiAvailable 只允许在闸门定义 (HostKeyTrustGate.kt) / 转发层 (MainViewModel.kt) / " +
                "宿主 (MainActivity.kt): 新增调用点会改变 KEX 线程上的失败语义, 必须重新评审: $filesWithCall",
            filesWithCall.all { it in ALLOWED_SET_UI_AVAILABLE_FILES },
        )
        assertEquals(
            "当前接线是 MainActivity → MainViewModel → 闸门: 定义与唯一转发点必须都在, " +
                "且 MainActivity 不得绕过 ViewModel 直接调用: $filesWithCall",
            setOf("HostKeyTrustGate.kt", "MainViewModel.kt"),
            filesWithCall,
        )
    }

    @Test
    fun `only the activity host and the view model mention the ui availability switch`() {
        val files = filesContaining("setHostKeyTrustUiAvailable(")

        assertEquals(
            "setHostKeyTrustUiAvailable 只允许宿主 (MainActivity: onStart/onStop 两处) 与转发层 " +
                "(MainViewModel: 定义) 出现: $files",
            setOf("MainActivity.kt", "MainViewModel.kt"),
            files,
        )
    }

    @Test
    fun `onDestroy does not touch the ui availability`() {
        val text = codeOnly(source(MAIN_ACTIVITY))
        val marker = "override fun onDestroy()"
        val violations =
            if (marker in text) {
                Regex("setHostKeyTrustUiAvailable\\s*\\(").findAll(functionBody(text, marker)).count()
            } else {
                0
            }

        assertEquals(
            "onDestroy 不得改可见性: 销毁期的语义是断开 (cancelAll), 不是\"UI 暂时不可见\"; " +
                "若确实要加, 必须先写明理由并更新本用例: $violations",
            0,
            violations,
        )
        assertEquals(
            "MainActivity 只允许两处可见性调用 (onStart true / onStop false), 新增生命周期钩子要重新评审",
            2,
            Regex("setHostKeyTrustUiAvailable\\s*\\(").findAll(text).count(),
        )
    }

    @Test
    fun `missing source fails with the resolved absolute candidate paths`() {
        val missing = "cn/srv0/sshinjector/ui/DoesNotExist.kt"
        val failure = assertThrows(IllegalStateException::class.java) { source(missing) }
        val message = failure.message.orEmpty()

        assertTrue(
            "失败信息必须列出全部候选绝对路径, 不得静默跳过: $message",
            message.contains(File("src/main/java/$missing").absolutePath) &&
                message.contains(File("app/src/main/java/$missing").absolutePath),
        )
        assertTrue("失败信息必须带 cwd 方便定位: $message", "cwd=" in message)
    }

    /** 取 MainActivity 某个生命周期函数的函数体 (含两端花括号), 注释不参与匹配。 */
    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun activityFunction(name: String): String =
        functionBody(codeOnly(source(MAIN_ACTIVITY)), "override fun $name()")

    /** 某个函数体里 `setHostKeyTrustUiAvailable(true|false)` 的出现次数。 */
    private fun calls(
        text: String,
        available: Boolean,
    ): Int = Regex("setHostKeyTrustUiAvailable\\s*\\(\\s*$available\\s*\\)").findAll(text).count()

    /** 第一次 `setHostKeyTrustUiAvailable(true|false)` 的下标; 不存在直接失败。 */
    private fun callIndex(
        text: String,
        available: Boolean,
    ): Int {
        val match =
            Regex("setHostKeyTrustUiAvailable\\s*\\(\\s*$available\\s*\\)").find(text)
                ?: throw AssertionError("源码里必须存在 setHostKeyTrustUiAvailable($available): $text")
        return match.range.first
    }

    /** 生产源码里 (去注释后) 含 [marker] 的文件名集合。 */
    private fun filesContaining(marker: String): Set<String> =
        productionSources()
            .filter { marker in codeOnly(it.readText()) }
            .map { it.name }
            .toSet()

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与仓库根, 找不到就带绝对路径失败。 */
    private fun source(relative: String): String {
        val candidates =
            listOf(
                File("src/main/java/$relative"),
                File("app/src/main/java/$relative"),
            )
        val file =
            candidates.firstOrNull { it.isFile }
                ?: error(
                    "缺少源码 $relative (cwd=${File(".").absolutePath}); 已尝试: " +
                        candidates.joinToString { it.absolutePath },
                )
        return file.readText()
    }

    /** 全部生产 Kotlin 源文件; 源码根缺失时同样带绝对路径失败。 */
    private fun productionSources(): List<File> {
        val roots = listOf(File("src/main/java"), File("app/src/main/java"))
        val root =
            roots.firstOrNull { it.isDirectory }
                ?: error(
                    "缺少源码根目录 (cwd=${File(".").absolutePath}); 已尝试: " +
                        roots.joinToString { it.absolutePath },
                )
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    /** [marker] 所在函数的函数体 (从第一个 `{` 到配对的 `}`)。 */
    private fun functionBody(
        text: String,
        marker: String,
    ): String {
        val start = indexOfRequired(text, marker)
        val open = indexOfRequired(text, "{", fromIndex = start)
        return text.substring(open, matchingBrace(text, open) + 1)
    }

    /** 找标记并返回下标; 找不到直接失败 (继续比较 -1 只会得到无意义的断言)。 */
    private fun indexOfRequired(
        text: String,
        marker: String,
        fromIndex: Int = 0,
    ): Int {
        val index = text.indexOf(marker, fromIndex)
        assertTrue("源码里缺少标记 `$marker` (from=$fromIndex)", index >= 0)
        return index
    }

    /** 只留代码行: KDoc/注释里提到某个名字不算一次用法。 */
    private fun codeOnly(text: String): String =
        text
            .lines()
            .filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")
            }.joinToString("\n")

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

    private companion object {
        private const val MAIN_ACTIVITY = "cn/srv0/sshinjector/ui/MainActivity.kt"
        private const val MAIN_VIEW_MODEL = "cn/srv0/sshinjector/ui/viewmodel/MainViewModel.kt"
        private const val HOST_KEY_TRUST_GATE =
            "cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustGate.kt"
        private val ALLOWED_SET_UI_AVAILABLE_FILES =
            setOf("HostKeyTrustGate.kt", "MainViewModel.kt", "MainActivity.kt")
    }
}
