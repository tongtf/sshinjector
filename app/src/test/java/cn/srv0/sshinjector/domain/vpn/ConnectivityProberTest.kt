package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.testing.FakeTunnelChannel
import cn.srv0.sshinjector.testing.awaitUntil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.InputStream
import java.net.ServerSocket

/**
 * 探测失败的阶段归因 (spec): 代理握手阶段 -> PROXY; CONNECT 回复等待超时 -> TUNNEL;
 * CONNECT 回复 rep!=0 / HTTP 无状态行 -> REMOTE。成功 = 收到任意 HTTP 状态行。
 *
 * 隧道替身用共享 harness 的 [FakeTunnelChannel]: 回程响应由 [respondWith] 在请求头写进隧道后
 * `feed` + `closeInput`, 与旧局部替身"见到请求头结束标记才注入响应, 送完即 EOF"同语义。
 */
class ConnectivityProberTest {
    private lateinit var fakeTunnel: FakeTunnelChannel
    private lateinit var server: Socks5ProxyServer
    private var port = 0

    @Before
    fun setUp() =
        runBlocking {
            fakeTunnel = FakeTunnelChannel()
            val factory = mock<SshChannelFactory>()
            whenever(factory.createDirectChannel(any(), any())).thenReturn(fakeTunnel)
            server = Socks5ProxyServer(factory, DnsInterceptor(), SshIoDispatcher())
            server.setExpectedAuth("testUser", "testPass")
            port = server.start(0, "127.0.0.1").getOrThrow()
        }

    @After
    fun tearDown() =
        runBlocking {
            fakeTunnel.disconnect()
            server.stop()
        }

    @Test
    fun `probe succeeds when remote returns any http status line`() {
        respondWith(HTTP_204)
        val result = newProber().probe()
        assertEquals(ConnectivityProber.Result.Ok, result)
    }

    @Test
    fun `wrong socks credentials attributed to PROXY`() {
        val result = newProber(auth = "testUser" to "wrongPass").probe()
        assertStep(HealthStep.PROXY, result)
    }

    @Test
    fun `unreachable local proxy attributed to PROXY`() {
        // 占一个端口立刻释放: 该端口无监听 -> 连本地代理即 ConnectException
        val deadPort = ServerSocket(0).use { it.localPort }
        val result = newProber(socksPort = deadPort).probe()
        assertStep(HealthStep.PROXY, result)
        assertTrue((result as ConnectivityProber.Result.Failed).reason.contains("proxy unreachable"))
    }

    @Test
    fun `no tunnel channel (socks reply rep!=0) attributed to REMOTE`() =
        runBlocking {
            val nullFactory = mock<SshChannelFactory>()
            whenever(nullFactory.createDirectChannel(any(), any())).thenReturn(null)
            val bare = Socks5ProxyServer(nullFactory, DnsInterceptor(), SshIoDispatcher())
            bare.setExpectedAuth("testUser", "testPass")
            val barePort = bare.start(0, "127.0.0.1").getOrThrow()
            try {
                val result = newProber(socksPort = barePort).probe()
                assertStep(HealthStep.REMOTE, result)
                assertTrue((result as ConnectivityProber.Result.Failed).reason.contains("rep="))
            } finally {
                bare.stop()
            }
        }

