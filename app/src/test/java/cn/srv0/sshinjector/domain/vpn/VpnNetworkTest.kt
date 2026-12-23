package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * [VpnNetwork] 纯 API 单测 (B7 补强): 假 IP 判据的 IPv4/IPv6 段边界、字符串形判据的前缀语义,
 * 以及 TUN 拓扑常量自洽。
 *
 * 全部是 IP 字面量, [InetAddress.getByName] 不触发 DNS; 无 socket、无 sleep、无 Android 框架。
 */
class VpnNetworkTest {
    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    private fun assertFake(literal: String) {
        assertTrue("$literal 必须落在假 IP 段内", VpnNetwork.isFakeIp(ip(literal)))
    }

    private fun assertNotFake(literal: String) {
        assertFalse("$literal 不得落在假 IP 段内", VpnNetwork.isFakeIp(ip(literal)))
    }

    @Test
    fun `ipv4 fake pool is exactly 198_18_0_0 slash 15`() {
        assertFake("198.18.0.0")
        assertFake("198.18.0.1")
        assertFake("198.19.255.255")
        assertNotFake("198.17.255.255")
        assertNotFake("198.20.0.0")
        assertNotFake("8.8.8.8")
        assertNotFake("127.0.0.1")
        assertNotFake("169.254.1.1")
    }

    @Test
    fun `ipv6 fake pool is exactly fd00 slash 8`() {
        assertFake("fd00::")
        assertFake("fd00::2")
        assertFake("fdff:ffff::")
        assertNotFake("fcff:ffff::")
        assertNotFake("fe00::")
        assertNotFake("2001:db8::")
    }

    @Test
    fun `fake host prefixes match the canonical fake addresses and reject non prefixes`() {
        assertTrue("198.18. 前缀", VpnNetwork.isFakeHost("198.18.0.0"))
        assertTrue("198.19. 前缀", VpnNetwork.isFakeHost("198.19.255.255"))
        assertTrue("fd00: 前缀", VpnNetwork.isFakeHost("fd00::2"))
        assertTrue("fd01:: 在 fd00::/8 内", VpnNetwork.isFakeHost("fd01::"))
        assertTrue("fdff:: 在 fd00::/8 内", VpnNetwork.isFakeHost("fdff::"))
        assertTrue("大写 FD00::2 同样命中", VpnNetwork.isFakeHost("FD00::2"))
        assertFalse("198.20.0.0 不在任何前缀内", VpnNetwork.isFakeHost("198.20.0.0"))
        assertFalse("fcff:: 不在 fd00::/8 内", VpnNetwork.isFakeHost("fcff::"))
        assertFalse("fe00:: 不在 fd00::/8 内", VpnNetwork.isFakeHost("fe00::"))
        assertFalse("2001:db8:: 不在假 IP 段", VpnNetwork.isFakeHost("2001:db8::"))
        assertFalse("空串不命中", VpnNetwork.isFakeHost(""))
        assertFalse("普通域名不命中", VpnNetwork.isFakeHost("example.com"))
        assertFalse("裸 hextet 没有冒号, 不是地址", VpnNetwork.isFakeHost("fd00"))
        assertFalse("以 fd00 开头的域名不命中", VpnNetwork.isFakeHost("fd00.example.com"))
        // 记录现状: IPv4 判据是裸 startsWith 前缀检查, 不做地址解析/完整校验。
        assertTrue("前缀本身即命中", VpnNetwork.isFakeHost("198.18."))
    }

    /** 曾经的偏差 (字符串形只认字面 `fd00:`) 已对齐, 本用例守住对齐后的 fd00::/8 全域。 */
    @Test
    fun `fake host string form covers the whole fd00 slash 8 like the byte form`() {
        assertTrue("字节形: fdff:ffff:: 在 fd00::/8 内", VpnNetwork.isFakeIp(ip("fdff:ffff::")))
        assertTrue("字符串形: fdff 首 hextet 同样在 fd00::/8 内", VpnNetwork.isFakeHost("fdff:ffff::"))
        assertTrue("字符串形大小写不敏感", VpnNetwork.isFakeHost("FDFF::1"))
        assertFalse("字符串形: fcff 不在 fd00::/8 内", VpnNetwork.isFakeHost("fcff::"))
    }

    /**
     * 两个判据对同一组 IPv6 字面量必须给出相同结论。
     *
     * 唯一保留的偏差: IPv4-mapped 形态 (`::ffff:198.18.0.1`) 被 [InetAddress] 还原成 IPv4,
     * 字节形因此命中; 字符串形是零分配前缀快判, 不拆包。除此之外不允许再有分歧。
     */
    @Test
    fun `fake host string form agrees with the byte form on ipv6 literals`() {
        val literals =
            listOf(
                "fd00::",
                "fd00::1",
                "fd00::2",
                "fd01::",
                "fd7f::1",
                "fdff:ffff::",
                "fd00:0:0:0:0:0:0:1",
                "FD00::2",
                "FDFF::1",
                "fcff::",
                "fe00::",
                "fe80::1",
                "2001:db8::",
                "::1",
                "fd::",
                "fd0::",
                "0fd0::",
                "::ffff:198.18.0.1",
                "::ffff:8.8.8.8",
            )
        val documentedStringFormDiffs = mapOf("::ffff:198.18.0.1" to false)

        for (literal in literals) {
            val byteForm = VpnNetwork.isFakeIp(ip(literal))
            val expected = documentedStringFormDiffs[literal] ?: byteForm
            assertEquals(
                "$literal: 字符串形与字节形 ($byteForm) 不一致",
                expected,
                VpnNetwork.isFakeHost(literal),
            )
        }
        // 例外本身也被钉住: 字符串形哪天能拆 mapped 形态, 这里会失败并提示收紧判据。
        documentedStringFormDiffs.forEach { (literal, expected) ->
            assertEquals("$literal: 已文档化的字符串形结论", expected, VpnNetwork.isFakeHost(literal))
            assertNotEquals(
                "$literal: 字节形应与其相反 (例外已不成立, 请更新判据与文档)",
                VpnNetwork.isFakeIp(ip(literal)),
                VpnNetwork.isFakeHost(literal),
            )
        }
    }

    @Test
    fun `tun address is a host inside the 10_0_0_0 slash 24 network`() {
        val tun = ip(VpnNetwork.TUN_IP)
        val gateway = ip(VpnNetwork.TUN_GATEWAY)
        assertEquals("TUN_IP 必须是 IPv4 字面量", 4, tun.address.size)
        assertEquals("TUN_IP 解析后必须原样往返", VpnNetwork.TUN_IP, tun.hostAddress)
        assertEquals("TUN 前缀长度", 24, VpnNetwork.TUN_PREFIX_LEN)
        assertNotEquals("TUN_IP 与网关必须是不同地址", tun, gateway)

        val route = CidrRoute(ip("10.0.0.0"), VpnNetwork.TUN_PREFIX_LEN)
        assertTrue("TUN_IP 必须在 10.0.0.0/24 内", CidrRoute.matches(tun, route))
        assertTrue("网关必须在同一 /24 内", CidrRoute.matches(gateway, route))
        assertFalse("相邻网段 10.0.1.2 不得命中", CidrRoute.matches(ip("10.0.1.2"), route))
        assertFalse("TUN 地址不得落在假 IP 段", VpnNetwork.isFakeIp(tun))
    }
}
