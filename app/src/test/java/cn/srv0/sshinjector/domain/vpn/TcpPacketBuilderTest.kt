package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * TcpPacketBuilder 的纯逻辑面 (2026-12-22 B7 测试补强)。
 *
 * 这些函数是数据面全部回包的底座, 坏了不会抛异常, 只会让客户端静默丢包:
 * - [TcpStateMachine.seqIsOlder] 的 u32 回绕判据错了 → 真重传段被当乱序丢掉, 窗口永不推进;
 * - [TcpStateMachine.parseSynWindowScale] 畸形 SYN 必须退出; clamp 错了 → 闸门恒闭;
 * - SYN-ACK 重传推进 serverSeq → 后续数据段出现永久序号洞;
 * - [TcpStateMachine.browserAckNumber] 漏掉 FIN → 客户端停在 FIN_WAIT_1 无限重传。
 *
 * 全部是同步纯调用: 不碰 TUN、不起线程、不 sleep。
 */
class TcpPacketBuilderTest {
    private val clientIp4 = InetAddress.getByName("10.0.0.2")
    private val serverIp4 = InetAddress.getByName("93.184.216.34")
    private val clientIp6 = InetAddress.getByName("fd00::2")
    private val serverIp6 = InetAddress.getByName("2606:4700:4700::1111")

    @Test
    fun `seqIsOlder follows RFC 1982 in both wrap directions`() {
        val sm = newStateMachine()
        assertFalse("相同序号不算更旧", sm.seqIsOlder(100L, 100L))
        assertTrue("普通回退", sm.seqIsOlder(100L, 200L))
        assertFalse("普通前进", sm.seqIsOlder(300L, 200L))
        assertTrue(
            "回绕前: seq 4294967200 对 expected 100 是更旧",
            sm.seqIsOlder(4294967200L, 100L),
        )
        assertFalse("回绕后: expected 4294967200 时 seq 50 是更新", sm.seqIsOlder(50L, 4294967200L))
    }

    @Test
    fun `seqIsOlder treats the half window as older and masks bits above u32`() {
        val sm = newStateMachine()
        val half = 1L shl 31
        assertTrue("恰好半窗 → 更旧 (>= 判据)", sm.seqIsOlder(half, 0L))
        assertFalse("半窗减一 → 更新", sm.seqIsOlder(half - 1, 0L))
        assertTrue("半窗是唯一双向歧义区, 两个方向都算更旧", sm.seqIsOlder(0L, half))
        assertTrue(
            "非歧义区间必须反对称",
            sm.seqIsOlder(1500L, 1000L) != sm.seqIsOlder(1000L, 1500L),
        )
        val wrap = 1L shl 32
        assertFalse("高于 32 位的部分必须被掩掉", sm.seqIsOlder(wrap + 100, 100L))
        assertTrue("掩码后按真实 u32 差值比较", sm.seqIsOlder(wrap + 100, 200L))
    }

    @Test
    fun `parseSynWindowScale reads valid options and clamps to the RFC 7323 maximum`() {
        val sm = newStateMachine()
        assertEquals(
            "MSS 之后的 WS 正常解析",
            7,
            sm.parseSynWindowScale(options(0x02, 0x04, 0x05, 0xB4, 0x01, 0x03, 0x03, 0x07), 0, 8),
        )
        assertEquals(
            "shift 0 是合法值, 不是未提供",
            0,
            sm.parseSynWindowScale(options(0x03, 0x03, 0x00), 0, 3),
        )
        assertEquals("14 是上限本身", 14, sm.parseSynWindowScale(options(0x03, 0x03, 0x0E), 0, 3))
        assertEquals("15 必须夹到 14", 14, sm.parseSynWindowScale(options(0x03, 0x03, 0x0F), 0, 3))
        assertEquals(
            "255 必须夹到 14 (否则 shl 按 6 位取模 → 负窗口)",
            14,
            sm.parseSynWindowScale(options(0x03, 0x03, 0xFF), 0, 3),
        )
    }

