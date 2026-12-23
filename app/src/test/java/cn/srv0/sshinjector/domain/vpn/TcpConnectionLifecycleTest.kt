package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import cn.srv0.sshinjector.testing.awaitUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * N1-05 连接表生命周期: `closeTcpConnection` / `reset` / `cleanupStaleConnections`。
 *
 * 四条不变量, 每条都对应一种真实故障形态:
 * 1. map 删除是 **identity remove** (两参) —— 同五元组"先关旧再建新"时, 单参 `remove(key)`
 *    会把新连接一并删掉, 后续包全部变成孤儿, 连接永久卡死;
 * 2. 陈旧清理只关 idle 连接且**幂等** —— 第二次不得再发 RST;
 * 3. 假 IP 引用与分类许可 **恰好释放一次** —— 多释放一次就吃掉别的连接的计数,
 *    映射/名额提前归零 (后续 CONNECT 全 0x03);
 * 4. `reset()` 必须唤醒停在回程窗口闸门上的发送线程 (否则线程永久搁浅, SshIoDispatcher
 *    耗尽后新连接全被拒), 且 `notifyBrowser=false` 不产生关闭包。
 *
 * 并发等待一律有界 (闩锁 / `awaitUntil` 截止时间), 注入线程为 daemon。
 */
class TcpConnectionLifecycleTest {
    private val clientIp = InetAddress.getByName("10.0.0.2")
    private val serverIp = InetAddress.getByName("93.184.216.34")
    private val srcPort = 41000
    private val dstPort = 443

    @Test
    fun `closing the old connection must not remove the new one with the same five tuple`() {
        val packets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(packets)
        // 同五元组的两代连接: fresh 是"close 旧 → 重建新"之后的那条, map 里只有它。
        val old = conn(1L, srcPort)
        val fresh = conn(2L, srcPort)
        assertEquals("same five tuple must produce the same key", old.key, fresh.key)
        sm.tcpConnections[old.key] = old
        sm.tcpConnections[fresh.key] = fresh

        sm.closeTcpConnection(old.key, old)

        assertEquals(TcpConnection.TcpState.Closed, old.state)
        assertSame(
            "identity remove must keep the rebuilt connection (single-arg remove(key) deletes it)",
            fresh,
            sm.tcpConnections[old.key],
        )
        assertEquals(
            "closing the old connection must not close the new one",
            TcpConnection.TcpState.SynSent,
            fresh.state,
        )
        assertEquals(1, sm.tcpConnections.size)
        assertEquals(1, packets.count(::isRst))
    }

    @Test
    fun `stale cleanup closes only idle connections and is idempotent`() {
        val packets = CopyOnWriteArrayList<ByteArray>()
        val sm = newStateMachine(packets)
        val idle = conn(1L, 41003)
        val busy = conn(2L, 41004)
        idle.lastActivity = System.currentTimeMillis() - 60_000
        busy.lastActivity = System.currentTimeMillis()
        sm.tcpConnections[idle.key] = idle
        sm.tcpConnections[busy.key] = busy

        sm.cleanupStaleConnections(timeoutMs = 1_000)

        assertEquals(TcpConnection.TcpState.Closed, idle.state)
        assertFalse("idle connection must be removed", sm.tcpConnections.containsKey(idle.key))
        assertSame("an active connection must survive the sweep", busy, sm.tcpConnections[busy.key])
        assertEquals(TcpConnection.TcpState.SynSent, busy.state)
        assertEquals(1, packets.count(::isRst))

        sm.cleanupStaleConnections(timeoutMs = 1_000)

        assertEquals("the second sweep must not emit another RST", 1, packets.count(::isRst))
        assertEquals(1, sm.tcpConnections.size)
    }

