package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.testing.FakeTunnelChannel
import cn.srv0.sshinjector.testing.awaitUntil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel

/**
 * 回归: 远端 clean EOF 后必须先把 `pendingWrites` 里的回程写完再 close。
 *
 * 旧实现 `relayFromTarget` 在 `callback == null` (直连 SOCKS / 本地代理) 时把回程
 * `sendReply` 入队, 读到 -1 立刻 `close()` → 队列里剩下的字节被事件环 cancel 丢弃。
 * 现场形态: 无 Content-Length 的响应偶发整段丢失 (CI 上 `fetchExitIp` 读到 null)。
 *
 * 构造确定性: 回程 4MB + 客户端先不读 → EOF 时回程队列必然非空 (4MB 远大于内核缓冲)。
 * 旧实现只能收到内核缓冲里的那些字节 (本机实测 0.5~2.9MB, 随内核缓冲浮动), 新实现必须收到完整 4MB。
 *
 * "先不读"不用 sleep 赌时序: 有界等到回程已全部从隧道读入 (见 [returnBytesReadFromTunnel]),
 * 此刻客户端一个字节都没读, 队列必有积压; 旧实现 EOF 即 close 仍会确定性丢尾。
 *
 * 隧道替身用共享 harness 的 [FakeTunnelChannel]: `feed(4MB)` + `closeInput()`
 * 与旧局部替身的 `ByteArrayInputStream(payload)` 读语义一致 (读完即 EOF)。
 */
class Socks5EofFlushTest {
    private lateinit var server: Socks5ProxyServer
    private var port = 0

    private val payload = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }

    @Before
    fun setUp() =
        runBlocking {
            val tunnel = FakeTunnelChannel()
            // 回程一次性可读, 读完即 EOF (等价于 ByteArrayInputStream(payload))
            tunnel.feed(payload)
            tunnel.closeInput()
            val factory = mock<SshChannelFactory>()
            whenever(factory.createDirectChannel(any(), any())).thenReturn(tunnel)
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
    fun `full return payload is flushed before close after remote clean eof`() =
        runBlocking {
            val sock = SocketChannel.open()
            sock.configureBlocking(true)
            sock.connect(InetSocketAddress("127.0.0.1", port))
            try {
                handshakeAuthConnect(sock)
                // 请求内容不重要: 假隧道的 outputStream 只记录
                sock.write(ByteBuffer.wrap("GET / HTTP/1.1\r\nHost: echo.test\r\n\r\n".toByteArray()))
                // 先不读: 有界等待回程已全部从隧道读入 (4MB 远大于内核缓冲,
                // 所以 EOF 时刻队列必然还有积压 —— 正是旧实现丢尾的触发条件)。
                awaitUntil(10_000, "回程必须先全部读入 (下行累计 == 4MB) 再让客户端开始读") {
                    returnBytesReadFromTunnel() >= payload.size.toLong()
                }

                val got = readUntilEof(sock)
                assertEquals("远端 clean EOF 前必须把回程队列全部写完", payload.size, got.size)
                // 内容完整性: 首/中/尾各抽一段 (整段 4MB 比较没必要)
                assertRange(got, 0)
                assertRange(got, payload.size / 2)
                assertRange(got, payload.size - 256)
            } finally {
                sock.close()
            }
        }

    /**
     * 已从隧道读回的累计字节 = 活跃连接的「下行累计」([Socks5ProxyServer.diagnostics])
     * + 已关闭连接的会话下行累计 ([Socks5ProxyServer.totalDownBytes])。
     *
     * 加上已关闭的部分: 旧实现 EOF 即 close, 连接会从 diagnostics 里消失, 只看活跃值
     * 会把"队列被丢"伪装成一次等待超时; 用累计值则旧实现照样越过等待, 由字节数断言
     * 给出"只收到半截"的明确失败。
     */
    private fun returnBytesReadFromTunnel(): Long {
        val text = server.diagnostics()
        val match = Regex("下行累计 (\\d+)B").find(text)
        if (match == null) throw AssertionError("诊断串缺少『下行累计 NB』: $text")
        return server.totalDownBytes + match.groupValues[1].toLong()
    }

    private fun assertRange(
        got: ByteArray,
        from: Int,
    ) {
        for (i in from until (from + 256).coerceAtMost(got.size)) {
            assertEquals("byte $i", payload[i], got[i])
        }
    }

    private fun handshakeAuthConnect(sock: SocketChannel) {
        sock.write(ByteBuffer.wrap(byteArrayOf(0x05, 0x01, 0x02)))
        assertBytes(readN(sock, 2), byteArrayOf(0x05, 0x02))

        val user = "testUser".toByteArray()
        val pass = "testPass".toByteArray()
        val auth =
            ByteBuffer
                .allocate(3 + user.size + pass.size)
                .apply {
                    put(0x01).put(user.size.toByte()).put(user)
                    put(pass.size.toByte()).put(pass)
                }.array()
        sock.write(ByteBuffer.wrap(auth))
        assertBytes(readN(sock, 2), byteArrayOf(0x01, 0x00))

        val connect =
            ByteBuffer
                .allocate(10)
                .apply {
                    put(0x05).put(0x01).put(0x00).put(0x01)
                    put(1).put(2).put(3).put(4)
                    put(0x00).put(0x50)
                }.array()
        sock.write(ByteBuffer.wrap(connect))
        val success = readN(sock, 10)
        assertEquals("CONNECT rep", 0x00, success[1].toInt() and 0xFF)
    }

    private fun assertBytes(
        got: ByteArray,
        expected: ByteArray,
    ) {
        assertEquals(expected.size, got.size)
        for (i in expected.indices) {
            assertEquals("byte $i", expected[i].toInt() and 0xFF, got[i].toInt() and 0xFF)
        }
    }

    private fun readN(
        sock: SocketChannel,
        n: Int,
    ): ByteArray {
        val buf = ByteBuffer.allocate(n)
        val deadline = System.currentTimeMillis() + 10_000
        while (buf.hasRemaining()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("read timeout at ${buf.position()}/$n")
            val r = sock.read(buf)
            if (r < 0) throw AssertionError("EOF at ${buf.position()}/$n")
        }
        return buf.array()
    }

    /** 读到 EOF; 有界等待, 避免回归时挂住 CI。 */
    private fun readUntilEof(sock: SocketChannel): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteBuffer.allocate(65536)
        val deadline = System.currentTimeMillis() + 20_000
        while (true) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("read timeout, got ${out.size()}B")
            buf.clear()
            val r = sock.read(buf)
            if (r < 0) break
            if (r > 0) out.write(buf.array(), 0, r)
        }
        return out.toByteArray()
    }
}
