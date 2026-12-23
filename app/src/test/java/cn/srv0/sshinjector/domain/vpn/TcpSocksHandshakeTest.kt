package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.testing.TcpStateMachineFixture
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * [buildSocks5ConnectRequest] 的纯协议帧回归 (RFC 1928 CONNECT):
 * 三种 ATYP (域名 0x03 / IPv4 0x01 / IPv6 0x04)、端口大端编码、长度字节与缓冲区边界。
 *
 * 只覆盖不需要活连接的纯逻辑。同文件的 [readSocksFully] / [writeSocksFully] /
 * [socksNegotiate] / [awaitLoopbackConnect] 都需要真实 [java.nio.channels.SocketChannel],
 * 在没有抽取"帧解析/组包"纯函数之前无法单测 (见 TcpSocksHandshake.kt)。
 */
class TcpSocksHandshakeTest {
    private val fixture = TcpStateMachineFixture()
    private val machine = fixture.newStateMachine(tunSink = null)

    @After
    fun tearDown() {
        fixture.close()
    }

    private fun request(
        dstIp: String,
        dstPort: Int,
        domain: String? = null,
    ): ByteArray = machine.buildSocks5ConnectRequest(InetAddress.getByName(dstIp), dstPort, domain)

    private fun u8(b: Byte): Int = b.toInt() and 0xFF

