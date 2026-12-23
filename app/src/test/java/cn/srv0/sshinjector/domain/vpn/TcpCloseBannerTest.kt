package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import cn.srv0.sshinjector.testing.FakeTunSink
import cn.srv0.sshinjector.testing.TcpStateMachineFixture
import cn.srv0.sshinjector.testing.awaitNever
import cn.srv0.sshinjector.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * F6 (关闭发 RST + 条目移除 + 同五元组可重建) 与 F8 (SYN-ACK 先于 banner 写入 TUN)。
 */
class TcpCloseBannerTest {
    private val fixture = TcpStateMachineFixture()
    private val clientIp = InetAddress.getByName("10.0.0.2")
    private val serverIp = InetAddress.getByName("93.184.216.34")
    private val srcPort = 41000
    private val dstPort = 443

    @After
    fun tearDown() {
        // 夹具自建的 SshIoDispatcher 随 close() 关闭; 各用例的假 SOCKS 服务端
        // (共享 FakeSocksServer) 已在用例自己的 finally 里先关掉, 所以这里的 reset()
        // 不会与仍活动的服务端线程抢跑。
        fixture.close()
    }

    @Test
    fun `socks connect refused sends RST and frees the5-tuple for retry (F6)`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val plugin = FakeSocksPlugin(closedPort)
        val sink = FakeTunSink()
        val sm = fixture.newStateMachine(plugin = plugin, tunSink = sink)

        sendSyn(sm)
        awaitUntil(description = "refused connect must emit RST within 5s") { sink.packets().any(::isRst) }
        // RST 先写 TUN、条目后从 map 删除 —— 不能把"看到关闭包"当作"条目已移除"。
        // 用 diagnostics 的连接数归零做可观测信号, 再发第二个 SYN (否则可能命中仍在的条目 → 假红)。
        awaitUntil(
            description = "connection entry must be removed after the close packet: ${sm.diagnostics()}",
        ) {
            connectionCount(sm) == 0
        }

