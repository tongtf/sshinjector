package cn.srv0.sshinjector

import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.IpPacketParser
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.getStats
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.mockito.kotlin.mock
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PacketProcessorTest {
    // connection key 属于 IpPacketParser (生产五元组哈希), 早期版本这里复制了一份私有
    // 实现测副本 —— 生产算法零覆盖且两份算法不一致。改为直接测生产函数。
    @Test
    fun `connection key is deterministic`() {
        val srcIp = InetAddress.getByName("192.168.1.1")
        val dstIp = InetAddress.getByName("10.0.0.1")

        val key1 = IpPacketParser.connectionKey(srcIp, dstIp, 12345, 80)
        val key2 = IpPacketParser.connectionKey(srcIp, dstIp, 12345, 80)
        assertEquals(key1, key2)
    }

    @Test
    fun `connection key differs by port and direction`() {
        val ipA = InetAddress.getByName("192.168.1.1")
        val ipB = InetAddress.getByName("10.0.0.1")

        val key1 = IpPacketParser.connectionKey(ipA, ipB, 12345, 80)
        val key2 = IpPacketParser.connectionKey(ipA, ipB, 12346, 80)
        assertNotEquals(key1, key2)

        // 反向 (A:12345→B:80 vs B:80→A:12345) 是两条不同连接, 键必须区分
        val reverse = IpPacketParser.connectionKey(ipB, ipA, 80, 12345)
        assertNotEquals(key1, reverse)
    }

    @Test
    fun `connection key differs by ip`() {
        val src1 = InetAddress.getByName("192.168.1.1")
        val src2 = InetAddress.getByName("192.168.1.2")
        val dst = InetAddress.getByName("10.0.0.1")

        assertNotEquals(
            IpPacketParser.connectionKey(src1, dst, 12345, 80),
            IpPacketParser.connectionKey(src2, dst, 12345, 80),
        )
    }

    @Test
    fun `malformed dns is dropped counted and never reprocessed (F12-e)`() {
        runBlocking {
            // 注入真实 DnsInterceptor: 未注入时只会走 interceptor==null 分支, 根本没解析负载,
            // 用例名字里的 "malformed dns" 就名不副实 (旧版盲点)。这里喂两种畸形负载:
            // ① 截断 header (dnsjava 解析抛异常) ② 合法 header 但 QDCOUNT=0 (无问题段)。
            val dns = DnsInterceptor()
            val processor = PacketProcessor(mock<TunnelManager>(), SshIoDispatcher())
            processor.setDnsInterceptor(dns)

            val truncated = buildIpv4UdpPacket(dstPort = 53, payload = byteArrayOf(0x12, 0x34, 0x01))
            assertFalse(
                "truncated DNS header must be dropped, not returned for TUN re-injection",
                processor.processIpv4Packet(ByteBuffer.wrap(truncated).order(ByteOrder.BIG_ENDIAN)),
            )

            val noQuestion = buildIpv4UdpPacket(dstPort = 53, payload = dnsHeader(qdCount = 0))
            assertFalse(
                "DNS header without questions must be dropped",
                processor.processIpv4Packet(ByteBuffer.wrap(noQuestion).order(ByteOrder.BIG_ENDIAN)),
            )

            // 两个包都必须计入丢弃 (stats 每 100ms 发布一次, 有界等待)
            withTimeout(3000) { processor.errors.first { it >= 2 } }
            // 从未进入"已解析"路径: 畸形负载不能在 DnsInterceptor 里被当成有效查询
            assertEquals("malformed payload must never reach the processed path", 0L, dns.getStats().queriesIntercepted)
        }
    }

    /** 12 字节 DNS header (无附加记录); [qdCount] 决定问题段数量。 */
    private fun dnsHeader(qdCount: Int): ByteArray =
        ByteBuffer
            .allocate(12)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                putShort(0x1234) // id
                putShort(0x0100) // RD
                putShort(qdCount.toShort())
                putShort(0) // ANCOUNT
                putShort(0) // NSCOUNT
                putShort(0) // ARCOUNT
            }.array()

    /** 最小 IPv4 + UDP 报文 (20B IP 头 + 8B UDP 头 + payload), 目的端口可指定。 */
    private fun buildIpv4UdpPacket(
        dstPort: Int,
        payload: ByteArray,
    ): ByteArray {
        val totalLen = 20 + 8 + payload.size
        return ByteBuffer
            .allocate(totalLen)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                put(0x45.toByte())
                put(0x00)
                putShort(totalLen.toShort())
                putShort(0x0001) // id
                putShort(0x4000) // DF
                put(64.toByte())
                put(17.toByte()) // UDP
                putShort(0) // checksum (接收路径不校验)
                put(InetAddress.getByName("10.0.0.2").address)
                put(InetAddress.getByName("8.8.8.8").address)
                // UDP 头
                putShort(40000.toShort())
                putShort(dstPort.toShort())
                putShort((8 + payload.size).toShort())
                putShort(0)
                put(payload)
            }.array()
    }
}
