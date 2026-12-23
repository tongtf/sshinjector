package cn.srv0.sshinjector.ui.viewmodel

import android.content.Context
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.testing.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * `MainViewModel.applyVpnStateToUi` / `resetPeakRate` 的状态矩阵 (N2 backlog P1-1)。
 *
 * 只直接调用映射函数, **不推进测试调度器**: `MainViewModel` 的 init 会启动资源监控等
 * 永不结束的轮询, `advanceUntilIdle` 会永不返回。`MainDispatcherRule` 提供 Main,
 * `runTest(mainRule.testDispatcher)` 与之共享同一个 scheduler。构造后立即断言, 末尾取消 `viewModelScope`。
 * 状态文案的完整分支已由 [cn.srv0.sshinjector.MainViewModelFormatTest] 覆盖, 这里只验证
 * applyVpnStateToUi 把 state 映射进 UiState 的字段语义 (连接态 / 行状态表 / exitIp / 文案接线)。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelStateTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Test
    fun `server id zero clears the row status table`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture()
            try {
                fixture.viewModel.mutableUiState.update {
                    it.copy(serverConnectionStatus = mapOf(1L to "Connected", 2L to "Connecting"))
                }
                fixture.applyState(VpnState(status = VpnState.VpnStatus.Disconnected))

                assertEquals(emptyMap<Long, String?>(), fixture.ui.serverConnectionStatus)
                assertEquals(0L, fixture.ui.currentServerId)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `healthy connected state maps to a Connected row and surfaces exit ip`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture()
            try {
                fixture.applyState(
                    VpnState(
                        status = VpnState.VpnStatus.Connected,
                        server = server(7, "vps-7"),
                        verified = true,
                        exitIp = "203.0.113.9",
                    ),
                )

                val ui = fixture.ui
                assertTrue(ui.isConnected)
                assertEquals(mapOf(7L to "Connected"), ui.serverConnectionStatus)
                assertEquals("203.0.113.9", ui.exitIp)
                assertEquals("vps-7", ui.currentServer)
                assertEquals(7L, ui.currentServerId)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `unverified or failed-step connected state maps to Degraded`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture()
            try {
                val target = server(7)
                fixture.applyState(VpnState(status = VpnState.VpnStatus.Connected, server = target, verified = false))
                assertEquals(mapOf(7L to "Degraded"), fixture.ui.serverConnectionStatus)

                // 已验证但带故障步骤同样只能显示 Degraded, 不能冒充 Connected
                fixture.applyState(
                    VpnState(
                        status = VpnState.VpnStatus.Connected,
                        server = target,
                        verified = true,
                        failedStep = HealthStep.TUNNEL,
                    ),
                )
                assertEquals(mapOf(7L to "Degraded"), fixture.ui.serverConnectionStatus)
                assertTrue(fixture.ui.isConnected)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `failed status is kept verbatim and not connected`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture()
            try {
                fixture.applyState(
                    VpnState(
                        status = VpnState.VpnStatus.Failed,
                        server = server(3),
                        error = "boom",
                        failedStep = HealthStep.SSH,
                    ),
                )

                val ui = fixture.ui
                assertFalse(ui.isConnected)
                assertEquals("Failed", ui.connectionStatus)
                assertEquals(mapOf(3L to "Failed"), ui.serverConnectionStatus)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `exit ip is only surfaced while connected`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture()
            try {
                val target = server(1)
                fixture.applyState(
                    VpnState(
                        status = VpnState.VpnStatus.Connected,
                        server = target,
                        verified = true,
                        exitIp = "1.2.3.4",
                    ),
                )
                assertEquals("1.2.3.4", fixture.ui.exitIp)

                fixture.applyState(
                    VpnState(status = VpnState.VpnStatus.Disconnecting, server = target, exitIp = "1.2.3.4"),
                )
                assertEquals("-", fixture.ui.exitIp)

                fixture.applyState(VpnState(status = VpnState.VpnStatus.Connected, server = target, verified = true))
                assertEquals("-", fixture.ui.exitIp)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `status table keeps only the current server row`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture()
            try {
                fixture.viewModel.mutableUiState.update {
                    it.copy(serverConnectionStatus = mapOf(1L to "Connected", 7L to "Connecting", 9L to "Failed"))
                }
                fixture.applyState(VpnState(status = VpnState.VpnStatus.Connected, server = server(7), verified = true))

                assertEquals(setOf(7L), fixture.ui.serverConnectionStatus.keys)
                assertEquals("Connected", fixture.ui.serverConnectionStatus[7L])
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `status display is wired through the context resolver`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture()
            try {
                fixture.applyState(VpnState(status = VpnState.VpnStatus.Connected, server = server(1), verified = true))
                assertEquals("res-${R.string.status_connected}", fixture.ui.statusDisplay)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `reset peak rate clears samples peaks and published fields`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture()
            try {
                fixture.viewModel.peakSamples.addLast(longArrayOf(1L, 10L, 20L))
                fixture.viewModel.peakSamples.addLast(longArrayOf(2L, 30L, 40L))
                fixture.viewModel.peakUpBps = 11L
                fixture.viewModel.peakDownBps = 22L
                fixture.viewModel.mutableUiState.update { it.copy(peakUpBps = 11L, peakDownBps = 22L) }

                fixture.viewModel.resetPeakRate()

                assertTrue(fixture.viewModel.peakSamples.isEmpty())
                assertEquals(0L, fixture.viewModel.peakUpBps)
                assertEquals(0L, fixture.viewModel.peakDownBps)
                assertEquals(0L, fixture.ui.peakUpBps)
                assertEquals(0L, fixture.ui.peakDownBps)
            } finally {
                fixture.close()
            }
        }

    /**
     * MainViewModel 的最小构造基座。
     *
     * `MainDispatcherRule` 在用例前已把 Main 换成与 `runTest` 共享 scheduler 的
     * StandardTestDispatcher: init 的 launch 必须落在测试调度器上。
     * 不推进调度器, 所以 mock 依赖只需满足**构造期**的同步访问: init 的 `context.getString` 与
     * `allServers` 属性对 `serverRepository.allServersFlow` 的立即求值。
     */
    private class Fixture {
        val context: Context = mock()
        val viewModel: MainViewModel

        init {
            whenever(context.getString(anyInt())).thenAnswer { invocation ->
                "res-${invocation.getArgument<Int>(0)}"
            }
            val serverRepository: ServerRepository = mock()
            whenever(serverRepository.allServersFlow).thenReturn(MutableStateFlow(emptyList<ServerConfig>()))
            viewModel =
                MainViewModel(
                    context,
                    mock<VpnController>(),
                    serverRepository,
                    mock<ServerDeleter>(),
                    mock<SettingsDataStore>(),
                )
        }

        val ui get() = viewModel.uiState.value

        fun applyState(state: VpnState) = viewModel.applyVpnStateToUi(state)

        fun close() {
            viewModel.viewModelScope.cancel()
        }
    }
}

private fun server(
    id: Long,
    name: String = "vps-$id",
) = ServerConfig(
    id = id,
    name = name,
    host = "h$id.example.com",
    username = "root",
    keyAlias = "key-$id",
)
