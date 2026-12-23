package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 物理网络选择 (纯策略) 回归。
 *
 * 真机黑洞 (2026-10-19): 白名单模式 (dnsMode=2) 下 `activeNetwork` 就是本 VPN, 它的 DNS 恒为
 * `10.0.0.2` (本机 TUN 地址)。受保护 socket 把查询发到物理链路上的该地址 → 无人应答 →
 * 「解析真实 IP」永远空、MX/TXT 直查同样哑掉。这里钉住"VPN 网络必须被排除"。
 */
class PhysicalNetworkSelectorTest {
    /** 网络快照的可变字段; 默认 = 具备 INTERNET 且已校验的普通网络。 */
    private data class NetSpec(
        val vpn: Boolean = false,
        val wifi: Boolean = false,
        val cellular: Boolean = false,
        val internet: Boolean = true,
        val validated: Boolean = true,
        val dns: List<String> = emptyList(),
    )

    private fun net(
        id: Long,
        spec: NetSpec = NetSpec(),
    ) = PhysicalNetworkSnapshot(
        id = id,
        isVpn = spec.vpn,
        isWifi = spec.wifi,
        isCellular = spec.cellular,
        hasInternet = spec.internet,
        isValidated = spec.validated,
        dnsServers = spec.dns,
    )

    @Test
    fun `VPN network is excluded even when active and validated`() {
        val vpn = net(1, NetSpec(vpn = true, dns = listOf("10.0.0.2")))
        val wifi = net(2, NetSpec(wifi = true, validated = false, dns = listOf("192.168.1.1")))

        assertEquals(
            "VPN 作为 activeNetwork 时, 它的 10.0.0.2 绝不能当上游",
            listOf("192.168.1.1"),
            PhysicalNetworkSelector.orderUpstreamDnsServers(
                PhysicalNetworkSelector.orderUpstreamNetworks(activeNetwork = vpn, allNetworks = listOf(vpn, wifi)),
            ),
        )
        assertEquals(
            "VPN 不是 active 时也不能从 allNetworks 里漏进来",
            listOf(wifi.id),
            PhysicalNetworkSelector
                .orderUpstreamNetworks(activeNetwork = wifi, allNetworks = listOf(vpn, wifi))
                .map { it.id },
        )
        assertEquals(
            "承载 VPN 的物理网络 id 不得选中 VPN 自己",
            wifi.id,
            PhysicalNetworkSelector.selectPhysicalNetworkId(activeNetwork = vpn, allNetworks = listOf(vpn, wifi)),
        )
    }

    @Test
    fun `active physical network is queried first`() {
        val cell = net(10, NetSpec(cellular = true, dns = listOf("10.1.1.1")))
        val wifi = net(20, NetSpec(wifi = true, dns = listOf("192.168.1.1")))

        assertEquals(
            listOf(20L, 10L),
            PhysicalNetworkSelector
                .orderUpstreamNetworks(activeNetwork = wifi, allNetworks = listOf(cell, wifi))
                .map { it.id },
        )
        assertEquals(
            "active 重复出现在 allNetworks 里也不能重复展开",
            listOf("192.168.1.1", "10.1.1.1"),
            PhysicalNetworkSelector.orderUpstreamDnsServers(
                PhysicalNetworkSelector.orderUpstreamNetworks(activeNetwork = wifi, allNetworks = listOf(cell, wifi)),
            ),
        )
    }

    @Test
    fun `validated networks come before unvalidated ones`() {
        val bad = net(1, NetSpec(cellular = true, validated = false, dns = listOf("172.16.0.1")))
        val good = net(2, NetSpec(wifi = true, validated = true, dns = listOf("192.168.1.1")))

        assertEquals(
            listOf(good.id, bad.id),
            PhysicalNetworkSelector
                .orderUpstreamNetworks(activeNetwork = null, allNetworks = listOf(bad, good))
                .map { it.id },
        )
        assertEquals(
            "物理网络 id: VALIDATED 优先",
            good.id,
            PhysicalNetworkSelector.selectPhysicalNetworkId(activeNetwork = null, allNetworks = listOf(bad, good)),
        )
    }