    @Test
    fun `silent socks server on connect attributed to TUNNEL`() {
        // 原始 SOCKS 服务端: 完成 greet/auth 后对 CONNECT 永不应答 -> 读超时
        ServerSocket(0).use { ss ->
            val ready = java.util.concurrent.CountDownLatch(1)
            val hold = java.util.concurrent.CountDownLatch(1)
            val t =
                Thread {
                    try {
                        ss.accept().use { s ->
                            val input = s.getInputStream()
                            val greet = readExact(input, 3)
                            assertEquals(0x05, greet[0].toInt())
                            s.getOutputStream().write(byteArrayOf(0x05, 0x02))
                            val ulen = readExact(input, 2)[1].toInt() and 0xFF
                            readExact(input, ulen)
                            val plen = readExact(input, 1)[0].toInt() and 0xFF
                            readExact(input, plen)
                            s.getOutputStream().write(byteArrayOf(0x01, 0x00))
                            ready.countDown()
                            // 不读也不关 CONNECT: 持有连接直到测试结束 (有界等待, 不 sleep)
                            hold.await(HOLD_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                        }
                    } catch (_: Exception) {
                    }
                }.apply {
                    isDaemon = true
                    start()
                }

            try {
                val result = newProber(socksPort = ss.localPort, timeoutMs = 800).probe()
                assertTrue("greet/auth must complete before silent phase", ready.count == 0L)
                assertStep(HealthStep.TUNNEL, result)
                assertTrue((result as ConnectivityProber.Result.Failed).reason.contains("socks-connect"))
            } finally {
                hold.countDown()
                t.interrupt()
            }
        }
    }

    @Test
    fun `garbage response body attributed to REMOTE`() {
        respondWith("NO-HTTP-STATUS-LINE".toByteArray())
        val result = newProber().probe()
        assertStep(HealthStep.REMOTE, result)
        assertTrue((result as ConnectivityProber.Result.Failed).reason.contains("no http status line"))
    }

    /**
     * 0 字节关闭必须归 TUNNEL: 探测端点是必然回状态行的健康服务, 一个字节都没回来
     * 说明断在本栈到远端之间 (SSH 会话健康但单条通道死也长这样)。
     * 归 REMOTE 曾经把排查方向带向"远端不可达", 而该看的是隧道侧零回程/回程读取异常日志。
     * 非空但不是 HTTP 状态行的垃圾响应仍然是远端问题 (见上面那条)。
     */
    @Test
    fun `zero byte eof at http phase attributed to TUNNEL not REMOTE`() {
        respondWith(ByteArray(0))
        val result = newProber().probe()
        assertStep(HealthStep.TUNNEL, result)
        assertTrue((result as ConnectivityProber.Result.Failed).reason.contains("0B"))
    }

    @Test
    fun `invalid endpoint url attributed to REMOTE`() {
        val prober =
            ConnectivityProber(
                socksPort = port,
                socksAuth = "testUser" to "testPass",
                endpointUrl = "ftp://bad",
            )
        assertStep(HealthStep.REMOTE, prober.probe())
    }

    // ---- 端点解析 / TLS ------------------------------------------------------

    /**
     * 默认端点: 2026-12-23 实测 `https://www.msftconnecttest.com/connecttest.txt` 不可用作默认值
     * (Akamai 边缘证书 SAN 不含该主机名, 而 openHttpStreams 强制 HTTPS 主机名校验 → 每次探测都会
     * 归因 REMOTE), 同一地址明文 HTTP 返回 200。改成证书匹配的 HTTPS 端点时连同
     * [ConnectivityProber.DEFAULT_ENDPOINT] 一起更新本用例。
     */
    @Test
    fun `default endpoint stays plain http ncsi until its https certificate matches`() {
        assertEquals(
            "http://www.msftconnecttest.com/connecttest.txt",
            ConnectivityProber.DEFAULT_ENDPOINT,
        )
        val endpoint = newProber().parseEndpoint(ConnectivityProber.DEFAULT_ENDPOINT)
        assertFalse(endpoint.tls)
        assertEquals(80, endpoint.port)
        assertEquals("www.msftconnecttest.com", endpoint.host)
        assertEquals("/connecttest.txt", endpoint.path)
    }

    @Test
    fun `https endpoint parses to tls with 443 default port`() {
        val endpoint = newProber().parseEndpoint("https://probe.test/health")
        assertTrue(endpoint.tls)
        assertEquals("probe.test", endpoint.host)
        assertEquals(443, endpoint.port)
        assertEquals("/health", endpoint.path)
    }

    @Test
    fun `https endpoint keeps explicit port and query`() {
        val endpoint = newProber().parseEndpoint("https://probe.test:8443/health?probe=1")
        assertTrue(endpoint.tls)
        assertEquals(8443, endpoint.port)
        assertEquals("/health?probe=1", endpoint.path)
    }

    @Test
    fun `http custom endpoint parses without tls`() {
        val endpoint = newProber().parseEndpoint("http://probe.test:8080/generate_204")
        assertFalse(endpoint.tls)
        assertEquals(8080, endpoint.port)
        assertEquals("/generate_204", endpoint.path)
    }

    /**
     * https 端点必须先做 TLS 握手: 同一假隧道回明文 HTTP 204 时 http 端点成功 (见首条用例),
     * https 端点必须失败。若 openHttpStreams 忽略 tls 标志直接发明文请求, 这条会拿到 Ok。
     */
    @Test
    fun `https endpoint performs a tls handshake before the http request`() {
        respondAfterFirstWrittenBytes(HTTP_204)
        val result = newProber(endpointUrl = "https://probe.test/generate_204").probe()
        assertStep(HealthStep.REMOTE, result)
    }

    @Test
    fun `fetchExitIp parses json ip body`() {
        respondWith("HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\n{\"ip\":\"203.0.113.7\"}".toByteArray())
        assertEquals("203.0.113.7", newProber().fetchExitIp("http://echo.test/"))
    }

    @Test
    fun `fetchExitIp reads plain body until eof when no content-length`() {
        respondWith("HTTP/1.1 200 OK\r\n\r\n198.51.100.23".toByteArray())
        assertEquals("198.51.100.23", newProber().fetchExitIp("http://echo.test/"))
    }

    @Test
    fun `fetchExitIp returns null on non-ip body`() {
        respondWith("HTTP/1.1 200 OK\r\nContent-Length: 17\r\n\r\n<html>oops</html>".toByteArray())
        assertNull(newProber().fetchExitIp("http://echo.test/"))
    }

    @Test
    fun `fetchExitIp returns null on empty body`() {
        respondWith(HTTP_204)
        assertNull(newProber().fetchExitIp("http://echo.test/"))
    }

    @Test
    fun `fetchExitIp returns null when local proxy unreachable`() {
        val deadPort = ServerSocket(0).use { it.localPort }
        assertNull(newProber(socksPort = deadPort).fetchExitIp("http://echo.test/"))
    }

    // ---- helpers ------------------------------------------------------------

    /**
     * 回程注入: 有界等到 prober 的请求头真的写进隧道, 再灌 canned 响应并 EOF
     * (与旧局部替身"见到 `\r\n\r\n` 才响应"同一语义)。
     *
     * 不能改成"探测前预先 feed + closeInput": 回程 EOF 会让代理在客户端写出请求前就关闭连接,
     * 这个时序竞速在慢 runner 上会把探测打成 IOException (归 REMOTE), 而不是断言想要的阶段。
     */
    private fun respondWith(bytes: ByteArray) {
        Thread {
            awaitUntil(5_000, "prober 请求头已写进隧道") {
                fakeTunnel.writtenText().contains("\r\n\r\n")
            }
            if (bytes.isNotEmpty()) fakeTunnel.feed(bytes)
            fakeTunnel.closeInput()
        }.apply { isDaemon = true }.start()
    }

    /** TLS 用: 隧道一出现出向字节 (ClientHello) 就灌 canned 响应并 EOF。 */
    private fun respondAfterFirstWrittenBytes(bytes: ByteArray) {
        Thread {
            awaitUntil(5_000, "prober 已向隧道写出字节 (TLS ClientHello)") {
                fakeTunnel.writtenSize > 0
            }
            fakeTunnel.feed(bytes)
            fakeTunnel.closeInput()
        }.apply { isDaemon = true }.start()
    }

    private fun newProber(
        socksPort: Int = port,
        auth: Pair<String, String>? = "testUser" to "testPass",
        timeoutMs: Int = 4000,
        endpointUrl: String = "http://probe.test/generate_204",
    ) = ConnectivityProber(socksPort, auth, endpointUrl, timeoutMs, timeoutMs)

    private fun assertStep(
        expected: HealthStep,
        result: ConnectivityProber.Result,
    ) {
        assertTrue("expected Failed, got $result", result is ConnectivityProber.Result.Failed)
        assertEquals(expected, (result as ConnectivityProber.Result.Failed).step)
    }

    private fun readExact(
        input: InputStream,
        n: Int,
    ): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            check(r >= 0) { "EOF at $off/$n" }
            off += r
        }
        return buf
    }

    companion object {
        private val HTTP_204 = "HTTP/1.1 204 No Content\r\n\r\n".toByteArray()

        /** 静默 SOCKS 服务端线程持有连接的等待上界 (测试结束由 latch 立即放开)。 */
        private const val HOLD_TIMEOUT_MS = 10_000L
    }
}
