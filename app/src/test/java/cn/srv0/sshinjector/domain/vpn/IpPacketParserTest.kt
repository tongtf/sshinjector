package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * TUN 一次 read 里粘连多个 IP 包时的定界语义 (`IpPacketParser.ipPacketTotalLength`), 以及
 * DNS 绕过转发用的 IP 头长 / UDP 载荷偏移 (`ipHeaderLength` / `udpPayloadOffset`)。
 *
 * 回归背景: `parseIpv4Header` 的 `payloadLength = buffer.remaining()` 是**到 buffer 末尾**的长度,
 * 多包时会把后续包整段算进第 1 包的 payload —— 隧道收到被污染的字节流 + 第 1 包的 ACK 推过了头,
 * 而后续包又被丢弃。定界只能用 IP 头自带的 total length。
 * IPv6 的坑在 bytes[2..5] 是 traffic class/flow label, 长度是 bytes[4..5] + 40。
 * UDP 载荷的坑是漏减 8 字节 UDP 头, 见 `udp payload offset...` 用例。
 */
class IpPacketParserTest {
    // ---------------------------------------------------------------- 正常帧

    @Test
    fun `IPv4 total length comes from the header field not the buffer end`() {
        val pkt = ipv4Packet(ByteArray(100))
        assertEquals(120, IpPacketParser.ipPacketTotalLength(buffer(pkt), 0))
    }

    @Test
    fun `stitched IPv4 packets are delimited one by one`() {
        val a = ipv4Packet(ByteArray(100))
        val b = ipv4Packet(ByteArray(40))
        val c = ipv4Packet(ByteArray(500))
        val stitched = a + b + c
        assertEquals(listOf(120, 60, 520), frameAll(buffer(stitched)))
        assertEquals(700, stitched.size)
    }

    @Test
    fun `IPv6 total length is 40 byte header plus payload length`() {
        val pkt = ipv6Packet(ByteArray(1000))
        assertEquals(1040, IpPacketParser.ipPacketTotalLength(buffer(pkt), 0))
    }

    @Test
    fun `stitched IPv6 packets are delimited one by one`() {
        val a = ipv6Packet(ByteArray(1000))
        val b = ipv6Packet(ByteArray(60))
        assertEquals(listOf(1040, 100), frameAll(buffer(a + b)))
    }

    /**
     * bytes[2..3] 是 traffic class / flow label 的一部分, 不是长度字段。
     * 读偏移 2 会得到 0xFFFF = 65535, 读偏移 4..5 + 40 才是 1040。
     */
    @Test
    fun `IPv6 flow label bytes are never mistaken for the length field`() {
        val pkt =
            ipv6Packet(ByteArray(1000)).also {
                it[2] = 0xFF.toByte()
                it[3] = 0xFF.toByte()
            }
        // 读偏移 2..3 会得到 0xFFFF=65535 (再 +40 = 65575), 只有读 4..5 才是 1040
        assertEquals(1040, IpPacketParser.ipPacketTotalLength(buffer(pkt), 0))
    }

    @Test
    fun `mixed IPv4 and IPv6 frames keep their own boundaries`() {
        val v4 = ipv4Packet(ByteArray(60))
        val v6 = ipv6Packet(ByteArray(200))
        assertEquals(listOf(80, 240), frameAll(buffer(v4 + v6)))
    }

    /** 长度字段比实际字节短 (报文被截断): 定界取字段值, 由调用方判定越界。 */
    @Test
    fun `a truncated frame reports the header field so the caller can reject it`() {
        val pkt = ipv4Packet(ByteArray(100))
        val truncated = pkt.copyOf(60)
        val total = IpPacketParser.ipPacketTotalLength(buffer(truncated), 0)
        assertEquals(120, total)
        assertTrue("caller must reject a frame longer than the buffer", total > truncated.size)
    }

    // ---------------------------------------------------------------- 非法帧

    @Test
    fun `malformed frames return minus one`() {
        // 版本未知 (5)
        val version5 = ipv4Packet(ByteArray(10))
        version5[0] = 0x55
        assertEquals(-1, IpPacketParser.ipPacketTotalLength(buffer(version5), 0))

        // IPv4 total length < IHL*4 (头装不下自己声称的长度)
        val badLen = ipv4Packet(ByteArray(100))
        badLen[2] = 0x00
        badLen[3] = 10
        assertEquals(-1, IpPacketParser.ipPacketTotalLength(buffer(badLen), 0))

        // IHL < 5 (非法头长)
        val badIhl = ipv4Packet(ByteArray(100))
        badIhl[0] = 0x44
        assertEquals(-1, IpPacketParser.ipPacketTotalLength(buffer(badIhl), 0))

        // IPv6 头不足 40 字节
        assertEquals(-1, IpPacketParser.ipPacketTotalLength(buffer(ipv6Packet(ByteArray(100)).copyOf(39)), 0))

        // IPv4 头不足 20 字节
        assertEquals(-1, IpPacketParser.ipPacketTotalLength(buffer(ipv4Packet(ByteArray(100)).copyOf(19)), 0))
    }

