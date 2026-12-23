package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.obs.LogLine
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleEditor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * 日志页 ViewModel (2026-12-23 N2-03): 环形缓冲 / clear 截止线 / 一键路由结果映射 / 撤销失败恢复。
 *
 * 全部用例跑在 [StandardTestDispatcher] 上: 日志流由 [MutableSharedFlow] 手动灌入 (先
 * `advanceUntilIdle()` 让 init 里的 collector 订阅上), 路由写入口是 mock, 没有任何真实线程或等待。
 * 级别筛选在 `LogScreen` 的 Compose `remember` 里, 不在 ViewModel 中 —— 这里只断言 ViewModel
 * 原样保留级别。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LogViewModelTest {
    private lateinit var vpnController: VpnController
    private lateinit var editor: RoutingRuleEditor
    private lateinit var exits: ProxyExitRepository
    private lateinit var settings: SettingsDataStore
    private lateinit var limits: ResourceLimits
    private lateinit var logFlow: MutableSharedFlow<LogLine>
    private lateinit var multiExitEnabled: MutableStateFlow<Boolean>

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        vpnController = mock()
        editor = mock()
        exits = mock()
        settings = mock()
        limits = ResourceLimits()
        logFlow = MutableSharedFlow(extraBufferCapacity = 64)
        multiExitEnabled = MutableStateFlow(true)
        whenever(vpnController.logFlow).thenReturn(logFlow)
        whenever(exits.allExitsFlow).thenReturn(flowOf(emptyList()))
        whenever(settings.multiExitEnabled).thenReturn(multiExitEnabled)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ---- 工具 ----

    private fun newViewModel(logUiMax: Int = 10): LogViewModel {
        limits.apply(
            ResourceTier.DAY,
            ResourceTier.DAY.preset().copy(logUiMax = logUiMax),
            ResourceTier.DAY.defaultQuotas(),
        )
        return LogViewModel(vpnController, editor, exits, settings, limits)
    }

    private fun line(
        timestamp: Long,
        message: String = "m$timestamp",
        level: LogLevel = LogLevel.INFO,
    ) = LogLine(timestamp, level, message)

    private fun result(
        previous: String = "before",
        enabled: Boolean = true,
        changed: Boolean = true,
    ) = RoutingRuleEditor.ApplyResult(previousText = previous, enabled = enabled, changed = changed)

    /** 灌入日志行并推进虚拟时间 (订阅者需已由调用方的 `advanceUntilIdle()` 挂上)。 */
    private fun TestScope.emit(vararg lines: LogLine) {
        lines.forEach { check(logFlow.tryEmit(it)) { "log flow must accept $it" } }
        advanceUntilIdle()
    }

    // ---- 1. 环形缓冲 ----

    @Test
    fun `ring buffer keeps the newest entries in order and evicts from the head at the cap`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = newViewModel(logUiMax = 3)
            try {
                advanceUntilIdle()
                emit(line(1), line(2), line(3))
                assertEquals("恰好等于上限时不淘汰", listOf("m1", "m2", "m3"), vm.entries.value.map { it.message })
                assertEquals(listOf(1L, 2L, 3L), vm.entries.value.map { it.id })

                val atCap = vm.entries.value
                emit(line(4))
                assertEquals(
                    "超限只淘汰队首, newest-last 顺序不变",
                    listOf("m2", "m3", "m4"),
                    vm.entries.value.map { it.message },
                )
                assertEquals(listOf(2L, 3L, 4L), vm.entries.value.map { it.id })
                assertEquals("已发布快照是不可变副本", listOf("m1", "m2", "m3"), atCap.map { it.message })
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ---- 2. clear 截止线 ----

    @Test
    fun `clear drops the backlog before the cutoff while newer entries and their levels survive`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = newViewModel()
            try {
                advanceUntilIdle()
                emit(line(100, "old-debug", LogLevel.DEBUG), line(200, "old-info", LogLevel.INFO))
                assertEquals(2, vm.entries.value.size)

                vm.clear()
                assertTrue("clear 后列表立即为空", vm.entries.value.isEmpty())
                verify(vpnController).clearLogs()

                // replay 缓存 / 订阅者在途缓冲里的旧条目 (时间戳早于 clear) 不得回灌
                emit(line(150, "stale-replay", LogLevel.ERROR))
                assertTrue("clear 前的存量再到达也必须被丢弃", vm.entries.value.isEmpty())

                val afterClear = System.currentTimeMillis() + 60_000L
                emit(
                    line(afterClear, "fresh-warn", LogLevel.WARNING),
                    line(afterClear + 1, "fresh-debug", LogLevel.DEBUG),
                )
                assertEquals(listOf("fresh-warn", "fresh-debug"), vm.entries.value.map { it.message })
                assertEquals(
                    "级别原样保留 (筛选在 UI 层)",
                    listOf(LogLevel.WARNING, LogLevel.DEBUG),
                    vm.entries.value.map { it.level },
                )
                assertEquals("id 跨 clear 继续单调", listOf(3L, 4L), vm.entries.value.map { it.id })
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ---- 3. 路由结果映射 (语言无关) ----

    @Test
    fun `applyDomain maps decision outcomes to sentinels and repeated outcomes bump the token`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = newViewModel()
            try {
                advanceUntilIdle()
                whenever(editor.upsertDomain("applied.com", "hk")).thenReturn(result())
                whenever(editor.upsertDomain("disabled.com", "hk")).thenReturn(result(enabled = false))
                whenever(editor.upsertDomain("unchanged.com", "hk")).thenReturn(result(changed = false))
                whenever(editor.upsertDomain("same.com", "hk")).thenReturn(result())

                vm.applyDomain("applied.com", "hk")
                advanceUntilIdle()
                assertEquals(LogRoutingOutcome.APPLIED, vm.routingMessage.value?.outcome)
                assertTrue("有改写才有撤销", vm.routingCanUndo.value)

                vm.applyDomain("disabled.com", "hk")
                advanceUntilIdle()
                assertEquals(LogRoutingOutcome.APPLIED_DISABLED, vm.routingMessage.value?.outcome)
                assertFalse("总开关镜像跟随结果", vm.routingEnabled.value)

                vm.applyDomain("unchanged.com", "hk")
                advanceUntilIdle()
                assertEquals(LogRoutingOutcome.UNCHANGED, vm.routingMessage.value?.outcome)
                assertFalse("无改写不置撤销", vm.routingCanUndo.value)
                vm.undo()
                advanceUntilIdle()
                verify(editor, never()).undo(any())

                vm.applyDomain("same.com", "hk")
                advanceUntilIdle()
                val first = vm.routingMessage.value
                vm.applyDomain("same.com", "hk")
                advanceUntilIdle()
                val second = vm.routingMessage.value
                assertEquals(first?.outcome, second?.outcome)
                assertTrue(
                    "同 outcome 连续两次 token 必须递增 (否则 StateFlow 去重 = 点了没反应)",
                    second!!.token > first!!.token,
                )
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `applyDomain failure reports FAILED and leaves no undo token`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = newViewModel()
            try {
                advanceUntilIdle()
                whenever(editor.upsertDomain("boom.com", "hk")).thenThrow(RuntimeException("write failed"))

                vm.applyDomain("boom.com", "hk")
                advanceUntilIdle()

                assertEquals(LogRoutingOutcome.FAILED, vm.routingMessage.value?.outcome)
                assertEquals("失败消息仍带目标域名", "boom.com", vm.routingMessage.value?.domain)
                assertFalse(vm.routingCanUndo.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ---- 4. 撤销失败 / 成功 ----

    @Test
    fun `failed undo restores the undo token and a successful undo clears it`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = newViewModel()
            try {
                advanceUntilIdle()
                val previous = "a.com -> hk\n"
                whenever(editor.upsertDomain("a.com", "hk")).thenReturn(result(previous = previous))
                whenever(editor.undo(previous))
                    .thenThrow(RuntimeException("write failed"))
                    .thenReturn(Unit)

                vm.applyDomain("a.com", "hk")
                advanceUntilIdle()
                assertTrue(vm.routingCanUndo.value)

                vm.undo()
                advanceUntilIdle()
                assertTrue("回写失败必须把撤销机会还回去", vm.routingCanUndo.value)
                assertEquals(LogRoutingOutcome.FAILED, vm.routingMessage.value?.outcome)

                vm.undo()
                advanceUntilIdle()
                assertFalse("成功撤销后清空", vm.routingCanUndo.value)
                verify(editor, times(2)).undo(previous)

                // 没有撤销凭据后 undo() 直接返回, 不再回写
                vm.undo()
                advanceUntilIdle()
                verify(editor, times(2)).undo(previous)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ---- 5. 域名 upsert 委托 ----

    @Test
    fun `applyDomain delegates once with the trimmed domain and exact exit, blank is a no-op`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = newViewModel()
            try {
                advanceUntilIdle()
                whenever(editor.upsertDomain("example.com", "hk")).thenReturn(result())

                vm.applyDomain("  example.com  ", "hk")
                advanceUntilIdle()
                verify(editor, times(1)).upsertDomain("example.com", "hk")

                vm.consumeRoutingMessage()
                vm.applyDomain("   ", "hk")
                advanceUntilIdle()
                verify(editor, times(1)).upsertDomain(any(), any())
                assertNull("空白域名不产生消息", vm.routingMessage.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }
}
