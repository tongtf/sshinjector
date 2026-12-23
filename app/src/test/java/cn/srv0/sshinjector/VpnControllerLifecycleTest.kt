package cn.srv0.sshinjector

import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinator
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGate
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustOutcome
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustUi
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.usecase.VpnSettingsStore
import cn.srv0.sshinjector.domain.usecase.reconcilerJobCount
import cn.srv0.sshinjector.domain.vpn.AppCategoryClassifier
import cn.srv0.sshinjector.domain.vpn.AppUsageStore
import cn.srv0.sshinjector.domain.vpn.ConnectionBudgetHolder
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.ResourceArbiter
import cn.srv0.sshinjector.domain.vpn.ResourceContext
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.getStats
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.seedPendingQueryForTest
import cn.srv0.sshinjector.domain.vpn.sessionGenerationForTest
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.testing.VpnControllerFixture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * `VpnController` 生命周期**编排**回归 (审计 P1-1 切片): `disconnect()` / `forceReset()`
 * 的共享 teardown, 以及 `connect()` 的失败路径与重复连接守卫。
 *
 * 纯顺序由 `SessionTeardownTest` 覆盖; 这里验证真实 `VpnController` 的**可观测接线**:
 * 停隧道 / 清预算与路由 / 用量落盘 / DNS 会话作废, 且中途失败不跳过后续步骤。
 * 不引入 Robolectric: 这些路径只碰 `android.util.Log` (单测返回默认值) 与 mock `Context`。
 * (`closeStreams` 在测试里是空操作 —— 没有真实 TUN 流, 其顺序由 `SessionTeardownTest` 钉住。)
 *
 * `markRunningForTest()` 是唯一新增的测试钩子: 生产运行态只由 `connect()` 置位, 而完整建连
 * 需要 TUN/Android 依赖; 只测断开/清理链时直接置位更聚焦。
 */
class VpnControllerLifecycleTest {
    private val order = mutableListOf<String>()
    private val controllerFixture = VpnControllerFixture()
    private lateinit var tunnelManager: TunnelManager
    private lateinit var dnsInterceptor: DnsInterceptor

    @Before
    fun setUp() {
        order.clear()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        controllerFixture.close()
        AppMetrics.resetSession()
    }

    private suspend fun newController(
        stopTunnelsThrows: Boolean = false,
        hostKeyTrustGate: HostKeyTrustGate? = null,
    ): VpnController {
        val usage =
            mock<AppUsageStore>().also {
                whenever(it.flush()).thenAnswer {
                    order += "flush"
                    Unit
                }
                whenever(it.refreshLimits()).thenAnswer { Unit }
            }
        val settingsDataStore =
            mock<VpnSettingsStore>().also {
                // connect() 的档位装配会读这两个 Flow; autoOptimize 关掉, 避免测试里跑 Room 逻辑
                whenever(it.resourceTierOrNull).thenReturn(flowOf("DAY"))
                whenever(it.categoryPercents).thenReturn(flowOf(""))
                whenever(it.autoOptimize).thenReturn(flowOf(false))
            }
        val resource =
            ResourceContext(
                limits = ResourceLimits(),
                arbiter = mock<ResourceArbiter>(),
                usage = usage,
                classifier = mock<AppCategoryClassifier>(),
            )
        tunnelManager =
            mock<TunnelManager>().also {
                whenever(it.getActiveOrFallback()).thenReturn(null)
                whenever(it.exitsSnapshot()).thenReturn(emptyList())
                whenever(it.stopAll()).thenAnswer {
                    order += "stopTunnels"
                    if (stopTunnelsThrows) error("sshd unreachable")
                    Unit
                }
                // connect() 失败路径: 隧道启动直接失败, 不触碰真实 SSH/网络
                whenever(it.startExit(any(), any(), any(), any(), any()))
                    .thenReturn(Result.failure(IllegalStateException("ssh handshake failed")))
            }
        val packetProcessor =
            mock<PacketProcessor>().also {
                whenever(it.tcpDiagnostics()).thenReturn("")
                whenever(it.udpDiagnostics()).thenReturn("")
                whenever(it.ipv6Diagnostics()).thenReturn("")
                whenever(it.domainStatsDiagnostics()).thenReturn("")
                whenever(it.appUidDiagnostics()).thenReturn("")
                whenever(it.resetTcpState()).thenAnswer { order += "resetTcp" }
            }
        val budgetHolder =
            mock<ConnectionBudgetHolder>().also {
                whenever(it.clearSession()).thenAnswer { order += "clearBudget" }
            }
        val routingTableStore =
            mock<RoutingTableStore>().also {
                whenever(it.current()).thenReturn(RoutingSnapshot.DISABLED)
                whenever(it.reset()).thenAnswer {
                    order += "resetRouting"
                    Unit
                }
            }
        dnsInterceptor = DnsInterceptor()

        return controllerFixture.newController(
            tunnelManager = tunnelManager,
            packetProcessor = packetProcessor,
            dnsInterceptor = dnsInterceptor,
            settingsDataStore = settingsDataStore,
            connectionBudgetHolder = budgetHolder,
            routingTableStore = routingTableStore,
            resource = resource,
            hostKeyTrustGate = hostKeyTrustGate,
        )
    }

