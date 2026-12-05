package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelConfig
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * F6 (关闭发 RST + 条目移除 + 同五元组可重建) 与 F8 (SYN-ACK 先于 banner 写入 TUN)。
 */
class TcpCloseBannerTest {
    private val clientIp = InetAddress.getByName("10.0.0.2")
    private val serverIp = InetAddress.getByName("93.184.216.34")
    private val srcPort = 41000
    private val dstPort = 443

    @Test
    fun `socks connect refused sends RST and frees the5-tuple for retry (F6)`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val plugin = FakeSocksPlugin(closedPort)
        val tunPackets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(plugin, tunPackets)

        sendSyn(sm)
        assertTrue("refused connect must emit RST within 5s", awaitUntil { tunPackets.any(::isRst) })
        // RST 先写 TUN、条目后从 map 删除 —— 不能把"看到关闭包"当作"条目已移除"。
        // 用 diagnostics 的连接数归零做可观测信号, 再发第二个 SYN (否则可能命中仍在的条目 → 假红)。
        assertTrue(
            "connection entry must be removed after the close packet: ${sm.diagnostics()}",
            awaitUntil { connectionCount(sm) == 0 },
        )

        tunPackets.clear()
        // 同五元组再来一个 SYN: 若条目未移除会走 existing 分支不再建连 → 不会有第二个 RST
        sendSyn(sm)
        assertTrue(
            "entry must be removed so a new SYN rebuilds and re-emits RST",
            awaitUntil { tunPackets.any(::isRst) },
        )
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
        val tunPackets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(plugin, tunPackets)