        sink.clear()
        // 同五元组再来一个 SYN: 若条目未移除会走 existing 分支不再建连 → 不会有第二个 RST
        sendSyn(sm)
        awaitUntil(description = "entry must be removed so a new SYN rebuilds and re-emits RST") {
            sink.packets().any(::isRst)
        }
    }

    @Test
    fun `SYN-ACK is written to TUN before server banner (F8)`() {
        lateinit var plugin: FakeSocksPlugin
        val banner = "SSH-2.0-testserver\r\n".toByteArray()
        val server =
            FakeSocksServer(
                beforeConnectReply = {
                    // 模拟真实竞态: 回程 relay 已在跑, banner 先于 CONNECT 应答产生
                    plugin.tunCallback?.invoke(banner, 0, banner.size)
                },
            )
        plugin = FakeSocksPlugin(server.port)
        val sink = FakeTunSink()
        val sm = fixture.newStateMachine(plugin = plugin, tunSink = sink)

        try {
            sendSyn(sm)
            awaitUntil(description = "banner must reach TUN") { sink.packets().any(::containsBanner) }

            val packets = sink.packets()
            val first = packets.first()
            assertEquals("first TUN packet must be SYN-ACK, not banner", 0x12, first[33].toInt() and 0xFF)
            val bannerIdx = packets.indexOfFirst(::containsBanner)
            assertTrue("banner must be written after SYN-ACK", bannerIdx > 0)
            assertEquals("banner segment is a pure ACK+PSH payload", 0x18, packets[bannerIdx][33].toInt() and 0xFF)
        } finally {
            server.close()
        }
    }

    @Test
    fun `browser FIN closes without RST and frees the5-tuple (F6)`() {
        // 无脚本钩子需求: 共享 FakeSocksServer 的 awaitConnect 闩锁与断言口径一致。
        val server = FakeSocksServer()
        val plugin = FakeSocksPlugin(server.port)
        val sink = FakeTunSink()
        val sm = fixture.newStateMachine(plugin = plugin, tunSink = sink)

        try {
            sendSyn(sm)
            awaitUntil(description = "handshake must reach SYN-ACK") { sink.packets().any(::isSynAck) }
            assertTrue("server must receive CONNECT", server.awaitConnect(5, TimeUnit.SECONDS))

            sendFinAck(sm)
            val finAckMessage =
                "browser FIN must be acknowledged (ack covers the FIN's sequence number)," +
                    " otherwise the client stays in FIN_WAIT_1 and retransmits the FIN forever" +
                    " — each retransmit is a payload-less segment that lands in the orphan bucket"
            awaitUntil(description = finAckMessage) { sink.packets().any(::ackCoversFin) }
            awaitNever(300, "browser FIN must not be answered with RST") { sink.packets().any(::isRst) }
            assertTrue(
                "browser FIN must not be answered with RST (peer already closed)",
                sink.packets().none(::isRst),
            )

            sink.clear()
            sendSyn(sm)
            awaitUntil(description = "entry must be removed by FIN close") { sink.packets().any(::isSynAck) }
        } finally {
            server.close()
        }
    }

    @Test
    fun `remote clean EOF closes with FIN not RST and frees the5-tuple`() {
        // tunCallback 注册失败 → 走 socket relay fallback, remote EOF 才会经过
        // startRelayFromSocks 的 read==-1 路径 (directRelay 模式该循环根本不启动)
        val server = FakeSocksServer(bannerThenClose = true)
        val plugin =
            FakeSocksPlugin(
                server.port,
                registerTunCallbackThrows = IllegalStateException("tun callback disabled (fallback mode)"),
            )
        val sink = FakeTunSink()
        val sm = fixture.newStateMachine(plugin = plugin, tunSink = sink)

        try {
            sendSyn(sm)
            awaitUntil(description = "banner must reach TUN") { sink.packets().any(::containsBanner) }
            awaitUntil(description = "clean remote EOF must emit FIN+ACK") { sink.packets().any(::isFinAck) }
            assertTrue(
                "normal close must not emit RST (app would see ECONNRESET)",
                sink.packets().none(::isRst),
            )

            sink.clear()
            sendSyn(sm)
            awaitUntil(description = "entry must be removed so a new SYN rebuilds") {
                sink.packets().any(::isSynAck)
            }
        } finally {
            server.close()
        }
    }

    /**
     * 主回程走直通回调 (directRelay=true) 时 [TcpStateMachine] **不跑** startRelayFromSocks,
     * 因此收不到 read==-1。少了 registerTargetEofCallback 这根线, 远端的 clean EOF 就无处上报:
     * 要么等客户端下次上行失败才发 RST (对端看到 connection reset 而非正常收尾),
     * 要么挂到 300s 陈旧清理才被 RST。上面那条 fallback 用例测不到这条路径。
     */
    @Test
    fun `direct-relay path closes with FIN not RST when the remote ends cleanly`() {
        val server = FakeSocksServer()
        val plugin = FakeSocksPlugin(server.port)
        val sink = FakeTunSink()
        val sm = fixture.newStateMachine(plugin = plugin, tunSink = sink)

        try {
            sendSyn(sm)
            awaitUntil(description = "handshake must reach SYN-ACK") { sink.packets().any(::isSynAck) }
            awaitUntil(description = "direct-relay 模式必须注册远端 EOF 钩子") { plugin.targetEofCallback != null }

            val eof = plugin.targetEofCallback!!
            eof.invoke(TargetEof.REMOTE_CLEAN)
            awaitUntil(description = "clean remote EOF must emit FIN+ACK") { sink.packets().any(::isFinAck) }
            assertTrue("normal close must not emit RST (peer would see ECONNRESET)", sink.packets().none(::isRst))

            // 幂等: 关闭可能被多条路径并发触发 (远端 EOF / relay finally / 上行写失败),
            // closeTcpConnection 必须以 state==Closed 占位, 第二次不得再发关闭包、再计一次黑洞。
            val finCount = sink.packets().count(::isFinAck)
            eof.invoke(TargetEof.REMOTE_CLEAN)
            awaitNever(200, "closeTcpConnection must be idempotent") {
                sink.packets().count(::isFinAck) != finCount
            }
            assertEquals("closeTcpConnection must be idempotent", finCount, sink.packets().count(::isFinAck))

            sink.clear()
            sendSyn(sm)
            awaitUntil(description = "entry must be removed so a new SYN rebuilds") {
                sink.packets().any(::isSynAck)
            }
        } finally {
            server.close()
        }
    }

    /**
     * `TargetEof.LOCAL_ABORT` 是代理层"本栈主动关闭 / 回程异常"的出口:
     * Socks5Connection.close() 与 relay catch 分支都靠它把关闭原因传过来。
     * 误传 `REMOTE_CLEAN` 会把隧道侧的断开伪装成远端正常收尾 —— 截断的下载
     * 被浏览器当成正常结束静默接受, 或者反过来纯下行连接挂着等 300s 陈旧清理。
     */
    @Test
    fun `aborting through the eof hook emits RST not FIN`() {
        val server = FakeSocksServer()
        val plugin = FakeSocksPlugin(server.port)
        val sink = FakeTunSink()
        val sm = fixture.newStateMachine(plugin = plugin, tunSink = sink)

        try {
            sendSyn(sm)
            awaitUntil(description = "handshake must reach SYN-ACK") { sink.packets().any(::isSynAck) }
            awaitUntil(description = "direct-relay 模式必须注册远端 EOF 钩子") { plugin.targetEofCallback != null }

            plugin.targetEofCallback!!.invoke(TargetEof.LOCAL_ABORT)
            awaitUntil(description = "LOCAL_ABORT must emit RST") { sink.packets().any(::isRst) }
            assertTrue("LOCAL_ABORT must not emit FIN", sink.packets().none(::isFinAck))

            sink.clear()
            sendSyn(sm)
            awaitUntil(description = "entry must be removed so a new SYN rebuilds") {
                sink.packets().any(::isSynAck)
            }
        } finally {
            server.close()
        }
    }

    /**
     * `TargetEof.SESSION_LOST`: 通道 EOF 但所属 SSH 会话已经断了。
     *
     * 2026-11-29 真机现场: 一条 SSH 会话掉线让 10 条不同域名的连接在 4 秒内一起 close,
     * 旧实现把它们全记成 `远端正常关闭(clean EOF)` 并给客户端发 FIN —— 截断的下载被浏览器
     * 当正常结束, 日志里也看不出"是会话没了"。这类关闭必须发 RST, 并计入独立的
     * `会话断开关闭` (快照), 不再伪装成远端收尾。
     */
    @Test
    fun `session lost eof closes with RST and is counted separately`() {
        val server = FakeSocksServer()
        val plugin = FakeSocksPlugin(server.port)
        val sink = FakeTunSink()
        val sm = fixture.newStateMachine(plugin = plugin, tunSink = sink)

        try {
            sendSyn(sm)
            awaitUntil(description = "handshake must reach SYN-ACK") { sink.packets().any(::isSynAck) }
            awaitUntil(description = "direct-relay 模式必须注册远端 EOF 钩子") { plugin.targetEofCallback != null }

            plugin.targetEofCallback!!.invoke(TargetEof.SESSION_LOST)
            awaitUntil(description = "session lost must emit RST") { sink.packets().any(::isRst) }
            assertTrue(
                "session lost must NOT emit FIN (peer would treat a truncated transfer as a clean end)",
                sink.packets().none(::isFinAck),
            )
            assertTrue(
                "session-lost closes must be counted separately from clean EOF, was: ${sm.diagnostics()}",
                sm.diagnostics().contains("会话断开关闭 1"),
            )
        } finally {
            server.close()
        }
    }

    /**
     * F3: SYN-ACK 走**非阻塞** `TunSink.write` (队列满即丢)。旧实现无条件置 `synAckWritten`:
     * 写失败时客户端仍在 SYN_SENT, 而回程闸门以为它已收到 → banner 直写 TUN 被客户端丢弃,
     * `serverSeq` 却已推进, 本栈无重传 → 该段永久丢失, 连接卡到 300s 陈旧清理。
     *
     * 本用例锁死修复语义: 写失败 → 回程继续排队 (TUN 上一个字节都不出); SYN 重传补发成功
     * 之后才放行, 且顺序严格在 SYN-ACK 之后。
     */
    @Test
    fun `failed SYN-ACK write keeps the banner queued until SYN retransmit (F3)`() {
        lateinit var plugin: FakeSocksPlugin
        val banner = "SSH-2.0-testserver\r\n".toByteArray()
        val server =
            FakeSocksServer(
                beforeConnectReply = { plugin.tunCallback?.invoke(banner, 0, banner.size) },
            )
        plugin = FakeSocksPlugin(server.port)
        val tun = FakeTunSink()
        tun.failWritesWhen = ::isSynAck
        val sink = SynAckAttemptSink(tun, ::isSynAck)
        val sm = fixture.newStateMachine(plugin = plugin, tunSink = sink)

        try {
            sendSyn(sm)
            assertTrue(
                "SYN-ACK 写点必须真的被执行 (模拟 TUN 队列满)",
                sink.synAckAttempt.await(5, TimeUnit.SECONDS),
            )
            // 写失败不置 synAckWritten: banner 必须仍留在 pendingReturn, 不得写 TUN
            awaitNever(300, "failed SYN-ACK must keep return data queued") { tun.packets().any(::containsBanner) }
            assertTrue(
                "failed SYN-ACK must keep return data queued (nothing may precede the SYN-ACK)",
                tun.packets().none(::containsBanner),
            )

            // 客户端重传 SYN (同一 seq): 补发成功后才放行缓存, 且 banner 必须在 SYN-ACK 之后
            tun.failWritesWhen = null
            sendSyn(sm)
            awaitUntil(description = "retransmitted SYN must be answered") { tun.packets().any(::isSynAck) }
            awaitUntil(description = "queued banner must flush after a successful SYN-ACK") {
                tun.packets().any(::containsBanner)
            }
            val packets = tun.packets()
            val synAckIdx = packets.indexOfFirst(::isSynAck)
            val bannerIdx = packets.indexOfFirst(::containsBanner)
            assertTrue(
                "banner must be written after the SYN-ACK (synAck=$synAckIdx banner=$bannerIdx)",
                synAckIdx in 0 until bannerIdx,
            )
        } finally {
            server.close()
        }
    }

    /**
     * 全部纯谓词都按 **IP 版本**定位 TCP 字段: IPv4 用 IHL (带选项时不是 20), IPv6 用固定的
     * 40 字节头。它们是 F3 观测壳 (`failWritesWhen` / [SynAckAttemptSink]) 与关闭语义断言的判据:
     * 只读 `p[33]` 时 IPv6 永远判 false、IPv4 带选项时读到的是 ack 字段/选项字节。
     */
    @Test
    fun `pure predicates locate TCP fields by IP version`() {
        assertTrue("IPv4 SYN-ACK", isSynAck(ipv4TcpPacket(flags = 0x12)))
        assertTrue(
            "IPv4 SYN-ACK with a 4-byte option word: flags live at IHL*4 + 13, not 33",
            isSynAck(ipv4TcpPacket(flags = 0x12, ihlWords = 6)),
        )
        assertTrue("IPv6 SYN-ACK: flags live after the fixed 40-byte header", isSynAck(ipv6TcpPacket(flags = 0x12)))
        assertFalse("IPv4 PSH+ACK banner segment is not a SYN-ACK", isSynAck(ipv4TcpPacket(flags = 0x18)))
        assertFalse("IPv6 RST is not a SYN-ACK", isSynAck(ipv6TcpPacket(flags = 0x14)))

        assertTrue("IPv4 RST", isRst(ipv4TcpPacket(flags = 0x14)))
        assertTrue("IPv4 RST with options: flags at IHL*4 + 13", isRst(ipv4TcpPacket(flags = 0x14, ihlWords = 6)))
        assertTrue("IPv6 RST", isRst(ipv6TcpPacket(flags = 0x14)))
        assertFalse(
            "IPv4 with options: byte 33 is the ack field, not the flags byte",
            isRst(ipv4TcpPacket(flags = 0x10, ihlWords = 6, ack = 0x00040000L)),
        )
        assertFalse(
            "IPv6: byte 33 is inside the destination address, not the flags byte",
            isRst(ipv6TcpPacket(flags = 0x10).also { it[33] = 0x04 }),
        )
        assertFalse("truncated IPv4: flags byte missing", isRst(ipv4TcpPacket(flags = 0x14).copyOf(33)))

        assertTrue("IPv4 FIN+ACK", isFinAck(ipv4TcpPacket(flags = 0x11)))
        assertTrue("IPv4 FIN+ACK with options", isFinAck(ipv4TcpPacket(flags = 0x11, ihlWords = 6)))
        assertTrue("IPv6 FIN+ACK", isFinAck(ipv6TcpPacket(flags = 0x11)))
        assertFalse("FIN without ACK is not a FIN+ACK", isFinAck(ipv4TcpPacket(flags = 0x01)))
        assertFalse("IPv6 ACK-only is not a FIN+ACK", isFinAck(ipv6TcpPacket(flags = 0x10)))

        assertEquals("IPv4 ack number", 12347L, ackNumber(ipv4TcpPacket(flags = 0x10, ack = 12347)))
        assertEquals(
            "IPv4 with options: ack lives at IHL*4 + 8, not 28",
            12347L,
            ackNumber(ipv4TcpPacket(flags = 0x10, ihlWords = 6, ack = 12347)),
        )
        assertEquals(
            "IPv6: ack lives at 40 + 8, not inside the destination address",
            12347L,
            ackNumber(ipv6TcpPacket(flags = 0x10, ack = 12347)),
        )
        assertNull("truncated IPv4: ack field incomplete", ackNumber(ipv4TcpPacket(flags = 0x10).copyOf(31)))

        assertTrue("ackCoversFin on IPv6", ackCoversFin(ipv6TcpPacket(flags = 0x10, ack = 12347)))
        assertTrue(
            "ackCoversFin with IPv4 options",
            ackCoversFin(ipv4TcpPacket(flags = 0x10, ihlWords = 6, ack = 12347)),
        )
        assertFalse("ACK flag missing", ackCoversFin(ipv6TcpPacket(flags = 0x02, ack = 12347)))
        assertFalse("wrong ack number", ackCoversFin(ipv6TcpPacket(flags = 0x10, ack = 12346)))

        val banner = "SSH-2.0-testserver\r\n".toByteArray()
        assertTrue("IPv4 banner", containsBanner(ipv4TcpPacket(flags = 0x18, payload = banner)))
        assertTrue(
            "IPv4 with options: payload starts at IHL*4 + dataOffset*4",
            containsBanner(ipv4TcpPacket(flags = 0x18, ihlWords = 6, payload = banner)),
        )
        assertTrue(
            "TCP options move the payload start by dataOffset*4",
            containsBanner(ipv6TcpPacket(flags = 0x18, tcpOptionsWords = 1, payload = banner)),
        )
        assertTrue("IPv6 banner", containsBanner(ipv6TcpPacket(flags = 0x18, payload = banner)))
        assertFalse(
            "payload that is not the banner",
            containsBanner(ipv6TcpPacket(flags = 0x18, payload = "GET / HTTP/1.1\r\n".toByteArray())),
        )
        assertFalse("no payload (SYN-ACK)", containsBanner(ipv6TcpPacket(flags = 0x12)))

        val v4 = ipv4TcpPacket(flags = 0x12)
        assertFalse("truncated IPv4: flags byte missing", isSynAck(v4.copyOf(33)))
        assertFalse(
            "IPv4 IHL beyond the buffer must be rejected, not read out of bounds",
            isSynAck(v4.copyOf(24).also { it[0] = 0x4F.toByte() }),
        )
        assertFalse("truncated IPv6: shorter than the fixed header", isSynAck(ipv6TcpPacket(flags = 0x12).copyOf(39)))
        assertFalse("not an IP packet (version 0)", isSynAck(ByteArray(40)))
        assertFalse("empty packet", isSynAck(ByteArray(0)))
    }

    private fun sendSyn(sm: TcpStateMachine) {
        val pkt = buildTcpPacket(0x02, 12345, 0)
        sm.processTcpPacket(
            ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN),
            IpPacketParser.ParsedPacket(clientIp, serverIp, 6, 0, pkt.size),
        )
    }

    private fun sendFinAck(sm: TcpStateMachine) {
        val pkt = buildTcpPacket(0x11, 12346, 1)
        sm.processTcpPacket(
            ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN),
            IpPacketParser.ParsedPacket(clientIp, serverIp, 6, 0, pkt.size),
        )
    }

    private fun isRst(p: ByteArray): Boolean {
        val flagsOffset = tcpFlagsOffset(p) ?: return false
        return (p[flagsOffset].toInt() and 0x04) != 0
    }

    /**
     * 正常收尾必须是 **FIN + ACK**: 只查 FIN 位会让"FIN-only 却没确认客户端 FIN"也过 ——
     * 客户端会停在 FIN_WAIT_1 无限重传 FIN (每帧落进孤儿桶)。
     */
    private fun isFinAck(p: ByteArray): Boolean {
        val flagsOffset = tcpFlagsOffset(p) ?: return false
        return (p[flagsOffset].toInt() and 0x11) == 0x11
    }

    /** 从 `数据面诊断` 里取当前连接数 (`TCP 连接 N · …`); 文案解析失败直接 fail。 */
    private fun connectionCount(sm: TcpStateMachine): Int {
        val text = sm.diagnostics()
        val match = Regex("TCP 连接 (\\d+)").find(text)
        return requireNotNull(match) { "unparsable diagnostics: $text" }.groupValues[1].toInt()
    }

    /**
     * SYN-ACK 判定: 按 **IP 版本**定位 TCP flags (见 [tcpFlagsOffset])。这是 F3 观测壳
     * (`failWritesWhen` / [SynAckAttemptSink]) 的判据。
     */
    private fun isSynAck(p: ByteArray): Boolean {
        val flagsOffset = tcpFlagsOffset(p) ?: return false
        return (p[flagsOffset].toInt() and 0xFF) == 0x12
    }

    /**
     * TCP 头起始下标 = IP 头长: IPv4 用 IHL (**含选项**, 不是恒定 20), IPv6 固定 40 字节。
     * null = 非 IP / 缓冲区装不下 IP 头 / IPv4 IHL 非法。
     *
     * **已知局限**: IPv6 扩展头不展开 (本栈自产的回包由 [TcpPacketBuilder] 组出,
     * 从不带扩展头; 若将来带, 这里必须跟着 next-header 链走,
     * 否则所有 TCP 字段下标都会错)。
     */
    private fun tcpHeaderOffset(p: ByteArray): Int? {
        if (p.size < 20) return null
        val ipHeaderLen =
            when ((p[0].toInt() shr 4) and 0x0F) {
                4 -> (p[0].toInt() and 0x0F) * 4
                6 -> 40
                else -> return null
            }
        return if (ipHeaderLen in 20..p.size) ipHeaderLen else null
    }

    /**
     * TCP flags 字节的下标 = TCP 头 + 13 (头内 0 起算: 端口 4 + seq 4 + ack 4 + dataOffset 1)。
     * null = 非 IP / 头被截断 / IPv4 IHL 非法。
     */
    private fun tcpFlagsOffset(p: ByteArray): Int? {
        val tcpOffset = tcpHeaderOffset(p) ?: return null
        return if (p.size < tcpOffset + 14) null else tcpOffset + 13
    }

    /**
     * 本端回包的 ack 是否覆盖了客户端 FIN。
     * `sendSyn` 用 seq=12345 建链, SYN 占 1 → FIN 落在 12346, 覆盖它的 ack = 12347;
     * 没有载荷转发 (forwardedBytes=0), 所以 12347 是唯一正确值。
     */
    private fun ackCoversFin(p: ByteArray): Boolean {
        val flagsOffset = tcpFlagsOffset(p) ?: return false
        if ((p[flagsOffset].toInt() and 0x10) == 0) return false
        return ackNumber(p) == 12347L
    }

    /** TCP 头里的 ack 序号 (头内偏移 8..11); null = 非 IP / 头被截断 / IPv4 IHL 非法。 */
    private fun ackNumber(p: ByteArray): Long? {
        val tcpOffset = tcpHeaderOffset(p) ?: return null
        if (p.size < tcpOffset + 12) return null
        var v = 0L
        for (i in tcpOffset + 8 until tcpOffset + 12) v = (v shl 8) or (p[i].toLong() and 0xFF)
        return v
    }

    /** 载荷起点 = TCP 头 + dataOffset*4 (dataOffset = TCP 头第 13 字节的高 4 位, 可含选项)。 */
    private fun containsBanner(p: ByteArray): Boolean {
        val tcpOffset = tcpHeaderOffset(p) ?: return false
        if (p.size < tcpOffset + 13) return false
        val tcpHeaderLen = ((p[tcpOffset + 12].toInt() shr 4) and 0x0F) * 4
        if (tcpHeaderLen < 20) return false
        val payloadStart = tcpOffset + tcpHeaderLen
        if (payloadStart >= p.size) return false
        return String(p, payloadStart, p.size - payloadStart, Charsets.ISO_8859_1).startsWith("SSH-2.0")
    }

    /** 纯 TCP 头 (无 IP 层), payloadStart=0。 */
    private fun buildTcpPacket(
        flags: Int,
        seq: Int,
        ack: Int,
    ): ByteArray =
        ByteBuffer
            .allocate(20)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                putShort(srcPort.toShort())
                putShort(dstPort.toShort())
                putInt(seq)
                putInt(ack)
                putShort(((5 shl 12) or flags).toShort())
                putShort(65535.toShort())
                putShort(0)
                putShort(0)
            }.array()

    /**
     * 最小 IPv4 TCP 报文: [ihlWords] 个 32 位字的 IP 头 (可带选项) + TCP 头
     * ([tcpOptionsWords] 个选项字) + [payload]。
     */
    private fun ipv4TcpPacket(
        flags: Int,
        ihlWords: Int = 5,
        ack: Long = 0,
        tcpOptionsWords: Int = 0,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        val ipHeaderLen = ihlWords * 4
        val tcpHeaderLen = (5 + tcpOptionsWords) * 4
        val p = ByteArray(ipHeaderLen + tcpHeaderLen + payload.size)
        p[0] = ((4 shl 4) or ihlWords).toByte()
        p[2] = (p.size shr 8).toByte()
        p[3] = p.size.toByte()
        p[8] = 64 // TTL
        p[9] = 6 // protocol = TCP
        p[12] = 10 // 源地址 10.0.0.2
        p[15] = 2
        p[16] = 93 // 目的地址 93.184.216.34
        p[19] = 34
        writeTcpFields(p, ipHeaderLen, flags, ack, tcpOptionsWords, payload)
        return p
    }

    /**
     * 最小 IPv6 TCP 报文: 固定 40B 头 + TCP 头 ([tcpOptionsWords] 个选项字) + [payload],
     * 无扩展头。
     */
    private fun ipv6TcpPacket(
        flags: Int,
        ack: Long = 0,
        tcpOptionsWords: Int = 0,
        payload: ByteArray = ByteArray(0),
    ): ByteArray {
        val tcpHeaderLen = (5 + tcpOptionsWords) * 4
        val p = ByteArray(40 + tcpHeaderLen + payload.size)
        p[0] = 0x60 // version 6
        p[4] = ((p.size - 40) shr 8).toByte() // payload length 高位
        p[5] = (p.size - 40).toByte() // payload length = TCP 头 + 载荷
        p[6] = 6 // next header = TCP
        p[7] = 64 // hop limit
        writeTcpFields(p, 40, flags, ack, tcpOptionsWords, payload)
        return p
    }

    /** 写判定需要的 TCP 字段: dataOffset、flags、ack 序号与可选载荷 (端口/seq 保持 0)。 */
    @Suppress("LongParameterList") // 报文构造器: 字段逐一显式
    private fun writeTcpFields(
        p: ByteArray,
        tcpOffset: Int,
        flags: Int,
        ack: Long,
        tcpOptionsWords: Int,
        payload: ByteArray,
    ) {
        p[tcpOffset + 12] = ((5 + tcpOptionsWords) shl 4).toByte()
        p[tcpOffset + 13] = flags.toByte()
        p[tcpOffset + 8] = (ack ushr 24).toByte()
        p[tcpOffset + 9] = (ack ushr 16).toByte()
        p[tcpOffset + 10] = (ack ushr 8).toByte()
        p[tcpOffset + 11] = ack.toByte()
        payload.copyInto(p, tcpOffset + (5 + tcpOptionsWords) * 4)
    }

    /**
     * F3 观测壳: 捕获与 SYN-ACK 非阻塞 `write` 失败 (等价于 TunWriter 队列满) 全部委托给
     * [FakeTunSink] (`failWritesWhen`); 本地只保留 [synAckAttempt] 闩锁 —— FakeTunSink 只有
     * 写尝试计数, 没有可阻塞等待的信号, 而谓词契约要求无副作用, 不能在 `failWritesWhen`
     * 里 countDown。`writeBlocking` 同样走 FakeTunSink, 永远成功 —— 若实现错误地在 SYN-ACK
     * 写失败后仍然 flush, banner 会从阻塞写冒出来。
     */
    private class SynAckAttemptSink(
        private val delegate: FakeTunSink,
        private val isSynAck: (ByteArray) -> Boolean,
    ) : TunSink by delegate {
        val synAckAttempt = CountDownLatch(1)

        override fun write(data: ByteArray): Boolean {
            if (isSynAck(data)) synAckAttempt.countDown()
            return delegate.write(data)
        }
    }
}
