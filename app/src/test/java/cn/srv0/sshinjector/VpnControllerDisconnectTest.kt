package cn.srv0.sshinjector

import android.content.Context
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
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
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * `VpnController.disconnect()` / `forceReset()` 的**编排**回归 (审计 P1-1 的最小切片)。
 *
 * 纯顺序由 `SessionTeardownTest` 覆盖; 这里验证的是"真实 `VpnController` 确实把每一步接到了
 * 真实协作者上, 且中途失败不会跳过后续步骤"。不引入 Robolectric: 断开链只碰
 * `android.util.Log` (单测返回默认值) 和 `Context` (mock), 其余协作者都可以用 Mockito 假件。
 *
 * `markRunningForTest()` 是唯一新增的测试钩子: 生产运行态只由 `connect()` 置位, 而完整建连
 * 需要 TUN/Android 依赖; 只测断开链时直接置位更聚焦。
 */
class VpnControllerDisconnectTest {
    private val order = mutableListOf<String>()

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
            }
        val resource =
            ResourceContext(
                limits = ResourceLimits(),
                arbiter = mock<ResourceArbiter>(),
                usage = usage,
                classifier = mock<AppCategoryClassifier>(),
            )
        val tunnelManager =
            mock<TunnelManager>().also {
                whenever(it.getActiveOrFallback()).thenReturn(null)
                whenever(it.exitsSnapshot()).thenReturn(emptyList())
                whenever(it.stopAll()).thenAnswer {
                    order += "stopTunnels"
                    if (stopTunnelsThrows) error("sshd unreachable")
                    Unit
                }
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

        return VpnController(
            tunnelManager = tunnelManager,
            packetProcessor = packetProcessor,
            dnsInterceptor = DnsInterceptor(),
            adBlocker = mock<AdBlocker>(),
            settingsDataStore = mock<SettingsDataStore>(),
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

            controller.disconnect()

            assertEquals(VpnState.VpnStatus.Disconnected, controller.vpnState.value.status)
            assertFalse(controller.isVpnRunning())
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
            assertTrue("失败步骤之后的清理必须真的执行", order.contains("resetRouting"))
        }

    @Test
    fun `forceReset runs the shared teardown even when already stopped`() =
        runBlocking {
            val controller = newController()
            assertFalse("前置: 未连接", controller.isVpnRunning())

            controller.forceReset()

            assertEquals(VpnState.VpnStatus.Disconnected, controller.vpnState.value.status)
            // forceReset 曾自己维护一份清理段并漏掉用量落盘; 与 disconnect 共用后必须一致
            assertEquals(
                listOf("resetTcp", "flush", "stopTunnels", "clearBudget", "resetRouting", "flush"),
                order,
            )
        }
}
