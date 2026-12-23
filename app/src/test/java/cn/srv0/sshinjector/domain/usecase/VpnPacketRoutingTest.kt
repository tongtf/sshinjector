package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.vpn.CidrRoute
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor.DnsTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * [VpnPacketRouting] 纯函数的定向单测 (无 TUN、无 socket、无 Android 框架依赖)。
 *
 * 这些函数是从 `VpnController` 的包循环里拆出的纯判定, 错了不抛异常, 只会静默走错路:
 * - 目的地址/端口/协议偏移读错 → 排除路由误判、DNS 绕过劫走非 DNS 包;
 * - IPv4 头长硬编码 20 → IHL > 5 时把 options 字节当端口;
 * - `matchesRaw` 漏地址族检查 → `0.0.0.0/0` 命中任意 IPv6 包 (全字节循环 0 次)。
 * 报文全部用 [ByteBuffer] 手工拼, 逐条断言偏移语义与边界。
 */
class VpnPacketRoutingTest {
    // ---------------------------------------------------------------- 组包

    private fun ip(s: String): InetAddress = InetAddress.getByName(s)

    private fun ByteBuffer.putBytes(
        offset: Int,
        bytes: ByteArray,
    ): ByteBuffer {
        for (i in bytes.indices) put(offset + i, bytes[i])
        return this
    }

    /** 传输层端口对; 默认 = 40000 → 53 (DNS 探测包)。 */
    private data class Ports(
        val src: Int = 40000,
        val dst: Int = DNS_PORT,
    )

    /** 最小 IPv4 包: 头 + 8 字节 UDP/TCP 头 + payload。`ihlWords` > 5 时 options 区填 0xBE 哨兵。 */
    private fun ipv4Packet(
        srcIp: String = "10.0.0.2",
        dstIp: String = "8.8.8.8",
        protocol: Int = PROTO_UDP,
        ports: Ports = Ports(),
        ihlWords: Int = 5,
    ): ByteBuffer {
        val headerLen = ihlWords * 4
        val total = headerLen + UDP_HEADER_LEN + PAYLOAD_LEN
        val buf = ByteBuffer.allocate(total)
        buf.put(0, ((4 shl 4) or ihlWords).toByte())
        buf.putShort(2, total.toShort())
        buf.put(8, TTL.toByte())
        buf.put(9, protocol.toByte())
        buf.putBytes(12, ip(srcIp).address)
        buf.putBytes(16, ip(dstIp).address)
        buf.putShort(headerLen, ports.src.toShort())
        buf.putShort(headerLen + 2, ports.dst.toShort())
        // 若谁把 IP 头长硬编码成 20, 目的端口会读到 0xBEBE (options 哨兵) 而不是真端口
        for (i in 20 until headerLen) buf.put(i, 0xBE.toByte())
        return buf
    }

    /** 最小 IPv6 包: 40 字节固定头 + 8 字节 UDP/TCP 头 + payload。 */
    private fun ipv6Packet(
        srcIp: String = "fd00::1",
        dstIp: String = "2606:4700:4700::1111",
        protocol: Int = PROTO_UDP,
        ports: Ports = Ports(),
    ): ByteBuffer {
        val transportLen = UDP_HEADER_LEN + PAYLOAD_LEN
        val buf = ByteBuffer.allocate(IPV6_HEADER_LEN + transportLen)
        buf.put(0, 0x60.toByte())
        buf.putShort(4, transportLen.toShort())
        buf.put(6, protocol.toByte())
        buf.put(7, TTL.toByte())
        buf.putBytes(8, ip(srcIp).address)
        buf.putBytes(24, ip(dstIp).address)
        buf.putShort(IPV6_HEADER_LEN, ports.src.toShort())
        buf.putShort(IPV6_HEADER_LEN + 2, ports.dst.toShort())
        return buf
    }

    /** 模拟 TUN 一次 read 里粘连多包: 在包前垫 [prefix] 字节并让 position 指向包起点。 */
    private fun frame(
        packet: ByteBuffer,
        prefix: Int = 9,
    ): ByteBuffer {
        val bytes = ByteArray(packet.remaining()).also { packet.duplicate().get(it) }
        val framed = ByteBuffer.allocate(prefix + bytes.size)
        framed.position(prefix)
        framed.put(bytes)
        framed.position(prefix)
        return framed
    }

    // ================================================================ extractDstIp

    @Test
    fun `extractDstIp reads the IPv4 destination and restores the position`() {
        val buf = ipv4Packet(srcIp = "10.0.0.2", dstIp = "8.8.8.8")
        assertEquals(ip("8.8.8.8"), extractDstIp(buf, 4))
        assertEquals("读地址不得移动游标", 0, buf.position())
    }

