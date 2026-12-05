package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * DNS 回程 UDP 组包。
 *
 * RFC 8200 §8.1: IPv6 上 UDP 校验和必填, 且算出 0 必须写成 **0xFFFF** ——
 * 0 是"无校验和"的保留非法值, 收端直接丢包 (表现是偶发一次 DNS 无响应)。
 * IPv4 的 0 才表示可选的"无校验和", 两个语义不能混。
 */
class UdpRelayTest {
    @Test
    fun `IPv6 UDP checksum of zero must be written as FFFF`() {
        val relay = UdpRelay(PacketStats())
        val src = InetAddress.getByName("fd00::2").address
        val dst = InetAddress.getByName("2001:4860:4860::8888").address

        // 暴力搜索: 高 16 位 payload 字覆盖全部 65536 种和, 必然命中 raw==0 的那个负载
        val payload = ByteArray(64)
        var hit = -1
        for (n in 0..0xFFFF) {
            payload[0] = (n shr 8).toByte()
            payload[1] = n.toByte()
            if (relay.udpChecksumV6(src, dst, udpHeader(payload)) == 0) {
                hit = n
                break
            }
        }
        require(hit >= 0) { "没有找到校验和为 0 的负载, 暴力搜索前提失效" }

        val packet = relay.buildUdpResponsePacket(src, dst, DNS_PORT, DNS_PORT, payload)
        val written =
            ((packet[IPV6_HDR_LEN + 6].toInt() and 0xFF) shl 8) or
                (packet[IPV6_HDR_LEN + 7].toInt() and 0xFF)

        assertEquals(
            "raw=0 的情况必须写成 0xFFFF (RFC 8200 §8.1), 写 0 会被收端当非法包丢掉",
            0xFFFF,
            written,
        )
    }

    @Test
    fun `IPv6 DNS response packet keeps its checksum field in range`() {
        val relay = UdpRelay(PacketStats())
        val src = InetAddress.getByName("fd00::2").address
        val dst = InetAddress.getByName("2001:4860:4860::8888").address
        val payload = ByteArray(120) { it.toByte() }

        val packet = relay.buildUdpResponsePacket(src, dst, DNS_PORT, DNS_PORT, payload)
        val written =
            ((packet[IPV6_HDR_LEN + 6].toInt() and 0xFF) shl 8) or
                (packet[IPV6_HDR_LEN + 7].toInt() and 0xFF)
        assertEquals(packet.size, IPV6_HDR_LEN + 8 + payload.size)
        assertTrue("IPv6 UDP 校验和不能是 0", written != 0)
    }

    /**
     * 非 53 UDP (QUIC/游戏) 必须按**目的端口**归因: 出现 443 才能判断"卡顿是不是 QUIC 被黑洞"。
     */
    @Test
    fun `non-DNS UDP is dropped and attributed to its destination port`() {
        val relay = UdpRelay(PacketStats())
        val src = InetAddress.getByName("10.0.0.2")
        val dst = InetAddress.getByName("142.250.0.1")

        assertTrue(
            "非 53 UDP 必须被消费 (返回 true 表示已处理/丢弃, 不再回注)",
            relay.processUdpPacket(udpPacket(51000, 443), src, dst, 0, 12),
        )
        assertEquals("QUIC=443 必须被计入丢弃分布", mapOf(443 to 1L), relay.droppedByDstPortForTest())

        // 重复丢弃同一端口必须累加 (不是只留最后一次)
        relay.processUdpPacket(udpPacket(51001, 443), src, dst, 0, 12)
        relay.processUdpPacket(udpPacket(51002, 1234), src, dst, 0, 12)
        assertEquals(
            mapOf(443 to 2L, 1234 to 1L),
            relay.droppedByDstPortForTest(),
        )
    }

    /** 53 端口走 DNS 拦截, **不得**计入"UDP 丢弃"分布 (否则运维会以为 DNS 也在黑洞)。 */
    @Test
    fun `DNS port 53 is not counted as a dropped UDP destination`() {
        val relay = UdpRelay(PacketStats())
        val src = InetAddress.getByName("10.0.0.2")
        val dst = InetAddress.getByName("8.8.8.8")

        // 未注入 DnsInterceptor → handleDnsPacket 返回 false, 但归因表必须保持干净
        relay.processUdpPacket(udpPacket(51000, 53), src, dst, 0, 12)
        relay.processUdpPacket(udpPacket(53, 51000), src, dst, 0, 12)

        assertTrue("53 端口不是'非 DNS UDP 丢弃'", relay.droppedByDstPortForTest().isEmpty())
    }

    private fun udpPacket(
        srcPort: Int,
        dstPort: Int,
        payloadSize: Int = 4,
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(UDP_HDR_LEN + payloadSize).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(srcPort.toShort())
        buf.putShort(dstPort.toShort())
        buf.putShort((UDP_HDR_LEN + payloadSize).toShort())
        buf.putShort(0)
        buf.put(ByteArray(payloadSize))
        buf.flip()
        return buf
    }

    /** 与 [UdpRelay.buildUdpResponsePacket] 内部组的 UDP 段逐字节一致 (csum 字段为 0)。 */
    private fun udpHeader(payload: ByteArray): ByteArray {
        val udpLen = UDP_HDR_LEN + payload.size
        return ByteBuffer
            .allocate(udpLen)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                putShort(DNS_PORT.toShort())
                putShort(DNS_PORT.toShort())
                putShort(udpLen.toShort())
                putShort(0)
                put(payload)
            }.array()
    }

    private companion object {
        const val DNS_PORT = 53
        const val IPV6_HDR_LEN = 40
        const val UDP_HDR_LEN = 8
    }
}
