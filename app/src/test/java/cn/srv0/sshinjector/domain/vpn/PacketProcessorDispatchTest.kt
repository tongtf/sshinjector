package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.testing.awaitValue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * N1-06: `PacketProcessor` 的协议分派与开关 (L2, 无 TUN/Socket)。
 *
 * 锁住的是 `processIpv4Packet` / `processIpv6Packet` 这一层的分派语义:
 * - `setEnableIPv6(false)` 只丢 IPv6 (不回注 TUN), IPv4 不受影响, 且丢弃在进 UDP 分支之前;
 * - 解析失败/未处理一律 `dropUnhandled` → 错误计数 (经 100ms 节流发布到 `errors` 流);
 * - 非 53 端口 UDP 是"已处理" (明确丢弃并计数), 不是错误;
 * - 53 端口 UDP 在没有 DNS 拦截器时被拒, 但**不计入** QUIC/UDP 丢弃;
 * - TCP 段不足 20 字节在进入连接表之前就被拒。
 */
class PacketProcessorDispatchTest {
    private fun newProcessor(): PacketProcessor = PacketProcessor(mock<TunnelManager>(), SshIoDispatcher())

    /** 等待节流发布后的累计错误数 (有界; 不用 sleep 赌 100ms 心跳)。 */
    private fun awaitErrors(
        processor: PacketProcessor,
        atLeast: Long,
    ): Long =
        runBlocking {
            awaitValue(
                timeoutMs = ERRORS_TIMEOUT_MS,
                description = "累计错误数 >= $atLeast",
                supplier = { processor.errors.value },
                predicate = { it >= atLeast },
            )
        }

    @Test
    fun `ipv6 packet is dispatched while enabled and only dropped once disabled`() {
        val processor = newProcessor()
        val packet = ipv6Udp(dstPort = 443, payload = byteArrayOf(0x01, 0x02))

        // 正向对照: 开启时 IPv6 UDP 443 走 UDP 分支 (明确丢弃 QUIC, 视为已处理)。
        assertTrue(
            "IPv6 must be dispatched while enabled",
            processor.processIpv6Packet(ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN)),
        )
        assertEquals("UDP 丢弃 1 个", processor.udpDiagnostics())