    @Test
    fun `disconnect runs the shared teardown in order and lands Disconnected`() =
        runBlocking {
            val controller = newController()
            controller.markRunningForTest()
            val generationBefore = dnsInterceptor.seedPendingQueryForTest(queryId = 7, qname = "example.com")

            controller.disconnect()

            assertEquals(VpnState.VpnStatus.Disconnected, controller.vpnState.value.status)
            assertFalse(controller.isVpnRunning())
            // resetDnsSession 是共享 teardown 的第一步; 不接线的回归在这里变红
            assertEquals("在途 DNS 查询必须被会话边界清掉", 0, dnsInterceptor.getStats().pendingQueries)
            assertEquals(
                "DNS 会话代际必须推进 (resetSessionState 确实被调用)",
                generationBefore + 1,
                dnsInterceptor.sessionGenerationForTest(),
            )
            assertEquals(
                listOf("resetTcp", "flush", "stopTunnels", "clearBudget", "resetRouting", "flush"),
                order,
            )
        }

    @Test
    fun `disconnect survives a failing tunnel stop and still finishes teardown`() =
        runBlocking {
            val controller = newController(stopTunnelsThrows = true)
            controller.markRunningForTest()

            // 单步失败不得让断开链卡在中途 (否则 stopAll/关流/置 Disconnected 全跳过)
            controller.disconnect()

            assertEquals(VpnState.VpnStatus.Disconnected, controller.vpnState.value.status)
            assertEquals(
                listOf("resetTcp", "flush", "stopTunnels", "clearBudget", "resetRouting", "flush"),
                order,
            )
        }

    @Test
    fun `forceReset runs the shared teardown even when already stopped`() =
        runBlocking {
            val controller = newController()
            assertFalse("前置: 未连接", controller.isVpnRunning())
            // 制造一个非终态 (真实兜底路径是卡在 Connecting/Disconnecting);
            // 否则 VpnState 默认就是 Disconnected, 终态断言没有判定力。
            controller.reportConnectStage(ConnectStage.TUN)
            assertEquals(
                "前置: 必须处于非终态",
                VpnState.VpnStatus.Connecting,
                controller.vpnState.value.status,
            )

            controller.forceReset()

            assertEquals(VpnState.VpnStatus.Disconnected, controller.vpnState.value.status)
            // forceReset 曾自己维护一份清理段并漏掉用量落盘; 与 disconnect 共用后必须一致
            assertEquals(
                listOf("resetTcp", "flush", "stopTunnels", "clearBudget", "resetRouting", "flush"),
                order,
            )
        }

