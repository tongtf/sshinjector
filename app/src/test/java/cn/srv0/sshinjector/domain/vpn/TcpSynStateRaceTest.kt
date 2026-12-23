package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.testing.FakeTunSink
import cn.srv0.sshinjector.testing.TcpStateMachineFixture
import cn.srv0.sshinjector.testing.awaitLatch
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.whenever
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 所有跨线程等待的上界: 与仓库其它并发用例的 5s 纪律一致。 */
private const val TIMEOUT_MS = 5_000L
private const val TIMEOUT_SECONDS = 5L

/**
 * 3.2 (2026-12-23 并发评审): SYN 路径曾在 `createTcpConnection` 之后**不持 `conn` 锁**把 state
 * 写回 `SynSent`, 与 [TcpStateMachine.closeTcpConnection] 置 `Closed` 形成覆写竞态
 * (`reset()` / 客户端 RST 并发时): "Closed 是终态"被打破, 之后 [TcpStateMachine.markEstablished]
 * 的 Closed 复查形同虚设。
 *
 * 这里用**确定性**交错而不是压力测试: 假 [AppUidResolver] 在 `request()` 里先报"已到达"、再卡在
 * 闩锁上 —— 这一刻连接**已入表**而 state 尚未写入 (生产顺序如此), 测试线程于是走真实关闭路径
 * 把 state 置 `Closed`, 再放行 SYN 线程。修复后 SYN 线程必须在锁内看到 Closed 并放弃建连;
 * 修复前它会把 state 覆写回 `SynSent` (用例必红)。
 *
 * 另用闩锁堵住 `tunnelManager.getActiveOrFallback()`: 若握手协程被错误启动, 它会停在那里
 * (于是 `scope` 的子协程数可被确定性地断言), 也防止它把连接再关一次而掩盖现场。
 * 全部等待有界 (5s), 不 sleep。
 */
class TcpSynStateRaceTest {
    private val fixture = TcpStateMachineFixture()
    private val clientIp = InetAddress.getByName("10.0.0.2")
    private val serverIp = InetAddress.getByName("93.184.216.34")
    private val srcPort = 41000
    private val dstPort = 443

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `a SYN racing with close must not revive the connection`() {
        val resolver = GatedUidResolver()
        val sink = FakeTunSink()
        val tunnelGate = CountDownLatch(1)
        val sm = fixture.newStateMachine(tunSink = sink, appUidResolver = resolver)
        whenever(fixture.tunnelManager.getActiveOrFallback()).thenAnswer {
            tunnelGate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            null
        }

        val worker = startSyn(sm, seq = 12345)
        try {
            awaitLatch(resolver.entered, TIMEOUT_MS, "SYN 路径必须停在 uid 反查 (连接已入表、state 未写)")
            val conn = sm.tcpConnections.values.single()

            // 竞态的另一半: reset / 客户端 RST 在 state 写入之前走真实关闭路径。
            sm.closeTcpConnection(conn.key, conn, notifyBrowser = false)
            assertEquals("关闭路径必须先把连接置 Closed", TcpConnection.TcpState.Closed, conn.state)

            resolver.release.countDown()
            worker.join(TIMEOUT_MS)
            assertFalse("SYN 处理线程必须收尾", worker.isAlive)

            assertEquals(
                "Closed 是终态: 竞态的 SYN 不得把 state 写回 SynSent",
                TcpConnection.TcpState.Closed,
                conn.state,
            )
            assertNull("已关闭的连接不得登记通道", conn.socksChannel)
            assertEquals("不得组 SYN-ACK", -1L, conn.synAckSeq)
            assertFalse("不得发布 SYN-ACK 已写出", conn.synAckWritten)
            assertTrue("不得向 TUN 写任何包 (实际 ${sink.packetCount})", sink.packets().isEmpty())
            assertEquals(
                "已关闭的连接不得再启动握手协程",
                0,
                sm.scope.coroutineContext[Job]!!
                    .children
                    .count(),
            )
        } finally {
            resolver.release.countDown()
            tunnelGate.countDown()
            worker.join(TIMEOUT_MS)
        }
    }

