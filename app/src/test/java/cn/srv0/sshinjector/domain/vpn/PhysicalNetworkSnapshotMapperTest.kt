package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 物理网络快照映射回归。
 *
 * 与 [PhysicalNetworkSelectorTest] 互补: 这里只钉"Android 边界读出的字段如何落进快照"
 * (VPN 标记、VALIDATED、Wi-Fi/蜂窝、INTERNET、DNS 原样传递、null capabilities), 不重复选择逻辑。
 * 核心是纯 [NetworkFacts.toSnapshot], 所以整个用例不需要构造 Android 对象。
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
}
