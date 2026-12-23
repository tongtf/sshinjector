package cn.srv0.sshinjector.domain.vpn

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Socks5Handshake 的协议级单测: 方法协商 (RFC 1928) / 用户名口令认证 (RFC 1929) /
 * CONNECT 请求解析 (domain / IPv4 / IPv6) / 应答构造。
 *
 * 全部是**确定性纯 JVM** 用例: 客户端 socket 是 Mockito 假 channel (只记录写出的字节),
 * 不建真连接、不 sleep、不起事件环。连接 buffer 是普通 ByteBuffer, 直接喂字节即可覆盖
 * 半包 (整条记录齐备前不消费)、边界长度与端口编码。
 */
class Socks5HandshakeTest {
    private lateinit var channel: SocketChannel
    private lateinit var dispatcher: SshIoDispatcher
    private lateinit var conn: Socks5Connection

    /** 假 channel 收到的应答 (按写出顺序; connectToTarget 的后台协程也可能追加, 故线程安全)。 */
    private val replies = CopyOnWriteArrayList<ByteArray>()

    @Before
    fun setUp() {
        channel = mock<SocketChannel>()
        whenever(channel.write(any<ByteBuffer>())).thenAnswer { invocation ->
            val buf = invocation.arguments[0] as ByteBuffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            replies += bytes
            bytes.size
        }
        dispatcher = SshIoDispatcher()
        conn = newConnection(USER to PASS)
    }

    @After
    fun tearDown() {
        conn.close()
    }

    // ---- 方法协商 -----------------------------------------------------------

    @Test
    fun `handshake waits for version and method count`() {
        conn.feed(0x05)
        assertFalse(conn.processHandshake())
        assertEquals(SocksState.Handshake, conn.state)
        assertEquals("no byte may be consumed before the record is complete", 0, conn.buffer.position())
        assertTrue("no reply before the record is complete", replies.isEmpty())
    }

    @Test
    fun `handshake waits for every offered method byte`() {
        // NMETHODS=2 但只到了 1 个方法字节
        conn.feed(0x05, 0x02, 0x00)
        assertFalse(conn.processHandshake())
        assertEquals(SocksState.Handshake, conn.state)
        assertEquals(0, conn.buffer.position())
    }

    @Test
    fun `non socks5 version closes without writing a reply`() {
        conn.feed(0x04, 0x01, 0x02)
        assertFalse(conn.processHandshake())
        assertEquals(SocksState.Closed, conn.state)
        assertTrue("a non-SOCKS5 client gets no reply, only EOF", replies.isEmpty())
    }

    @Test
    fun `handshake rejects username password offer when no credentials are configured`() {
        val bare = newConnection(null)
        try {
            bare.feed(0x05, 0x01, 0x02)
            assertFalse("no credentials configured = fail closed", bare.processHandshake())
            assertEquals(SocksState.Closed, bare.state)
            assertReply(0, 0x05, 0xFF)
        } finally {
            bare.close()
        }
    }

