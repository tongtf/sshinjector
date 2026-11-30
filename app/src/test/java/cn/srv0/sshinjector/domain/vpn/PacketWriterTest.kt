package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 组包公共段 (2026-11-30 覆盖补全; 此前 `PacketWriter` 无直接单测)。
 *
 * 这些字段错一个就是整包被对端丢弃 (版本/IHL/长度/协议/校验和), 而它被数据 / ACK /
 * SYN-ACK / 关闭包与 UDP 回程五处共用 —— 回归保护必须落在字节级。
 */
class PacketWriterTest {
    private val src4 = byteArrayOf(10, 0, 0, 2)
    private val dst4 = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)
    private val src6 =
        ByteArray(16).also {
            it[0] = 0xFD.toByte()
            it[15] = 2
        }
    private val dst6 = ByteArray(16).also { it[0] = 0x24.toByte() }

    @Test
    fun `ipv4 header has correct version length protocol and valid checksum`() {
        val packet = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        PacketWriter.writeIpHeader(
            packet = packet,
            srcIp = src4,
            dstIp = dst4,
            totalLen = 40,
            l4Len = 20,
            protocol = 6,
            ipv4Flags = 0,
        )
        PacketWriter.writeIpv4HeaderChecksum(packet, 20)

        val p = packet.array()
        assertEquals("version=4, IHL=5", 0x45, p[0].toInt() and 0xFF)
        assertEquals("DSCP/ECN 0", 0, p[1].toInt() and 0xFF)
        assertEquals("total length", 40, readU16(p, 2))
        assertEquals("TTL 64", 64, p[8].toInt() and 0xFF)
        assertEquals("protocol TCP", 6, p[9].toInt() and 0xFF)
        assertArrayEquals(src4, p.copyOfRange(12, 16))
        assertArrayEquals(dst4, p.copyOfRange(16, 20))
        assertEquals("校验和必须可被对端验证", 0xFFFF, checksumSum(p))
    }

    @Test
    fun `ipv4 identification increments so same millisecond packets differ`() {
        val first = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        val second = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        repeat(2) { index ->
            PacketWriter.writeIpHeader(
                packet = if (index == 0) first else second,
                srcIp = src4,
                dstIp = dst4,
                totalLen = 40,
                l4Len = 20,
                protocol = 6,
                ipv4Flags = 0x4000,
            )
        }
        val id1 = readU16(first.array(), 4)
        val id2 = readU16(second.array(), 4)
        assertNotEquals("同一毫秒连发必须用不同 id (旧实现取时间低 16 位会撞)", id1, id2)
        assertEquals("id 必须单调 +1 (允许 16 位回绕)", (id1 + 1) and 0xFFFF, id2)
        assertEquals("DF 标志必须保留", 0x4000, readU16(first.array(), 6))
    }

    @Test
    fun `ipv6 header has version payload length and hop limit but no checksum`() {
        val packet = ByteBuffer.allocate(40).order(ByteOrder.BIG_ENDIAN)
        PacketWriter.writeIpHeader(
            packet = packet,
            srcIp = src6,
            dstIp = dst6,
            totalLen = 60,
            l4Len = 20,
            protocol = 6,
            ipv4Flags = 0,
        )

        val p = packet.array()
        assertEquals("version=6", 6, (p[0].toInt() shr 4) and 0xF)
        assertEquals("payload length = L4 长度", 20, readU16(p, 4))
        assertEquals("next header TCP", 6, p[6].toInt() and 0xFF)
        assertEquals("hop limit 64", 64, p[7].toInt() and 0xFF)
        assertArrayEquals(src6, p.copyOfRange(8, 24))
        assertArrayEquals(dst6, p.copyOfRange(24, 40))
    }

    @Test
    fun `tcp header writes ports seq ack flags and window`() {
        val packet = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        PacketWriter.writeTcpHeader(
            packet = packet,
            srcPort = 12345,
            dstPort = 443,
            seqNum = 0x11223344L,
            ackNum = 0x55667788L,
            flagsWord = 0x5018, // data offset=5 + PSH|ACK (调用方负责 data offset)
            window = 65535,
        )

        val p = packet.array()
        assertEquals(12345, readU16(p, 0))
        assertEquals(443, readU16(p, 2))
        assertEquals(0x11223344, readU32(p, 4))
        assertEquals(0x55667788, readU32(p, 8))
        assertEquals("flagsWord 原样写入 (data offset 由调用方提供)", 0x5018, readU16(p, 12))
        assertEquals(65535, readU16(p, 14))
        assertEquals("checksum 占位", 0, readU16(p, 16))
        assertEquals("urgent 占位", 0, readU16(p, 18))
    }

    @Test
    fun `tcp checksum covers pseudo header payload and matches calculator`() {
        val payload = byteArrayOf(1, 2, 3, 4)
        val tcpLen = 20 + payload.size
        val packet = ByteBuffer.allocate(20 + tcpLen).order(ByteOrder.BIG_ENDIAN)
        PacketWriter.writeIpHeader(packet, src4, dst4, 20 + tcpLen, tcpLen, 6, 0)
        PacketWriter.writeTcpHeader(packet, 12345, 443, 1L, 1L, 0x18, 65535)
        packet.put(payload)
        PacketWriter.writeIpv4HeaderChecksum(packet, 20)
        // 期望值必须在回填前算: tcpChecksum 会把 checksum 字段也计入, 回填后再算必然不等
        val expected = ChecksumCalculator.tcpChecksum(src4, dst4, packet.array(), 20, tcpLen)
        PacketWriter.writeTcpChecksum(packet, 20, tcpLen, src4, dst4)
        assertEquals(
            "TCP 校验和必须与计算器一致",
            expected.toInt() and 0xFFFF,
            readU16(packet.array(), 20 + 16),
        )
        assertTrue("校验和不得为 0 (占位未回填)", (expected.toInt() and 0xFFFF) != 0)
    }

    private fun readU16(
        p: ByteArray,
        at: Int,
    ): Int = ((p[at].toInt() and 0xFF) shl 8) or (p[at + 1].toInt() and 0xFF)

    private fun readU32(
        p: ByteArray,
        at: Int,
    ): Int =
        ((p[at].toInt() and 0xFF) shl 24) or
            ((p[at + 1].toInt() and 0xFF) shl 16) or
            ((p[at + 2].toInt() and 0xFF) shl 8) or
            (p[at + 3].toInt() and 0xFF)

    /** IPv4 头校验和正确的判据: 16 位反码和 == 0xFFFF。 */
    private fun checksumSum(header: ByteArray): Int {
        var sum = 0
        var i = 0
        while (i < header.size) {
            sum += readU16(header, i)
            i += 2
        }
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum
    }
}
