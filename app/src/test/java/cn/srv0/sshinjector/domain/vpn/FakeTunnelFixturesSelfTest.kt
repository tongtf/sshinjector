package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.testing.awaitUntil
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [FakeSocksServer] 的观测/控制点自测: [FakeSocksServer.awaitConnect] (成功 + 超时)、
 * [FakeSocksServer.received] 字节记账、[FakeSocksServer.stallConnectReply] 门控与
 * [FakeSocksServer.releaseConnectReply] 放行、应答前钩子与 banner-then-close、
 * 以及默认 (不 stall / 无钩子 / 不主动关闭) 立即应答。
 *
 * [FakeSocksPlugin] 的控制点自测: 默认记录回调、配置的注册失败被抛出、
 * 失败时回调字段保持原值。
 *
 * 全部等待有界: socket `soTimeout` + latch/轮询 deadline, 不 sleep 赌时序。
 */
class FakeTunnelFixturesSelfTest {
    @Test
    fun `awaitConnect returns true once CONNECT arrives`() {
        val server = FakeSocksServer()
        try {
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                socket.socksHandshake()
                assertFalse("CONNECT 尚未发出", server.awaitConnect(0, TimeUnit.MILLISECONDS))
                socket.sendConnectRequest()
                assertTrue(server.awaitConnect(5, TimeUnit.SECONDS))
                assertEquals(1, server.accepted.get())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `awaitConnect times out when no CONNECT arrives`() {
        val server = FakeSocksServer()
        try {
            assertFalse(server.awaitConnect(50, TimeUnit.MILLISECONDS))
        } finally {
            server.close()
        }
    }

    @Test
    fun `received counts upstream bytes after the CONNECT reply`() {
        val server = FakeSocksServer()
        try {
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                socket.socksHandshake()
                socket.sendConnectRequest()
                assertTrue(server.awaitConnect(5, TimeUnit.SECONDS))
                readConnectReply(socket.getInputStream())
                assertEquals("握手字节不得计入上行", 0L, server.received())

                val payload = ByteArray(4096) { (it and 0xFF).toByte() }
                socket.getOutputStream().write(payload)
                socket.getOutputStream().flush()
                awaitUntil(5_000, "服务端必须收到全部上行字节") { server.received() >= payload.size }
                assertEquals(payload.size.toLong(), server.received())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `stalled connect reply is withheld until released`() {
        val server = FakeSocksServer()
        try {
            server.stallConnectReply = true
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                socket.socksHandshake()
                socket.sendConnectRequest()
                // 闩锁在应答之前释放: stall 只挡应答, 不挡 "CONNECT 已到达" 的观测。
                assertTrue(server.awaitConnect(5, TimeUnit.SECONDS))

                socket.soTimeout = STALL_PROBE_TIMEOUT_MS
                val withheld =
                    try {
                        socket.getInputStream().read()
                        false
                    } catch (_: SocketTimeoutException) {
                        true
                    }
                assertTrue("stall 期间不得回 CONNECT success", withheld)

                server.releaseConnectReply()
                server.releaseConnectReply() // 幂等
                socket.soTimeout = SOCKET_TIMEOUT_MS
                readConnectReply(socket.getInputStream())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `default server replies to CONNECT immediately`() {
        val server = FakeSocksServer()
        try {
            assertFalse("默认不 stall", server.stallConnectReply)
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                socket.socksHandshake()
                socket.sendConnectRequest()
                readConnectReply(socket.getInputStream())

                // 默认不 banner-then-close: 应答之后既没有 banner 也没有 EOF, 连接保持打开。
                socket.soTimeout = STALL_PROBE_TIMEOUT_MS
                val unexpected =
                    try {
                        socket.getInputStream().read()
                        true
                    } catch (_: SocketTimeoutException) {
                        false
                    }
                assertFalse("默认语义: 应答后不得写 banner 或主动关闭", unexpected)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `beforeConnectReply runs before the CONNECT reply is written`() {
        val hookEntered = CountDownLatch(1)
        val hookGate = CountDownLatch(1)
        val server =
            FakeSocksServer(
                beforeConnectReply = {
                    hookEntered.countDown()
                    hookGate.await(5, TimeUnit.SECONDS)
                },
            )
        try {
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                socket.socksHandshake()
                socket.sendConnectRequest()
                assertTrue("钩子必须在 CONNECT 解析后执行", hookEntered.await(5, TimeUnit.SECONDS))

                socket.soTimeout = STALL_PROBE_TIMEOUT_MS
                val replyWithheld =
                    try {
                        socket.getInputStream().read()
                        false
                    } catch (_: SocketTimeoutException) {
                        true
                    }
                assertTrue("钩子未返回前不得写 CONNECT 应答", replyWithheld)

                hookGate.countDown()
                socket.soTimeout = SOCKET_TIMEOUT_MS
                readConnectReply(socket.getInputStream())
            }
        } finally {
            // 断言失败时也别让处理线程等满 5s
            hookGate.countDown()
            server.close()
        }
    }

    @Test
    fun `bannerThenClose sends the banner after the reply and then EOF`() {
        val expected = "SSH-2.0-testserver\r\n".toByteArray()
        val server = FakeSocksServer(bannerThenClose = true)
        try {
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                socket.socksHandshake()
                socket.sendConnectRequest()
                readConnectReply(socket.getInputStream())

                val actual = ByteArray(expected.size)
                readFully(socket.getInputStream(), actual)
                assertArrayEquals("banner 必须在应答之后完整送达", expected, actual)
                assertEquals("banner 之后必须是 clean EOF", -1, socket.getInputStream().read())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `FakeSocksPlugin records the tun callback by default`() {
        val plugin = FakeSocksPlugin(0)
        var deliveredData: ByteArray? = null
        var deliveredOffset = -1
        var deliveredLength = -1
        val callback: (ByteArray, Int, Int) -> Unit = { data, offset, length ->
            deliveredData = data
            deliveredOffset = offset
            deliveredLength = length
        }

        plugin.registerTunCallback(4321, callback)

        assertSame("默认必须原样记录回调", callback, plugin.tunCallback)
        val payload = byteArrayOf(1, 2, 3, 4)
        plugin.tunCallback?.invoke(payload, 1, 2)
        assertSame(payload, deliveredData)
        assertEquals(1, deliveredOffset)
        assertEquals(2, deliveredLength)
    }

    @Test
    fun `FakeSocksPlugin throws the configured failure from registerTunCallback`() {
        val failure = IllegalStateException("tun callback disabled (fallback mode)")
        val plugin = FakeSocksPlugin(0, registerTunCallbackThrows = failure)

        val thrown =
            assertThrows(IllegalStateException::class.java) {
                plugin.registerTunCallback(4321) { _, _, _ -> }
            }

        assertSame("必须抛出配置的同一个异常实例", failure, thrown)
        assertNull("失败时不得记录回调", plugin.tunCallback)
    }

    @Test
    fun `FakeSocksPlugin leaves an existing tun callback untouched when registration fails`() {
        val existing: (ByteArray, Int, Int) -> Unit = { _, _, _ -> }
        val plugin = FakeSocksPlugin(0, registerTunCallbackThrows = IllegalArgumentException("boom"))
        plugin.tunCallback = existing

        assertThrows(IllegalArgumentException::class.java) {
            plugin.registerTunCallback(4321) { _, _, _ -> }
        }

        assertSame("失败不得改写已有回调", existing, plugin.tunCallback)
    }

    /** 方法选择 (服务端固定回用户名/密码认证) + RFC 1929 认证。 */
    private fun Socket.socksHandshake() {
        val inp = getInputStream()
        val out = getOutputStream()

        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val method = ByteArray(2)
        readFully(inp, method)
        assertEquals(0x05, method[0].toInt())
        assertEquals(0x02, method[1].toInt())

        val user = "user".toByteArray()
        val pass = "pass".toByteArray()
        out.write(byteArrayOf(0x01, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass)
        out.flush()
        val auth = ByteArray(2)
        readFully(inp, auth)
        assertEquals(0x01, auth[0].toInt())
        assertEquals(0x00, auth[1].toInt())
    }

    /** CONNECT 127.0.0.1:80 (IPv4 ATYP)。 */
    private fun Socket.sendConnectRequest() {
        val out = getOutputStream()
        out.write(byteArrayOf(0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, 0x00, 0x50))
        out.flush()
    }

    /** CONNECT 应答: VER REP RSV ATYP BND.ADDR BND.PORT (10 字节)。 */
    private fun readConnectReply(inp: InputStream) {
        val reply = ByteArray(10)
        readFully(inp, reply)
        assertEquals(0x05, reply[0].toInt())
        assertEquals(0x00, reply[1].toInt())
    }

    private fun readFully(
        inp: InputStream,
        buf: ByteArray,
    ) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            check(n > 0) { "unexpected EOF after $off bytes (expected ${buf.size})" }
            off += n
        }
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 5_000
        const val STALL_PROBE_TIMEOUT_MS = 500
    }
}