    @Test
    fun `parseSynWindowScale terminates on truncated zero length and overlong options`() {
        val sm = newStateMachine()
        assertNull("只有 kind 没有 len (截断)", sm.parseSynWindowScale(options(0x03), 0, 1))
        assertNull("零长选项", sm.parseSynWindowScale(options(0x09, 0x00, 0x00, 0x00), 0, 4))
        assertNull("长度越过选项区末尾", sm.parseSynWindowScale(options(0x09, 0x63, 0x01, 0x02), 0, 4))
        assertNull(
            "kind=3 但 len != 3 → 跳过, 后面没有第二个 WS",
            sm.parseSynWindowScale(options(0x03, 0x02, 0x01, 0x01), 0, 4),
        )
    }

    @Test
    fun `parseSynWindowScale scans from an absolute offset and stops at EOL`() {
        val sm = newStateMachine()
        val buf = options(0xEE, 0xEE, 0xEE, 0xEE, 0x01, 0x05, 0x02, 0x03, 0x03, 0x09)
        assertEquals("前缀不是选项区, NOP 与未知选项都要跳过", 9, sm.parseSynWindowScale(buf, 4, 10))
        assertNull(
            "EOL (kind 0) 立即终止, 其后的 WS 不再解析",
            sm.parseSynWindowScale(options(0x00, 0x03, 0x03, 0x09), 0, 4),
        )
        assertNull("空区间", sm.parseSynWindowScale(options(), 0, 0))
        assertNull("start 在 end 之后", sm.parseSynWindowScale(buf, 10, 4))
    }

    @Test
    fun `browserAckNumber counts ISN payload and FIN and wraps at u32`() {
        val sm = newStateMachine()
        val c = conn().apply { browserSeq = 1000L }
        assertEquals("ISN 占一个序号", 1001L, sm.browserAckNumber(c))
        c.forwardedBytes = 500L
        assertEquals("已转发的载荷全部确认", 1501L, sm.browserAckNumber(c))
        c.clientFinSeen = true
        assertEquals("FIN 再占一个序号", 1502L, sm.browserAckNumber(c))

        val wrapped =
            conn().apply {
                browserSeq = 0xFFFFFFFFL
                forwardedBytes = 1L
            }
        assertEquals("ISN+载荷 溢出回绕到 1", 1L, sm.browserAckNumber(wrapped))
        wrapped.clientFinSeen = true
        assertEquals(2L, sm.browserAckNumber(wrapped))
    }

    @Test
    fun `SYN-ACK consumes one sequence number and retransmit reuses the ISN`() {
        val sm = newStateMachine()
        val c =
            conn().apply {
                browserSeq = 12345L
                serverSeq = 1000L
            }
        val first = sm.buildSynAckPacket(c)!!
        assertEquals("SYN 占一个序号", 1001L, c.serverSeq)
        assertEquals(1000L, c.synAckSeq)
        assertEquals(1000L, readU32(first, 24))
        assertEquals(12346L, readU32(first, 28))

        // 握手后 serverSeq 已被回程数据推进: 重传必须复用原 ISN, 且不得覆盖当前 serverSeq
        c.serverSeq = 5000L
        val retransmit = sm.buildSynAckPacket(c)!!
        assertEquals("重传不得再推进 serverSeq", 5000L, c.serverSeq)
        assertEquals("重传复用原 ISN", 1000L, readU32(retransmit, 24))
        assertEquals(12346L, readU32(retransmit, 28))
    }