    @Test
    fun `handshake rejects client that only offers no auth`() {
        conn.feed(0x05, 0x02, 0x00, 0x01)
        assertFalse("no-auth must never be accepted", conn.processHandshake())
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x05, 0xFF)
    }

    @Test
    fun `handshake selects username password among several methods`() {
        conn.feed(0x05, 0x03, 0x00, 0x02, 0x80)
        assertTrue(conn.processHandshake())
        assertEquals(SocksState.AuthMethods, conn.state)
        assertReply(0, 0x05, 0x02)
        assertEquals("the whole methods section is consumed", 0, conn.buffer.remaining())
    }

    // ---- RFC 1929 认证 ------------------------------------------------------

    @Test
    fun `auth waits for the two byte header`() {
        handshakeDone()
        conn.feed(0x01)
        assertFalse(conn.processAuthMethods())
        assertEquals(SocksState.AuthMethods, conn.state)
        assertEquals(0, conn.buffer.position())
    }

    @Test
    fun `auth rejects wrong subnegotiation version`() {
        handshakeDone()
        conn.feed(0x02, 0x01, 0x02)
        assertFalse(conn.processAuthMethods())
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x01, 0x01)
    }

    @Test
    fun `auth rejects zero length username`() {
        handshakeDone()
        conn.feed(0x01, 0x00, 0x02)
        assertFalse(conn.processAuthMethods())
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x01, 0x01)
    }

    @Test
    fun `auth waits for the full username before consuming`() {
        handshakeDone()
        conn.feed(0x01, 0x04, 'u'.code, 's'.code, 'e'.code)
        assertFalse(conn.processAuthMethods())
        assertEquals(0, conn.buffer.position())
        assertEquals(SocksState.AuthMethods, conn.state)
    }

    @Test
    fun `auth waits for the password length byte`() {
        handshakeDone()
        conn.feed(0x01, 0x04, 'u'.code, 's'.code, 'e'.code, 'r'.code)
        assertFalse(conn.processAuthMethods())
        assertEquals(0, conn.buffer.position())
    }

    @Test
    fun `auth waits for the full password`() {
        handshakeDone()
        conn.feed(0x01, 0x04, 'u'.code, 's'.code, 'e'.code, 'r'.code, 0x04, 'p'.code, 'a'.code, 's'.code)
        assertFalse(conn.processAuthMethods())
        assertEquals(0, conn.buffer.position())
    }

    @Test
    fun `auth rejects wrong username`() {
        handshakeDone()
        conn.feed(authRequest("nobody", PASS))
        assertFalse(conn.processAuthMethods())
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x01, 0x01)
    }

    @Test
    fun `auth rejects wrong password`() {
        handshakeDone()
        conn.feed(authRequest(USER, "nope"))
        assertFalse(conn.processAuthMethods())
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x01, 0x01)
    }

    @Test
    fun `auth success advances to the request stage`() {
        handshakeDone()
        conn.feed(authRequest(USER, PASS))
        assertTrue(conn.processAuthMethods())
        assertEquals(SocksState.Request, conn.state)
        assertReply(0, 0x01, 0x00)
        assertEquals("credentials record fully consumed", 0, conn.buffer.remaining())
    }

    // ---- CONNECT 请求 -------------------------------------------------------

    @Test
    fun `request waits for the four byte header`() {
        readyForRequest()
        conn.feed(0x05, 0x01, 0x00)
        assertFalse(conn.processRequest())
        assertEquals(SocksState.Request, conn.state)
        assertEquals(0, conn.buffer.position())
    }

    @Test
    fun `udp associate is rejected with command not supported`() {
        readyForRequest()
        conn.feed(0x05, 0x03, 0x00, 0x01, 1, 2, 3, 4, 0, 53)
        assertFalse(conn.processRequest())
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x05, 0x07, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    }

    @Test
    fun `unsupported address type is rejected`() {
        readyForRequest()
        conn.feed(0x05, 0x01, 0x00, 0x02)
        assertFalse(conn.processRequest())
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x05, 0x08, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    }

    @Test
    fun `domain request waits for the length byte`() {
        readyForRequest()
        conn.feed(0x05, 0x01, 0x00, 0x03)
        assertFalse(conn.processRequest())
        assertEquals(SocksState.Request, conn.state)
        assertEquals(0, conn.buffer.position())
    }

    @Test
    fun `domain request waits for all name bytes and the port`() {
        readyForRequest()
        conn.feed(0x05, 0x01, 0x00, 0x03, 0x08, 'a'.code, 'b'.code, 'c'.code)
        assertFalse(conn.processRequest())
        assertEquals(0, conn.buffer.position())
    }

    @Test
    fun `ipv4 connect parses address and port`() {
        readyForRequest()
        conn.feed(ipv4Request(byteArrayOf(192.toByte(), 168.toByte(), 1, 10), 8080))
        assertTrue(conn.processRequest())
        assertEquals("192.168.1.10", conn.remoteHost)
        assertEquals(8080, conn.remotePort)
        assertEquals("whole request consumed", 0, conn.buffer.remaining())
    }

    @Test
    fun `ipv4 port encoding is unsigned at its boundaries`() {
        readyForRequest()
        for (port in listOf(0, 1, 32768, 65535)) {
            conn.feed(ipv4Request(byteArrayOf(10, 0, 0, 1), port))
            assertTrue("port $port must parse", conn.processRequest())
            assertEquals("port $port", port, conn.remotePort)
        }
    }

    @Test
    fun `ipv6 connect parses a full sixteen byte address`() {
        readyForRequest()
        conn.feed(ipv6Request(IPV6_2001_DB8_1, 443))
        assertTrue(conn.processRequest())
        assertEquals(InetAddress.getByName("2001:db8::1"), InetAddress.getByName(conn.remoteHost!!))
        assertEquals(443, conn.remotePort)
        assertEquals(0, conn.buffer.remaining())
    }

    @Test
    fun `ipv6 request waits for all sixteen address bytes`() {
        readyForRequest()
        val full = ipv6Request(IPV6_2001_DB8_1, 443)
        conn.feed(full.copyOf(full.size - 1))
        assertFalse(conn.processRequest())
        assertEquals(0, conn.buffer.position())
        conn.feed(full)
        assertTrue(conn.processRequest())
    }

    @Test
    fun `domain connect parses host and port`() {
        readyForRequest()
        conn.feed(domainRequest("example.com", 443))
        assertTrue(conn.processRequest())
        assertEquals("example.com", conn.remoteHost)
        assertEquals(443, conn.remotePort)
        assertEquals(0, conn.buffer.remaining())
    }

    @Test
    fun `domain length 255 is accepted only at the exact record size`() {
        readyForRequest()
        val host = "a".repeat(255)
        val full = domainRequest(host, 80)
        conn.feed(full.copyOf(full.size - 1))
        assertFalse("declared 255 bytes but the record is one byte short", conn.processRequest())
        assertEquals(0, conn.buffer.position())
        conn.feed(full)
        assertTrue(conn.processRequest())
        assertEquals(host, conn.remoteHost)
    }

    @Test
    fun `bytes pipelined after connect are preserved for the tunnel`() {
        readyForRequest()
        val payload = "GET / HTTP/1.1\r\n\r\n".toByteArray()
        conn.feed(ipv4Request(byteArrayOf(1, 2, 3, 4), 80) + payload)
        assertTrue(conn.processRequest())
        assertEquals("request bytes stay behind for the tunnel", payload.size, conn.buffer.remaining())
        conn.extractPendingConnectData()
        assertArrayEquals(payload, conn.pendingConnectData!!)
        assertEquals(0, conn.buffer.remaining())
    }

    @Test
    fun `no pending data when the request ends exactly at the buffer limit`() {
        readyForRequest()
        conn.feed(ipv4Request(byteArrayOf(1, 2, 3, 4), 80))
        assertTrue(conn.processRequest())
        conn.extractPendingConnectData()
        assertNull(conn.pendingConnectData)
    }

    // ---- 应答构造 -----------------------------------------------------------

    @Test
    fun `success reply is the canonical ten byte ipv4 reply`() {
        assertBytes(conn.buildSuccessReply(), 0x05, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    }

    @Test
    fun `error reply carries the rep code and closes the connection`() {
        conn.sendErrorReplyAndClose(0x03)
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x05, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    }

    @Test
    fun `timeout during handshake replies method not acceptable then closes`() {
        conn.state = SocksState.Handshake
        conn.closeOnTimeout()
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x05, 0xFF)
    }

    @Test
    fun `timeout during auth replies auth failure then closes`() {
        conn.state = SocksState.AuthMethods
        conn.closeOnTimeout()
        assertEquals(SocksState.Closed, conn.state)
        assertReply(0, 0x01, 0x01)
    }

    @Test
    fun `timeout during request replies general failure`() {
        conn.state = SocksState.Request
        conn.closeOnTimeout()
        assertReply(0, 0x05, 0x05, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    }

    @Test
    fun `timeout while connecting only closes`() {
        conn.state = SocksState.Connecting
        conn.closeOnTimeout()
        assertEquals(SocksState.Closed, conn.state)
        assertTrue("nothing to reply once the request was accepted", replies.isEmpty())
    }

    // ---- 应答写出路径 -------------------------------------------------------

    @Test
    fun `reply is queued for op write when the selection key is writable`() {
        val key = mock<SelectionKey>()
        val selector = mock<Selector>()
        whenever(key.isValid).thenReturn(true)
        whenever(key.interestOps()).thenReturn(SelectionKey.OP_READ)
        whenever(key.selector()).thenReturn(selector)
        conn.selectionKey = key

        conn.sendReply(byteArrayOf(0x05, 0x02))

        assertEquals(1, conn.pendingWrites.size)
        val queued = requireNotNull(conn.pendingWrites.peek())
        val bytes = ByteArray(queued.remaining()).also { queued.get(it) }
        assertBytes(bytes, 0x05, 0x02)
        verify(key).interestOps(SelectionKey.OP_READ or SelectionKey.OP_WRITE)
        verify(selector).wakeup()
        verify(channel, never()).write(any<ByteBuffer>())
    }

    @Test
    fun `reply is written directly when the selection key is invalid`() {
        val key = mock<SelectionKey>()
        whenever(key.isValid).thenReturn(false)
        conn.selectionKey = key

        conn.sendReply(byteArrayOf(0x01, 0x00))

        assertTrue(conn.pendingWrites.isEmpty())
        assertReply(0, 0x01, 0x00)
    }

    // ---- helpers ------------------------------------------------------------

    private fun newConnection(auth: Pair<String, String>?): Socks5Connection =
        Socks5Connection(
            id = 1L,
            channel = channel,
            sshChannelFactory = null,
            sshIoDispatcher = dispatcher,
            onClosed = { _, _ -> },
            expectedAuth = auth,
        )

    private fun Socks5Connection.feed(vararg bytes: Int) = feed(ByteArray(bytes.size) { bytes[it].toByte() })

    private fun Socks5Connection.feed(bytes: ByteArray) {
        buffer.clear()
        buffer.put(bytes)
        buffer.flip()
    }

    /** 走完方法协商, 停在等待认证报文的阶段。 */
    private fun handshakeDone() {
        conn.feed(0x05, 0x01, 0x02)
        assertTrue(conn.processHandshake())
        assertEquals(SocksState.AuthMethods, conn.state)
        replies.clear()
    }

    /** 走完协商 + 认证, 停在等待 CONNECT 请求的阶段。 */
    private fun readyForRequest() {
        handshakeDone()
        conn.feed(authRequest(USER, PASS))
        assertTrue(conn.processAuthMethods())
        assertEquals(SocksState.Request, conn.state)
        replies.clear()
    }

    private fun authRequest(
        user: String,
        pass: String,
    ): ByteArray {
        val u = user.toByteArray(Charsets.UTF_8)
        val p = pass.toByteArray(Charsets.UTF_8)
        return byteArrayOf(0x01, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p
    }

    private fun ipv4Request(
        address: ByteArray,
        port: Int,
    ): ByteArray = byteArrayOf(0x05, 0x01, 0x00, 0x01) + address + portBytes(port)

    private fun ipv6Request(
        address: ByteArray,
        port: Int,
    ): ByteArray = byteArrayOf(0x05, 0x01, 0x00, 0x04) + address + portBytes(port)

    private fun domainRequest(
        host: String,
        port: Int,
    ): ByteArray {
        val name = host.toByteArray(Charsets.US_ASCII)
        return byteArrayOf(0x05, 0x01, 0x00, 0x03, name.size.toByte()) + name + portBytes(port)
    }

    private fun portBytes(port: Int): ByteArray =
        byteArrayOf(
            ((port ushr 8) and 0xFF).toByte(),
            (port and 0xFF).toByte(),
        )

    private fun assertBytes(
        actual: ByteArray,
        vararg expected: Int,
    ) {
        assertArrayEquals("wire bytes", expected.map { it.toByte() }.toByteArray(), actual)
    }

    private fun assertReply(
        index: Int,
        vararg expected: Int,
    ) {
        assertTrue("reply #$index missing (written: ${replies.size})", replies.size > index)
        assertBytes(replies[index], *expected)
    }

    private companion object {
        const val USER = "user"
        const val PASS = "pass"

        /** 2001:db8::1 的 16 字节线格式 (IPv6 ATYP 必须逐字节读满)。 */
        val IPV6_2001_DB8_1 =
            byteArrayOf(
                0x20,
                0x01,
                0x0d,
                0xb8.toByte(),
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0x01,
            )
    }
}
