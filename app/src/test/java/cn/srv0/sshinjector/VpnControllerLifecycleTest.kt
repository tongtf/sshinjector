package cn.srv0.sshinjector

import android.content.Context
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.usecase.VpnSettingsStore
import cn.srv0.sshinjector.domain.vpn.AdBlocker
import cn.srv0.sshinjector.domain.vpn.AppCategoryClassifier
import cn.srv0.sshinjector.domain.vpn.AppIdentity
import cn.srv0.sshinjector.domain.vpn.AppUsageStore
import cn.srv0.sshinjector.domain.vpn.ConnectionBudgetHolder
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.ResourceArbiter
import cn.srv0.sshinjector.domain.vpn.ResourceContext
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.getStats
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.seedPendingQueryForTest
import cn.srv0.sshinjector.domain.vpn.sessionGenerationForTest
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private lateinit var tunnelManager: TunnelManager
    private lateinit var dnsInterceptor: DnsInterceptor

    @Before
    fun setUp() {
        order.clear()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        AppMetrics.resetSession()
    }

    private suspend fun newController(stopTunnelsThrows: Boolean = false): VpnController {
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
        val proxyExitRepository =
            mock<ProxyExitRepository>().also {
                whenever(it.allExitsFlow).thenReturn(MutableStateFlow<List<ProxyExit>>(emptyList()))
            }
        dnsInterceptor = DnsInterceptor()

        return VpnController(
            tunnelManager = tunnelManager,
            packetProcessor = packetProcessor,
            dnsInterceptor = dnsInterceptor,
            adBlocker = mock<AdBlocker>(),
            settingsDataStore = settingsDataStore,
            domainListManager = mock<DomainListManager>(),
            adBlockManager = mock<AdBlockManager>(),
            connectionBudgetHolder = budgetHolder,
            serverRepository = mock<ServerRepository>(),
            routingTableStore = routingTableStore,
            proxyExitRepository = proxyExitRepository,
            domainStats = mock<DomainStatsStore>(),
            sshIoDispatcher = mock<SshIoDispatcher>(),
            appIdentity = mock<AppIdentity>(),
            context = mock<Context>(),
            resource = resource,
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
}
