package cn.srv0.sshinjector.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 主机密钥信任 (TOFU → 显式确认) 的 **UI 接线结构守卫**: 纯 JVM, 只读源码文本。
 *
 * 行为面由 `data/remote/ssh/HostKeyTrustWiringTest` (闸门语义) 与
 * `ui/component/HostKeyTrustDialogStringsTest` (文案资源) 覆盖; 这里锁的是接线本身:
 * - `MainViewModel.pendingHostKeyTrust` 是 getter 委托, 不是构造期快照;
 * - 批准/拒绝/取消委托 `VpnController` 的信任门面 (闸门为 null 时安全 no-op, fail closed);
 * - 闸门唯一的直接访问点是 `setHostKeyTrustUiAvailable` (门面没有 setUiAvailable 等价方法);
 * - 根级 `HostKeyTrustDialog` 渲染在 `MainScreen` 的根 Box 内, 由 `collectAsState` 驱动;
 * - `onDecision(true)` = 批准, `onDecision(false)` / `onDismiss` = 拒绝;
 * - 通知栏没有第二条确认路径;
 * - 对话框只用既有的 `host_key_trust_*` 资源, 没有硬编码文案。
 *
 * 读不到源码时带解析后的绝对路径失败, 绝不静默跳过。
 */
class HostKeyTrustWiringSourceGuardTest {
    @Test
    fun `pendingHostKeyTrust is a getter delegation not a constructor snapshot`() {
        val text = source(MAIN_VIEW_MODEL)
        val declaration = indexOfRequired(text, "val pendingHostKeyTrust")
        val getter = indexOfRequired(text, "get() = vpnController.pendingHostKeyTrust", fromIndex = declaration)
        val between = text.substring(declaration, getter)

        assertFalse(
            "属性不得带初始化器 (= / by): 构造期快照在 Activity 重建后读到旧请求, " +
                "必须每次走 getter: $between",
            '=' in between || " by " in between,
        )
        assertTrue(
            "getter 必须直接委托 vpnController.pendingHostKeyTrust: declaration=$declaration getter=$getter",
            getter > declaration,
        )

        val constructorStart = indexOfRequired(text, "constructor(")
        val constructorEnd = indexOfRequired(text, ") : ViewModel()", fromIndex = constructorStart)
        val constructor = text.substring(constructorStart, constructorEnd)
        assertFalse(
            "pendingHostKeyTrust 不得作为构造参数注入 (状态会冻结在构造期): $constructor",
            "pendingHostKeyTrust" in constructor,
        )
    }

    @Test
    fun `approve and reject delegate to the controller facade with the exact request id`() {
        val flat = normalized(source(MAIN_VIEW_MODEL))
        val approve =
            "fun approveHostKey(requestId: Long): Boolean = vpnController.approveHostKeyTrust(requestId)"
        val reject =
            "fun rejectHostKey(requestId: Long): Boolean = vpnController.rejectHostKeyTrust(requestId)"

        assertTrue(
            "approveHostKey 必须原样转发入参 requestId 到 VpnController 门面 " +
                "(null 安全与 `== true` 归门面负责): $approve",
            approve in flat,
        )
        assertTrue(
            "rejectHostKey 必须原样转发入参 requestId 到 VpnController 门面 " +
                "(null 安全与 `== true` 归门面负责): $reject",
            reject in flat,
        )
    }

