package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSelector
import cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 上游 DNS 选择 (受保护 socket 绕过 VPN 直查) 的纯策略回归。
 *
 * 直接打 [PhysicalNetworkSelector] 的两级 API (网络快照列表 → 排序后的网络 → 有序 DNS),
 * 语义与 `PhysicalNetworkSelectorTest` 一致。
 *
 * 真机黑洞 (2026-10-19): 白名单模式 (dnsMode=2) 下 `activeNetwork` 就是本 VPN, 它的 DNS 恒为
 * `10.0.0.2` (本机 TUN 地址)。受保护 socket 把查询发到物理链路上的该地址 → 无人应答 →
 * 「解析真实 IP」永远空、MX/TXT 直查同样哑掉。这里钉住"VPN 网络必须被排除"。
 */
class SystemDnsOrderingTest {
    private fun net(
        id: Long,
        vpn: Boolean = false,
        validated: Boolean = true,
        hosts: List<String>,
    ) = PhysicalNetworkSnapshot(
        id = id,
        isVpn = vpn,
        isValidated = validated,
        dnsServers = hosts,
    )

    /** 生产调用链: 先排网络, 再展开 DNS ([PhysicalNetworkSelector.orderUpstreamDnsServers])。 */
    private fun orderedDns(
        activeNetwork: PhysicalNetworkSnapshot?,
        allNetworks: List<PhysicalNetworkSnapshot>,
    ): List<String> =
        PhysicalNetworkSelector.orderUpstreamDnsServers(
            PhysicalNetworkSelector.orderUpstreamNetworks(
                activeNetwork = activeNetwork,
                allNetworks = allNetworks,
            ),
        )

    @Test
    fun `VPN networks are never used as upstream DNS`() {
        val vpn = net(1, vpn = true, hosts = listOf("10.0.0.2"))
        val wifi = net(2, hosts = listOf("192.168.1.1"))

        assertEquals(
            "VPN 作为 activeNetwork 时, 它的 10.0.0.2 绝不能当上游",
            listOf("192.168.1.1"),
            orderedDns(activeNetwork = vpn, allNetworks = listOf(vpn, wifi)),
        )
        // 即便 VPN 不是 active, 也不能从 allNetworks 里漏进来
        assertEquals(
            listOf("192.168.1.1"),
            orderedDns(activeNetwork = wifi, allNetworks = listOf(vpn, wifi)),
        )
    }

    @Test
    fun `active physical network is queried first`() {
        val cell = net(10, validated = true, hosts = listOf("10.1.1.1"))
        val wifi = net(20, validated = true, hosts = listOf("192.168.1.1"))

        assertEquals(
            listOf("192.168.1.1", "10.1.1.1"),
            orderedDns(activeNetwork = wifi, allNetworks = listOf(cell, wifi)),
        )
    }

    @Test
    fun `validated networks come before unvalidated ones`() {
        val bad = net(1, validated = false, hosts = listOf("172.16.0.1"))
        val good = net(2, validated = true, hosts = listOf("192.168.1.1"))

        assertEquals(
            listOf("192.168.1.1", "172.16.0.1"),
            orderedDns(activeNetwork = null, allNetworks = listOf(bad, good)),
        )
    }

    @Test
    fun `loopback and link-local DNS are filtered and duplicates removed`() {
        val n =
            net(
                1,
                hosts = listOf("127.0.0.1", "::1", "fe80::1", "192.168.1.1", "192.168.1.1"),
            )

        assertEquals(
            listOf("192.168.1.1"),
            orderedDns(activeNetwork = n, allNetworks = listOf(n)),
        )
    }

    @Test
    fun `IPv4 is ordered before IPv6 across networks`() {
        val ipv6 = net(1, hosts = listOf("2001:db8::1"))
        val ipv4 = net(2, hosts = listOf("192.168.1.1"))

        assertEquals(
            listOf("192.168.1.1", "2001:db8::1"),
            orderedDns(activeNetwork = ipv6, allNetworks = listOf(ipv6, ipv4)),
        )
    }
}