    @Test
    fun `extractDstIp reads all 16 IPv6 destination bytes at offset 24`() {
        // 源与目的不同: 读成源地址 (偏移 8) 或只读后 4 字节都会不等
        val buf = ipv6Packet(srcIp = "fd00::1", dstIp = "2001:db8:aaaa:bbbb:cccc:dddd:eeee:1111")
        assertEquals(ip("2001:db8:aaaa:bbbb:cccc:dddd:eeee:1111"), extractDstIp(buf, 6))
        assertEquals(0, buf.position())
    }

    @Test
    fun `extractDstIp works when the packet starts at a non-zero buffer position`() {
        val framed = frame(ipv4Packet(dstIp = "192.0.2.7"), prefix = 9)
        assertEquals(ip("192.0.2.7"), extractDstIp(framed, 4))
        assertEquals(9, framed.position())
    }

    @Test
    fun `extractDstIp returns null for truncated packets and keeps the position`() {
        val shortV4 = ByteBuffer.wrap(ByteArray(19))
        assertNull(extractDstIp(shortV4, 4))
        assertEquals(0, shortV4.position())
        assertNull(extractDstIp(ByteBuffer.wrap(ByteArray(39)), 6))
        // 恰好一个 IPv6 头: 边界上应当成功读出全零地址
        assertEquals(ip("::"), extractDstIp(ByteBuffer.wrap(ByteArray(40)), 6))
    }

    // ================================================================ extractProtocol

    @Test
    fun `extractProtocol reads the IPv4 protocol and the IPv6 next header`() {
        assertEquals(PROTO_UDP, extractProtocol(ipv4Packet(protocol = PROTO_UDP), 4))
        assertEquals(PROTO_TCP, extractProtocol(ipv4Packet(protocol = PROTO_TCP), 4))
        assertEquals(PROTO_TCP, extractProtocol(ipv6Packet(protocol = PROTO_TCP), 6))
    }

    @Test
    fun `extractProtocol returns minus one when the header is truncated`() {
        // IPv4 协议字段在绝对下标 9, IPv6 next header 在下标 6
        assertEquals(-1, extractProtocol(ByteBuffer.wrap(ByteArray(9)), 4))
        assertEquals(-1, extractProtocol(ByteBuffer.wrap(ByteArray(6)), 6))
    }

    // ================================================================ extractDstPort

    @Test
    fun `extractDstPort reads the IPv4 destination port`() {
        val buf = ipv4Packet(ports = Ports(src = 1234, dst = 443))
        assertEquals(443, extractDstPort(buf, 4))
        assertEquals("读端口不得移动游标", 0, buf.position())
    }

    @Test
    fun `extractDstPort honours an IPv4 header longer than 20 bytes`() {
        // IHL=6 → 头 24 字节, 目的端口在 26..27; 硬编码 20 会读到 options 哨兵 0xBEBE
        assertEquals(DNS_PORT, extractDstPort(ipv4Packet(ihlWords = 6), 4))
    }

    @Test
    fun `extractDstPort reads the IPv6 destination port after the 40 byte header`() {
        assertEquals(5353, extractDstPort(ipv6Packet(ports = Ports(dst = 5353)), 6))
    }

    @Test
    fun `extractDstPort round trips the port boundaries`() {
        assertEquals(0, extractDstPort(ipv4Packet(ports = Ports(dst = 0)), 4))
        assertEquals(65535, extractDstPort(ipv4Packet(ports = Ports(dst = 65535)), 4))
    }

    @Test
    fun `extractDstPort returns minus one when the transport header is missing`() {
        assertEquals(-1, extractDstPort(ByteBuffer.wrap(ByteArray(2)), 4))
        assertEquals(-1, extractDstPort(ByteBuffer.wrap(ByteArray(43)), 6))
    }

    // ================================================================ isSystemDnsQuery

    @Test
    fun `isSystemDnsQuery accepts UDP 53 in SYSTEM mode for both families`() {
        assertTrue(isSystemDnsQuery(ipv4Packet(), 4, DnsTransport.SYSTEM))
        assertTrue(isSystemDnsQuery(ipv6Packet(), 6, DnsTransport.SYSTEM))
    }

    @Test
    fun `isSystemDnsQuery rejects other ports protocols and modes`() {
        val udp53 = ipv4Packet()
        assertFalse("非 53 端口", isSystemDnsQuery(ipv4Packet(ports = Ports(dst = 5353)), 4, DnsTransport.SYSTEM))
        assertFalse(
            "TCP:53 不是 DNS 绕过目标",
            isSystemDnsQuery(ipv4Packet(protocol = PROTO_TCP), 4, DnsTransport.SYSTEM),
        )
        assertFalse("REMOTE 不走受保护 socket", isSystemDnsQuery(udp53, 4, DnsTransport.REMOTE))
        assertFalse(isSystemDnsQuery(udp53, 4, DnsTransport.WHITELIST))
        assertFalse(isSystemDnsQuery(udp53, 4, DnsTransport.DOMAIN_SPLIT))
    }