    @Test
    fun `wifi and cellular are equal except for validated, system order is kept`() {
        val wifi = net(1, NetSpec(wifi = true, validated = false))
        val cell = net(2, NetSpec(cellular = true, validated = false))
        val validatedCell = net(3, NetSpec(cellular = true, validated = true))

        assertEquals(
            "VALIDATED 优先; 同一档位保持系统给出的顺序 (不额外偏好 Wi-Fi)",
            listOf(validatedCell.id, wifi.id, cell.id),
            PhysicalNetworkSelector
                .orderUpstreamNetworks(
                    activeNetwork = null,
                    allNetworks = listOf(wifi, cell, validatedCell),
                ).map { it.id },
        )
        assertEquals(
            validatedCell.id,
            PhysicalNetworkSelector.selectPhysicalNetworkId(
                activeNetwork = null,
                allNetworks = listOf(wifi, cell, validatedCell),
            ),
        )
    }

    @Test
    fun `physical network id selection only accepts internet capable wifi or cellular`() {
        val ethernet = net(1, NetSpec(internet = true))
        val noInternetWifi = net(2, NetSpec(wifi = true, internet = false))
        val wifi = net(3, NetSpec(wifi = true, internet = true))

        assertEquals(
            "非 Wi-Fi/蜂窝 (如以太网) 且不是 active 时不得选中",
            -1L,
            PhysicalNetworkSelector.selectPhysicalNetworkId(activeNetwork = null, allNetworks = listOf(ethernet)),
        )
        assertEquals(
            "无 INTERNET 的 Wi-Fi 不得选中",
            -1L,
            PhysicalNetworkSelector.selectPhysicalNetworkId(activeNetwork = null, allNetworks = listOf(noInternetWifi)),
        )
        assertEquals(
            wifi.id,
            PhysicalNetworkSelector.selectPhysicalNetworkId(activeNetwork = null, allNetworks = listOf(ethernet, wifi)),
        )
        assertEquals(
            "active 非 VPN 时直接采用, 不再检查传输类型 (与旧实现一致)",
            ethernet.id,
            PhysicalNetworkSelector.selectPhysicalNetworkId(activeNetwork = ethernet, allNetworks = listOf(wifi)),
        )
    }

    @Test
    fun `IPv4 is ordered before IPv6 across networks`() {
        val ipv6 = net(1, NetSpec(wifi = true, dns = listOf("2001:db8::1")))
        val ipv4 = net(2, NetSpec(cellular = true, dns = listOf("192.168.1.1")))

        assertEquals(
            listOf("192.168.1.1", "2001:db8::1"),
            PhysicalNetworkSelector.orderUpstreamDnsServers(
                PhysicalNetworkSelector.orderUpstreamNetworks(activeNetwork = ipv6, allNetworks = listOf(ipv6, ipv4)),
            ),
        )
    }

    @Test
    fun `loopback and link-local DNS are filtered and duplicates removed`() {
        val n =
            net(
                1,
                NetSpec(
                    wifi = true,
                    dns = listOf("127.0.0.1", "::1", "fe80::1", "192.168.1.1", "192.168.1.1"),
                ),
            )

        assertEquals(
            listOf("192.168.1.1"),
            PhysicalNetworkSelector.orderUpstreamDnsServers(
                PhysicalNetworkSelector.orderUpstreamNetworks(activeNetwork = n, allNetworks = listOf(n)),
            ),
        )
    }

    @Test
    fun `empty or vpn only network lists select nothing`() {
        val vpn = net(1, NetSpec(vpn = true, wifi = true))

        assertEquals(
            emptyList<Long>(),
            PhysicalNetworkSelector
                .orderUpstreamNetworks(activeNetwork = null, allNetworks = emptyList())
                .map { it.id },
        )
        assertEquals(
            emptyList<String>(),
            PhysicalNetworkSelector.orderUpstreamDnsServers(emptyList()),
        )
        assertEquals(
            -1L,
            PhysicalNetworkSelector.selectPhysicalNetworkId(activeNetwork = null, allNetworks = emptyList()),
        )
        assertEquals(
            -1L,
            PhysicalNetworkSelector.selectPhysicalNetworkId(activeNetwork = vpn, allNetworks = listOf(vpn)),
        )
    }

    @Test
    fun `non positive network ids are ignored by selection`() {
        assertEquals(
            -1L,
            PhysicalNetworkSelector.selectPhysicalNetworkId(
                activeNetwork = null,
                allNetworks = listOf(net(0, NetSpec(wifi = true)), net(-1, NetSpec(cellular = true))),
            ),
        )
    }
}
