package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.InputStream
import java.io.OutputStream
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
 * 用假通道确定性复现: 第一次 read 返回 1 字节并把 `isConnected` 翻 false, 下一轮循环退出。
 */
class Socks5RelayExitTest {
    private lateinit var server: Socks5ProxyServer
    private var port = 0

    /** 只返回一个字节, 随后把自己标成"会话已断"。 */
    private class DyingTunnel : TunnelChannel {
        @Volatile private var connected = true
        private var sent = false

        override val inputStream: InputStream =
            object : InputStream() {
                override fun read(): Int = -1

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (sent) return 0
                    sent = true
                    b[off] = 0x42
                    connected = false // 会话掉线: 下一轮 while 条件为 false
                    return 1
                }
            }

        override val outputStream: OutputStream = OutputStream.nullOutputStream()

        override val isConnected: Boolean get() = connected

        // 关键: 会话已断, 关闭归因必须是 SESSION_LOST 而不是 LOCAL_ABORT
        override val transportAlive: Boolean = false

        override val sessionId: String = "S-test"

        override fun connect(timeoutMs: Int): Boolean = true

        override fun disconnect() {
            connected = false
        }
    }

    @Before
    fun setUp() =
        runBlocking {
            val factory = mock<SshChannelFactory>()
            whenever(factory.createDirectChannel(any(), any())).thenReturn(DyingTunnel())
            server = Socks5ProxyServer(factory, DnsInterceptor(), SshIoDispatcher())
            server.setExpectedAuth("testUser", "testPass")
            port = server.start(0, "127.0.0.1").getOrThrow()
        }

    @After
    fun tearDown() =
        runBlocking {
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
                // 等第一条回调 (有界): 用 latch 而不是 sleep 赌时序
                val deadline = System.currentTimeMillis() + 5_000
                while (count.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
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
