package cn.srv0.sshinjector.ui.viewmodel

import android.content.Context
import android.net.ConnectivityManager
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.HostKeyRejectReason
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustAnswer
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinator
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGate
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustOutcome
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustUi
import cn.srv0.sshinjector.data.remote.ssh.PendingHostKeyTrust
import cn.srv0.sshinjector.domain.model.ConnectionStats
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import cn.srv0.sshinjector.testing.MainDispatcherRule
import cn.srv0.sshinjector.testing.cancelAndDrain
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.time.Duration.Companion.seconds

/**
 * `MainViewModel` 的主机密钥信任接线 (首次信任确认的 UI 层)。
 *
 * 用**真实的** [HostKeyTrustGate] + [HostKeyTrustCoordinator] (而不是 mock) 作为后端:
 * 这样"approve/reject 是否把**同一个** requestId 送到闸门"由闸门自身的 id 校验与
 * `CompletableDeferred` 一次性完成语义来判定, 而不是只验证"某个方法被调过一次"。
 * 协调器需要 gate 当 UI、gate 又需要协调器, 构造环用惰性适配器打破
 * (与 `HostKeyTrustGateTest` 同一套写法)。
 *
 * 确定性: `runTest` 虚拟时间 + `runCurrent`, 不 sleep、不赌真实线程时序;
 * `MainViewModel` 的 init 轮询永不结束, 所以**禁止 `advanceUntilIdle`**,
 * 每个用例末尾用 [cancelAndDrain] 有界收尾。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelHostKeyTrustTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Test
    fun `pending mirrors the controller flow from null to the shown request`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this)
            try {
                assertNull("没有请求时必须为 null", fixture.viewModel.pendingHostKeyTrust.value)

                val request = fixture.request(PRESENTATION)
                runCurrent()

                val shown = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value)
                assertSame(
                    "必须委托控制器那条流, 而不是另建一份状态",
                    checkNotNull(fixture.gate).pending,
                    fixture.viewModel.pendingHostKeyTrust,
                )
                assertEquals(PRESENTATION, shown.presentation)
                assertEquals(checkNotNull(fixture.gate).pending.value?.requestId, shown.requestId)

                assertTrue(fixture.viewModel.approveHostKey(shown.requestId))
                runCurrent()
                assertNull("作答后必须回到 null", fixture.viewModel.pendingHostKeyTrust.value)
                assertEquals(HostKeyTrustOutcome.Approved(PRESENTATION), request.await())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `approve forwards only the exact request id`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this)
            try {
                val request = fixture.request(PRESENTATION)
                runCurrent()
                val requestId = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value).requestId

                assertFalse("别的 id 不得作答", fixture.viewModel.approveHostKey(requestId + 1))
                assertTrue("错误 id 不得改变待确认请求", fixture.viewModel.pendingHostKeyTrust.value != null)

                assertTrue(fixture.viewModel.approveHostKey(requestId))
                runCurrent()

                assertEquals(HostKeyTrustOutcome.Approved(PRESENTATION), request.await())
                assertNull("作答后必须清空 pending", fixture.viewModel.pendingHostKeyTrust.value)
                assertFalse("重复答案必须被丢弃", fixture.viewModel.approveHostKey(requestId))
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `reject forwards only the exact request id`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this)
            try {
                val request = fixture.request(PRESENTATION)
                runCurrent()
                val requestId = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value).requestId

                assertFalse("别的 id 不得作答", fixture.viewModel.rejectHostKey(requestId + 1))
                assertTrue("错误 id 不得改变待确认请求", fixture.viewModel.pendingHostKeyTrust.value != null)

                assertTrue(fixture.viewModel.rejectHostKey(requestId))
                runCurrent()

                assertEquals(HostKeyTrustOutcome.Rejected(PRESENTATION, HostKeyRejectReason.USER), request.await())
                assertNull("作答后必须清空 pending", fixture.viewModel.pendingHostKeyTrust.value)
                assertFalse("重复答案必须被丢弃", fixture.viewModel.rejectHostKey(requestId))
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `cancel delegates to the gate and cancels the waiting group`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this)
            try {
                val request = fixture.request(PRESENTATION)
                runCurrent()
                checkNotNull(fixture.viewModel.pendingHostKeyTrust.value)

                fixture.viewModel.cancelHostKeyTrust()
                runCurrent()

                assertNull("取消后 pending 必须清空", fixture.viewModel.pendingHostKeyTrust.value)
                assertTrue("等待组必须被释放", request.isCompleted)
                // Cancelled 而不是 Rejected(USER) 证明取消真的到达了协调器, 不是只完成了对话框那一层。
                assertEquals(HostKeyTrustOutcome.Cancelled(PRESENTATION), request.await())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `missing gate makes every action a safe no-op`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this, withGate = false)
            try {
                assertNull(fixture.viewModel.pendingHostKeyTrust.value)

                assertFalse(fixture.viewModel.approveHostKey(1L))
                assertFalse(fixture.viewModel.rejectHostKey(1L))
                fixture.viewModel.cancelHostKeyTrust() // 只要求不抛
                // 无闸门时的 false/no-op 必须来自门面本身 (UI 不再自己写一份 null 判断)。
                verify(fixture.vpnController).approveHostKeyTrust(1L)
                verify(fixture.vpnController).rejectHostKeyTrust(1L)
                verify(fixture.vpnController).cancelPendingHostKeyTrust()
                fixture.viewModel.setHostKeyTrustUiAvailable(false) // 同上: 闸门为 null 时必须安全
                fixture.viewModel.setHostKeyTrustUiAvailable(true)

                assertNull(fixture.viewModel.pendingHostKeyTrust.value)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `default ui availability fails a background request fast until the activity enables it`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this, uiAvailable = false)
            try {
                val blocked = fixture.request(PRESENTATION)
                runCurrent()

                assertNull(
                    "Activity 未 onStart 时不得发布 pending",
                    fixture.viewModel.pendingHostKeyTrust.value,
                )
                assertEquals(
                    HostKeyTrustOutcome.Rejected(PRESENTATION, HostKeyRejectReason.UI_UNAVAILABLE),
                    blocked.await(),
                )
                assertEquals("不得等提示超时", 0L, testScheduler.currentTime)

                // onStart 的等价动作之后, 同一个请求能正常弹窗并被批准。
                fixture.viewModel.setHostKeyTrustUiAvailable(true)
                val request = fixture.request(PRESENTATION)
                runCurrent()
                val shown = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value)
                assertTrue(fixture.viewModel.approveHostKey(shown.requestId))
                runCurrent()
                assertEquals(HostKeyTrustOutcome.Approved(PRESENTATION), request.await())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `ui availability false fails new requests fast and true restores prompting`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this)
            try {
                fixture.viewModel.setHostKeyTrustUiAvailable(false)

                val blocked = fixture.request(PRESENTATION)
                runCurrent()

                assertNull("UI 不可见时不得发布 pending", fixture.viewModel.pendingHostKeyTrust.value)
                // gate 返回 UI_UNAVAILABLE, coordinator 按 UI 不可用收尾 (同样 fail closed)。
                assertEquals(
                    HostKeyTrustOutcome.Rejected(PRESENTATION, HostKeyRejectReason.UI_UNAVAILABLE),
                    blocked.await(),
                )

                fixture.viewModel.setHostKeyTrustUiAvailable(true)
                val request = fixture.request(PRESENTATION)
                runCurrent()

                val shown = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value)
                assertTrue(fixture.viewModel.approveHostKey(shown.requestId))
                runCurrent()
                assertEquals(HostKeyTrustOutcome.Approved(PRESENTATION), request.await())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `ui availability false rejects the in-flight prompt and re-enable does not revive it`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this)
            try {
                val request = fixture.request(PRESENTATION)
                runCurrent()
                val requestId = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value).requestId

                fixture.viewModel.setHostKeyTrustUiAvailable(false)
                fixture.viewModel.setHostKeyTrustUiAvailable(true)
                runCurrent()

                assertNull("禁用必须立刻清空 pending", fixture.viewModel.pendingHostKeyTrust.value)
                assertFalse("恢复可见不得复活已拒绝的请求", fixture.viewModel.approveHostKey(requestId))
                assertEquals(
                    HostKeyTrustOutcome.Rejected(PRESENTATION, HostKeyRejectReason.UI_UNAVAILABLE),
                    request.await(),
                )

                // 代际已递增: 下一次请求是全新提示, requestId 必须更大, 且能正常作答。
                val next = fixture.request(PRESENTATION)
                runCurrent()
                val nextShown = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value)
                assertTrue("新请求必须拿到新的 requestId", nextShown.requestId > requestId)
                assertTrue(fixture.viewModel.approveHostKey(nextShown.requestId))
                runCurrent()
                assertEquals(HostKeyTrustOutcome.Approved(PRESENTATION), next.await())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `approve reject and cancel are routed through the controller facade`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val fixture = Fixture(this)
            try {
                val approved = fixture.request(PRESENTATION)
                runCurrent()
                val approvedId = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value).requestId
                assertTrue(fixture.viewModel.approveHostKey(approvedId))
                verify(fixture.vpnController).approveHostKeyTrust(approvedId)
                assertEquals(HostKeyTrustOutcome.Approved(PRESENTATION), approved.await())

                val rejected = fixture.request(PRESENTATION)
                runCurrent()
                val rejectedId = checkNotNull(fixture.viewModel.pendingHostKeyTrust.value).requestId
                assertTrue(fixture.viewModel.rejectHostKey(rejectedId))
                verify(fixture.vpnController).rejectHostKeyTrust(rejectedId)
                assertEquals(
                    HostKeyTrustOutcome.Rejected(PRESENTATION, HostKeyRejectReason.USER),
                    rejected.await(),
                )

                val cancelled = fixture.request(PRESENTATION)
                runCurrent()
                checkNotNull(fixture.viewModel.pendingHostKeyTrust.value)
                fixture.viewModel.cancelHostKeyTrust()
                verify(fixture.vpnController).cancelPendingHostKeyTrust()
                assertEquals(HostKeyTrustOutcome.Cancelled(PRESENTATION), cancelled.await())
            } finally {
                fixture.close()
            }
        }

    // ---------------------------------------------------------------- harness

    /** coordinator 需要 gate 当 UI, gate 又需要 coordinator: 用惰性适配器打破构造环。 */
    private class GateUi(
        private val gate: () -> HostKeyTrustGate,
    ) : HostKeyTrustUi {
        @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
        override suspend fun confirm(presentation: HostKeyPresentation): HostKeyTrustAnswer =
            gate().confirm(presentation)
    }

    /**
     * MainViewModel 的最小构造基座: 依赖全部 mock, 只有闸门/协调器是真的。
     *
     * [withGate] = false 模拟"未接线"装配 (闸门为 null): 方法必须是安全 no-op。
     */
    private class Fixture(
        private val scope: TestScope,
        withGate: Boolean = true,
        uiAvailable: Boolean = true,
    ) {
        val gate: HostKeyTrustGate?
        private val coordinator: HostKeyTrustCoordinator?
        val vpnController: VpnController
        val viewModel: MainViewModel

        init {
            val context: Context = mock()
            whenever(context.getString(anyInt())).thenAnswer { invocation ->
                "res-${invocation.getArgument<Int>(0)}"
            }
            val connectivity: ConnectivityManager = mock()
            whenever(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivity)

            vpnController = mock()
            whenever(vpnController.vpnState).thenReturn(MutableStateFlow(VpnState()))
            whenever(vpnController.connectionStats).thenReturn(MutableStateFlow(ConnectionStats()))

            if (withGate) {
                lateinit var created: HostKeyTrustGate
                val createdCoordinator = HostKeyTrustCoordinator(GateUi { created })
                created = HostKeyTrustGate { createdCoordinator }
                // 闸门默认不可见 (fail closed): 默认按 MainActivity 已 onStart 装配;
                // uiAvailable = false 保留默认, 用于验证后台请求快速失败。
                if (uiAvailable) created.setUiAvailable(true)
                gate = created
                coordinator = createdCoordinator
                whenever(vpnController.hostKeyTrustGate).thenReturn(created)
                whenever(vpnController.pendingHostKeyTrust).thenReturn(created.pending)
                // ViewModel 只许走门面: 门面在真实控制器里就是这两个委托 + cancelAll。
                whenever(vpnController.approveHostKeyTrust(anyLong()))
                    .thenAnswer { created.approve(it.getArgument(0)) }
                whenever(vpnController.rejectHostKeyTrust(anyLong()))
                    .thenAnswer { created.reject(it.getArgument(0)) }
                whenever(vpnController.cancelPendingHostKeyTrust()).thenAnswer { created.cancelAll() }
            } else {
                gate = null
                coordinator = null
                whenever(vpnController.hostKeyTrustGate).thenReturn(null)
                whenever(vpnController.pendingHostKeyTrust)
                    .thenReturn(MutableStateFlow<PendingHostKeyTrust?>(null))
                // 未接线时门面的真实语义: 批准/拒绝 false, 取消 no-op (mock 默认值即如此, 显式钉住)。
                whenever(vpnController.approveHostKeyTrust(anyLong())).thenReturn(false)
                whenever(vpnController.rejectHostKeyTrust(anyLong())).thenReturn(false)
            }

            val serverRepository: ServerRepository = mock()
            whenever(serverRepository.allServersFlow).thenReturn(MutableStateFlow(emptyList<ServerConfig>()))
            whenever(serverRepository.activeServerFlow).thenReturn(MutableStateFlow<ServerConfig?>(null))
            val settingsDataStore: SettingsDataStore = mock()
            whenever(settingsDataStore.dnsMode).thenAnswer { flowOf(DNS_MODE_REMOTE) }

            viewModel =
                MainViewModel(
                    context,
                    vpnController,
                    serverRepository,
                    mock<ServerDeleter>(),
                    settingsDataStore,
                )
            scope.runCurrent()
        }

        /** 走真实的协调器发起一次确认: 它会把提示发布到闸门, 并挂起等待答案。 */
        fun request(presentation: HostKeyPresentation): Deferred<HostKeyTrustOutcome> =
            scope.async { checkNotNull(coordinator).request(presentation) }

        suspend fun close() {
            viewModel.cancelAndDrain(SCOPE_DRAIN_TIMEOUT_MS)
        }
    }
}

private val PRESENTATION = HostKeyPresentation("h.example", 2222, "ssh-ed25519", "SHA256:aaaa")

/** ViewModel 作用域收敛的上限 (真实时间, 超时即失败)。 */
private const val SCOPE_DRAIN_TIMEOUT_MS = 2_000L