    @Test
    fun `an out of range start index returns minus one`() {
        val pkt = ipv4Packet(ByteArray(10))
        assertEquals(-1, IpPacketParser.ipPacketTotalLength(buffer(pkt), -1))
        assertEquals(-1, IpPacketParser.ipPacketTotalLength(buffer(pkt), pkt.size))
    }

    // ------------------------------------------------ UDP 载荷偏移 (DNS 绕过转发)

    /**
     * DNS 绕过转发 (`VpnController.forwardDnsBypassPacket`) 取载荷时必须同时跳过 IP 头和
     * **8 字节 UDP 头**。少减 8 = 把 srcPort/dstPort/len/cksum 当 DNS 消息发出去,
     * 对端把 dstPort=0x0035 当成 QDCOUNT 直接丢包 → 本地 5s 超时, 而日志只报
     * "DNS 响应超时", 排障方向被完全带偏。
     */
    @Test
    fun `udp payload offset skips both the ip header and the 8 byte udp header`() {
        val dns = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0)

        val v4 = udpV4Packet(ihlWords = 5, dns = dns)
        assertEquals("IPv4 无选项: 20 + 8", 28, IpPacketParser.udpPayloadOffset(v4, 4))
        assertArrayEquals("载荷必须正好是 DNS 消息", dns, v4.copyOfRange(28, v4.size))