    @Test
    fun `cancel delegates to the facade and the only direct gate access is setUiAvailable`() {
        val text = source(MAIN_VIEW_MODEL)
        val flat = normalized(text)
        val region =
            text.substring(
                indexOfRequired(text, "fun approveHostKey"),
                indexOfRequired(text, "val allServers"),
            )

        assertTrue(
            "cancelHostKeyTrust 必须委托 VpnController 门面 (断开时让等待组失败, 否则对话框永远挂着)",
            "fun cancelHostKeyTrust() { vpnController.cancelPendingHostKeyTrust() }" in flat,
        )
        assertFalse(
            "批准/拒绝/取消不得绕过门面直接访问闸门 (门面才是唯一入口): $region",
            Regex("hostKeyTrustGate\\?\\.(approve|reject|cancelAll)").containsMatchIn(region),
        )
        assertEquals(
            "闸门只允许在 setHostKeyTrustUiAvailable 里访问一次 (门面没有 setUiAvailable " +
                "等价方法; 其余入口一律走门面, 新增访问点必须重新评审): $region",
            1,
            Regex("hostKeyTrustGate\\?\\.").findAll(region).count(),
        )
        assertFalse(
            "闸门必须用安全调用 (null = 安全 no-op), 不得 !!",
            "hostKeyTrustGate!!" in region,
        )
        assertFalse(
            "闸门结果不得 fail-open (?: true): 未知主机必须默认拒绝",
            "?: true" in region,
        )
    }

    @Test
    fun `MainScreen collects pending state and renders the dialog inside the root box`() {
        val text = source(MAIN_ACTIVITY)
        val mainScreen = indexOfRequired(text, "fun MainScreen(")
        val collect =
            indexOfRequired(
                text,
                "val pendingHostKeyTrust by viewModel.pendingHostKeyTrust.collectAsState()",
                fromIndex = mainScreen,
            )
        val rootBox = indexOfRequired(text, "Box(", fromIndex = mainScreen)
        val boxLambda = text.indexOf('{', indexOfRequired(text, ") {", fromIndex = rootBox))
        val boxEnd = matchingBrace(text, boxLambda)
        val dialog = indexOfRequired(text, "HostKeyTrustDialog(", fromIndex = mainScreen)

        assertTrue(
            "对话框必须在根 Box 的 lambda 体内 (覆盖全部导航页, 含向导): " +
                "dialog=$dialog box=${boxLambda + 1}..$boxEnd",
            dialog in (boxLambda + 1) until boxEnd,
        )
        assertTrue(
            "对话框必须由 collectAsState 的 pendingHostKeyTrust 驱动: collect=$collect dialog=$dialog",
            collect < dialog,
        )
        assertTrue(
            "只在存在待确认请求时渲染 (pendingHostKeyTrust?.let), 空态不得显示对话框",
            "pendingHostKeyTrust?.let { pending ->" in text.substring(boxLambda, boxEnd),
        )
    }

    @Test
    fun `dialog decisions map true to approve and false or dismiss to reject`() {
        val text = source(MAIN_ACTIVITY)
        val decision = lambdaBody(text, "onDecision = {")
        val trusted = indexOfRequired(decision, "if (trusted)")
        val approve = indexOfRequired(decision, "viewModel.approveHostKey(pending.requestId)")
        val reject = indexOfRequired(decision, "viewModel.rejectHostKey(pending.requestId)")

        assertTrue(
            "if (trusted) 分支必须调用 approve: trusted=$trusted approve=$approve",
            approve > trusted,
        )
        assertTrue(
            "else 分支必须调用 reject (false = 显式拒绝): approve=$approve reject=$reject",
            reject > approve && "else" in decision.substring(approve, reject),
        )

        val dismiss = lambdaBody(text, "onDismiss = {")
        assertTrue(
            "onDismiss (返回键/点外部) 必须按拒绝处理 (fail closed), 不得静默忽略: $dismiss",
            "viewModel.rejectHostKey(pending.requestId)" in dismiss,
        )
        assertFalse(
            "onDismiss 绝不能放行连接: $dismiss",
            "approveHostKey" in dismiss,
        )
    }

    @Test
    fun `notification controller has no host key confirmation path`() {
        val text = source(VPN_NOTIFICATION_CONTROLLER)
        listOf(
            "hostKeyTrustGate",
            "pendingHostKeyTrust",
            "approveHostKey",
            "rejectHostKey",
            "cancelAll",
            "HostKeyTrustDialog",
        ).forEach { forbidden ->
            assertFalse(
                "通知栏不得成为主机密钥确认面 (`$forbidden` 出现在 VpnNotificationController): " +
                    "确认只允许在 Activity 的根级对话框里",
                forbidden in text,
            )
        }
    }