    @Test
    fun `a rebuilt connection closed during creation must not start the handshake`() {
        val resolver = GatedUidResolver()
        val sink = FakeTunSink()
        val tunnelGate = CountDownLatch(1)
        val sm = fixture.newStateMachine(tunSink = sink, appUidResolver = resolver)
        whenever(fixture.tunnelManager.getActiveOrFallback()).thenAnswer {
            tunnelGate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            null
        }
        // 同五元组的旧连接: browserSeq 与新 SYN 不同 → 走"旧状态整体作废 + 重建"分支。
        val old = TcpConnection(id = 1L, srcIp = clientIp, dstIp = serverIp, srcPort = srcPort, dstPort = dstPort)
        old.browserSeq = 111L
        sm.tcpConnections[old.key] = old

        val worker = startSyn(sm, seq = 222)
        try {
            awaitLatch(resolver.entered, TIMEOUT_MS, "重建分支必须在 uid 反查处暂停")
            assertEquals("旧连接必须已被关闭", TcpConnection.TcpState.Closed, old.state)
            val fresh = sm.tcpConnections.values.single()

            sm.closeTcpConnection(fresh.key, fresh, notifyBrowser = false)
            resolver.release.countDown()
            worker.join(TIMEOUT_MS)
            assertFalse("SYN 处理线程必须收尾", worker.isAlive)

            assertEquals("已关闭的新连接不得被启动握手", TcpConnection.TcpState.Closed, fresh.state)
            assertEquals(
                "不得启动握手协程",
                0,
                sm.scope.coroutineContext[Job]!!
                    .children
                    .count(),
            )
            assertTrue("不得向 TUN 写任何包 (实际 ${sink.packetCount})", sink.packets().isEmpty())
        } finally {
            resolver.release.countDown()
            tunnelGate.countDown()
            worker.join(TIMEOUT_MS)
        }
    }

    @Test
    fun `a SYN on a live connection still starts the handshake`() {
        val resolver = GatedUidResolver()
        val tunnelEntered = CountDownLatch(1)
        val tunnelGate = CountDownLatch(1)
        val sm = fixture.newStateMachine(appUidResolver = resolver)
        whenever(fixture.tunnelManager.getActiveOrFallback()).thenAnswer {
            tunnelEntered.countDown()
            tunnelGate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            null
        }

        val worker = startSyn(sm, seq = 333)
        try {
            awaitLatch(resolver.entered, TIMEOUT_MS, "SYN 路径必须停在 uid 反查")
            val conn = sm.tcpConnections.values.single()
            resolver.release.countDown()

            awaitLatch(tunnelEntered, TIMEOUT_MS, "正常 SYN 必须启动握手并读取隧道插件")
            assertEquals(
                "正常 SYN 的既有语义不变: 建连期间连接处于 SynSent",
                TcpConnection.TcpState.SynSent,
                conn.state,
            )
        } finally {
            resolver.release.countDown()
            tunnelGate.countDown()
            worker.join(TIMEOUT_MS)
        }
    }

    /** SYN 线程: 纯 TCP 头 (无 IP 层, payloadStart = 0) + 同包解析结果。 */
    private fun startSyn(
        sm: TcpStateMachine,
        seq: Int,
    ): Thread =
        Thread {
            val pkt =
                ByteBuffer
                    .allocate(20)
                    .order(ByteOrder.BIG_ENDIAN)
                    .apply {
                        putShort(srcPort.toShort())
                        putShort(dstPort.toShort())
                        putInt(seq)
                        putInt(0)
                        putShort(((5 shl 12) or 0x02).toShort())
                        putShort(65535.toShort())
                        putShort(0)
                        putShort(0)
                    }.array()
            sm.processTcpPacket(
                ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN),
                IpPacketParser.ParsedPacket(clientIp, serverIp, 6, 0, pkt.size),
            )
        }.apply {
            isDaemon = true
            start()
        }

    /**
     * 假反查器: [request] 先归零 [entered] (连接此时已入表), 再卡在 [release] 上。
     * 生产实现只入队, 这里的阻塞仅用于把 SYN 路径钉在"入表之后、state 写入之前"。
     */
    private class GatedUidResolver : AppUidResolver {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun request(
            srcIp: ByteArray,
            srcPort: Int,
            dstIp: ByteArray,
            dstPort: Int,
        ): UidRequest {
            entered.countDown()
            release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            return UidRequest.completed(AppUidResolver.NO_UID)
        }

        override fun diagnostics(): String = "gated"
    }
}