        try {
            sendSyn(sm)
            assertTrue("banner must reach TUN", awaitUntil { tunPackets.any(::containsBanner) })

            val first = tunPackets.first()
            assertEquals("first TUN packet must be SYN-ACK, not banner", 0x12, first[33].toInt() and 0xFF)
            val bannerIdx = tunPackets.indexOfFirst(::containsBanner)
            assertTrue("banner must be written after SYN-ACK", bannerIdx > 0)
            assertEquals("banner segment is a pure ACK+PSH payload", 0x18, tunPackets[bannerIdx][33].toInt() and 0xFF)
        } finally {
            server.close()
        }
    }

    @Test
    fun `browser FIN closes without RST and frees the5-tuple (F6)`() {
        val server = FakeSocksServer()
        val plugin = FakeSocksPlugin(server.port)
        val tunPackets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(plugin, tunPackets)

        try {
            sendSyn(sm)
            assertTrue("handshake must reach SYN-ACK", awaitUntil { tunPackets.any(::isSynAck) })
            assertTrue("server must receive CONNECT", server.awaitConnect(5, TimeUnit.SECONDS))

            sendFinAck(sm)
            assertTrue(
                "browser FIN must be acknowledged (ack covers the FIN's sequence number)," +
                    " otherwise the client stays in FIN_WAIT_1 and retransmits the FIN forever" +
                    " — each retransmit is a payload-less segment that lands in the orphan bucket",
                awaitUntil { tunPackets.any(::ackCoversFin) },
            )
            Thread.sleep(300)
            assertTrue(
                "browser FIN must not be answered with RST (peer already closed)",
                tunPackets.none(::isRst),
            )

            tunPackets.clear()
            sendSyn(sm)
            assertTrue("entry must be removed by FIN close", awaitUntil { tunPackets.any(::isSynAck) })
        } finally {
            server.close()
        }
    }

    @Test
    fun `remote clean EOF closes with FIN not RST and frees the5-tuple`() {
        // tunCallback 注册失败 → 走 socket relay fallback, remote EOF 才会经过
        // startRelayFromSocks 的 read==-1 路径 (directRelay 模式该循环根本不启动)
        val server = FakeSocksServer(bannerThenClose = true)
        val plugin = FakeSocksPlugin(server.port, failTunCallback = true)
        val tunPackets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(plugin, tunPackets)

        try {
            sendSyn(sm)
            assertTrue("banner must reach TUN", awaitUntil { tunPackets.any(::containsBanner) })
            assertTrue("clean remote EOF must emit FIN+ACK", awaitUntil { tunPackets.any(::isFinAck) })
            assertTrue(
                "normal close must not emit RST (app would see ECONNRESET)",
                tunPackets.none(::isRst),
            )

            tunPackets.clear()
            sendSyn(sm)
            assertTrue(
                "entry must be removed so a new SYN rebuilds",
                awaitUntil { tunPackets.any(::isSynAck) },
            )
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
        val tunPackets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(plugin, tunPackets)

        try {
            sendSyn(sm)
            assertTrue("handshake must reach SYN-ACK", awaitUntil { tunPackets.any(::isSynAck) })
            assertTrue(
                "direct-relay 模式必须注册远端 EOF 钩子",
                awaitUntil { plugin.targetEofCallback != null },
            )

            val eof = plugin.targetEofCallback!!
            eof.invoke(TargetEof.REMOTE_CLEAN)
            assertTrue("clean remote EOF must emit FIN+ACK", awaitUntil { tunPackets.any(::isFinAck) })
            assertTrue("normal close must not emit RST (peer would see ECONNRESET)", tunPackets.none(::isRst))

            // 幂等: 关闭可能被多条路径并发触发 (远端 EOF / relay finally / 上行写失败),
            // closeTcpConnection 必须以 state==Closed 占位, 第二次不得再发关闭包、再计一次黑洞。
            val finCount = tunPackets.count(::isFinAck)
            eof.invoke(TargetEof.REMOTE_CLEAN)
            Thread.sleep(200)
            assertEquals("closeTcpConnection must be idempotent", finCount, tunPackets.count(::isFinAck))

            tunPackets.clear()
            sendSyn(sm)
            assertTrue(
                "entry must be removed so a new SYN rebuilds",
                awaitUntil { tunPackets.any(::isSynAck) },
            )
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
        val tunPackets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(plugin, tunPackets)

        try {
            sendSyn(sm)
            assertTrue("handshake must reach SYN-ACK", awaitUntil { tunPackets.any(::isSynAck) })
            assertTrue(
                "direct-relay 模式必须注册远端 EOF 钩子",
                awaitUntil { plugin.targetEofCallback != null },
            )

            plugin.targetEofCallback!!.invoke(TargetEof.LOCAL_ABORT)
            assertTrue("LOCAL_ABORT must emit RST", awaitUntil { tunPackets.any(::isRst) })
            assertTrue("LOCAL_ABORT must not emit FIN", tunPackets.none(::isFinAck))

            tunPackets.clear()
            sendSyn(sm)
            assertTrue(
                "entry must be removed so a new SYN rebuilds",
                awaitUntil { tunPackets.any(::isSynAck) },
            )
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
        val tunPackets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(plugin, tunPackets)

        try {
            sendSyn(sm)
            assertTrue("handshake must reach SYN-ACK", awaitUntil { tunPackets.any(::isSynAck) })
            assertTrue(
                "direct-relay 模式必须注册远端 EOF 钩子",
                awaitUntil { plugin.targetEofCallback != null },
            )

            plugin.targetEofCallback!!.invoke(TargetEof.SESSION_LOST)
            assertTrue("session lost must emit RST", awaitUntil { tunPackets.any(::isRst) })
            assertTrue(
                "session lost must NOT emit FIN (peer would treat a truncated transfer as a clean end)",
                tunPackets.none(::isFinAck),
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
        val tunPackets = CopyOnWriteArrayList<ByteArray>()
        val sink = SynAckDroppingSink(tunPackets)
        val sm = newStateMachine(plugin, tunPackets, sink)

        try {
            sendSyn(sm)
            assertTrue(
                "SYN-ACK 写点必须真的被执行 (模拟 TUN 队列满)",
                sink.synAckAttempt.await(5, TimeUnit.SECONDS),
            )
            // 写失败不置 synAckWritten: banner 必须仍留在 pendingReturn, 不得写 TUN
            Thread.sleep(300)
            assertTrue(
                "failed SYN-ACK must keep return data queued (nothing may precede the SYN-ACK)",
                tunPackets.none(::containsBanner),
            )

            // 客户端重传 SYN (同一 seq): 补发成功后才放行缓存, 且 banner 必须在 SYN-ACK 之后
            sink.dropSynAck = false
            sendSyn(sm)
            assertTrue("retransmitted SYN must be answered", awaitUntil { tunPackets.any(::isSynAck) })
            assertTrue(
                "queued banner must flush after a successful SYN-ACK",
                awaitUntil { tunPackets.any(::containsBanner) },
            )
            val synAckIdx = tunPackets.indexOfFirst(::isSynAck)
            val bannerIdx = tunPackets.indexOfFirst(::containsBanner)
            assertTrue(
                "banner must be written after the SYN-ACK (synAck=$synAckIdx banner=$bannerIdx)",
                synAckIdx in 0 until bannerIdx,
            )
        } finally {
            server.close()
        }
    }

    private fun newStateMachine(
        plugin: TunnelPlugin,
        tunPackets: CopyOnWriteArrayList<ByteArray>,
        sink: TunSink? = null,
    ): TcpStateMachine {
        val tunnelManager = mock<TunnelManager>()
        whenever(tunnelManager.getActiveOrFallback()).thenReturn(plugin)
        return TcpStateMachine(
            tunnelManager,
            { sink ?: tunSinkOf { p: ByteArray -> tunPackets.add(p) } },
            PacketStats(),
            SshIoDispatcher(),
        )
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

    private fun isRst(p: ByteArray) = p.size >= 34 && (p[33].toInt() and 0x04) != 0

    /**
     * 正常收尾必须是 **FIN + ACK**: 只查 FIN 位会让"FIN-only 却没确认客户端 FIN"也过 ——
     * 客户端会停在 FIN_WAIT_1 无限重传 FIN (每帧落进孤儿桶)。
     */
    private fun isFinAck(p: ByteArray) = p.size >= 34 && (p[33].toInt() and 0x11) == 0x11

    /** 从 `数据面诊断` 里取当前连接数 (`TCP 连接 N · …`); 文案解析失败直接 fail。 */
    private fun connectionCount(sm: TcpStateMachine): Int {
        val text = sm.diagnostics()
        val match = Regex("TCP 连接 (\\d+)").find(text)
        return requireNotNull(match) { "unparsable diagnostics: $text" }.groupValues[1].toInt()
    }

    private fun isSynAck(p: ByteArray) = p.size >= 34 && (p[33].toInt() and 0xFF) == 0x12

    /**
     * 本端回包的 ack 是否覆盖了客户端 FIN。
     * `sendSyn` 用 seq=12345 建链, SYN 占 1 → FIN 落在 12346, 覆盖它的 ack = 12347;
     * 没有载荷转发 (forwardedBytes=0), 所以 12347 是唯一正确值。
     */
    private fun ackCoversFin(p: ByteArray): Boolean {
        if (p.size < 34) return false
        if ((p[33].toInt() and 0x10) == 0) return false
        return ackNumber(p) == 12347L
    }

    private fun ackNumber(p: ByteArray): Long {
        var v = 0L
        for (i in 28..31) v = (v shl 8) or (p[i].toLong() and 0xFF)
        return v
    }

    private fun containsBanner(p: ByteArray): Boolean {
        if (p.size <= 40) return false
        return String(p, 40, p.size - 40, Charsets.ISO_8859_1).startsWith("SSH-2.0")
    }

    private fun awaitUntil(
        timeoutMs: Long = 5000,
        cond: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(20)
        }
        return cond()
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

    /** 最小可用 SOCKS5 服务端: 用户名/密码认证 + CONNECT, 支持多连接。 */
    private class FakeSocksServer(
        private val beforeConnectReply: (() -> Unit)? = null,
        private val bannerThenClose: Boolean = false,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int get() = serverSocket.localPort
        private val connectLatch = CountDownLatch(1)
        private val banner = "SSH-2.0-testserver\r\n".toByteArray()

        fun awaitConnect(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = connectLatch.await(timeout, unit)

        init {
            Thread {
                try {
                    while (true) {
                        handle(serverSocket.accept())
                    }
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        private fun handle(s: Socket) {
            try {
                s.soTimeout = 5000
                val inp = s.getInputStream()
                val out = s.getOutputStream()

                // 方法选择: VER NM METHODS...
                inp.read()
                val nm = inp.read()
                repeat(nm) { inp.read() }
                out.write(byteArrayOf(0x05, 0x02))
                out.flush()

                // RFC 1929 认证
                inp.read()
                val ul = inp.read()
                repeat(ul) { inp.read() }
                val pl = inp.read()
                repeat(pl) { inp.read() }
                out.write(byteArrayOf(0x01, 0x00))
                out.flush()

                // CONNECT: VER CMD RSV ATYP ADDR PORT
                inp.read()
                inp.read()
                inp.read()
                when (inp.read()) {
                    0x01 -> repeat(6) { inp.read() }
                    0x04 -> repeat(18) { inp.read() }
                    0x03 -> {
                        val l = inp.read()
                        repeat(l + 2) { inp.read() }
                    }
                    else -> return
                }
                connectLatch.countDown()
                beforeConnectReply?.invoke()
                out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
                if (bannerThenClose) {
                    // 正常收尾: 回一段数据后主动 FIN — 触发 startRelayFromSocks 的
                    // cleanEof 路径, 断言回给浏览器的是 FIN 而不是 RST
                    out.write(banner)
                    out.flush()
                    return
                }
                while (inp.read() != -1) {
                    // 消费浏览器→服务端数据直到对端关闭
                }
            } catch (_: Exception) {
            } finally {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
        }

        override fun close() {
            try {
                serverSocket.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * F3 替身: SYN-ACK 的非阻塞 `write` 失败 (等价于 TunWriter 队列满), 其余包照常记录。
     * `writeBlocking` 永远成功 —— 若实现错误地在 SYN-ACK 写失败后仍然 flush, banner 会从这里冒出。
     */
    private class SynAckDroppingSink(
        private val captured: MutableList<ByteArray>,
    ) : TunSink {
        @Volatile var dropSynAck: Boolean = true
        val synAckAttempt = CountDownLatch(1)

        override fun write(data: ByteArray): Boolean {
            if (isSynAck(data)) {
                synAckAttempt.countDown()
                if (dropSynAck) return false
            }
            captured.add(data)
            return true
        }

        override fun writeBlocking(data: ByteArray): Boolean {
            captured.add(data)
            return true
        }

        private fun isSynAck(data: ByteArray): Boolean {
            if (data.isEmpty()) return false
            val ipHeader = if ((data[0].toInt() shr 4) == 6) 40 else 20
            return data.size > ipHeader + 13 && (data[ipHeader + 13].toInt() and 0xFF) == 0x12
        }
    }

    private class FakeSocksPlugin(
        override val localSocksPort: Int,
        private val failTunCallback: Boolean = false,
    ) : TunnelPlugin {
        @Volatile var tunCallback: ((ByteArray, Int, Int) -> Unit)? = null

        /** 远端结束钩子 (形参 = 关闭归因), 见 [TunnelPlugin.registerTargetEofCallback]。 */
        @Volatile var targetEofCallback: ((TargetEof) -> Unit)? = null

        override val id = "fake-socks"
        override val socksAuth: Pair<String, String> = "user" to "pass"

        override suspend fun connect(config: TunnelConfig): Result<Unit> = Result.success(Unit)

        override suspend fun disconnect() = Unit

        override fun registerTunCallback(
            clientPort: Int,
            callback: (ByteArray, Int, Int) -> Unit,
        ) {
            if (failTunCallback) error("tun callback disabled (fallback mode)")
            tunCallback = callback
        }

        override fun removeTunCallback(clientPort: Int) {
            tunCallback = null
        }

        override fun registerTargetEofCallback(
            clientPort: Int,
            callback: (TargetEof) -> Unit,
        ) {
            targetEofCallback = callback
        }

        override fun removeTargetEofCallback(clientPort: Int) {
            targetEofCallback = null
        }
    }
}