        val v6 = udpV6Packet(dns = dns)
        assertEquals("IPv6: 40 + 8", 48, IpPacketParser.udpPayloadOffset(v6, 6))
        assertArrayEquals("载荷必须正好是 DNS 消息", dns, v6.copyOfRange(48, v6.size))
    }

    /** IPv4 带选项时 IHL > 5, 头长必须跟着变 —— 硬编码 20 会读到选项字节。 */
    @Test
    fun `ipv4 options extend the header so the payload offset follows`() {
        val dns = ByteArray(16)
        val v4 = udpV4Packet(ihlWords = 6, dns = dns) // 24 字节头
        assertEquals(24, IpPacketParser.ipHeaderLength(v4, 4))
        assertEquals(32, IpPacketParser.udpPayloadOffset(v4, 4))
    }

    @Test
    fun `unparsable headers make the offset minus one so the caller can drop the packet`() {
        assertEquals(-1, IpPacketParser.ipHeaderLength(ByteArray(10), 4)) // 装不下最小头
        assertEquals(-1, IpPacketParser.udpPayloadOffset(ByteArray(10), 4))
        assertEquals(-1, IpPacketParser.udpPayloadOffset(ByteArray(40), 6)) // 头刚好占满, 无 UDP 头
        assertEquals(-1, IpPacketParser.ipHeaderLength(udpV4Packet(5, ByteArray(4)), 5)) // 版本未知
    }

    // ---------------------------------------------------------------- 复用解析目标 (每包 0 分配)

    /** 旧的单参重载保持"每次新对象"语义 (测试/冷路径依赖它, 不能被复用槽污染)。 */
    @Test
    fun `the allocating overload returns a fresh instance per parse`() {
        IpPacketParser.newFrame()
        val bytes = ipv4With("10.0.0.2", "192.168.1.1")
        val first = IpPacketParser.parseIpv4Header(buffer(bytes))!!
        val second = IpPacketParser.parseIpv4Header(buffer(bytes))!!
        assertNotSame(first, second)
        assertEquals(first.srcLow, second.srcLow)
        assertEquals(first.payloadLength, second.payloadLength)
        assertArrayEquals(first.srcIp.address, second.srcIp.address)
    }

    /** 复用目标: 返回同一个实例, 且每个字段都与新分配的结果一致。 */
    @Test
    fun `parse into reuses the same instance and matches a fresh parse`() {
        IpPacketParser.newFrame()
        val target = IpPacketParser.newParseTarget()
        val bytes = ipv4With("10.0.0.2", "192.168.1.1")
        val fresh = IpPacketParser.parseIpv4Header(buffer(bytes))!!
        val reused = IpPacketParser.parseIpv4Header(buffer(bytes), target)!!

        assertSame(target, reused)
        assertEquals(fresh.protocol, reused.protocol)
        assertEquals(fresh.payloadStart, reused.payloadStart)
        assertEquals(fresh.payloadLength, reused.payloadLength)
        assertEquals(fresh.srcLow, reused.srcLow)
        assertEquals(fresh.dstLow, reused.dstLow)
        assertArrayEquals(fresh.srcIp.address, reused.srcIp.address)
        assertArrayEquals(fresh.dstIp.address, reused.dstIp.address)
    }

    /** 跨帧复用: 实例不变, 惰性地址缓存必须被清空而不是命中上一包。 */
    @Test
    fun `a reused target is rebound across frames and never serves the previous packet`() {
        IpPacketParser.newFrame()
        val target = IpPacketParser.newParseTarget()
        val first = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.2", "192.168.1.1")), target)!!
        // 先把两个地址都物化进缓存 (下面的断言必须证明它们被清掉, 而不是命中旧缓存)
        assertArrayEquals(InetAddress.getByName("10.0.0.2").address, first.srcIp.address)
        assertArrayEquals(InetAddress.getByName("192.168.1.1").address, first.dstIp.address)

        IpPacketParser.newFrame()
        val before = IpPacketParser.staleAddressReads()
        val second = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.9", "192.168.1.9")), target)!!
        assertSame(target, second)
        assertEquals(0x0A000009L, second.srcLow)
        assertArrayEquals(InetAddress.getByName("10.0.0.9").address, second.srcIp.address)
        assertArrayEquals(InetAddress.getByName("192.168.1.9").address, second.dstIp.address)
        // 重绑必须同时换上当前帧号: 否则之后每次读地址都会被误计成越帧读取 (哨兵变成噪声)
        assertEquals(before, IpPacketParser.staleAddressReads())
    }

    /** 同一个目标从 IPv4 切到 IPv6: dst 偏移 (4 vs 16) 必须跟着版本走。 */
    @Test
    fun `a reused target switches address families`() {
        IpPacketParser.newFrame()
        val target = IpPacketParser.newParseTarget()
        IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.2", "192.168.1.1")), target)!!
        val v6 = IpPacketParser.parseIpv6Header(buffer(ipv6With("2001:db8::1", "fd00::abcd:1234")), target)!!
        assertSame(target, v6)
        assertArrayEquals(InetAddress.getByName("2001:db8::1").address, v6.srcIp.address)
        // dst 偏移依赖版本: 版本没跟着换会读到源地址的后半段
        assertArrayEquals(InetAddress.getByName("fd00::abcd:1234").address, v6.dstIp.address)
    }

    /** 复用槽在新帧里尚未重填时, 读旧引用必须计失效 (代际哨兵对复用目标仍然有效)。 */
    @Test
    fun `reading a reused target after the frame ended is counted`() {
        IpPacketParser.newFrame()
        val target = IpPacketParser.newParseTarget()
        val parsed = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.2", "192.168.1.1")), target)!!
        assertArrayEquals(InetAddress.getByName("10.0.0.2").address, parsed.srcIp.address) // 同帧物化 src
        val before = IpPacketParser.staleAddressReads()

        IpPacketParser.newFrame() // 新帧, 槽尚未重填
        assertNotNull(parsed.dstIp) // dst 首次物化 → 越帧 → 计一次
        assertEquals(before + 1, IpPacketParser.staleAddressReads())
    }

    /** 解析失败: 目标必须失效并清缓存, 同一帧内读旧引用也要计数, 不能返回上一包的地址。 */
    @Test
    fun `a failed parse invalidates the reused target instead of leaving the previous packet`() {
        IpPacketParser.newFrame()
        val target = IpPacketParser.newParseTarget()
        val ok = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.2", "192.168.1.1")), target)!!
        assertArrayEquals(InetAddress.getByName("10.0.0.2").address, ok.srcIp.address)
        assertArrayEquals(InetAddress.getByName("192.168.1.1").address, ok.dstIp.address)
        val before = IpPacketParser.staleAddressReads()

        assertNull(IpPacketParser.parseIpv4Header(buffer(ByteArray(10)), target))
        assertNotNull(ok.srcIp)
        assertEquals(before + 1, IpPacketParser.staleAddressReads())
    }

    /**
     * OCR #28: 解析失败后 [IpPacketParser.ParsedPacket] 的**全部可读状态**都必须被毒化,
     * 而不只是"清缓存 + 置标志位"。旧实现里标志位只让哨兵 +1, `addressBytes` 仍从上一包遗留的
     * buffer/offset/version 读出**上一包的地址** (以及旧的 protocol/payload 区间/low32),
     * 与 `parseIpv4Header` 的 KDoc 承诺 "而不是静默返回上一个包的地址" 相反。
     *
     * 本用例钉住四点: ① src/dst 都不等于上一包; ② 每次读取仍计一次失效;
     * ③ 公共字段归零; ④ 有效重解析后复用槽恢复正常 (毒化不是永久失效)。
     */
    @Test
    fun `a failed parse poisons every readable field so a stale read cannot return the previous packet`() {
        IpPacketParser.newFrame()
        val target = IpPacketParser.newParseTarget()
        val previousSrc = InetAddress.getByName("10.0.0.2")
        val previousDst = InetAddress.getByName("192.168.1.1")
        val ok = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.2", "192.168.1.1")), target)!!
        // 先物化进缓存: 下面的断言必须同时证明"缓存被清"与"旧字节已不可读"
        assertArrayEquals(previousSrc.address, ok.srcIp.address)
        assertArrayEquals(previousDst.address, ok.dstIp.address)
        val before = IpPacketParser.staleAddressReads()

        assertNull(IpPacketParser.parseIpv4Header(buffer(ByteArray(10)), target))

        assertNotEquals(previousSrc, ok.srcIp)
        assertEquals(before + 1, IpPacketParser.staleAddressReads())
        assertNotEquals(previousDst, ok.dstIp)
        assertEquals(before + 2, IpPacketParser.staleAddressReads())

        // 公共字段同样不得再描述上一包
        assertEquals(0, ok.protocol)
        assertEquals(0, ok.payloadStart)
        assertEquals(0, ok.payloadLength)
        assertEquals(0L, ok.srcLow)
        assertEquals(0L, ok.dstLow)

        // 有效重解析后复用槽恢复正常, 且不再产生失效计数
        val next = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.9", "192.168.1.9")), target)!!
        assertSame(target, next)
        assertArrayEquals(InetAddress.getByName("10.0.0.9").address, next.srcIp.address)
        assertArrayEquals(InetAddress.getByName("192.168.1.9").address, next.dstIp.address)
        assertEquals(0x0A000009L, next.srcLow)
        assertEquals(0xC0A80109L, next.dstLow)
        assertEquals(before + 2, IpPacketParser.staleAddressReads())
    }

    /** 粘连包逐个解析进同一个目标: 每个包的结果只属于它自己 (与 drainPackets 的步进一致)。 */
    @Test
    fun `a reused target parses stitched packets one by one without cross contamination`() {
        IpPacketParser.newFrame()
        val target = IpPacketParser.newParseTarget()
        val a = ipv4With("10.0.0.2", "192.168.1.1")
        val b = ipv4With("10.0.0.9", "192.168.1.9")
        val buf = buffer(a + b)

        val first = IpPacketParser.parseIpv4Header(buf, target)!!
        assertEquals(0x0A000002L, first.srcLow)
        assertArrayEquals(InetAddress.getByName("10.0.0.2").address, first.srcIp.address)

        // drainPackets 就是这样按定界长度步进的
        buf.position(a.size)
        val second = IpPacketParser.parseIpv4Header(buf, target)!!
        assertSame(target, second)
        assertEquals(0x0A000009L, second.srcLow)
        assertArrayEquals(InetAddress.getByName("10.0.0.9").address, second.srcIp.address)
        assertArrayEquals(InetAddress.getByName("192.168.1.9").address, second.dstIp.address)
    }

    // ------------------------------------------------ 并发复用 (每线程一个目标)

    /**
     * ThreadLocal 契约的并发回归: 4 条 daemon 线程各持自己的复用目标, 交替解析 IPv4/IPv6 共 1000 次
     * (生产 `PacketProcessor.parseTarget` 正是 `ThreadLocal.withInitial { newParseTarget() }`)。
     *
     * 复用目标是**可变**对象: 一旦被两条线程共享, 一条线程就会读到另一条线程刚解析的包
     * (src/dst 串号)。
     * 本用例钉死三点:
     * ① 四个目标互不相同 (每线程一个, 不是全局单例);
     * ② 每次解析的 srcLow/dstLow 与**完整地址**都等于本线程自己的报文;
     * ③ 全程 [IpPacketParser.staleAddressReads] 不增长 (没有跨帧物化), 且没有线程抛异常。
     *
     * 全部等待有界: 启动闩 + 10s 结束闩 + 每线程 1s join; 不 sleep。
     */
    @Test
    fun `four threads reusing their own parse targets never see each other's packets`() {
        val threadCount = 4
        val iterations = 1000
        IpPacketParser.newFrame()
        val staleBefore = IpPacketParser.staleAddressReads()

        val targets = arrayOfNulls<IpPacketParser.ParsedPacket>(threadCount)
        val failures = List(threadCount) { mutableListOf<String>() }
        val errors = arrayOfNulls<Throwable>(threadCount)
        val start = CountDownLatch(1)
        val finished = CountDownLatch(threadCount)

        val workers =
            (0 until threadCount).map { index ->
                Thread({
                    try {
                        val target = IpPacketParser.newParseTarget()
                        targets[index] = target
                        start.await()
                        for (iteration in 0 until iterations) {
                            parseAndCheck(index, iteration, target, failures[index])
                        }
                    } catch (t: Throwable) {
                        errors[index] = t
                    } finally {
                        finished.countDown()
                    }
                }, "ip-parse-target-$index").apply { isDaemon = true }
            }

        workers.forEach { it.start() }
        start.countDown()

        val allFinished = finished.await(10, TimeUnit.SECONDS)
        workers.forEach { it.join(1000) }
        val stuck = workers.filter { it.isAlive }.map { it.name }
        assertTrue("解析线程未在 10s 内结束: $stuck", allFinished && stuck.isEmpty())

        val thrown = errors.filterNotNull()
        assertTrue("解析线程抛出异常: ${thrown.firstOrNull()}", thrown.isEmpty())

        for (index in 0 until threadCount) {
            assertNotNull("线程 $index 没拿到解析目标", targets[index])
            for (other in index + 1 until threadCount) {
                assertNotSame("线程 $index 与 $other 共用了同一个解析目标", targets[index], targets[other])
            }
        }

        val firstMismatch = failures.firstNotNullOfOrNull { it.firstOrNull() }
        if (firstMismatch != null) fail("复用目标串号: $firstMismatch")

        assertEquals("并发复用不得产生越帧读取", staleBefore, IpPacketParser.staleAddressReads())
    }

    /**
     * 一条线程的一轮: 奇偶交替 IPv4/IPv6, 逐字段比对。不一致只记录 (每线程前 10 条),
     * 不抛异常 —— 断言统一放在 join 之后, 失败信息才稳定可读。
     */
    private fun parseAndCheck(
        thread: Int,
        iteration: Int,
        target: IpPacketParser.ParsedPacket,
        failures: MutableList<String>,
    ) {
        val isIpv4 = iteration % 2 == 0
        val src = if (isIpv4) v4Address(thread, iteration, 1) else v6Address(thread, iteration, 1)
        val dst = if (isIpv4) v4Address(thread, iteration, 2) else v6Address(thread, iteration, 2)
        val packet = if (isIpv4) ipv4FromBytes(src, dst) else ipv6FromBytes(src, dst)
        val parsed =
            if (isIpv4) {
                IpPacketParser.parseIpv4Header(buffer(packet), target)
            } else {
                IpPacketParser.parseIpv6Header(buffer(packet), target)
            }

        val where = "线程 $thread 第 $iteration 轮"
        if (parsed == null) {
            recordFailure(failures, "$where 解析返回 null")
            return
        }
        if (parsed !== target) recordFailure(failures, "$where 没有写回复用目标")
        if (parsed.srcLow != low32(src)) {
            recordFailure(failures, "$where srcLow=${parsed.srcLow} 期望 ${low32(src)}")
        }
        if (parsed.dstLow != low32(dst)) {
            recordFailure(failures, "$where dstLow=${parsed.dstLow} 期望 ${low32(dst)}")
        }
        if (!parsed.srcIp.address.contentEquals(src)) {
            recordFailure(
                failures,
                "$where srcIp=${parsed.srcIp.hostAddress} 期望 ${InetAddress.getByAddress(src)}",
            )
        }
        if (!parsed.dstIp.address.contentEquals(dst)) {
            recordFailure(
                failures,
                "$where dstIp=${parsed.dstIp.hostAddress} 期望 ${InetAddress.getByAddress(dst)}",
            )
        }
    }

    /** 共享目标被误用时每条线程会产出成千上万条不一致, 只留前几条用于定位。 */
    private fun recordFailure(
        failures: MutableList<String>,
        message: String,
    ) {
        if (failures.size < MAX_REPORTED_FAILURES) failures += message
    }

    // ---------------------------------------------------------------- helpers

    /** IPv4 报文: 可变 IHL 的 IP 头 + 8 字节 UDP 头 + 载荷。 */
    private fun udpV4Packet(
        ihlWords: Int,
        dns: ByteArray,
    ): ByteArray {
        val ipHeaderLen = ihlWords * 4
        val total = ipHeaderLen + 8 + dns.size
        val head = ByteArray(ipHeaderLen)
        head[0] = (0x40 or ihlWords).toByte() // version=4 | IHL
        head[2] = (total shr 8).toByte()
        head[3] = total.toByte()
        head[9] = 17 // UDP
        return head + udpHeader(dns.size) + dns
    }

    /** IPv6 报文: 40 字节固定头 + 8 字节 UDP 头 + 载荷。 */
    private fun udpV6Packet(dns: ByteArray): ByteArray {
        val payloadLen = 8 + dns.size
        val head = ByteArray(40)
        head[0] = 0x60 // version=6
        head[4] = (payloadLen shr 8).toByte()
        head[5] = payloadLen.toByte()
        head[6] = 17 // next header = UDP
        head[7] = 64 // hop limit
        return head + udpHeader(dns.size) + dns
    }

    /** dstPort=53 是关键: 少跳这 8 字节时它会被对端当成 QDCOUNT。 */
    private fun udpHeader(payloadLen: Int): ByteArray {
        val udp = ByteArray(8)
        udp[0] = 0xC0.toByte()
        udp[1] = 0x00 // src 49152
        udp[2] = 0x00
        udp[3] = 53 // dst DNS
        val len = 8 + payloadLen
        udp[4] = (len shr 8).toByte()
        udp[5] = len.toByte()
        return udp
    }

    // ------------------------------------------------------------ connectionKey 零分配路径

    /**
     * 五元组 key 就是连接身份: 位布局一旦漂移, 回程数据会被投给别的连接 (或连接凭空消失)。
     * 这里用**独立于生产实现**的参考公式 (直接拼字节, 见 [referenceKey]) 锁定, 再显式断言
     * 两个地址各自取了哪 4 字节 —— 参考公式与生产实现同时改错才会漏过。
     */
    @Test
    fun `connection key layout is locked for IPv4 and IPv6`() {
        val v4src = InetAddress.getByName("10.0.0.2")
        val v4dst = InetAddress.getByName("192.168.1.1")
        assertEquals(0x0A000002L, IpPacketParser.addressLow32(v4src))
        assertEquals(0xC0A80101L, IpPacketParser.addressLow32(v4dst))
        assertEquals(
            referenceKey(v4src.address, v4dst.address, 12345, 80),
            IpPacketParser.connectionKey(v4src, v4dst, 12345, 80),
        )
        assertEquals(
            IpPacketParser.connectionKey(0x0A000002L, 0xC0A80101L, 12345, 80),
            IpPacketParser.connectionKey(v4src, v4dst, 12345, 80),
        )

        // IPv6 只取**后 4 字节** (历史行为, 不改成前 4 字节 —— 改了 key 就变)。
        val v6src = InetAddress.getByName("2001:db8::1")
        val v6dst = InetAddress.getByName("fd00::abcd:1234")
        assertEquals(0x00000001L, IpPacketParser.addressLow32(v6src))
        assertEquals(0xABCD1234L, IpPacketParser.addressLow32(v6dst))
        assertEquals(
            referenceKey(v6src.address, v6dst.address, 443, 54321),
            IpPacketParser.connectionKey(v6src, v6dst, 443, 54321),
        )
    }

    /** 直接从 buffer 绝对下标取低 32 位: IPv4 取 offset 起 4 字节, IPv6 取后 4 字节。 */
    @Test
    fun `address low32 from buffer matches the InetAddress version`() {
        val v4 = ipv4With("10.0.0.2", "192.168.1.1")
        assertEquals(0x0A000002L, IpPacketParser.addressLow32(buffer(v4), 4, 12))
        assertEquals(0xC0A80101L, IpPacketParser.addressLow32(buffer(v4), 4, 16))

        val v6 = ipv6With("2001:db8::1", "fd00::abcd:1234")
        assertEquals(0x00000001L, IpPacketParser.addressLow32(buffer(v6), 6, 8))
        assertEquals(0xABCD1234L, IpPacketParser.addressLow32(buffer(v6), 6, 24))
    }

    /** 解析出的 `srcLow`/`dstLow` 必须与逐字段算出的值一致 (零分配路径不许引入偏差)。 */
    @Test
    fun `parsed packet carries low32 values matching the addresses`() {
        val v4 = ipv4With("10.0.0.2", "192.168.1.1")
        val parsed4 = IpPacketParser.parseIpv4Header(buffer(v4))
        assertEquals(0x0A000002L, parsed4!!.srcLow)
        assertEquals(0xC0A80101L, parsed4.dstLow)
        assertEquals(IpPacketParser.addressLow32(parsed4.srcIp), parsed4.srcLow)

        val v6 = ipv6With("2001:db8::1", "fd00::abcd:1234")
        val parsed6 = IpPacketParser.parseIpv6Header(buffer(v6))
        assertEquals(0x00000001L, parsed6!!.srcLow)
        assertEquals(0xABCD1234L, parsed6.dstLow)
        assertEquals(IpPacketParser.addressLow32(parsed6.dstIp), parsed6.dstLow)
    }

    // ---------------------------------------------------------------- T-A05 惰性地址

    /**
     * T-A05: 地址改为惰性物化 (只记 buffer + **绝对下标**)。低 32 位对**不代表**完整地址对
     * (IPv6 的 key 只取后 4 字节), 所以两个地址族都要断言完整字节。
     */
    @Test
    fun `lazy addresses materialize the full address for both families`() {
        val parsed4 = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.2", "192.168.1.1")))!!
        assertArrayEquals(InetAddress.getByName("10.0.0.2").address, parsed4.srcIp.address)
        assertArrayEquals(InetAddress.getByName("192.168.1.1").address, parsed4.dstIp.address)

        val parsed6 = IpPacketParser.parseIpv6Header(buffer(ipv6With("2001:db8::1", "fd00::abcd:1234")))!!
        assertArrayEquals(InetAddress.getByName("2001:db8::1").address, parsed6.srcIp.address)
        assertArrayEquals(InetAddress.getByName("fd00::abcd:1234").address, parsed6.dstIp.address)
    }

    /**
     * 惰性地址用**绝对**下标, 与解析器推进的 `position` 无关: 同一个包放在缓冲区偏移 8 处
     * (粘连包/前缀场景) 必须读出同样的地址 —— 记下标而不是记 position 的自证点。
     */
    @Test
    fun `lazy addresses are correct at a non zero packet start offset`() {
        val buf = buffer(ByteArray(8) + ipv4With("10.0.0.2", "192.168.1.1"))
        buf.position(8)
        val parsed = IpPacketParser.parseIpv4Header(buf)!!
        assertArrayEquals(InetAddress.getByName("10.0.0.2").address, parsed.srcIp.address)
        assertArrayEquals(InetAddress.getByName("192.168.1.1").address, parsed.dstIp.address)
        assertEquals(0x0A000002L, parsed.srcLow)
    }

    /** 支付载荷长度必须相对本包起点计算; 粘连包偏移非 0 时旧实现会少算 packetStart 并截断载荷。 */
    @Test
    fun `ipv6 payload length is correct at a non zero packet start offset`() {
        val payload = ByteArray(8) { (it + 1).toByte() }
        val buf = buffer(ByteArray(8) + ipv6Packet(payload))
        buf.position(8)

        val parsed = IpPacketParser.parseIpv6Header(buf)!!
        assertEquals(payload.size, parsed.payloadLength)
        val actual = ByteArray(parsed.payloadLength)
        buf.duplicate().also { it.position(parsed.payloadStart) }.get(actual)
        assertArrayEquals(payload, actual)
    }

    /** 同上, 但带一个 8 字节 Hop-by-Hop 扩展头 (真正用 "payloadStart - 40" 会算出负/零载荷)。 */
    @Test
    fun `ipv6 payload length subtracts only the extension header`() {
        val payload = ByteArray(8) { (it + 3).toByte() }
        val ext = ByteArray(8)
        ext[0] = 6 // Next Header = TCP; length=0 → 8 字节
        val pkt = ipv6Packet(ext + payload)
        pkt[6] = 0 // 固定头的 Next Header = Hop-by-Hop
        val buf = buffer(ByteArray(8) + pkt)
        buf.position(8)

        val parsed = IpPacketParser.parseIpv6Header(buf)!!
        assertEquals(6, parsed.protocol)
        assertEquals(payload.size, parsed.payloadLength)
        val actual = ByteArray(parsed.payloadLength)
        buf.duplicate().also { it.position(parsed.payloadStart) }.get(actual)
        assertArrayEquals(payload, actual)
    }

    /**
     * T-A05 的核心不变量 (自证点): 惰性地址必须在**同一次 TUN read 的帧内**读完 —— 帧外 buffer
     * 已被下一包覆盖, 读到的会是一个"看起来合法"的脏地址 (比抛异常更危险)。用代际哨兵
     * ([IpPacketParser.newFrame] / [IpPacketParser.staleAddressReads]) 把这件事变成可断言的行为。
     */
    @Test
    fun `reading a lazy address after the frame ended is counted not silent`() {
        IpPacketParser.newFrame()
        val parsed = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.2", "192.168.1.1")))!!
        val before = IpPacketParser.staleAddressReads()

        // 同帧内物化: 不计失效
        assertArrayEquals(InetAddress.getByName("10.0.0.2").address, parsed.srcIp.address)
        assertEquals(before, IpPacketParser.staleAddressReads())

        // 新的一帧 (等价于 TUN 又读了一包) 之后, 新对象的地址照常物化、不计失效
        IpPacketParser.newFrame()
        val next = IpPacketParser.parseIpv4Header(buffer(ipv4With("10.0.0.3", "192.168.1.1")))!!
        assertNotNull(next.srcIp)
        assertEquals(before, IpPacketParser.staleAddressReads())

        // 越帧读**旧**对象 (dst 此时才首次物化) → 计一次失效, 且不抛异常
        assertNotNull(parsed.dstIp)
        assertEquals(before + 1, IpPacketParser.staleAddressReads())
    }

    /** 按 `ipPacketTotalLength` 步进走完整个缓冲区, 返回每个包的定界长度。 */
    private fun frameAll(buffer: ByteBuffer): List<Int> {
        val outerLimit = buffer.limit()
        val sizes = mutableListOf<Int>()
        var start = 0
        while (start < outerLimit) {
            val total = IpPacketParser.ipPacketTotalLength(buffer, start)
            assertTrue("无法在 offset=$start 定界 (limit=$outerLimit)", total > 0)
            assertTrue("包 $total 字节越过缓冲区末尾", start + total <= outerLimit)
            sizes += total
            start += total
        }
        return sizes
    }

    private fun buffer(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)

    private fun ipv4Packet(payload: ByteArray): ByteArray {
        val total = 20 + payload.size
        val head = ByteArray(20)
        head[0] = 0x45 // version=4, IHL=5
        head[2] = (total shr 8).toByte()
        head[3] = total.toByte()
        head[9] = 6 // TCP
        return head + payload
    }

    private fun ipv6Packet(payload: ByteArray): ByteArray {
        val head = ByteArray(40)
        head[0] = 0x60 // version=6
        head[4] = (payload.size shr 8).toByte()
        head[5] = payload.size.toByte()
        head[6] = 6 // next header = TCP
        head[7] = 64 // hop limit
        return head + payload
    }

    private fun ipv4With(
        src: String,
        dst: String,
    ): ByteArray {
        val pkt = ipv4Packet(ByteArray(8))
        System.arraycopy(InetAddress.getByName(src).address, 0, pkt, 12, 4)
        System.arraycopy(InetAddress.getByName(dst).address, 0, pkt, 16, 4)
        return pkt
    }

    private fun ipv6With(
        src: String,
        dst: String,
    ): ByteArray {
        val pkt = ipv6Packet(ByteArray(8))
        System.arraycopy(InetAddress.getByName(src).address, 0, pkt, 8, 16)
        System.arraycopy(InetAddress.getByName(dst).address, 0, pkt, 24, 16)
        return pkt
    }

    /** 线程/迭代唯一的 IPv4 地址 (tag 区分 src/dst), 用于断言结果没被别的线程覆盖。 */
    private fun v4Address(
        thread: Int,
        iteration: Int,
        tag: Int,
    ): ByteArray =
        byteArrayOf(
            10.toByte(),
            thread.toByte(),
            (((iteration shr 8) shl 4) or tag).toByte(),
            iteration.toByte(),
        )

    /** 同上, IPv6: 前 4 字节固定 2001:db8:, 其余字节随线程/迭代/tag 变化 (低 32 位也会变)。 */
    private fun v6Address(
        thread: Int,
        iteration: Int,
        tag: Int,
    ): ByteArray {
        val bytes = ByteArray(16)
        bytes[0] = 0x20
        bytes[1] = 0x01
        bytes[2] = 0x0d
        bytes[3] = 0xb8.toByte()
        bytes[4] = tag.toByte()
        bytes[5] = thread.toByte()
        bytes[6] = (iteration shr 8).toByte()
        bytes[7] = iteration.toByte()
        for (i in 8 until 16) bytes[i] = (thread * 97 + tag * 31 + i + iteration).toByte()
        return bytes
    }

    /** 参考口径的低 32 位: IPv4 取全 4 字节, IPv6 取后 4 字节 (与连接 key 的取样规则一致)。 */
    private fun low32(bytes: ByteArray): Long {
        val offset = bytes.size - 4
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }

    private fun ipv4FromBytes(
        src: ByteArray,
        dst: ByteArray,
    ): ByteArray {
        val pkt = ipv4Packet(ByteArray(8))
        System.arraycopy(src, 0, pkt, 12, 4)
        System.arraycopy(dst, 0, pkt, 16, 4)
        return pkt
    }

    private fun ipv6FromBytes(
        src: ByteArray,
        dst: ByteArray,
    ): ByteArray {
        val pkt = ipv6Packet(ByteArray(8))
        System.arraycopy(src, 0, pkt, 8, 16)
        System.arraycopy(dst, 0, pkt, 24, 16)
        return pkt
    }

    /**
     * **独立于生产实现**的参考公式: 低位取样 + 位布局按 `AGENTS.md`/历史实现写死。
     * IPv4 取 bytes[0..3]; IPv6 取 bytes[12..15]。
     */
    private fun referenceKey(
        src: ByteArray,
        dst: ByteArray,
        srcPort: Int,
        dstPort: Int,
    ): Long {
        fun low(b: ByteArray): Long {
            val off = if (b.size == 16) 12 else 0
            return ((b[off].toLong() and 0xFF) shl 24) or
                ((b[off + 1].toLong() and 0xFF) shl 16) or
                ((b[off + 2].toLong() and 0xFF) shl 8) or
                (b[off + 3].toLong() and 0xFF)
        }
        return (low(src) shl 48) xor (low(dst) shl 32) xor (srcPort.toLong() shl 16) xor dstPort.toLong()
    }

    private companion object {
        /** 每条线程最多记录的不一致条数 (共享目标时会产出成千上万条)。 */
        const val MAX_REPORTED_FAILURES = 10
    }
}