    @Test
    fun `ipv4 request is ver cmd rsv atyp then address and big endian port`() {
        val req = request("1.2.3.4", 80)
        assertEquals(10, req.size)
        assertEquals(0x05, u8(req[0])) // VER
        assertEquals(0x01, u8(req[1])) // CMD CONNECT
        assertEquals(0x00, u8(req[2])) // RSV
        assertEquals(0x01, u8(req[3])) // ATYP IPv4
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), req.copyOfRange(4, 8))
        assertEquals(0x00, u8(req[8])) // port 80 = 0x0050
        assertEquals(0x50, u8(req[9]))
    }

    @Test
    fun `ipv4 golden frame stays byte identical`() {
        assertArrayEquals(
            byteArrayOf(
                0x05,
                0x01,
                0x00,
                0x01,
                0xC0.toByte(),
                0x00,
                0x02,
                0x01,
                0x01,
                0xBB.toByte(),
            ),
            request("192.0.2.1", 443),
        )
    }

    @Test
    fun `ipv6 request carries all sixteen address bytes with atyp 4`() {
        val ipv6 = InetAddress.getByName("2001:db8::1")
        val req = request("2001:db8::1", 443)
        assertEquals(16, ipv6.address.size)
        assertEquals(22, req.size)
        assertEquals(0x04, u8(req[3])) // ATYP IPv6
        assertArrayEquals(ipv6.address, req.copyOfRange(4, 20))
        assertEquals(0x01, u8(req[20])) // port 443 = 0x01BB
        assertEquals(0xBB, u8(req[21]))
    }

    @Test
    fun `domain request uses atyp 3 with length byte and ascii payload`() {
        val domain = "example.com"
        val req = request("127.0.0.1", 443, domain)
        assertEquals(4 + 1 + domain.length + 2, req.size)
        assertEquals(0x05, u8(req[0]))
        assertEquals(0x01, u8(req[1]))
        assertEquals(0x00, u8(req[2]))
        assertEquals(0x03, u8(req[3])) // ATYP Domain
        assertEquals(domain.length, u8(req[4])) // LEN
        assertArrayEquals(domain.toByteArray(Charsets.US_ASCII), req.copyOfRange(5, 5 + domain.length))
        assertEquals(0x01, u8(req[req.size - 2]))
        assertEquals(0xBB, u8(req[req.size - 1]))
    }

    @Test
    fun `domain frame declares exactly its bytes so a reader has no leftover`() {
        val domain = "a.b.c.example"
        val req = request("192.0.2.1", 8080, domain)
        val buf = ByteBuffer.wrap(req)
        assertEquals(0x05, u8(buf.get()))
        assertEquals(0x01, u8(buf.get()))
        assertEquals(0x00, u8(buf.get()))
        assertEquals(0x03, u8(buf.get()))
        val len = u8(buf.get())
        assertEquals(domain.length, len)
        val encoded = ByteArray(len)
        buf.get(encoded)
        assertArrayEquals(domain.toByteArray(Charsets.US_ASCII), encoded)
        assertEquals(8080, buf.short.toInt() and 0xFFFF)
        assertFalse("no leftover bytes after the declared frame", buf.hasRemaining())
    }

    @Test
    fun `port encodes big endian at every boundary`() {
        val zero = request("192.0.2.1", 0)
        assertEquals(0x00, u8(zero[zero.size - 2]))
        assertEquals(0x00, u8(zero[zero.size - 1]))

        val max = request("192.0.2.1", 65535)
        assertEquals(0xFF, u8(max[max.size - 2]))
        assertEquals(0xFF, u8(max[max.size - 1]))

        val ordered = request("192.0.2.1", 0x1234)
        assertEquals(0x12, u8(ordered[ordered.size - 2]))
        assertEquals(0x34, u8(ordered[ordered.size - 1]))

        // 域名分支与 IP 分支共用同一端口编码
        val domainPort = request("192.0.2.1", 0x0102, "x")
        assertEquals(0x01, u8(domainPort[domainPort.size - 2]))
        assertEquals(0x02, u8(domainPort[domainPort.size - 1]))
    }

    @Test
    fun `domain length byte covers empty and protocol maximum 255`() {
        val empty = request("192.0.2.1", 80, "")
        assertEquals(4 + 1 + 0 + 2, empty.size)
        assertEquals(0x03, u8(empty[3]))
        assertEquals(0, u8(empty[4]))
        assertEquals(0x00, u8(empty[5]))
        assertEquals(0x50, u8(empty[6]))

        val maxDomain = "a".repeat(255) // RFC 1928 域名长度字段只有 1 字节
        val max = request("192.0.2.1", 80, maxDomain)
        assertEquals(4 + 1 + 255 + 2, max.size)
        assertEquals(255, u8(max[4]))
        assertArrayEquals(maxDomain.toByteArray(Charsets.US_ASCII), max.copyOfRange(5, 5 + 255))
    }

    @Test
    fun `domain takes precedence over destination address family`() {
        val overIpv6 = request("2001:db8::1", 443, "example.com")
        val overIpv4 = request("192.0.2.1", 443, "example.com")
        assertEquals(0x03, u8(overIpv6[3]))
        assertEquals(4 + 1 + "example.com".length + 2, overIpv6.size)
        // 域名分支不读 dstIp: 同一域名下两个地址族生成同一帧
        assertArrayEquals(overIpv4, overIpv6)
    }

    @Test
    fun `atyp follows the actual address byte length`() {
        listOf("0.0.0.0", "255.255.255.255").forEach { ip ->
            val addr = InetAddress.getByName(ip)
            assertEquals("family of $ip", 4, addr.address.size)
            val req = request(ip, 80)
            assertEquals("atyp of $ip", 0x01, u8(req[3]))
            assertEquals("size of $ip", 10, req.size)
        }
        listOf("::", "fd00::2", "2001:db8::dead:beef").forEach { ip ->
            val addr = InetAddress.getByName(ip)
            assertEquals("family of $ip", 16, addr.address.size)
            val req = request(ip, 80)
            assertEquals("atyp of $ip", 0x04, u8(req[3]))
            assertEquals("size of $ip", 22, req.size)
        }
    }

    @Test
    fun `non ascii domain is us ascii encoded and length byte matches encoded bytes`() {
        val domain = "bücher.example"
        val req = request("192.0.2.1", 80, domain)
        val encoded = domain.toByteArray(Charsets.US_ASCII)
        // US_ASCII 一字符一字节 ('ü' → '?'), 长度字节必须等于真实写出的字节数
        assertEquals(domain.length, encoded.size)
        assertEquals(encoded.size, u8(req[4]))
        assertArrayEquals(encoded, req.copyOfRange(5, 5 + encoded.size))
        assertEquals(0x3F, u8(req[6])) // '?' 替换 'ü'
        assertEquals(4 + 1 + encoded.size + 2, req.size)
    }
}