    // ================================================================ shouldBypassVpnRaw

    @Test
    fun `shouldBypassVpnRaw returns false when there are no excluded routes`() {
        assertFalse(shouldBypassVpnRaw(ipv4Packet(dstIp = "8.8.8.8"), 4, emptyList()))
        assertFalse(shouldBypassVpnRaw(ipv6Packet(dstIp = "2606:4700::1"), 6, emptyList()))
    }

    @Test
    fun `shouldBypassVpnRaw matches an IPv4 excluded prefix`() {
        val routes = listOf(CidrRoute.parse("10.0.0.0/8")!!)
        assertTrue(shouldBypassVpnRaw(ipv4Packet(dstIp = "10.1.2.3"), 4, routes))
        assertFalse(shouldBypassVpnRaw(ipv4Packet(dstIp = "11.1.2.3"), 4, routes))
    }

    @Test
    fun `shouldBypassVpnRaw matches an IPv6 excluded prefix`() {
        val routes = listOf(CidrRoute.parse("fd00::/8")!!)
        assertTrue(shouldBypassVpnRaw(ipv6Packet(dstIp = "fd12:3456::1"), 6, routes))
        assertFalse(shouldBypassVpnRaw(ipv6Packet(dstIp = "fe80::1"), 6, routes))
    }

    @Test
    fun `shouldBypassVpnRaw checks the destination not the source`() {
        val routes = listOf(CidrRoute.parse("10.0.0.0/8")!!)
        assertFalse(
            "源在 10/8、目的不在 → 不得直连 (读错偏移就会误判)",
            shouldBypassVpnRaw(ipv4Packet(srcIp = "10.0.0.2", dstIp = "8.8.8.8"), 4, routes),
        )
        assertTrue(
            "目的在 10/8、源不在 → 必须直连",
            shouldBypassVpnRaw(ipv4Packet(srcIp = "8.8.8.8", dstIp = "10.0.0.2"), 4, routes),
        )
    }

    @Test
    fun `a zero prefix route never matches the other address family`() {
        // 回归: prefixLen=0 时全字节循环 0 次, 漏掉地址族检查会命中任意包
        val v4All = listOf(CidrRoute.parse("0.0.0.0/0")!!)
        val v6All = listOf(CidrRoute.parse("::/0")!!)
        assertFalse(shouldBypassVpnRaw(ipv6Packet(dstIp = "2606:4700::1"), 6, v4All))
        assertFalse(shouldBypassVpnRaw(ipv4Packet(dstIp = "8.8.8.8"), 4, v6All))
        assertTrue(shouldBypassVpnRaw(ipv4Packet(dstIp = "8.8.8.8"), 4, v4All))
        assertTrue(shouldBypassVpnRaw(ipv6Packet(dstIp = "2606:4700::1"), 6, v6All))
    }

    @Test
    fun `shouldBypassVpnRaw considers every route and a non-zero packet start`() {
        val routes =
            listOf(
                CidrRoute.parse("192.168.0.0/16")!!,
                CidrRoute.parse("172.16.0.0/12")!!,
            )
        assertTrue(
            "第二条路由命中",
            shouldBypassVpnRaw(frame(ipv4Packet(dstIp = "172.20.0.9"), prefix = 5), 4, routes),
        )
        assertFalse(shouldBypassVpnRaw(frame(ipv4Packet(dstIp = "172.32.0.9"), prefix = 5), 4, routes))
    }

    @Test
    fun `shouldBypassVpnRaw agrees with CidrRoute matches on the extracted address`() {
        val routes =
            listOf("10.0.0.0/8", "203.0.113.0/24", "fd00::/8", "2001:db8::/33", "0.0.0.0/0", "::/0")
                .map { CidrRoute.parse(it)!! }
        val packets =
            listOf(
                ipv4Packet(dstIp = "10.9.9.9") to 4,
                ipv4Packet(dstIp = "203.0.113.77") to 4,
                ipv4Packet(dstIp = "8.8.8.8") to 4,
                ipv6Packet(dstIp = "fd00::42") to 6,
                ipv6Packet(dstIp = "2001:db8:1234::1") to 6,
                ipv6Packet(dstIp = "2606:4700::1") to 6,
            )
        for ((packet, version) in packets) {
            val dst = extractDstIp(packet.duplicate(), version)!!
            val expected = routes.any { CidrRoute.matches(dst, it) }
            assertEquals("dst=$dst", expected, shouldBypassVpnRaw(packet, version, routes))
        }
    }

    private companion object {
        const val PROTO_TCP = 6
        const val PROTO_UDP = 17
        const val DNS_PORT = 53
        const val UDP_HEADER_LEN = 8
        const val IPV6_HEADER_LEN = 40
        const val PAYLOAD_LEN = 16
        const val TTL = 64
    }
}
