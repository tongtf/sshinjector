package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * UI 不可用 vs 用户拒绝的**归因分类守卫**: 纯 JVM, 只读源码文本。
 *
 * 行为面由 `HostKeyTrustGateTest` / `HostKeyTrustCoordinatorTest` 覆盖; 这里锁的是分类本身:
 * - 闸门的 approve/reject 分别交 APPROVED/REJECTED, 而禁用 UI 交 UI_UNAVAILABLE;
 * - 入口、排队、提示被清掉三条路径都归为 UI_UNAVAILABLE, 不得折叠成 REJECTED;
 * - 协调器把三态映射成互不相同的结果 (`UI_UNAVAILABLE` → `Rejected(UI_UNAVAILABLE)`);
 * - cancelAll 仍是独立的 Cancelled, 不是 USER / UI_UNAVAILABLE。
 *
 * 读不到源码时带解析后的绝对路径失败, 绝不静默跳过。
 */
class HostKeyTrustClassificationSourceGuardTest {
    @Test
    fun `approve completes APPROVED and reject completes REJECTED`() {
        val text = normalized(source(GATE))

        assertTrue(
            "approve 必须交出 APPROVED, 不能复用 REJECTED: " +
                "fun approve(requestId: Long): Boolean = answer(requestId, HostKeyTrustAnswer.APPROVED)",
            "fun approve(requestId: Long): Boolean = answer(requestId, HostKeyTrustAnswer.APPROVED)" in text,
        )
        assertTrue(
            "reject 必须交出 REJECTED: " +
                "fun reject(requestId: Long): Boolean = answer(requestId, HostKeyTrustAnswer.REJECTED)",
            "fun reject(requestId: Long): Boolean = answer(requestId, HostKeyTrustAnswer.REJECTED)" in text,
        )

        val answer = between(text, "private fun answer(", "private fun publish(")
        assertTrue(
            "答案必须经 CompletableDeferred 一次性完成 (重复/迟到作答返回 false): $answer",
            "return prompt.answer.complete(answer)" in answer,
        )
    }

    @Test
    fun `disabling the ui completes the pending prompt with UI_UNAVAILABLE not REJECTED`() {
        val body = between(normalized(source(GATE)), "fun setUiAvailable(", "private fun answer(")

        assertTrue(
            "setUiAvailable(false) 必须用 UI_UNAVAILABLE 收尾当前提示: $body",
            "rejected?.answer?.complete(HostKeyTrustAnswer.UI_UNAVAILABLE)" in body,
        )
        assertFalse(
            "UI 不可用不得伪装成用户拒绝 (REJECTED): $body",
            "HostKeyTrustAnswer.REJECTED" in body,
        )
        assertTrue(
            "禁用必须同步清空 pending (对话框不留在屏幕上): $body",
            "pendingState.value = null" in body,
        )
        assertTrue(
            "禁用必须递增代际, 排队者恢复可见后也不补弹: $body",
            "cancelGeneration++" in body,
        )
    }

    @Test
    fun `entry and queued prompts yield UI_UNAVAILABLE when the ui is unavailable`() {
        val text = normalized(source(GATE))
        val confirm = between(text, "override suspend fun confirm(", "fun approve(")
        val publish = between(text, "private fun publish(", "private fun clearIfCurrent(")

        assertTrue(
            "入口 (UI 已不可见) 必须直接返回 UI_UNAVAILABLE, 不排队: $confirm",
            "} ?: return HostKeyTrustAnswer.UI_UNAVAILABLE" in confirm,
        )
        assertTrue(
            "拿到 promptMutex 后请求已作废 (publish 返回 null) 也必须返回 UI_UNAVAILABLE: $confirm",
            "?: return@withLock HostKeyTrustAnswer.UI_UNAVAILABLE" in confirm,
        )
        assertFalse(
            "入口/排队路径不得返回 REJECTED (那是用户明确拒绝的归因): $confirm",
            "HostKeyTrustAnswer.REJECTED" in confirm,
        )
        assertTrue(
            "publish 必须在 UI 不可见或代际变化时放弃发布: $publish",
            "if (!uiAvailable || cancelGeneration != entryGeneration) return@synchronized null" in publish,
        )
    }

    @Test
    fun `clearing an unanswered prompt is attributed to UI_UNAVAILABLE`() {
        val text = normalized(source(GATE))
        val clear = text.substring(indexOfRequired(text, "private fun clearIfCurrent("))

        assertTrue(
            "调用方被取消 (没有用户答案) 时必须归因为 UI_UNAVAILABLE: $clear",
            "prompt.answer.complete(HostKeyTrustAnswer.UI_UNAVAILABLE)" in clear,
        )
        assertFalse(
            "提示被清掉不是用户拒绝: $clear",
            "HostKeyTrustAnswer.REJECTED" in clear,
        )
    }