        processor.setEnableIPv6(false)
        assertFalse(
            "IPv6 must be dropped once disabled",
            processor.processIpv6Packet(ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN)),
        )
        assertEquals("IPv6 丢弃 1 个", processor.ipv6Diagnostics())
        // 关闭后连 UDP 分支都不进: 丢弃数不能再涨 (S5: 丢弃而非处理)。
        assertEquals("UDP 丢弃 1 个", processor.udpDiagnostics())

        // 开关只针对 IPv6: IPv4 的 UDP 分派必须照常。
        assertTrue(
            "IPv4 must be unaffected by the IPv6 switch",
            processor.processIpv4Packet(ByteBuffer.wrap(ipv4Udp(dstPort = 443)).order(ByteOrder.BIG_ENDIAN)),
        )
        assertEquals("UDP 丢弃 2 个", processor.udpDiagnostics())
    }

    @Test
    fun `truncated ipv4 packet is rejected and counted as an error`() {
        val processor = newProcessor()

        // 不足 IPv4 最小头 (20B): parseIpv4Header 返回 null → dropUnhandled。
        assertFalse(
            "a truncated IPv4 packet must not be reported as handled",
            processor.processIpv4Packet(ByteBuffer.wrap(ByteArray(10)).order(ByteOrder.BIG_ENDIAN)),
        )
        assertEquals(1L, awaitErrors(processor, 1))
        // 它没有到达任何协议分支。
        assertEquals("UDP 丢弃 0 个", processor.udpDiagnostics())
        assertTrue(processor.tcpDiagnostics().startsWith("TCP 连接 0"))
    }

    @Test
    fun `non dns udp is dropped but reported as handled`() {
        val processor = newProcessor()

        // 非 53 UDP (QUIC/游戏) 没有中继可走: 明确丢弃 + 计数, 但返回 true = 已处理,
        // 不能进 dropUnhandled (否则会被当成解析失败, 排障方向被带偏)。
        assertTrue(
            processor.processIpv4Packet(ByteBuffer.wrap(ipv4Udp(dstPort = 443)).order(ByteOrder.BIG_ENDIAN)),
        )
        assertEquals("UDP 丢弃 1 个", processor.udpDiagnostics())

        assertTrue(
            processor.processIpv4Packet(ByteBuffer.wrap(ipv4Udp(dstPort = 443)).order(ByteOrder.BIG_ENDIAN)),
        )
        assertEquals("UDP 丢弃 2 个", processor.udpDiagnostics())
    }

    @Test
    fun `dns port udp without interceptor is rejected but not counted as quic drop`() {
        val processor = newProcessor()

        // 53 端口但未注入 DnsInterceptor: 不能"假装转发" (回注是黑洞), 只能拒绝。
        assertFalse(
            processor.processIpv4Packet(ByteBuffer.wrap(ipv4Udp(dstPort = 53)).order(ByteOrder.BIG_ENDIAN)),
        )
        // 关键区分: 这是 DNS 失败, 不是 QUIC/UDP 丢弃 (后者只统非 53 端口)。
        assertEquals("UDP 丢弃 0 个", processor.udpDiagnostics())
        assertEquals(1L, awaitErrors(processor, 1))
    }

    @Test
    fun `tcp segment shorter than the minimum header is rejected before entering the connection table`() {
        val processor = newProcessor()

        // IP 头合法, 但 TCP 段只有 10 字节 (< 20 最小头): processTcpPacket 直接拒绝。
        assertFalse(
            processor.processIpv4Packet(
                ByteBuffer.wrap(ipv4Tcp(tcpBytes = 10)).order(ByteOrder.BIG_ENDIAN),
            ),
        )
        assertEquals(1L, awaitErrors(processor, 1))
        // 没有任何连接被建出来 (连 SYN 表都不该碰)。
        assertTrue(processor.tcpDiagnostics().startsWith("TCP 连接 0"))
        assertEquals("UDP 丢弃 0 个", processor.udpDiagnostics())
    }

    private companion object {
        const val ERRORS_TIMEOUT_MS = 3_000L
        const val IPV4_HEADER = 20
        const val IPV6_HEADER = 40
        const val UDP_HEADER = 8

        val SRC_V4: ByteArray = InetAddress.getByName("10.0.0.2").address
        val DST_V4: ByteArray = InetAddress.getByName("8.8.8.8").address
        val SRC_V6: ByteArray = InetAddress.getByName("fd00::2").address
        val DST_V6: ByteArray = InetAddress.getByName("2001:db8::1").address
    }

    /** 最小 IPv4 + UDP 报文 (20B IP 头 + 8B UDP 头 + payload)。 */
    private fun ipv4Udp(
        dstPort: Int,
        payload: ByteArray = byteArrayOf(0x01),
    ): ByteArray {
        val totalLen = IPV4_HEADER + UDP_HEADER + payload.size
        return ByteBuffer
            .allocate(totalLen)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                put(0x45.toByte())
                put(0x00.toByte())
                putShort(totalLen.toShort())
                putShort(0x0001) // id
                putShort(0x4000) // DF
                put(64.toByte())
                put(17.toByte()) // UDP
                putShort(0) // checksum (接收路径不校验)
                put(SRC_V4)
                put(DST_V4)
                putShort(40000.toShort())
                putShort(dstPort.toShort())
                putShort((UDP_HEADER + payload.size).toShort())
                putShort(0)
                put(payload)
            }.array()
    }

    /** 最小 IPv4 + TCP 报文, TCP 段长度为 [tcpBytes] (用于头部不足 20 字节的用例)。 */
    private fun ipv4Tcp(tcpBytes: Int): ByteArray {
        val totalLen = IPV4_HEADER + tcpBytes
        return ByteBuffer
            .allocate(totalLen)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                put(0x45.toByte())
                put(0x00.toByte())
                putShort(totalLen.toShort())
                putShort(0x0002) // id
                putShort(0x4000) // DF
                put(64.toByte())
                put(6.toByte()) // TCP
                putShort(0)
                put(SRC_V4)
                put(DST_V4)
                // 10 字节的"TCP 段" (源/目的端口 + 序号...), 长度本身就不合法。
                putShort(40000.toShort())
                putShort(80.toShort())
                repeat(tcpBytes - 4) { put(0.toByte()) }
            }.array()
    }

    /** 最小 IPv6 + UDP 报文 (40B 固定头 + 8B UDP 头 + payload)。 */
    private fun ipv6Udp(
        dstPort: Int,
        payload: ByteArray,
    ): ByteArray {
        val udpLen = UDP_HEADER + payload.size
        return ByteBuffer
            .allocate(IPV6_HEADER + udpLen)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                putInt(6 shl 28) // version 6, traffic class/flow label 0
                putShort(udpLen.toShort()) // payload length
                put(17.toByte()) // next header = UDP
                put(64.toByte()) // hop limit
                put(SRC_V6)
                put(DST_V6)
                putShort(40000.toShort())
                putShort(dstPort.toShort())
                putShort(udpLen.toShort())
                putShort(0) // checksum (接收路径不校验)
                put(payload)
            }.array()
    }
}
