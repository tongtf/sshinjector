package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import cn.srv0.sshinjector.testing.FakeTunnelChannel
import cn.srv0.sshinjector.testing.awaitCount
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 审计 P1-5 (2026-11-30): 会话在**两次回程迭代之间**掉线时, `while (isConnected && Relaying)`
 * 条件直接为 false 退出, 既不触发 read==-1 也不抛异常 —— 必须补一次 TargetEof 上报,
 * 否则连接挂到 300s 且不发 FIN/RST。
 *
 * 用共享 harness 的 [FakeTunnelChannel] 确定性复现: CONNECT 成功应答已到 (= connect() 已返回)
 * 之后把通道标成断开 (`connected = false`), 再灌一个字节让可能已阻塞在 read 上的回程完成本轮
 * read; 无论与回程线程怎样交错, 下一轮 while 条件必为 false, 走的都是"迭代之间退出"那条分支。
 * `transportAlive = false` 固定为"会话已断", 所以关闭归因必须是 SESSION_LOST。
 */
class Socks5RelayExitTest {
    private lateinit var server: Socks5ProxyServer
    private lateinit var tunnel: FakeTunnelChannel
    private var port = 0

    @Before
    fun setUp() =
        runBlocking {
            tunnel = FakeTunnelChannel(sessionId = "S-test", transportAliveInitially = false)
            val factory = mock<SshChannelFactory>()
            whenever(factory.createDirectChannel(any(), any())).thenReturn(tunnel)
            server = Socks5ProxyServer(factory, DnsInterceptor(), SshIoDispatcher())
            server.setExpectedAuth("testUser", "testPass")
            port = server.start(0, "127.0.0.1").getOrThrow()
        }

    @After
    fun tearDown() =
        runBlocking {
            tunnel.closeInput()
            server.stop()
        }

    @Test
    fun `session dying between iterations reports SESSION_LOST exactly once`() =
        runBlocking {
            val sock = SocketChannel.open()
            sock.configureBlocking(true)
            sock.connect(InetSocketAddress("127.0.0.1", port))
            val callbackCount = CountDownLatch(2)
            val count = AtomicInteger(0)
            val reported = AtomicReference<TargetEof?>(null)
            try {
                handshakeAuth(sock)
                // 回调键 = 客户端这条连接的**本地端口** (生产里由 TcpStateMachine 在 SYN 时注册)
                server.registerTargetEofCallback(
                    sock.socket().localPort,
                ) { eof ->
                    reported.set(eof)
                    count.incrementAndGet()
                    callbackCount.countDown()
                }
                sendConnect(sock, "1.2.3.4", 80)
                // 读到 CONNECT 成功应答 = onTargetConnected 已跑完 = connect() 早已返回 true。
                // 在这之前改通道状态会让 connect() 直接失败, 根本进不了中继。
                readN(sock, 10)
                // 会话在两次回程迭代之间掉线: isConnected 翻 false。不走 disconnect(), 因为它
                // 同时关闭回程输入, read 会返回 -1, 走的就是 EOF 分支而不是本用例要锁的"条件退出"。
                tunnel.connected = false
                // 让可能已阻塞在 read 上的回程完成一次 read 后再判条件 (没有数据它只会一直等)。
                tunnel.feed(byteArrayOf(0x42))
                // 有界等待第一条回调; 超时会带上实际值 fail, 不 sleep 赌时序。
                awaitCount(
                    expected = 1,
                    description = "会话掉线退出循环后必须上报 TargetEof (否则挂到 300s)",
                ) { count.get() }
                assertEquals(
                    "会话掉线退出循环后必须上报 TargetEof (否则挂到 300s)",
                    1,
                    count.get(),
                )
                assertEquals(
                    "会话已断 → SESSION_LOST (RST), 不能伪装成 LOCAL_ABORT/REMOTE_CLEAN",
                    TargetEof.SESSION_LOST,
                    reported.get(),
                )
                // exactly-once: 500ms 内不得再触发第二次 (remove-and-invoke 的原子性)
                assertFalse("TargetEof 上报必须恰好一次", callbackCount.await(500, TimeUnit.MILLISECONDS))
                assertEquals("重复上报会让同一条连接被关两次/计两次会话断开", 1, count.get())
            } finally {
                sock.close()
            }
        }

    private fun handshakeAuth(sock: SocketChannel) {
        sock.write(ByteBuffer.wrap(byteArrayOf(0x05, 0x01, 0x02)))
        readN(sock, 2)
        val user = "testUser".toByteArray()
        val pass = "testPass".toByteArray()
        val auth =
            ByteBuffer.allocate(3 + user.size + pass.size).apply {
                put(0x01)
                put(user.size.toByte())
                put(user)
                put(pass.size.toByte())
                put(pass)
                flip()
            }
        sock.write(auth)
        readN(sock, 2)
    }

    private fun sendConnect(
        sock: SocketChannel,
        host: String,
        targetPort: Int,
    ) {
        val ip = host.split('.').map { it.toInt().toByte() }.toByteArray()
        val req =
            ByteBuffer.allocate(10).apply {
                put(0x05)
                put(0x01)
                put(0x00)
                put(0x01)
                put(ip)
                putShort(targetPort.toShort())
                flip()
            }
        sock.write(req)
    }

    private fun readN(
        sock: SocketChannel,
        n: Int,
    ) {
        val buf = ByteBuffer.allocate(n)
        while (buf.hasRemaining()) {
            if (sock.read(buf) < 0) break
        }
    }
}