    // ---- 主机密钥首次信任的 UI 桥 (VpnController 门面) ----

    @Test
    fun `pending host key trust is exposed and cancelled through the controller`() =
        runBlocking {
            lateinit var gate: HostKeyTrustGate
            val coordinator =
                HostKeyTrustCoordinator(HostKeyTrustUi { presentation -> gate.confirm(presentation) })
            gate = HostKeyTrustGate { coordinator }
            // 闸门默认不可见 (fail closed): 本用例验证的是门面暴露与取消, 先按 MainActivity onStart 打开。
            gate.setUiAvailable(true)
            val controller = newController(hostKeyTrustGate = gate)
            val presentation = HostKeyPresentation("h.example", 2222, "ssh-ed25519", "SHA256:aaaa")

            val request = async(Dispatchers.Default) { coordinator.request(presentation) }
            val pending = withTimeout(5_000L) { gate.pending.filterNotNull().first() }
            assertEquals("门面必须直接暴露闸门的 pending", pending, controller.pendingHostKeyTrust.value)

            // 断开路径在等 connectMutex 之前调它: 等待中的确认必须立刻以取消收尾
            controller.cancelPendingHostKeyTrust()

            assertEquals(HostKeyTrustOutcome.Cancelled(presentation), request.await())
            assertNull(controller.pendingHostKeyTrust.value)
        }

    // ---- connect() 的失败路径 (同一套假协作者, 隧道启动直接失败) ----

    private val server =
        ServerConfig(
            name = "test",
            host = "example.com",
            username = "tester",
            keyAlias = "test-key",
        )

    @Test
    fun `connect failure from tunnel start cleans up and lands Disconnected`() =
        runBlocking {
            val controller = newController()

            val result = controller.connect(server)

            assertTrue("隧道启动失败必须返回 failure", result.isFailure)
            assertEquals("ssh handshake failed", result.exceptionOrNull()?.message)
            assertEquals(VpnState.VpnStatus.Disconnected, controller.vpnState.value.status)
            assertFalse("失败后必须回到未运行态", controller.isVpnRunning())
            verify(tunnelManager).startExit(any(), any(), any(), any(), any())
            assertEquals(
                "失败路径必须走完整 teardown",
                listOf("resetTcp", "flush", "stopTunnels", "clearBudget", "resetRouting", "flush"),
                order,
            )
        }

    @Test
    fun `connect while already running refuses to start a second tunnel`() =
        runBlocking {
            val controller = newController()
            controller.markRunningForTest()

            val result = controller.connect(server)

            assertTrue(result.isFailure)
            val message = result.exceptionOrNull()?.message.orEmpty()
            assertTrue("必须明确告知已在运行: $message", message.contains("already running"))
            verify(tunnelManager, never()).startExit(any(), any(), any(), any(), any())
            Unit
        }

    // ---- 出口对账 scope (刻意进程级, 不随会话取消; 见 VpnController.reconcilerScope) ----

    @Test
    fun `reconciler scope job count stays bounded across connect and disconnect cycles`() =
        runBlocking {
            val controller = newController()
            // init 起的那条出口对账 collector 是唯一常驻子任务 (允许它存在)
            assertEquals("对账 collector 必须恰好一条", 1, controller.reconcilerJobCount())

            repeat(5) { cycle ->
                controller.markRunningForTest()
                controller.disconnect()
                assertEquals(
                    "第 ${cycle + 1} 轮 disconnect 后对账 scope 不得增长",
                    1,
                    controller.reconcilerJobCount(),
                )
            }

            // connect 的失败路径同样只碰会话 scope, 不得往对账 scope 里塞任务
            repeat(3) { cycle ->
                controller.connect(server)
                assertEquals(
                    "第 ${cycle + 1} 次失败连接后对账 scope 不得增长",
                    1,
                    controller.reconcilerJobCount(),
                )
            }
        }
}
