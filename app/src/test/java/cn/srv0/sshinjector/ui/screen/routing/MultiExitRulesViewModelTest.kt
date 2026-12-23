package cn.srv0.sshinjector.ui.screen.routing

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.repository.ProxyExitStore
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.ExitRuleParser
import cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleEditor
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableSource
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTextStore
import cn.srv0.sshinjector.domain.vpn.routing.RuleIssue
import cn.srv0.sshinjector.domain.vpn.routing.SimplePolicyUnsupported
import cn.srv0.sshinjector.ui.screen.whitelist.InstalledApp
import cn.srv0.sshinjector.ui.screen.whitelist.InstalledAppsSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * 规则编辑器的状态派生与保存纪律 (计划 N2-05, `docs/specs/next-phase/2026-12-23-ui-viewmodel-test-plan.md` §2-16)。
 *
 * 锁住的语义:
 * 1. `updateText` 重算 issues (按行号排序) / unresolved (去重排序) / tooMany (512 边界) / hasNetworkRule;
 * 2. 模式矩阵: 网络段 / 端口 / 语法错都不可表达 → 留在高级模式 + 一次性提示, **原文一字不动**;
 *    可表达的文本在简单 ↔ 高级之间往返不产生 dirty;
 * 3. 保存期间继续输入: 落库内容是**点击时的快照**, `text` 保留最新输入。
 *
 * 全部用虚拟时间 + `StandardTestDispatcher`, 写入闸门是 [CompletableDeferred] (不 sleep、不无界等待)。
 * 规则编辑用**真实** [RoutingRuleEditor], 只把 `RoutingTextStore` / `ProxyExitStore` 换成假实现。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultiExitRulesViewModelTest {
    private val createdViewModels = mutableListOf<MultiExitRulesViewModel>()

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `updateText recomputes issues, unresolved exits and network flag`() =
        runVmTest {
            val fixture = fixture()

            fixture.vm.updateText("")
            assertEquals(
                emptyList<Int>(),
                fixture.vm.state.value.issues
                    .map { it.lineNo },
            )
            assertEquals(emptyList<String>(), fixture.vm.state.value.unresolvedExits)
            assertFalse(fixture.vm.state.value.hasNetworkRule)

            // default 不在最后: 解析器把它排在行号 3 的语法错**之后**, ViewModel 必须重排成 [1, 3]
            fixture.vm.updateText("default -> hk\nb.com -> jp\nbad line")
            assertEquals(
                listOf(1 to RuleIssue.DEFAULT_NOT_LAST, 3 to RuleIssue.INVALID_TARGET),
                fixture.vm.state.value.issues
                    .map { it.lineNo to it.issue },
            )

            // 未知出口: 去重 + 排序; `default` 永远不算 unresolved
            fixture.vm.updateText("a.com -> zz\nb.com -> aa\nc.com -> zz\ndefault -> hk")
            assertEquals(listOf("aa", "zz"), fixture.vm.state.value.unresolvedExits)

            fixture.vm.updateText("10.0.0.0/8 -> hk")
            assertTrue(fixture.vm.state.value.hasNetworkRule)
        }

    @Test
    fun `rule limit is enforced exactly above 512 lines`() =
        runVmTest {
            val fixture = fixture()

            fixture.vm.updateText((1..ExitRuleParser.MAX_RULES).joinToString("\n") { "h$it.com -> hk" })
            assertFalse("恰好 512 行仍是合法上限", fixture.vm.state.value.tooManyRules)
            assertTrue(fixture.vm.state.value.canSave)

            fixture.vm.updateText((1..(ExitRuleParser.MAX_RULES + 1)).joinToString("\n") { "h$it.com -> hk" })
            assertTrue(fixture.vm.state.value.tooManyRules)
            assertFalse("超过上限必须整体拒绝保存", fixture.vm.state.value.canSave)
        }

    @Test
    fun `mode switch never drops text the simple model cannot express`() =
        runVmTest {
            val fixture = fixture()
            assertEquals(RulesEditorMode.SIMPLE, fixture.vm.state.value.mode)
            fixture.vm.setMode(RulesEditorMode.ADVANCED)
            assertFalse("只切视图不能凭空 dirty", fixture.vm.state.value.dirty)

            val cases =
                listOf(
                    "10.0.0.0/8 -> hk" to SimplePolicyUnsupported.ADVANCED_RULE,
                    "a.com:443 -> hk" to SimplePolicyUnsupported.ADVANCED_RULE,
                    "bad line" to SimplePolicyUnsupported.INVALID_RULE,
                )
            for ((text, reason) in cases) {
                fixture.vm.updateText(text)
                fixture.vm.setMode(RulesEditorMode.SIMPLE)
                val state = fixture.vm.state.value
                assertEquals(
                    "不可表达的文本必须留在高级模式且原文不动: $text",
                    text to RulesEditorMode.ADVANCED,
                    state.text to state.mode,
                )
                assertEquals("原因必须来自解析器: $text", reason, state.simpleUnsupported)
            }
            assertEquals(MultiExitRulesViewModel.MSG_SIMPLE_UNSUPPORTED, fixture.vm.state.value.message)
        }

    @Test
    fun `supported text round trips between simple and advanced unchanged`() =
        runVmTest {
            val original = "app:com.example.a -> jp\nb.com -> hk\ndefault -> hk"
            val fixture = fixture(initialText = original)
            assertEquals(RulesEditorMode.SIMPLE, fixture.vm.state.value.mode)

            fixture.vm.setMode(RulesEditorMode.ADVANCED)
            assertEquals("简单模式下没改动, 切高级必须保留原文", original, fixture.vm.state.value.text)

            fixture.vm.setMode(RulesEditorMode.SIMPLE)
            assertEquals(RulesEditorMode.SIMPLE, fixture.vm.state.value.mode)
            assertEquals(original, fixture.vm.state.value.text)
            assertFalse(fixture.vm.state.value.dirty)
        }

    @Test
    fun `save in flight is not clobbered by later typing`() =
        runVmTest {
            val writeGate = CompletableDeferred<Unit>()
            val fixture = fixture(writeGate = writeGate)
            // 简单模式保存的是策略序列化文本 (default 行恒在最后), 这里让原文与规范化结果一致
            fixture.vm.updateText("a.com -> hk\ndefault -> hk")
            fixture.vm.save()
            runCurrent()
            assertEquals("写库被闸住时不应有已完成写入", emptyList<String>(), fixture.textStore.writes)

            fixture.vm.updateText("a.com -> hk\nb.com -> jp\ndefault -> hk")
            writeGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("落库内容必须是点击保存那一刻的快照", listOf("a.com -> hk\ndefault -> hk"), fixture.textStore.writes)
            val state = fixture.vm.state.value
            assertEquals("a.com -> hk\ndefault -> hk", state.savedText)
            assertEquals("保存期间的新输入不能被旧快照覆盖", "a.com -> hk\nb.com -> jp\ndefault -> hk", state.text)
            assertTrue("还有未保存改动 → 保持 dirty", state.dirty)
            assertEquals(MultiExitRulesViewModel.MSG_SAVED, state.message)
        }

    @Test
    fun `invalid domain add keeps the text and reports the reason`() =
        runVmTest {
            val fixture = fixture()

            fixture.vm.addDomainRoute("not a domain", "hk")
            assertEquals(MultiExitRulesViewModel.MSG_DOMAIN_INVALID, fixture.vm.state.value.message)
            assertEquals("非法域名不得改写文本", "", fixture.vm.state.value.text)

            fixture.vm.addDomainRoute("*.Example.COM.", "hk")
            assertEquals("example.com -> hk\ndefault -> default", fixture.vm.state.value.text)

            fixture.vm.consumeMessage()
            val before = fixture.vm.state.value.text
            fixture.vm.addDomainRoute("b.com", "bad exit!")
            assertEquals("非法出口引用必须是 no-op", before, fixture.vm.state.value.text)
            assertNull(fixture.vm.state.value.message)
        }

    // ---------------------------------------------------------------- harness

    private fun runVmTest(block: suspend TestScope.() -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                block()
            } finally {
                // ViewModel 作用域不是 runTest 的子协程, 必须显式取消 (仓库既有约定)
                createdViewModels.forEach { it.viewModelScope.cancel() }
                createdViewModels.clear()
            }
        }

    /**
     * 构造真实的 [MultiExitRulesViewModel] + 真实 [RoutingRuleEditor]。
     *
     * `SettingsDataStore` / `InstalledAppsSource` 带 Android 依赖只能 mock; 规则文本与出口集合是断言语义的一部分,
     * 所以给假实现 ([FakeRoutingTextStore] / [FakeProxyExitStore])。
     */
    private suspend fun TestScope.fixture(
        initialText: String = "",
        exits: List<ProxyExit> = DEFAULT_EXITS,
        writeGate: CompletableDeferred<Unit>? = null,
    ): Fixture {
        val textStore = FakeRoutingTextStore(initialText, writeGate)
        val exitStore = FakeProxyExitStore(exits)
        val settings = mock<SettingsDataStore>()
        whenever(settings.multiExitRules).thenReturn(textStore.multiExitRules)
        val appsSource = mock<InstalledAppsSource>()
        whenever(appsSource.load(any())).thenReturn(listOf(InstalledApp("com.example.app", "Example", false, 10001)))
        val editor = RoutingRuleEditor(textStore, RoutingTableStore(FakeRoutingTableSource(textStore), exitStore))
        val vm = MultiExitRulesViewModel(settings, exitStore, editor, appsSource)
        createdViewModels += vm
        advanceUntilIdle()
        return Fixture(vm, textStore)
    }

    private class Fixture(
        val vm: MultiExitRulesViewModel,
        val textStore: FakeRoutingTextStore,
    )

    private companion object {
        val DEFAULT_EXITS =
            listOf(
                ProxyExit(id = 1, name = "hk", serverId = 1, enabled = true, priority = 10),
                ProxyExit(id = 2, name = "jp", serverId = 2, enabled = true, priority = 20),
                ProxyExit(id = 3, name = "off", serverId = 3, enabled = false, priority = 5),
            )
    }

    /** 规则文本键的假实现: 写入可被闸门挂起 (测"保存在途"), 记录实际落库的内容。 */
    private class FakeRoutingTextStore(
        initialText: String,
        private val writeGate: CompletableDeferred<Unit>? = null,
    ) : RoutingTextStore {
        private val text = MutableStateFlow(initialText)
        val writes = mutableListOf<String>()

        override val multiExitEnabled: Flow<Boolean> = MutableStateFlow(true)
        override val multiExitRules: Flow<String> = text

        override suspend fun setMultiExitRules(rules: String?) {
            writeGate?.await()
            val value = rules.orEmpty()
            writes += value
            text.value = value
        }
    }

    private class FakeRoutingTableSource(
        private val textStore: RoutingTextStore,
    ) : RoutingTableSource {
        override val multiExitEnabled: Flow<Boolean> = MutableStateFlow(true)
        override val multiExitFailoverEnabled: Flow<Boolean> = MutableStateFlow(true)
        override val multiExitRules: Flow<String> get() = textStore.multiExitRules
    }

    private class FakeProxyExitStore(
        initialExits: List<ProxyExit>,
    ) : ProxyExitStore {
        private val exits = MutableStateFlow(initialExits)
        override val allExitsFlow: Flow<List<ProxyExit>> = exits

        override suspend fun getEnabled(): List<ProxyExit> = exits.value.filter { it.enabled }.sortedBy { it.priority }

        override suspend fun create(
            rawName: String,
            serverId: Long,
            priority: Int,
        ): Result<Long> = unsupported()

        override suspend fun rename(
            id: Long,
            rawName: String,
        ): Result<Unit> = unsupported()

        override suspend fun setEnabled(
            id: Long,
            enabled: Boolean,
        ): Result<Unit> = unsupported()

        override suspend fun delete(id: Long): Result<Unit> = unsupported()

        @Suppress("ktlint:standard:function-signature") // 单行签名 + 多行链式表达式: 两规则互斥
        private fun <T> unsupported(): Result<T> =
            Result.failure(UnsupportedOperationException("not used in this test"))
    }
}