    @Test
    fun `stale cleanup releases the fake ip and the category permit exactly once`() {
        val packets = CopyOnWriteArrayList<ByteArray>()
        val dns = DnsInterceptor()
        val fakeIp = InetAddress.getByName("198.18.0.6")
        val ip = requireNotNull(fakeIp.hostAddress)
        dns.seedFakeIpMappingForTest(ip, "stale.test")
        val (sm, arbiter) = newResourceStateMachine(packets, dns)
        val uid = 10_001
        val stale = resourceConn(1L, 41001, fakeIp, uid)
        val live = resourceConn(2L, 41002, fakeIp, uid)
        assertTrue(sm.markEstablished(stale, SocketChannel.open()))
        assertTrue(sm.markEstablished(live, SocketChannel.open()))
        assertEquals(2, sm.fakeIpActiveConnCount(ip))
        assertEquals(2, arbiter.activeTotal())

        stale.lastActivity = System.currentTimeMillis() - 60_000
        live.lastActivity = System.currentTimeMillis()
        sm.tcpConnections[stale.key] = stale
        sm.tcpConnections[live.key] = live
        sm.cleanupStaleConnections(timeoutMs = 1_000)

        assertEquals(
            "one holder left: a double release would drop the live connection's reference",
            1,
            sm.fakeIpActiveConnCount(ip),
        )
        assertEquals(1, arbiter.activeTotal())
        assertEquals(1, arbiter.activeOfUid(uid))
        assertFalse(stale.categoryHeld)
        assertNotNull("the live connection still holds the mapping", dns.lookupDomain(ip))

        sm.cleanupStaleConnections(timeoutMs = 1_000)

        assertEquals("the second sweep must not release again", 1, sm.fakeIpActiveConnCount(ip))
        assertEquals(1, arbiter.activeTotal())

        sm.closeForTest(connSrcPort = 41002)
        assertEquals(0, sm.fakeIpActiveConnCount(ip))
        assertEquals(0, arbiter.activeTotal())
    }

    @Test
    fun `double close emits one close packet and releases each permit once`() {
        val packets = CopyOnWriteArrayList<ByteArray>()
        val dns = DnsInterceptor()
        val fakeIp = InetAddress.getByName("198.18.0.8")
        val ip = requireNotNull(fakeIp.hostAddress)
        dns.seedFakeIpMappingForTest(ip, "double-close.test")
        val (sm, arbiter) = newResourceStateMachine(packets, dns)
        val uid = 10_003
        val closing = resourceConn(1L, 41005, fakeIp, uid)
        val bystander = resourceConn(2L, 41006, fakeIp, uid)
        assertTrue(sm.markEstablished(closing, SocketChannel.open()))
        assertTrue(sm.markEstablished(bystander, SocketChannel.open()))
        sm.tcpConnections[closing.key] = closing
        sm.tcpConnections[bystander.key] = bystander
        assertEquals(2, sm.fakeIpActiveConnCount(ip))

        sm.closeTcpConnection(closing.key, closing)
        sm.closeTcpConnection(closing.key, closing)

        assertEquals("a second close must not emit a second close packet", 1, packets.count(::isRst))
        assertEquals(
            "a second release would take the bystander's fake ip reference",
            1,
            sm.fakeIpActiveConnCount(ip),
        )
        assertEquals(
            "a second release would take the bystander's category permit",
            1,
            arbiter.activeTotal(),
        )
        assertEquals(1, arbiter.activeOfUid(uid))
        assertFalse(closing.fakeIpAcquired)
        assertFalse(closing.categoryHeld)

        sm.closeForTest(connSrcPort = 41006)
        assertEquals(0, sm.fakeIpActiveConnCount(ip))
        assertEquals(0, arbiter.activeTotal())
    }

