package cn.srv0.sshinjector.domain.usecase

import android.content.Context
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.obs.LogLine
import cn.srv0.sshinjector.domain.vpn.AdBlocker
import cn.srv0.sshinjector.domain.vpn.AppCategoryClassifier
import cn.srv0.sshinjector.domain.vpn.AppIdentity
import cn.srv0.sshinjector.domain.vpn.AppUsageStore
import cn.srv0.sshinjector.domain.vpn.CidrRoute
import cn.srv0.sshinjector.domain.vpn.ConnectionBudgetHolder
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.net.InetAddress

/**
 * N1-08: 路由规划的纯逻辑 (`VpnRoutePlanner.kt` 的 `baseExcludedRoutes` /
 * `addSystemDnsBypassRoutes` / `updateDnsTransportMode` / `getSystemDnsServers`)。
 *
 * 这些是 `connect()` 与 `updateDnsMode()` 共用的那份逻辑, 回归代价很高:
 * - 排除路由解析失败时静默丢条目 → 该直连的目标被塞进隧道;
 * - SYSTEM 模式忘了把系统 DNS 加进绕过列表 → 受保护 socket 的查询被本 VPN 接走, 静默超时
 *   (2026-10-19 真机: 「解析真实 IP」永远为空, 且日志里没有线索);
 * - 模式切换 (REMOTE ↔ SYSTEM ↔ WHITELIST) 后不重建排除路由 →
 *   切回 SYSTEM 直到重连才能解析。
 *
 * 装置: 照 `VpnControllerLifecycleTest.newController` 的最小 mock 构造。`Context` 是 mock,
 * `getSystemService` 返回 null → `getSystemDnsServers` 走异常兜底 (这正是"平台不可用"分支,
 * 也是 `updateDnsMode` 在单测里必然走"系统 DNS 为空 → 三条回退"的原因)。
 * 应用内日志经 [AppLogHub] 的真实出口观察 (replay 缓存), 全是同步调用, 无线程、无 sleep。
 */
class VpnRoutePlannerTest {
    private lateinit var settingsDataStore: VpnSettingsStore

    @Before
    fun setUp() {
        AppMetrics.resetSession()
        // 节流表与 replay 缓存是进程级的:
        // 不隔离的话前一个用例写下的窗口会吞掉本用例的日志断言
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
    }

    @After
    fun tearDown() {
        AppMetrics.resetSession()
        AppLogHub.resetForTest()
    }

    // ------------------------------------------------------------ baseExcludedRoutes

    @Test
    fun `base excluded routes parse only valid CIDR entries`() {
        val controller = newController()
        assertEquals(
            "未配置服务器时没有排除路由",
            emptyList<CidrRoute>(),
            controller.baseExcludedRoutes(),
        )

        controller.currentServer =
            server("10.0.0.0/8", "10.0.0.0/abc", "192.168.1.0/33", "2400:cb00::/32")

        val routes = controller.baseExcludedRoutes()
        assertEquals("非法前缀/越界/非数字必须跳过", 2, routes.size)
        assertEquals(listOf(8, 32), routes.map { it.prefixLength })
        assertTrue(
            "IPv4 网段要真的命中其成员",
            CidrRoute.matches(InetAddress.getByName("10.1.2.3"), routes[0]),
        )
        assertFalse(
            "10.0.0.0/8 之外的地址不得命中",
            CidrRoute.matches(InetAddress.getByName("11.0.0.1"), routes[0]),
        )
        assertTrue(
            "IPv6 网段保持自己的地址族",
            CidrRoute.matches(InetAddress.getByName("2400:cb00::1"), routes[1]),
        )
    }

    // ------------------------------------------------------------ addSystemDnsBypassRoutes

    @Test
    fun `adding DNS bypass routes is a no-op outside SYSTEM mode`() {
        val controller = newController()
        controller.transportMode = DnsInterceptor.DnsTransport.REMOTE
        controller.excludedRoutes = emptyList()

        controller.addSystemDnsBypassRoutes(listOf("8.8.8.8"))

        assertTrue(
            "非 SYSTEM 模式下 DNS 走拦截器, 不得改排除路由",
            controller.excludedRoutes.isEmpty(),
        )
        assertFalse(
            "非 SYSTEM 模式不得打 SYSTEM 模式的日志: ${cachedLogs()}",
            cachedLogs().any { it.message.contains("SYSTEM 模式") },
        )
    }