    @Test
    fun `dialog only uses existing host key trust resources and no hardcoded text`() {
        val code = codeOnly(source(HOST_KEY_TRUST_DIALOG))
        val referenced = Regex("""R\.string\.(\w+)""").findAll(code).map { it.groupValues[1] }.toSet()
        val unexpected = referenced.filterNot { it.startsWith(KEY_PREFIX) }
        val literals = Regex("\"[^\"]*\"").findAll(code).map { it.value }.toList()

        assertTrue("对话框必须至少引用一条 host_key_trust_* 资源: $referenced", referenced.isNotEmpty())
        assertTrue(
            "只能用现成的 host_key_trust_* 资源 (新文案必须先进四份 strings.xml): $unexpected",
            unexpected.isEmpty(),
        )
        assertTrue("不得硬编码用户可见文案 (必须走 stringResource): $literals", literals.isEmpty())
        assertTrue(
            "AlertDialog 必须把 onDismissRequest 接到 onDismiss (返回键/点外部 = 拒绝)",
            "onDismissRequest = onDismiss" in code,
        )
    }

    @Test
    fun `dialog confirm emits true and cancel emits false`() {
        val code = codeOnly(source(HOST_KEY_TRUST_DIALOG))
        val confirm = indexOfRequired(code, "confirmButton = {")
        val dismiss = indexOfRequired(code, "dismissButton = {")

        assertTrue(
            "确认按钮必须交出 true (批准): ${code.substring(confirm, dismiss)}",
            "onDecision(true)" in code.substring(confirm, dismiss),
        )
        assertTrue(
            "取消按钮必须交出 false (拒绝): ${code.substring(dismiss)}",
            "onDecision(false)" in code.substring(dismiss),
        )
    }

    @Test
    fun `missing source fails with the resolved absolute path`() {
        val missing = "cn/srv0/sshinjector/ui/DoesNotExist.kt"
        val failure = assertThrows(IllegalStateException::class.java) { source(missing) }
        val message = failure.message.orEmpty()

        assertTrue(
            "失败信息必须带候选绝对路径, 而不是静默跳过: $message",
            message.contains("src/main/java/$missing"),
        )
        assertTrue("失败信息必须带 cwd: $message", "cwd=" in message)
    }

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

    /** 折成单行: 断言不受换行与缩进影响。 */
    private fun normalized(text: String): String = text.replace(Regex("\\s+"), " ")

    /** 只留代码行: KDoc/注释里提到某个名字不算一次用法。 */
    private fun codeOnly(text: String): String =
        text
            .lines()
            .filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")
            }.joinToString("\n")

    /** [startMarker] 之后第一个 lambda 体 (含两端花括号)。 */
    private fun lambdaBody(
        text: String,
        startMarker: String,
    ): String {
        val start = indexOfRequired(text, startMarker)
        val open = text.indexOf('{', start)
        assertTrue("`$startMarker` 后必须紧跟 lambda 体: start=$start", open > start)
        return text.substring(open, matchingBrace(text, open) + 1)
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

    private companion object {
        private const val MAIN_VIEW_MODEL = "cn/srv0/sshinjector/ui/viewmodel/MainViewModel.kt"
        private const val MAIN_ACTIVITY = "cn/srv0/sshinjector/ui/MainActivity.kt"
        private const val HOST_KEY_TRUST_DIALOG = "cn/srv0/sshinjector/ui/component/HostKeyTrustDialog.kt"
        private const val VPN_NOTIFICATION_CONTROLLER = "cn/srv0/sshinjector/vpn/VpnNotificationController.kt"
        private const val KEY_PREFIX = "host_key_trust_"
    }
}