    @Test
    fun `coordinator maps APPROVED REJECTED and UI_UNAVAILABLE to distinct outcomes`() {
        val text = normalized(source(COORDINATOR))
        val whenBlock = text.substring(indexOfRequired(text, "return when (answer) {"))
        val approved = between(whenBlock, "HostKeyTrustAnswer.APPROVED ->", "HostKeyTrustAnswer.REJECTED ->")
        val rejected = between(whenBlock, "HostKeyTrustAnswer.REJECTED ->", "HostKeyTrustAnswer.UI_UNAVAILABLE ->")
        val unavailable = between(whenBlock, "HostKeyTrustAnswer.UI_UNAVAILABLE ->", "null ->")

        assertEquals(
            "APPROVED 必须映射为 Approved (只有它能落盘): $approved",
            "HostKeyTrustOutcome.Approved(group.presentation)",
            approved,
        )
        assertEquals(
            "REJECTED 是用户明确拒绝, 必须保留 USER 归因: $rejected",
            "HostKeyTrustOutcome.Rejected(group.presentation, HostKeyRejectReason.USER)",
            rejected,
        )
        assertEquals(
            "UI_UNAVAILABLE 必须归因为 UI 不可用, 不得折叠成 USER: $unavailable",
            "HostKeyTrustOutcome.Rejected(group.presentation, HostKeyRejectReason.UI_UNAVAILABLE)",
            unavailable,
        )
    }

    @Test
    fun `USER rejection literal appears only in the REJECTED branch`() {
        val code = normalized(codeOnly(source(COORDINATOR)))
        val occurrences = Regex("HostKeyRejectReason\\.USER").findAll(code).toList()
        val unavailable = between(code, "HostKeyTrustAnswer.UI_UNAVAILABLE ->", "null ->")

        assertEquals(
            "HostKeyRejectReason.USER 只允许出现一次 (用户明确拒绝): ${occurrences.size} 处",
            1,
            occurrences.size,
        )
        assertFalse(
            "UI_UNAVAILABLE 分支内不得出现 Rejected(USER): $unavailable",
            "HostKeyRejectReason.USER" in unavailable,
        )
    }

    @Test
    fun `coordinator without ui rejects as UI_UNAVAILABLE not USER`() {
        val request = between(normalized(source(COORDINATOR)), "suspend fun request(", "private fun claimPrompt(")

        assertTrue(
            "没有 UI 实现时必须归因为 UI_UNAVAILABLE: $request",
            "return HostKeyTrustOutcome.Rejected(presentation, HostKeyRejectReason.UI_UNAVAILABLE)" in request,
        )
        assertFalse(
            "没有 UI 实现不是用户拒绝: $request",
            "HostKeyRejectReason.USER" in request,
        )
    }

    @Test
    fun `cancelAll completes the group as Cancelled without a reject reason`() {
        val gateCancel = between(normalized(source(GATE)), "fun cancelAll()", "fun setUiAvailable(")
        val coordinatorSource = source(COORDINATOR)
        val coordinatorText = normalized(coordinatorSource)
        val coordinatorCancel = between(coordinatorText, "fun cancelAll()", "internal fun pendingCount()")
        val cancelledDeclaration =
            coordinatorSource
                .substringAfter("data class Cancelled(")
                .substringBefore(") : HostKeyTrustOutcome")
                .replace(Regex("\\s+"), " ")
                .trim()
                .trimEnd(',', ' ')

        assertTrue(
            "闸门的 cancelAll 必须委托协调器取消全部等待组: $gateCancel",
            "coordinatorProvider().cancelAll()" in gateCancel,
        )
        assertTrue(
            "协调器的 cancelAll 必须把每组收尾为 Cancelled: $coordinatorCancel",
            "HostKeyTrustOutcome.Cancelled(it.presentation)" in coordinatorCancel,
        )
        assertFalse(
            "取消不是用户拒绝, 不得构造 Rejected: $coordinatorCancel",
            "HostKeyTrustOutcome.Rejected" in coordinatorCancel,
        )
        assertFalse(
            "取消不得混入 UI_UNAVAILABLE: $coordinatorCancel",
            "UI_UNAVAILABLE" in coordinatorCancel,
        )
        assertEquals(
            "Cancelled 必须是独立结果类型, 不是 Rejected 的一种",
            "override val presentation: HostKeyPresentation",
            cancelledDeclaration,
        )
        assertFalse("Cancelled 不得复述 Rejected 的 reason", "reason" in cancelledDeclaration)
    }

    @Test
    fun `answer enum keeps UI_UNAVAILABLE as a distinct third state`() {
        val entries =
            between(normalized(codeOnly(source(ANSWER))), "enum class HostKeyTrustAnswer {", "}")
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

        assertEquals(
            "答案必须是三态且 UI_UNAVAILABLE 独立于 REJECTED (折叠即丢失归因): $entries",
            listOf("APPROVED", "REJECTED", "UI_UNAVAILABLE"),
            entries,
        )
    }

    @Test
    fun `missing source fails with the resolved absolute path`() {
        val missing = "cn/srv0/sshinjector/data/remote/ssh/DoesNotExist.kt"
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

    /** [start] 与 [end] 之间的片段 (两端标记不含), 找不到任一端都失败。 */
    private fun between(
        text: String,
        start: String,
        end: String,
    ): String {
        val from = indexOfRequired(text, start)
        val to = indexOfRequired(text, end, fromIndex = from + start.length)
        return text.substring(from + start.length, to).trim()
    }

    private companion object {
        private const val GATE = "cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustGate.kt"
        private const val COORDINATOR = "cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustCoordinator.kt"
        private const val ANSWER = "cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustAnswer.kt"
    }
}
