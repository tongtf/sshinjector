package cn.srv0.sshinjector.domain.vpn.routing

import cn.srv0.sshinjector.data.local.SettingsRoutingTextStore
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import kotlin.time.Duration.Companion.seconds

/**
 * 一键路由的**唯一**写入口 (设计 §"一键路由的 Mutex 串行")。
 *
 * 这里只锁接线与串行语义: 行级改写本身在 `RoutingRuleTextTest`, 快照重建在 `RoutingTableStoreTest`。
 * 最要命的一条是并发读-改-写: 两个入口同时点"加入"时, 不加锁会各读到同一旧文本 → 后写覆盖前写,
 * 前一条规则静默消失 (现场形态: 用户点两条规则, 只有一条生效)。
 */
class RoutingRuleEditorTest {
    /** `multiExitRules` 的可观测替身: 读走 Flow, 写回落到同一个 StateFlow。 */
    private fun settingsWith(
        rules: MutableStateFlow<String>,
        enabled: Boolean = true,
        slowRulesRead: Boolean = false,
    ): SettingsDataStore {
        // 冷流 + 延迟: 两个并发协程都会先读到**同一旧文本**, 这正是丢更新的前提
        val rulesFlow =
            if (slowRulesRead) {
                flow {
                    delay(20)
                    emit(rules.value)
                }
            } else {
                rules
            }
        return mock {
            on { multiExitEnabled } doReturn flowOf(enabled)
            on { multiExitRules } doReturn rulesFlow
            onBlocking { setMultiExitRules(anyOrNull()) } doSuspendableAnswer { inv ->
                rules.value = inv.getArgument<String?>(0).orEmpty()
            }
        }
    }

    /** 快照重建在别的用例里覆盖; 这里只要它是可被 verify 的 no-op。 */
    private fun noopTableStore(): RoutingTableStore =
        mock {
            onBlocking { refresh() } doReturn RoutingSnapshot.DISABLED
        }

    @Test
    fun `upsertDomain writes the row level result and reports the pre edit text`() =
        runTest(timeout = 30.seconds) {
            val rules = MutableStateFlow("example.com -> hk\n")
            val settings = settingsWith(rules, enabled = true)
            val tableStore = noopTableStore()
            val editor = RoutingRuleEditor(SettingsRoutingTextStore(settings), tableStore)

            val result = editor.upsertDomain("a.com", "jp")

            assertTrue("新规则必须算作改动", result.changed)
            assertTrue("enabled 来自 settings 的多出口总开关", result.enabled)
            assertEquals("previousText 是改写**前**的完整文本 (撤销凭据)", "example.com -> hk\n", result.previousText)
            assertEquals("example.com -> hk\na.com -> jp\n", rules.value)
            assertEquals("写入内容必须与行级改写结果一致", rules.value, result.previousText + "a.com -> jp\n")

            verify(settings, times(1)).setMultiExitRules(rules.value)
            verify(tableStore, times(1)).refresh()
        }

    @Test
    fun `upserting the same target again is a no op and touches nothing`() =
        runTest(timeout = 30.seconds) {
            val rules = MutableStateFlow("a.com -> hk")
            val settings = settingsWith(rules, enabled = true)
            val tableStore = noopTableStore()
            val editor = RoutingRuleEditor(SettingsRoutingTextStore(settings), tableStore)

            val result = editor.upsertDomain("a.com", "hk")

            assertFalse("文本没有任何变化", result.changed)
            assertEquals("a.com -> hk", rules.value)
            verify(settings, never()).setMultiExitRules(anyOrNull())
            verify(tableStore, never()).refresh()
        }

    @Test
    fun `undo writes the previous text back verbatim and refreshes the snapshot`() =
        runTest(timeout = 30.seconds) {
            val rules = MutableStateFlow("b.com -> jp")
            val settings = settingsWith(rules, enabled = true)
            val tableStore = noopTableStore()
            val editor = RoutingRuleEditor(SettingsRoutingTextStore(settings), tableStore)

            editor.undo("a.com -> hk\nb.com -> jp")

            assertEquals("撤销 = 原样回写应用前快照", "a.com -> hk\nb.com -> jp", rules.value)
            verify(settings, times(1)).setMultiExitRules("a.com -> hk\nb.com -> jp")
            verify(tableStore, times(1)).refresh()
        }

    @Test
    fun `concurrent upserts must not lose either rule`() =
        runBlocking {
            val rules = MutableStateFlow("")
            val settings = settingsWith(rules, enabled = true, slowRulesRead = true)
            val tableStore = noopTableStore()
            val editor = RoutingRuleEditor(SettingsRoutingTextStore(settings), tableStore)

            val first = async(Dispatchers.Default) { editor.upsertDomain("a.com", "hk") }
            val second = async(Dispatchers.Default) { editor.upsertDomain("b.com", "jp") }
            withTimeout(10_000) {
                first.await()
                second.await()
            }

            val finalText = rules.value
            assertTrue("第一次 upsert 必须被保留, 实际:\n$finalText", finalText.contains("a.com -> hk"))
            assertTrue(
                "第二次 upsert 必须被保留 (串行重读旧文本才不会互相覆盖), 实际:\n$finalText",
                finalText.contains("b.com -> jp"),
            )
            assertEquals("两条规则 = 两次真实写入", 2, finalText.lineSequence().count { it.isNotBlank() })
        }

    @Test
    fun `replaceText swaps the whole text and allows clearing`() =
        runTest(timeout = 30.seconds) {
            val rules = MutableStateFlow("old.com -> hk")
            val settings = settingsWith(rules, enabled = true)
            val tableStore = noopTableStore()
            val editor = RoutingRuleEditor(SettingsRoutingTextStore(settings), tableStore)

            val replaced = editor.replaceText("new.com -> jp\nother.com -> hk")

            assertEquals("old.com -> hk", replaced.previousText)
            assertTrue(replaced.changed)
            assertEquals("new.com -> jp\nother.com -> hk", rules.value)

            val cleared = editor.replaceText("")

            assertTrue("空串也是有效改动 (清空全部规则)", cleared.changed)
            assertEquals("previousText 仍是本次改写前的文本", "new.com -> jp\nother.com -> hk", cleared.previousText)
            assertEquals("", rules.value)
        }
}