    @Test
    fun `SYSTEM mode adds one host route per DNS server, v4 as 32 and v6 as 128`() {
        val controller = newController()
        controller.transportMode = DnsInterceptor.DnsTransport.SYSTEM
        controller.excludedRoutes = listOfNotNull(CidrRoute.parse("10.0.0.0/8"))

        controller.addSystemDnsBypassRoutes(listOf("8.8.8.8", "2001:db8::53"))

        assertEquals("基础路由保留, 每个 DNS 服务器追加一条", 3, controller.excludedRoutes.size)
        val v4 = controller.excludedRoutes[1]
        val v6 = controller.excludedRoutes[2]
        assertEquals("IPv4 DNS 是 /32", 32, v4.prefixLength)
        assertEquals("IPv6 DNS 是 /128", 128, v6.prefixLength)
        assertTrue(CidrRoute.matches(InetAddress.getByName("8.8.8.8"), v4))
        assertFalse("单主机路由不得命中邻居地址", CidrRoute.matches(InetAddress.getByName("8.8.4.4"), v4))
        assertTrue(
            "追加 DNS 绕过路径必须打 INFO 让现场可判读: ${cachedLogs()}",
            cachedLogs().any {
                it.level == LogLevel.INFO && it.message.contains("SYSTEM 模式: 绕过 VPN 的 DNS 服务器")
            },
        )
    }

    @Test
    fun `SYSTEM mode without DNS servers falls back to three public resolvers`() {
        val controller = newController()
        controller.transportMode = DnsInterceptor.DnsTransport.SYSTEM

        controller.addSystemDnsBypassRoutes(emptyList())

        assertEquals(3, controller.excludedRoutes.size)
        assertEquals(
            setOf("8.8.8.8", "1.1.1.1", "114.114.114.114"),
            controller.excludedRoutes.mapNotNull { it.network.hostAddress }.toSet(),
        )
        assertTrue("回退条目都是单主机路由", controller.excludedRoutes.all { it.prefixLength == 32 })
        assertTrue(
            "拿不到系统 DNS 必须显式告警: ${cachedLogs()}",
            cachedLogs().any {
                it.level == LogLevel.WARNING && it.message.contains("未获取到系统 DNS")
            },
        )
    }

    // ------------------------------------------------------------ updateDnsTransportMode

    @Test
    fun `updateDnsMode switches transport and rebuilds excluded routes from the server config`() =
        runBlocking {
            val controller = newController()
            controller.markRunningForTest()
            controller.currentServer = server("10.0.0.0/8")

            whenever(settingsDataStore.dnsMode).thenReturn(flowOf(DNS_MODE_SYSTEM))
            controller.updateDnsMode()

            assertEquals(DnsInterceptor.DnsTransport.SYSTEM, controller.transportMode)
            assertEquals(
                "setTransportMode 必须同步到拦截器本身 (不只是控制器字段)",
                DnsInterceptor.DnsTransport.SYSTEM,
                controller.dnsInterceptor.transportMode,
            )
            assertEquals(
                "基础排除路由 + 空系统 DNS 的三条回退 (mock Context 取不到平台 DNS)",
                4,
                controller.excludedRoutes.size,
            )

            whenever(settingsDataStore.dnsMode).thenReturn(flowOf(DNS_MODE_REMOTE))
            controller.updateDnsMode()

            assertEquals(DnsInterceptor.DnsTransport.REMOTE, controller.transportMode)
            assertEquals(
                "切回 REMOTE 必须只留基础排除路由 (不再有 DNS 绕过)",
                listOf(8),
                controller.excludedRoutes.map { it.prefixLength },
            )
        }

