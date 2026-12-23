package cn.srv0.sshinjector.ui.viewmodel

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ConnectionStats
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.testing.MainDispatcherRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * `MainViewModel` 的动作层: 连接 / VPN 授权 / 断开 / 默认服务器 / 删除 / 网络信息刷新。
 *
 * 基座 (测试计划 §3.2): [MainDispatcherRule] 的 StandardTestDispatcher 作 Main + 全虚拟时间,
 * 依赖全部 mock, `withContext(Dispatchers.IO)` 段的真实线程用有界等待收敛。
 * init 里的资源监控 / 会话统计是 `while(true)` 轮询 → **禁止 `advanceUntilIdle`**,
 * 只用 `advanceTimeBy`/`runCurrent` 精确推进; 每个用例 finally 取消并收敛 `viewModelScope`。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelActionsTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Before
    fun setUp() {
        // 进程级 object: 节流表与 replay 缓存会跨用例残留 (照抄 AppLogHubTest 的隔离方式)
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    // ===== 1. connect / startVpnService =====

    @Test
    fun `connect starts the vpn service once and publishes the connecting row`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.viewModel.connect(7L)
                runCurrent()

                verify(fixture.context, times(1)).startForegroundService(any())
                assertEquals("Connecting", fixture.ui.serverConnectionStatus[7L])
                assertNull("权限已授予时没有待处理的连接 id", fixture.ui.pendingConnectServerId)
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    @Test
    fun `connect is a no-op for the server that is already connected`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.viewModel.applyVpnStateToUi(
                    VpnState(status = VpnState.VpnStatus.Connected, server = server(7L), verified = true),
                )

                fixture.viewModel.connect(7L)
                runCurrent()

                // 服务端会按"无需重复连接"直接返回, 不会再有 vpnState 事件把该行改回来,
                // 所以这里必须完全不置 Connecting
                verify(fixture.context, never()).startForegroundService(any())
                assertEquals("Connected", fixture.ui.serverConnectionStatus[7L])
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    @Test
    fun `a failing service start rolls back the connecting row and logs a warning`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                whenever(fixture.context.startForegroundService(any()))
                    .thenThrow(IllegalStateException("fgs quota"))

                fixture.viewModel.connect(9L)
                runCurrent()

                // 乐观 Connecting 必须收回, 否则该行永久转圈
                assertNull(fixture.ui.serverConnectionStatus[9L])
                val warning =
                    requireNotNull(
                        AppLogHub.logFlow.replayCache.lastOrNull {
                            it.level == LogLevel.WARNING && it.message.startsWith("启动 VPN 服务失败")
                        },
                    ) { "启动失败必须留下 WARNING: ${AppLogHub.logFlow.replayCache}" }
                assertTrue("细节必须带异常信息: ${warning.message}", warning.message.contains("fgs quota"))
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    // ===== 2. VPN 授权 =====

    @Test
    fun `connect stores the permission request and starts only after the grant`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            val permissionIntent: Intent = mock()
            val mocked = Mockito.mockStatic(VpnService::class.java)
            try {
                mocked.`when`<Intent> { VpnService.prepare(fixture.context) }.thenReturn(permissionIntent)

                fixture.viewModel.connect(11L)
                runCurrent()

                assertSame(permissionIntent, fixture.ui.vpnPermissionIntent)
                assertEquals(11L, fixture.ui.pendingConnectServerId)
                assertNull("授权前不得置乐观 Connecting", fixture.ui.serverConnectionStatus[11L])
                verify(fixture.context, never()).startForegroundService(any())

                fixture.viewModel.onVpnPermissionGranted(11L)
                runCurrent()

                assertNull(fixture.ui.vpnPermissionIntent)
                assertNull(fixture.ui.pendingConnectServerId)
                assertEquals("Connecting", fixture.ui.serverConnectionStatus[11L])
                verify(fixture.context, times(1)).startForegroundService(any())
            } finally {
                mocked.close()
                fixture.viewModel.cancelAndDrain()
            }
        }

    @Test
    fun `clear vpn permission request drops the intent and the pending row`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.viewModel.mutableUiState.update {
                    it.copy(
                        vpnPermissionIntent = mock<Intent>(),
                        pendingConnectServerId = 4L,
                        serverConnectionStatus = mapOf(4L to "Connecting"),
                    )
                }

                fixture.viewModel.clearVpnPermissionRequest()

                assertNull(fixture.ui.vpnPermissionIntent)
                assertNull(fixture.ui.pendingConnectServerId)
                assertNull("取消授权必须收回该行的乐观 Connecting", fixture.ui.serverConnectionStatus[4L])
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    // ===== 3. disconnect =====

    @Test
    fun `disconnect asks the service and force-disconnects while still disconnecting`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.vpnState.value = VpnState(status = VpnState.VpnStatus.Disconnecting)

                fixture.viewModel.disconnect()
                assertEquals("Disconnecting", fixture.ui.connectionStatus)
                verify(fixture.context, times(1)).startService(any())

                advanceTimeBy(2_999)
                runCurrent()
                // 3s 兜底未到期不得重复请求
                verify(fixture.context, times(1)).startService(any())

                advanceTimeBy(1)
                runCurrent()
                // 状态仍是 Disconnecting → 必须走强制断开兜底
                verify(fixture.context, times(2)).startService(any())
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    @Test
    fun `disconnect skips the force fallback when the state already left disconnecting`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.vpnState.value =
                    VpnState(status = VpnState.VpnStatus.Connected, server = server(3L), verified = true)

                fixture.viewModel.disconnect()
                advanceTimeBy(3_000)
                runCurrent()

                verify(fixture.context, times(1)).startService(any())
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    @Test
    fun `a failing disconnect request restores the previous status`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                whenever(fixture.context.startService(any())).thenThrow(SecurityException("blocked"))

                fixture.viewModel.disconnect()

                // 请求没送出去就必须回滚, 不能卡在 Disconnecting
                assertEquals("Disconnected", fixture.ui.connectionStatus)
                val warning =
                    requireNotNull(
                        AppLogHub.logFlow.replayCache.lastOrNull {
                            it.level == LogLevel.WARNING && it.message.startsWith("发送断开请求失败")
                        },
                    ) { "断开请求失败必须留下 WARNING: ${AppLogHub.logFlow.replayCache}" }
                assertTrue("细节必须带异常信息: ${warning.message}", warning.message.contains("blocked"))

                advanceTimeBy(3_000)
                runCurrent()
                // 请求没送出去时不得再排 3s 兜底
                verify(fixture.context, times(1)).startService(any())
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    // ===== 4. toggleDefaultServer (读-改-写串行) =====

    @Test
    fun `toggle default serializes the read modify write and flips both ways`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                val gate = CompletableDeferred<Unit>()
                var active = false
                fixture.serverRepository.stub {
                    onBlocking { getServerById(1L) } doSuspendableAnswer {
                        gate.await()
                        server(1L).copy(isActive = active)
                    }
                    onBlocking { setActiveServer(1L) } doSuspendableAnswer { active = true }
                    onBlocking { deactivateAllServers() } doSuspendableAnswer { active = false }
                }

                fixture.viewModel.toggleDefaultServer(1L)
                runCurrent()
                fixture.viewModel.toggleDefaultServer(1L)
                runCurrent()

                // 第二次必须在第一次的读-改-写之后, 不能并发读到旧值
                verify(fixture.serverRepository, times(1)).getServerById(1L)

                gate.complete(Unit)
                runCurrent()

                verify(fixture.serverRepository, times(2)).getServerById(1L)
                verify(fixture.serverRepository, times(1)).setActiveServer(1L)
                // 第二次读到已激活 → 走取消默认
                verify(fixture.serverRepository, times(1)).deactivateAllServers()
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    // ===== 5. deleteServer =====

    @Test
    fun `delete server delegates once and the default state follows the repository flow`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                fixture.serverDeleter.stub {
                    onBlocking { delete(1L) } doReturn Unit
                }
                fixture.activeServer.value = server(1L)
                runCurrent()
                assertEquals("默认服务器来自 activeServerFlow", 1L, fixture.ui.defaultServerId)
                assertTrue(fixture.ui.hasDefaultServer)

                fixture.viewModel.deleteServer(1L)
                runCurrent()
                verify(fixture.serverDeleter, times(1)).delete(1L)

                fixture.activeServer.value = null
                runCurrent()
                assertEquals(0L, fixture.ui.defaultServerId)
                assertFalse(fixture.ui.hasDefaultServer)
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    // ===== 6. refreshNetworkInfo =====

    @Test
    fun `refresh network info maps connectivity manager and dns mode into ui state`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                // init 的 loadNetworkInfo 也写同一组字段: 先等它落地再改输入,
                // 否则分不清是谁写的
                runMainUntil { fixture.ui.deviceIpv4 != "-" }
                val network: Network = mock()
                val caps: NetworkCapabilities =
                    mock { on { hasTransport(NetworkCapabilities.TRANSPORT_VPN) } doReturn true }
                whenever(fixture.connectivity.activeNetwork).thenReturn(network)
                whenever(fixture.connectivity.getNetworkCapabilities(any())).thenReturn(caps)
                fixture.dnsModeValue = DNS_MODE_WHITELIST

                fixture.viewModel.refreshNetworkInfo()
                runCurrent()
                runMainUntil {
                    val ui = fixture.ui
                    ui.networkDetail == "VPN" && ui.dnsModeValue == DNS_MODE_WHITELIST
                }

                val ui = fixture.ui
                assertEquals("VPN", ui.networkDetail)
                assertEquals(DNS_MODE_WHITELIST, ui.dnsModeValue)
                assertEquals("res-${R.string.dashboard_dns_whitelist}", ui.dnsMode)
                // IPv4/IPv6 来自真实 NetworkInterface, JVM 里不可注入 → 只断言"地址或安全占位符"
                assertTrue(
                    "IPv4 必须是地址或安全占位符: ${ui.deviceIpv4}",
                    ui.deviceIpv4 == "---" || ui.deviceIpv4.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")),
                )
                assertTrue(
                    "IPv6 必须是地址或安全占位符: ${ui.deviceIpv6}",
                    ui.deviceIpv6 == "---" || ui.deviceIpv6.contains(":"),
                )
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    @Test
    fun `refresh network info keeps safe placeholders without an active network`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                runMainUntil { fixture.ui.deviceIpv4 != "-" }
                fixture.dnsModeValue = DNS_MODE_DOMAIN_SPLIT

                fixture.viewModel.refreshNetworkInfo()
                runCurrent()
                runMainUntil { fixture.ui.dnsModeValue == DNS_MODE_DOMAIN_SPLIT }

                assertEquals(
                    "没有活动网络时详情必须是安全占位符, 而不是崩溃",
                    "-",
                    fixture.ui.networkDetail,
                )
            } finally {
                fixture.viewModel.cancelAndDrain()
            }
        }

    // ---------------------------------------------------------------- harness

    /**
     * 有界地推进 Main 队列直到 [condition] 成立。
     *
     * `loadNetworkInfo`/`refreshNetworkInfo` 里有一段真实的 `withContext(Dispatchers.IO)`
     * (NetworkInterface/系统服务查询), 测试调度器管不到那条线程: IO 段结束后它把续体投回
     * Main 队列, 只能"跑当前队列 + 让出 CPU"等它。**不能用 `advanceUntilIdle`**:
     * init 里的 while(true) 轮询会让它永不返回。
     */
    private fun TestScope.runMainUntil(
        timeoutMs: Long = 5_000,
        condition: () -> Boolean,
    ) {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            check(System.nanoTime() < deadlineNs) { "Main 队列在 ${timeoutMs}ms 内没有推进到预期状态" }
            runCurrent()
            Thread.yield()
        }
        runCurrent()
    }

    /**
     * 取消 ViewModel 作用域并等子协程收敛 (仓库既有约定): 只 cancel 不 join 会让在途续体
     * 落到下个用例 `resetMain()` 之后。超时必须按真实时间计, 所以 join 放在 Default 上。
     */
    private suspend fun MainViewModel.cancelAndDrain() {
        viewModelScope.cancel()
        val job = viewModelScope.coroutineContext[Job] ?: return
        withContext(Dispatchers.Default) {
            withTimeout(SCOPE_DRAIN_TIMEOUT_MS) { job.join() }
        }
    }

    /**
     * MainViewModel 的最小构造基座。
     *
     * Main 由 [MainDispatcherRule] 提供 (StandardTestDispatcher, 与 `runTest` 共享 scheduler),
     * 构造后 `runCurrent()` 让 init 的收集器先处理首帧 —— 否则 `connect` 刚写入的乐观
     * Connecting 会被 `observeVpnState` 对初始 Disconnected 的首轮映射清掉。
     */
    private class Fixture(
        scope: TestScope,
    ) {
        val context: Context = mock()
        val connectivity: ConnectivityManager = mock()
        val vpnState = MutableStateFlow(VpnState())
        val connectionStats = MutableStateFlow(ConnectionStats())
        val activeServer = MutableStateFlow<ServerConfig?>(null)
        val vpnController: VpnController = mock()
        val serverRepository: ServerRepository = mock()
        val serverDeleter: ServerDeleter = mock()
        val settingsDataStore: SettingsDataStore = mock()
        var dnsModeValue = DNS_MODE_REMOTE
        val viewModel: MainViewModel

        init {
            whenever(context.getString(anyInt())).thenAnswer { invocation ->
                "res-${invocation.getArgument<Int>(0)}"
            }
            whenever(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivity)
            whenever(vpnController.vpnState).thenReturn(vpnState)
            whenever(vpnController.connectionStats).thenReturn(connectionStats)
            whenever(serverRepository.allServersFlow).thenReturn(MutableStateFlow(emptyList<ServerConfig>()))
            whenever(serverRepository.activeServerFlow).thenReturn(activeServer)
            // flowOf: dnsMode 的收集器只取一次就结束, 不会在后续改值时抢写 UiState
            whenever(settingsDataStore.dnsMode).thenAnswer { flowOf(dnsModeValue) }
            viewModel = MainViewModel(context, vpnController, serverRepository, serverDeleter, settingsDataStore)
            scope.runCurrent()
        }

        val ui get() = viewModel.uiState.value
    }
}

private const val SCOPE_DRAIN_TIMEOUT_MS = 2_000L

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
