package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * ICMPv6 邻居发现 (ND) 回包 (2026-11-30 覆盖补全; 此前该类无任何单测)。
 *
 * 这些包完全由本栈手工组包, 字段错一个客户端就会丢弃:
 * - NA/RA 的 Hop Limit 必须 255 (RFC 4861; Linux `ndisc_rcv` 非 255 直接丢);
 * - NA 的源地址必须是**被解析的目标地址** (假 IP), 否则客户端不认;
 * - ICMPv6 校验和必须带伪头部 (src/dst/len/nextHeader=58)。
 */
class Icmpv6ResponderTest {
    private val packets = CopyOnWriteArrayList<ByteArray>()
    private val responder = Icmpv6Responder { tunSinkOf { packets.add(it) } }

    private val client = InetAddress.getByName("fd00::1234")
    private val gateway = InetAddress.getByName("fd00::1")
    private val fakeTarget = InetAddress.getByName("fd00::2")

    @Test
    fun `neighbor solicitation for a fake ip is answered with a valid NA`() {
        val ok = responder.processIcmpv6Packet(ns(fakeTarget.address), client, gateway, 0, 24)

        assertTrue("NS for fd00::/8 must be answered", ok)
        assertEquals(1, packets.size)
        val p = packets[0]
        assertEquals("IPv6 40 + NA 24 + option 8", 72, p.size)
        assertEquals(6, (p[0].toInt() shr 4) and 0xF)
        assertEquals(32, readU16(p, 4))
        assertEquals(58, p[6].toInt() and 0xFF)
        assertEquals("ND 必须 Hop Limit 255", 255, p[7].toInt() and 0xFF)
        assertArrayEquals("NA 源地址必须是目标假 IP", fakeTarget.address, p.copyOfRange(8, 24))
        assertArrayEquals(client.address, p.copyOfRange(24, 40))
        assertEquals(136, p[40].toInt() and 0xFF)
        assertEquals(0, p[41].toInt() and 0xFF)
        // checksum 在 42..43; NA 的 flags 在 44 (S=1 O=1), 45..47 保留
        assertEquals("S=1 O=1", 0xC0, p[44].toInt() and 0xFF)
        assertEquals(0, p[45].toInt() and 0xFF)
        assertEquals(0, p[46].toInt() and 0xFF)
        assertEquals(0, p[47].toInt() and 0xFF)
        assertArrayEquals(fakeTarget.address, p.copyOfRange(48, 64))
        assertEquals("Target Link-layer Address option", 2, p[64].toInt() and 0xFF)
        assertEquals(1, p[65].toInt() and 0xFF)
        assertChecksumValid(p)
    }

    @Test
    fun `neighbor solicitation outside fd00 is rejected`() {
        val realV6 = InetAddress.getByName("2400:cb00::1")
        assertFalse(
            "只对假 IP 段回 NA, 否则会劫持真实 IPv6 邻居",
            responder.processIcmpv6Packet(ns(realV6.address), client, gateway, 0, 24),
        )
        assertTrue(packets.isEmpty())
    }

    @Test
    fun `truncated neighbor solicitation is rejected`() {
        assertFalse(responder.processIcmpv6Packet(ByteBuffer.allocate(4), client, gateway, 0, 4))
        assertFalse(
            "NS 必须带 16B target",
            responder.processIcmpv6Packet(ByteBuffer.allocate(20), client, gateway, 0, 20),
        )
        assertTrue(packets.isEmpty())
    }

    @Test
    fun `router solicitation is answered with an RA`() {
        val rs =
            ByteBuffer.allocate(4).apply {
                put(133.toByte())
                put(0)
                putShort(0)
                flip()
            }

        assertTrue(responder.processIcmpv6Packet(rs, client, gateway, 0, 4))
        assertEquals(1, packets.size)
        val p = packets[0]
        assertEquals(64, p.size)
        assertEquals(58, p[6].toInt() and 0xFF)
        assertEquals(255, p[7].toInt() and 0xFF)
        assertEquals(134, p[40].toInt() and 0xFF)
        assertEquals(64, p[44].toInt() and 0xFF)
        assertEquals(1800, readU16(p, 46))
        assertEquals(1, p[56].toInt() and 0xFF)
        assertEquals(1, p[57].toInt() and 0xFF)
        assertChecksumValid(p)
    }

    @Test
    fun `unknown icmpv6 type is dropped`() {
        val unknown =
            ByteBuffer.allocate(8).apply {
                put(200.toByte())
                put(0)
                putShort(0)
                putInt(0)
                flip()
            }
        assertFalse(responder.processIcmpv6Packet(unknown, client, gateway, 0, 8))
        assertTrue(packets.isEmpty())
    }

    /** NS: Type(1) Code(1) Checksum(2) Reserved(4) Target(16)。 */
    private fun ns(target: ByteArray): ByteBuffer =
        ByteBuffer.allocate(24).apply {
            put(135.toByte())
            put(0)
            putShort(0)
            putInt(0)
            put(target)
            flip()
        }

    private fun readU16(
        p: ByteArray,
        at: Int,
    ): Int = ((p[at].toInt() and 0xFF) shl 8) or (p[at + 1].toInt() and 0xFF)

    /** 校验和正确时, 带伪头部重算的结果必须是 0。 */
    private fun assertChecksumValid(packet: ByteArray) {
        val checksum =
            ChecksumCalculator.icmpv6Checksum(
                packet = packet,
                srcIp = packet.copyOfRange(8, 24),
                dstIp = packet.copyOfRange(24, 40),
                icmpOffset = 40,
                icmpLen = packet.size - 40,
            )
        assertEquals("ICMPv6 校验和必须可被对端验证 (含伪头部)", 0, checksum.toInt())
    }
}