    @Test
    fun `SYN-ACK without window scale is MSS only and echoes the local shift`() {
        val sm = newStateMachine()
        val plain =
            conn().apply {
                browserSeq = 1L
                serverSeq = 100L
            }
        val p = sm.buildSynAckPacket(plain)!!
        assertEquals("IPv4 20 + TCP 24", 44, p.size)
        assertEquals("dataOffset = 6", 0x60, p[32].toInt() and 0xFF)
        assertEquals("flags = SYN+ACK", 0x12, p[33].toInt() and 0xFF)
        assertEquals("通告窗口 65535", 65535, readU16(p, 34))
        assertEquals("MSS 选项 kind/len", 0x0204, readU16(p, 40))
        assertEquals("MSS = 1500 - 40", 1460, readU16(p, 42))
        assertEquals("IPv4 头校验和自洽", 0xFFFF, ipv4ChecksumSum(p.copyOfRange(0, 20)))
        assertEquals(
            "TCP 校验和必须与伪头重算一致",
            tcpChecksumOf(
                packet = p,
                ipHeaderLen = 20,
                tcpLen = p.size - 20,
                srcIp = plain.dstIpBytes,
                dstIp = plain.srcIpBytes,
            ),
            readU16(p, 36),
        )

        val scaled =
            conn().apply {
                browserSeq = 1L
                serverSeq = 100L
                clientWscaleOffered = 9
            }
        val ws = sm.buildSynAckPacket(scaled)!!
        assertEquals("回显 WS 时 TCP 头是 28B", 48, ws.size)
        assertEquals("dataOffset = 7", 0x70, ws[32].toInt() and 0xFF)
        assertEquals("NOP 对齐", 0x01, ws[44].toInt() and 0xFF)
        assertEquals("WS kind", 0x03, ws[45].toInt() and 0xFF)
        assertEquals("WS len", 0x03, ws[46].toInt() and 0xFF)
        assertEquals("通告本端 shift 3, 不是客户端提供的 9", 0x03, ws[47].toInt() and 0xFF)
    }

    @Test
    fun `SYN-ACK on IPv6 swaps addresses and uses the IPv6 MSS`() {
        val sm = newStateMachine()
        val c =
            conn(srcIp = clientIp6, dstIp = serverIp6).apply {
                browserSeq = 1L
                serverSeq = 100L
            }
        val p = sm.buildSynAckPacket(c)!!
        assertEquals("IPv6 40 + TCP 24", 64, p.size)
        assertEquals("version 6", 6, (p[0].toInt() shr 4) and 0xF)
        assertArrayEquals("回包源 = 原目的地址", serverIp6.address, p.copyOfRange(8, 24))
        assertArrayEquals("回包目的 = 原源地址", clientIp6.address, p.copyOfRange(24, 40))
        assertEquals("flags", 0x12, p[53].toInt() and 0xFF)
        assertEquals("MSS = 1500 - 60", 1440, readU16(p, 62))
        assertEquals(
            "IPv6 TCP 校验和必须与伪头重算一致",
            tcpChecksumOf(
                packet = p,
                ipHeaderLen = 40,
                tcpLen = p.size - 40,
                srcIp = c.dstIpBytes,
                dstIp = c.srcIpBytes,
            ),
            readU16(p, 56),
        )
    }

    @Test
    fun `pure ACK and close packets share the browser ack without consuming sequence`() {
        val sm = newStateMachine()
        val c =
            conn().apply {
                browserSeq = 1000L
                serverSeq = 5000L
                forwardedBytes = 10L
            }
        val ack = sm.buildAckPacket(c)!!
        assertEquals("IPv4 20 + TCP 20", 40, ack.size)
        assertEquals("flags = ACK", 0x10, ack[33].toInt() and 0xFF)
        assertEquals("seq = 本端未用序号", 5000L, readU32(ack, 24))
        assertEquals("ack = ISN + 1 + 载荷", 1011L, readU32(ack, 28))
        assertEquals("ACK 不消耗序号", 5000L, c.serverSeq)

        c.clientFinSeen = true
        val fin = sm.buildClosePacket(c, flagsWord = 0x5011)!!
        assertEquals("FIN+ACK", 0x11, fin[33].toInt() and 0x11)
        assertEquals("关闭包窗口恒 0", 0, readU16(fin, 34))
        assertEquals("ack 必须覆盖 FIN", 1012L, readU32(fin, 28))
        val rst = sm.buildClosePacket(c, flagsWord = 0x5014)!!
        assertEquals("ACK+RST 位原样保留", 0x14, rst[33].toInt() and 0x14)
        assertEquals("RST 的 ack 同样覆盖 FIN", 1012L, readU32(rst, 28))
        assertEquals("关闭包不消耗序号", 5000L, c.serverSeq)
    }

