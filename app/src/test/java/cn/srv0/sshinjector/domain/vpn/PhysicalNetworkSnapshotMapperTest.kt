package cn.srv0.sshinjector.domain.vpn

import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * 物理网络快照映射回归。
 *
 * 与 [PhysicalNetworkSelectorTest] 互补: 这里只钉"Android 边界读出的字段如何落进快照"
 * (VPN 标记、VALIDATED、Wi-Fi/蜂窝、INTERNET、DNS 原样传递、null capabilities), 不重复选择逻辑。
 *
 * 前半段是纯 [NetworkFacts.toSnapshot]; 后半段直接测 [physicalNetworkSnapshot] 的 Android 边界,
 * `NetworkCapabilities` 用 Mockito inline mock maker 接管 (final 类, 不构造真实 Android 对象),
 * 没有任何真实网络、线程或 sleep。
 */
class PhysicalNetworkSnapshotMapperTest {
    @Test
    fun `default facts produce an empty non vpn snapshot`() {
        val snapshot = NetworkFacts().toSnapshot(networkHandle = 42L)

        assertEquals(42L, snapshot.id)
        assertFalse(snapshot.isVpn)
        assertFalse(snapshot.isWifi)
        assertFalse(snapshot.isCellular)
        assertFalse(snapshot.hasInternet)
        assertFalse(snapshot.isValidated)
        assertEquals(emptyList<String>(), snapshot.dnsServers)
    }

    @Test
    fun `each fact maps to its own snapshot field`() {
        // 真值表: 一次只置一个事实, 断言只有对应字段为 true (防止字段串位)。
        val cases =
            listOf(
                NetworkFacts(isVpn = true),
                NetworkFacts(isWifi = true),
                NetworkFacts(isCellular = true),
                NetworkFacts(hasInternet = true),
                NetworkFacts(isValidated = true),
            )
        val expected =
            listOf(
                PhysicalNetworkSnapshot(id = 7L, isVpn = true),
                PhysicalNetworkSnapshot(id = 7L, isWifi = true),
                PhysicalNetworkSnapshot(id = 7L, isCellular = true),
                PhysicalNetworkSnapshot(id = 7L, hasInternet = true),
                PhysicalNetworkSnapshot(id = 7L, isValidated = true),
            )

        cases.zip(expected).forEach { (facts, want) ->
            assertEquals("facts=$facts", want, facts.toSnapshot(networkHandle = 7L))
        }
    }

    @Test
    fun `all facts set together are all preserved`() {
        val snapshot =
            NetworkFacts(
                isVpn = true,
                isWifi = true,
                isCellular = true,
                hasInternet = true,
                isValidated = true,
            ).toSnapshot(networkHandle = 99L, dnsServers = listOf("192.168.1.1", "2001:db8::1"))

        assertEquals(
            PhysicalNetworkSnapshot(
                id = 99L,
                isVpn = true,
                isWifi = true,
                isCellular = true,
                hasInternet = true,
                isValidated = true,
                dnsServers = listOf("192.168.1.1", "2001:db8::1"),
            ),
            snapshot,
        )
    }

    @Test
    fun `validated is independent from internet capability`() {
        // VALIDATED 是排序用的软标记, 不是 INTERNET 的替代: 两者必须分别传递。
        val validatedOnly = NetworkFacts(isValidated = true, hasInternet = false).toSnapshot(1L)
        val internetOnly = NetworkFacts(isValidated = false, hasInternet = true).toSnapshot(1L)

        assertTrue(validatedOnly.isValidated)
        assertFalse(validatedOnly.hasInternet)
        assertFalse(internetOnly.isValidated)
        assertTrue(internetOnly.hasInternet)
    }

    @Test
    fun `vpn transport is marked so the selector can exclude it`() {
        val vpn =
            NetworkFacts(isVpn = true, isWifi = true, hasInternet = true, isValidated = true)
                .toSnapshot(networkHandle = 1L, dnsServers = listOf("10.0.0.2"))
        val physical = NetworkFacts(isWifi = true, hasInternet = true, isValidated = true).toSnapshot(2L)

        assertTrue("VPN 标记必须保留, 选择器靠它排除本 VPN 的 TUN", vpn.isVpn)
        assertFalse(physical.isVpn)
        assertEquals("VPN 的 DNS 也不得被丢弃 (由选择器决定不用它)", listOf("10.0.0.2"), vpn.dnsServers)
    }

    @Test
    fun `dns servers are passed through untouched`() {
        // 不排序 / 不去重 / 不过滤: 那是 PhysicalNetworkSelector.orderUpstreamDnsServers 的职责。
        val raw = listOf("2001:db8::1", "8.8.8.8", "8.8.8.8", "fe80::1")

        assertEquals(raw, NetworkFacts(isWifi = true).toSnapshot(3L, raw).dnsServers)
    }

    @Test
    fun `dns list is defensively copied so mutating the source cannot change a published snapshot`() {
        val source = mutableListOf("192.168.1.1", "2001:db8::1")
        val snapshot = NetworkFacts(isWifi = true).toSnapshot(networkHandle = 11L, dnsServers = source)

        assertEquals(listOf("192.168.1.1", "2001:db8::1"), snapshot.dnsServers)
        assertNotSame("非空时快照必须持有自己的列表实例", source, snapshot.dnsServers)

        source[0] = "10.0.0.1"
        source += "8.8.8.8"

        assertEquals("快照发布后源列表的修改不得回写", listOf("192.168.1.1", "2001:db8::1"), snapshot.dnsServers)
    }