    @Test
    fun `updateDnsMode degrades an empty whitelist to SYSTEM and keeps a populated one on WHITELIST`() =
        runBlocking {
            val controller = newController()
            controller.markRunningForTest()
            whenever(settingsDataStore.dnsMode).thenReturn(flowOf(DNS_MODE_WHITELIST))

            controller.whitelistPackages = emptyList()
            controller.updateDnsMode()
            assertEquals(
                "空名单时假 IP 无路由, 必须退化为 SYSTEM 直连解析",
                DnsInterceptor.DnsTransport.SYSTEM,
                controller.transportMode,
            )

            controller.whitelistPackages = listOf("com.example.browser")
            controller.updateDnsMode()
            assertEquals(
                "名单非空才允许 WHITELIST (假 IP 有路由可用)",
                DnsInterceptor.DnsTransport.WHITELIST,
                controller.transportMode,
            )
        }

    @Test
    fun `updateDnsMode is a no-op while the VPN is not running`() =
        runBlocking {
            val controller = newController()
            assertFalse("前置: 未运行", controller.isVpnRunning())
            whenever(settingsDataStore.dnsMode).thenReturn(flowOf(DNS_MODE_SYSTEM))

            controller.updateDnsMode()

            assertEquals(
                "未运行时不得改传输模式 (写路径只在已建立的会话上生效)",
                DnsInterceptor.DnsTransport.REMOTE,
                controller.transportMode,
            )
            assertTrue("未运行时也不得重建排除路由", controller.excludedRoutes.isEmpty())
        }

    // ------------------------------------------------------------ getSystemDnsServers

    @Test
    fun `system DNS discovery failure is logged and yields an empty list`() {
        val controller = newController() // mock Context: getSystemService 返回 null → 类型转换失败被兜底

        val servers = controller.getSystemDnsServers()

        assertTrue("平台查询失败必须返回空列表而不是崩溃", servers.isEmpty())
        assertTrue(
            "失败必须进应用内日志 (无 adb 时唯一的诊断面): ${cachedLogs()}",
            cachedLogs().any {
                it.level == LogLevel.WARNING && it.message.contains("获取系统 DNS 失败")
            },
        )
    }

    // ------------------------------------------------------------ 装置

    private fun cachedLogs(): List<LogLine> = AppLogHub.logFlow.replayCache

    private fun server(vararg excludedRoutes: String): ServerConfig =
        ServerConfig(
            name = "test",
            host = "example.com",
            username = "tester",
            keyAlias = "test-key",
            excludedRoutes = excludedRoutes.toList(),
        )

    /**
     * 最小 [VpnController] 构造 (照 `VpnControllerLifecycleTest.newController`):
     * 只把边界换成 mock, 数据面/隧道都不会被真正触碰。
     */
    private fun newController(): VpnController {
        settingsDataStore =
            mock<VpnSettingsStore>().also {
                whenever(it.dnsMode).thenReturn(flowOf(DNS_MODE_REMOTE))
            }
        val resource =
            ResourceContext(
                limits = ResourceLimits(),
                arbiter = mock<ResourceArbiter>(),
                usage = mock<AppUsageStore>(),
                classifier = mock<AppCategoryClassifier>(),
            )
        val tunnelManager =
            mock<TunnelManager>().also {
                whenever(it.getActiveOrFallback()).thenReturn(null)
                whenever(it.exitsSnapshot()).thenReturn(emptyList())
            }
        val proxyExitRepository =
            mock<ProxyExitRepository>().also {
                // init 里的出口对账 collector 会订阅它 (独立 scope, 不随会话取消)
                whenever(it.allExitsFlow).thenReturn(MutableStateFlow<List<ProxyExit>>(emptyList()))
            }
        val routingTableStore =
            mock<RoutingTableStore>().also {
                whenever(it.current()).thenReturn(RoutingSnapshot.DISABLED)
            }
        return VpnController(
            tunnelManager = tunnelManager,
            packetProcessor = mock<PacketProcessor>(),
            dnsInterceptor = DnsInterceptor(),
            adBlocker = mock<AdBlocker>(),
            settingsDataStore = settingsDataStore,
            domainListManager = mock<DomainListManager>(),
            adBlockManager = mock<AdBlockManager>(),
            connectionBudgetHolder = mock<ConnectionBudgetHolder>(),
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
}