    @Test
    fun `response packet copies the payload slice and advances serverSeq modulo u32`() {
        val sm = newStateMachine()
        val c =
            conn().apply {
                browserSeq = 10L
                serverSeq = 0xFFFFFFFEL
            }
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val p = sm.buildTcpResponsePacket(c, payload, payloadOffset = 1, payloadLength = 3)!!
        assertEquals("IPv4 20 + TCP 20 + 3", 43, p.size)
        assertEquals("IPv4 总长字段", 43, readU16(p, 2))
        assertEquals("flags = PSH+ACK", 0x18, p[33].toInt() and 0xFF)
        assertEquals("seq = 推进前的 serverSeq", 0xFFFFFFFEL, readU32(p, 24))
        assertEquals("ack = browserAckNumber", 11L, readU32(p, 28))
        assertArrayEquals("只拷贝 [offset, offset+length)", byteArrayOf(2, 3, 4), p.copyOfRange(40, 43))
        assertEquals("0xFFFFFFFE + 3 在 u32 内回绕到 1", 1L, c.serverSeq)

        val v6 = conn(srcIp = clientIp6, dstIp = serverIp6).apply { serverSeq = 7L }
        val empty = sm.buildTcpResponsePacket(v6, ByteArray(0), 0, 0)!!
        assertEquals("IPv6 40 + TCP 20", 60, empty.size)
        assertEquals("空载荷不推进 serverSeq", 7L, v6.serverSeq)
    }

    @Test
    fun `synAckWritten is published only after a successful TUN write`() {
        val sink = RecordingSink()
        val sm = newStateMachine { sink }
        val c = conn()
        val packet = byteArrayOf(1, 2, 3)

        sink.accept = false
        assertFalse("write=false 表示队列满, 包并未送达", sm.writeSynAck(c, packet))
        assertFalse("写失败不得放行回程闸门", c.synAckWritten)
        assertTrue("失败的包不得计入已写", sink.written.isEmpty())

        sink.accept = true
        assertTrue(sm.writeSynAck(c, packet))
        assertTrue("写成功才置位", c.synAckWritten)
        assertEquals(1, sink.written.size)

        val noSink = newStateMachine()
        val other = conn()
        assertFalse("没有 TUN 出口时按失败处理", noSink.writeSynAck(other, packet))
        assertFalse(other.synAckWritten)
    }

    private fun newStateMachine(tun: () -> TunSink? = { null }): TcpStateMachine =
        TcpStateMachine(mock<TunnelManager>(), tun, PacketStats(), SshIoDispatcher())

    private fun conn(
        srcIp: InetAddress = clientIp4,
        dstIp: InetAddress = serverIp4,
    ): TcpConnection =
        TcpConnection(
            id = 1L,
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = 41000,
            dstPort = 443,
        )

    @Suppress("ktlint:standard:function-signature") // 单行签名 + 多行链式表达式: 两规则互斥
    private fun options(vararg values: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(values.size) { values[it].toByte() })

    private fun readU16(
        p: ByteArray,
        at: Int,
    ): Int = ((p[at].toInt() and 0xFF) shl 8) or (p[at + 1].toInt() and 0xFF)

    private fun readU32(
        p: ByteArray,
        at: Int,
    ): Long =
        ((p[at].toLong() and 0xFF) shl 24) or
            ((p[at + 1].toLong() and 0xFF) shl 16) or
            ((p[at + 2].toLong() and 0xFF) shl 8) or
            (p[at + 3].toLong() and 0xFF)

    private fun ipv4ChecksumSum(header: ByteArray): Int {
        var sum = 0
        var i = 0
        while (i < header.size) {
            sum += readU16(header, i)
            i += 2
        }
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum
    }

    private fun tcpChecksumOf(
        packet: ByteArray,
        ipHeaderLen: Int,
        tcpLen: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
    ): Int {
        val zeroed = packet.copyOf()
        zeroed[ipHeaderLen + 16] = 0
        zeroed[ipHeaderLen + 17] = 0
        return ChecksumCalculator.tcpChecksum(srcIp, dstIp, zeroed, ipHeaderLen, tcpLen).toInt() and 0xFFFF
    }

    /** 只记录写入、可切换成功/失败的最小 [TunSink]。 */
    private class RecordingSink : TunSink {
        val written = mutableListOf<ByteArray>()
        var accept = true

        override fun write(data: ByteArray): Boolean {
            if (!accept) return false
            written += data
            return true
        }

        override fun writeBlocking(data: ByteArray): Boolean = write(data)
    }
}
