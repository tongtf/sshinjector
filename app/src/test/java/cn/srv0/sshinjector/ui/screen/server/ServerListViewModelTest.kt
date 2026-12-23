package cn.srv0.sshinjector.ui.screen.server

import android.app.Application
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.testing.MainDispatcherRule
import cn.srv0.sshinjector.ui.component.UiMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * 服务器列表页「连接中」转圈的终态判定 (T-14 的回归面)。
 *
 * 这里锁的是四条容易回归的语义:
 * ① 启动服务前 `vpnState` 的当前值只是**基线**, 它本身是终态 (Failed) 也不能把新转圈立刻收起;
 * ② `Connected` 只有在 server id 与本次请求一致时才算本次尝试的结果;
 * ③ 30s 虚拟时间后一定收起 (失败没有回写, 只靠超时兜底);
 * ④ watchdog 的 finally 只清**自己那条**连接 —— 旧 watchdog 到期不得抹掉新一次尝试。
 * 另加两条消息路径: 未知 id / 启动服务抛错都必须经 `error` 上报并收起转圈。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerListViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Test
    fun `baseline terminal state does not clear a fresh connect spinner`() =
        runTest(mainRule.testDispatcher) {
            // 上一次尝试留下的 Failed 就是 StateFlow 的当前值: 不排除基线时本次转圈会立刻熄灭。
            val staleFailure = VpnState(status = VpnState.VpnStatus.Failed, error = "old attempt")
            val fixture = Fixture(this, initialState = staleFailure)
            try {
                fixture.viewModel.connect(1)
                runCurrent()

                assertEquals(1L, fixture.viewModel.connectingServerId.value)

                advanceTimeBy(1_000)
                runCurrent()
                assertEquals("同一 Failed 帧不是本次尝试的结果", 1L, fixture.viewModel.connectingServerId.value)
                assertEquals(emptyList<UiMessage>(), fixture.messages)

                // 重试: 新失败帧的内容可能与基线完全相同 (error/stats 一模一样) ——
                // 见到 Connecting 之后它必须按本次尝试的终态收起, 不能干等到 30s。
                fixture.vpnState.value = VpnState(status = VpnState.VpnStatus.Connecting)
                runCurrent()
                fixture.vpnState.value = staleFailure
                runCurrent()
                assertNull(fixture.viewModel.connectingServerId.value)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `connected clears the spinner only for the matching server id`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.viewModel.connect(1)
                runCurrent()
                assertEquals(1L, fixture.viewModel.connectingServerId.value)

                fixture.vpnState.value = VpnState(status = VpnState.VpnStatus.Connecting)
                runCurrent()

                // 别的服务器连上了不代表本次请求结束
                fixture.vpnState.value =
                    VpnState(status = VpnState.VpnStatus.Connected, server = testServer(2))
                runCurrent()
                assertEquals(1L, fixture.viewModel.connectingServerId.value)

                fixture.vpnState.value =
                    VpnState(status = VpnState.VpnStatus.Connected, server = testServer(1))
                runCurrent()
                assertNull(fixture.viewModel.connectingServerId.value)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `spinner clears after the 30s virtual timeout`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.viewModel.connect(1)
                runCurrent()

                // 差 1ms: 兜底超时还差一点, 转圈必须还在
                advanceTimeBy(29_999)
                runCurrent()
                assertEquals(1L, fixture.viewModel.connectingServerId.value)

                advanceTimeBy(1)
                runCurrent()
                assertNull(fixture.viewModel.connectingServerId.value)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `stale watchdog cannot clear a newer connect attempt`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.viewModel.connect(1)
                runCurrent()
                advanceTimeBy(20_000)

                fixture.viewModel.connect(2)
                runCurrent()
                assertEquals(2L, fixture.viewModel.connectingServerId.value)

                // 第一个 watchdog 在 t=30s 到期: 它只能清自己那条 (id=1), 不得抹掉 id=2
                advanceTimeBy(10_000)
                runCurrent()
                assertEquals("旧 watchdog 不得清掉后续连接", 2L, fixture.viewModel.connectingServerId.value)

                // 第二个 watchdog 在 t=50s 到期: 本次尝试的兜底才生效
                advanceTimeBy(20_000)
                runCurrent()
                assertNull(fixture.viewModel.connectingServerId.value)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `a new failed frame clears the spinner`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this, initialState = VpnState(status = VpnState.VpnStatus.Failed, error = "old"))
            try {
                fixture.viewModel.connect(1)
                runCurrent()
                assertEquals(1L, fixture.viewModel.connectingServerId.value)

                // 与基线不同的失败帧 = 本次尝试的新事件, 必须收起
                fixture.vpnState.value = VpnState(status = VpnState.VpnStatus.Failed, error = "new")
                runCurrent()
                assertNull(fixture.viewModel.connectingServerId.value)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `unknown server id reports a message and leaves no spinner`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.viewModel.connect(999)
                runCurrent()

                assertNull(fixture.viewModel.connectingServerId.value)
                assertEquals(UiMessage.Res(R.string.server_list_error_missing), fixture.messages.single())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `service start failure reports a message and clears the spinner`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            doThrow(IllegalStateException("boom")).whenever(fixture.application).startForegroundService(any())
            try {
                fixture.viewModel.connect(1)
                runCurrent()

                assertNull(fixture.viewModel.connectingServerId.value)
                assertEquals(
                    UiMessage.Res(R.string.server_list_error_start_vpn, listOf("boom")),
                    fixture.messages.single(),
                )
            } finally {
                fixture.close()
            }
        }

    /**
     * 一台服务器 + 可控的 VPN 状态流 + 错误消息收集器。
     *
     * [MainDispatcherRule] 已在用例前把 Main 换成与 `runTest(mainRule.testDispatcher)` 共享 scheduler 的
     * `StandardTestDispatcher` (init 里的 launch 必须落在测试调度器上),
     * 末尾 `runCurrent()` 让 init 的两个 collector 先完成首轮收集 (服务器列表就绪, 否则 `connect` 恒判 unknown id)。
     */
    private class Fixture(
        scope: TestScope,
        initialState: VpnState = VpnState(),
    ) {
        val application: Application = mock()
        val vpnState = MutableStateFlow(initialState)
        val messages = mutableListOf<UiMessage>()
        val viewModel: ServerListViewModel

        init {
            val repository: ServerRepository = mock()
            whenever(repository.allServersFlow).thenReturn(MutableStateFlow(listOf(testServer(1), testServer(2))))
            val vpnController: VpnController = mock()
            whenever(vpnController.vpnState).thenReturn(vpnState)
            viewModel = ServerListViewModel(application, repository, mock<ServerDeleter>(), vpnController)
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                viewModel.error.collect { messages += it }
            }
            scope.runCurrent()
        }

        fun close() {
            viewModel.viewModelScope.cancel()
        }
    }
}

private fun testServer(id: Long) =
    ServerConfig(
        id = id,
        name = "server-$id",
        host = "h$id.example.com",
        username = "root",
        keyAlias = "key-$id",
    )