    @Test
    fun `null capabilities fall back to an id only snapshot`() {
        val snapshot = physicalNetworkSnapshot(networkHandle = 12345L, caps = null)

        assertEquals(PhysicalNetworkSnapshot(id = 12345L), snapshot)
    }

    @Test
    fun `null capabilities keep the dns list of the network`() {
        // VpnRoutePlanner 在 caps 缺失时仍拿到 LinkProperties 的 DNS: 不能因 caps 为 null 就丢。
        val snapshot =
            physicalNetworkSnapshot(
                networkHandle = 5L,
                caps = null,
                dnsServers = listOf("192.168.1.1"),
            )

        assertEquals(PhysicalNetworkSnapshot(id = 5L, dnsServers = listOf("192.168.1.1")), snapshot)
    }

    // ------------------------------------------- Android 边界: mock 的 NetworkCapabilities

    @Test
    fun `null capabilities map to the default snapshot and keep every dns entry`() {
        val dns = listOf("2001:db8::1", "8.8.8.8", "8.8.8.8")

        // 整个 data class 相等: 五个布尔全为默认 false, DNS 不排序不去重。
        assertEquals(
            PhysicalNetworkSnapshot(id = 777L, dnsServers = dns),
            physicalNetworkSnapshot(networkHandle = 777L, caps = null, dnsServers = dns),
        )
        assertEquals(
            "dnsServers 的默认参数是空列表",
            emptyList<String>(),
            physicalNetworkSnapshot(networkHandle = 777L, caps = null).dnsServers,
        )
    }

    @Test
    fun `vpn transport maps to isVpn`() {
        assertTrue(physicalNetworkSnapshot(1L, caps(vpn = true)).isVpn)
        assertFalse("物理传输不得被标成 VPN", physicalNetworkSnapshot(2L, caps(wifi = true)).isVpn)
    }

    @Test
    fun `wifi and cellular transports map independently and together`() {
        assertEquals(
            PhysicalNetworkSnapshot(id = 1L, isWifi = true),
            physicalNetworkSnapshot(1L, caps(wifi = true)),
        )
        assertEquals(
            PhysicalNetworkSnapshot(id = 2L, isCellular = true),
            physicalNetworkSnapshot(2L, caps(cellular = true)),
        )
        assertEquals(
            "双传输 (如 Wi-Fi 热点) 两个标记都要保留",
            PhysicalNetworkSnapshot(id = 3L, isWifi = true, isCellular = true),
            physicalNetworkSnapshot(3L, caps(wifi = true, cellular = true)),
        )
    }

    @Test
    fun `internet capability maps to hasInternet`() {
        assertTrue(physicalNetworkSnapshot(1L, caps(internet = true)).hasInternet)
        assertFalse(physicalNetworkSnapshot(2L, caps(internet = false)).hasInternet)
    }

    @Test
    fun `validated maps independently from internet`() {
        val validatedOnly = physicalNetworkSnapshot(1L, caps(validated = true, internet = false))
        val internetOnly = physicalNetworkSnapshot(2L, caps(validated = false, internet = true))

        assertTrue(validatedOnly.isValidated)
        assertFalse(validatedOnly.hasInternet)
        assertFalse(internetOnly.isValidated)
        assertTrue(internetOnly.hasInternet)
    }

    @Test
    fun `all capabilities true map every field`() {
        assertEquals(
            PhysicalNetworkSnapshot(
                id = 99L,
                isVpn = true,
                isWifi = true,
                isCellular = true,
                hasInternet = true,
                isValidated = true,
                dnsServers = listOf("10.0.0.2"),
            ),
            physicalNetworkSnapshot(
                networkHandle = 99L,
                caps = caps(vpn = true, wifi = true, cellular = true, internet = true, validated = true),
                dnsServers = listOf("10.0.0.2"),
            ),
        )
    }

    @Test
    fun `dns entries pass through without sorting or deduplication`() {
        val wifi = caps(wifi = true)
        val unsorted = listOf("2001:db8::1", "8.8.8.8", "1.1.1.1")
        val duplicates = listOf("8.8.8.8", "8.8.8.8")

        assertEquals(emptyList<String>(), physicalNetworkSnapshot(1L, wifi, emptyList()).dnsServers)
        assertEquals(listOf("8.8.8.8"), physicalNetworkSnapshot(2L, wifi, listOf("8.8.8.8")).dnsServers)
        assertEquals(unsorted, physicalNetworkSnapshot(3L, wifi, unsorted).dnsServers)
        assertEquals(duplicates, physicalNetworkSnapshot(4L, wifi, duplicates).dnsServers)
    }

    /**
     * 每个能力都显式 stub (默认 false): 漏 stub 的调用会得到 Mockito 的默认 false,
     * 与"实现读错方法"无法区分, 所以不给未定义行为留空间。
     */
    private fun caps(
        vpn: Boolean = false,
        wifi: Boolean = false,
        cellular: Boolean = false,
        internet: Boolean = false,
        validated: Boolean = false,
    ): NetworkCapabilities {
        val capabilities: NetworkCapabilities = mock()
        whenever(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)).thenReturn(vpn)
        whenever(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(wifi)
        whenever(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)).thenReturn(cellular)
        whenever(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(internet)
        whenever(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)).thenReturn(validated)
        return capabilities
    }
}