    @Test
    fun `reset unblocks a sender gated on the return window and clears the connection map`() {
        val server = FakeSocksServer()
        val plugin = FakeSocksPlugin(server.port)
        val packets = CopyOnWriteArrayList<ByteArray>()
        val tunnelManager = mock<TunnelManager>()
        whenever(tunnelManager.getActiveOrFallback()).thenReturn(plugin)
        val sm =
            TcpStateMachine(
                tunnelManager,
                { tunSinkOf { p -> packets.add(p) } },
                PacketStats(),
                SshIoDispatcher(),
            )
        try {
            sendSyn(sm)
            awaitUntil(5_000, "handshake must reach SYN-ACK") { packets.any(::isSynAck) }
            awaitUntil(5_000, "return callback must be registered") { plugin.tunCallback != null }
            awaitUntil(5_000, "local proxy must accept the connection") { server.accepted.get() >= 1 }
            val isn = readIsn(packets.first(::isSynAck))
            // 客户端通告窗口 = 0: 回程发送线程必须停在闸门上 (flowWaiters 是它停住的信号)
            sendAckWindow(sm, ack = isn + 1, window = 0)

            val callback = plugin.tunCallback!!
            val payload = ByteArray(500) { 9 }
            val done = CountDownLatch(1)
            val injector =
                Thread {
                    try {
                        callback.invoke(payload, 0, payload.size)
                    } finally {
                        done.countDown()
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
            awaitUntil(5_000, "sender must park on the flow gate") { sm.flowWaiters.get() > 0 }

            sm.reset()

            assertTrue("reset must wake the gated sender", done.await(5, TimeUnit.SECONDS))
            injector.join(3_000)
            assertFalse("gated sender thread must exit", injector.isAlive)
            assertTrue("reset must clear the connection map", sm.tcpConnections.isEmpty())
            assertTrue("reset closes with notifyBrowser=false: no RST may be written", packets.none(::isRst))
            assertTrue("the gated payload must not reach TUN", packets.none(::hasTcpPayload))
            assertNull("reset must unregister the return callback", plugin.tunCallback)
        } finally {
            server.close()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun conn(
        id: Long,
        fromPort: Int,
        dstIp: InetAddress = serverIp,
    ): TcpConnection =
        TcpConnection(
            id = id,
            srcIp = clientIp,
            dstIp = dstIp,
            srcPort = fromPort,
            dstPort = dstPort,
        )

    private fun resourceConn(
        id: Long,
        fromPort: Int,
        dstIp: InetAddress,
        uid: Int,
    ): TcpConnection =
        conn(id, fromPort, dstIp).apply {
            appUid = uid
            appCategory = AppCategory.BROWSER
        }

    private fun newStateMachine(
        packets: MutableList<ByteArray>,
        resource: ResourceContext? = null,
        dns: DnsInterceptor? = null,
    ): TcpStateMachine {
        val sm =
            TcpStateMachine(
                tunnelManager = mock<TunnelManager>(),
                tunWriterProvider = { tunSinkOf { p -> packets.add(p) } },
                stats = PacketStats(),
                sshIoDispatcher = SshIoDispatcher(),
                resource = resource,
            )
        if (dns != null) sm.setDnsInterceptor(dns)
        return sm
    }

    /** 带资源协作者的状态机: 分类配额与假 IP 的生命周期都走真实仲裁器。 */
    private fun newResourceStateMachine(
        packets: MutableList<ByteArray>,
        dns: DnsInterceptor,
    ): Pair<TcpStateMachine, ResourceArbiter> {
        val limits =
            ResourceLimits().also {
                it.apply(
                    tier = ResourceTier.CUSTOM,
                    limits = ResourceTier.DAY.preset().copy(maxConnections = 64),
                    quotas = ResourceTier.DAY.defaultQuotas(),
                )
            }
        val arbiter = ResourceArbiter(limits)
        val classifier = mock<AppCategoryClassifier>()
        whenever(classifier.classify(any())).thenReturn(AppCategory.BROWSER)
        val resource =
            ResourceContext(
                limits = limits,
                arbiter = arbiter,
                usage = mock(),
                classifier = classifier,
            )
        return newStateMachine(packets, resource = resource, dns = dns) to arbiter
    }

    private fun sendSyn(sm: TcpStateMachine) {
        val pkt = buildTcpPacket(flags = 0x02, seq = 12345, ack = 0)
        sm.processTcpPacket(
            ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN),
            IpPacketParser.ParsedPacket(clientIp, serverIp, 6, 0, pkt.size),
        )
    }

    private fun sendAckWindow(
        sm: TcpStateMachine,
        ack: Int,
        window: Int,
    ) {
        val pkt = buildTcpPacket(flags = 0x10, seq = 12346, ack = ack, window = window)
        sm.processTcpPacket(
            ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN),
            IpPacketParser.ParsedPacket(clientIp, serverIp, 6, 0, pkt.size),
        )
    }

    /** 纯 TCP 头 (无 IP 层), payloadStart = 0。 */
    private fun buildTcpPacket(
        flags: Int,
        seq: Int,
        ack: Int,
        window: Int = 65535,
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
                putShort(window.toShort())
                putShort(0)
                putShort(0)
            }.array()

    private fun ipHeaderLen(p: ByteArray): Int = if (p[0].toInt() shr 4 == 6) 40 else 20

    @Suppress("ktlint:standard:function-signature") // 单行签名 + 多行链式表达式: 两规则互斥
    private fun readIsn(synAck: ByteArray): Int =
        ByteBuffer.wrap(synAck, ipHeaderLen(synAck) + 4, 4).order(ByteOrder.BIG_ENDIAN).int

    private fun isSynAck(p: ByteArray): Boolean {
        val ipHeader = ipHeaderLen(p)
        return p.size >= ipHeader + 14 && (p[ipHeader + 13].toInt() and 0xFF) == 0x12
    }

    private fun isRst(p: ByteArray): Boolean {
        val ipHeader = ipHeaderLen(p)
        return p.size >= ipHeader + 14 && (p[ipHeader + 13].toInt() and 0x04) != 0
    }

    /** 有 TCP payload 的数据段 (排除 SYN/RST/FIN 与纯 ACK)。 */
    private fun hasTcpPayload(p: ByteArray): Boolean {
        val ipHeader = ipHeaderLen(p)
        if (p.size <= ipHeader + 20) return false
        val flags = p[ipHeader + 13].toInt() and 0xFF
        return flags and 0x07 == 0
    }
}
