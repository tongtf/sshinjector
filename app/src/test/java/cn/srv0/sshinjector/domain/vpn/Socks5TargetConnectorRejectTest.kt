package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * N1-04 建连拒绝矩阵: [Socks5Connection.connectToTarget] 的每条出口都必须"回明确的 SOCKS 拒绝码 +
 * 不建通道 / 不泄漏已建通道"。
 *
 * 锁四条不变量:
 * - SSH IO 池饱和 → rep=0x05, 通道工厂**一次都不许调** (饱和时若让 CallerRunsPolicy 接管, 阻塞建连会
 *   跑在 eventLoop 上冻结所有连接);
 * - 假 IP 无域名映射 → rep=0x03 秒拒 (把 198.18.x.x 当真实主机发给远端只会黑洞到超时, 客户端永远
 *   "连接中");
 * - `connect` 返回 false / 抛异常 → rep=0x05 且已打开的通道**恰好** disconnect 一次 (通道挂在 JSch
 *   静态池里会持续灌 1MB 输入管道, 冻结整条 SSH 会话的读线程);
 * - 成功路径 → rep=0x00 且通道登记为 `targetTunnel`, 关闭时恰好释放一次。
 *
 * 全确定性: 客户端 channel 是 Mockito 假件 (只捕获写出的字节), 隧道与工厂是手写假件 (只计数),
 * 异步建连路径用闩锁 / 有界队列等待, 不用 sleep。
 */
class Socks5TargetConnectorRejectTest {
    private lateinit var channel: SocketChannel

    /** 假 channel 收到的应答 (建连协程也会写, 故用线程安全队列 + 有界等待)。 */
    private val replies = LinkedBlockingQueue<ByteArray>()

    /** `Socks5Connection.close()` 走完的信号 (onClosed 是 close 的最后一步, 之前的状态已全部落定)。 */
    private val closed = CountDownLatch(1)

    @Before
    fun setUp() {
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
        channel = mock<SocketChannel>()
        whenever(channel.write(any<ByteBuffer>())).thenAnswer { invocation ->
            val buf = invocation.arguments[0] as ByteBuffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            replies.add(bytes)
            bytes.size
        }
    }

    @After
    fun tearDown() {
        AppMetrics.resetSession()
        AppLogHub.resetForTest()
    }

    // ---- 拒绝路径 -----------------------------------------------------------

    @Test
    fun `saturated ssh io dispatcher replies 0x05 without creating a channel`() {
        val factory = RecordingFactory(tunnel = null)
        val conn = newConnection(factory = factory, dispatcher = SaturatedDispatcher())
        try {
            conn.beginConnect(TARGET_HOST, TARGET_PORT)

            assertReply(awaitReply(), 0x05)
            assertEquals(SocksState.Closed, conn.state)
            assertEquals(
                "saturation must reject before any channel is opened",
                0,
                factory.created.size,
            )
            assertNull("no host is resolved on the saturation path", conn.resolvedRemoteHost)
        } finally {
            conn.close()
        }
    }

    @Test
    fun `fake ip without a domain mapping is rejected fast with 0x03`() {
        val factory = RecordingFactory(tunnel = null)
        val lookedUp = CopyOnWriteArrayList<String>()
        val conn =
            newConnection(
                factory = factory,
                lookup = { host: String ->
                    lookedUp += host
                    null
                },
            )
        try {
            conn.beginConnect(FAKE_IP, TARGET_PORT)

            assertReply(awaitReply(), 0x03)
            assertEquals(SocksState.Closed, conn.state)
            assertEquals("the fake IP must be reverse looked up exactly once", listOf(FAKE_IP), lookedUp)
            assertEquals("a dead fake-IP mapping must never reach the factory", 0, factory.created.size)
            assertNull(conn.resolvedRemoteHost)
        } finally {
            conn.close()
        }
    }

    @Test
    fun `factory returning null replies 0x05 and closes`() {
        val factory = RecordingFactory(tunnel = null)
        val conn = newConnection(factory = factory)
        try {
            conn.beginConnect(TARGET_HOST, TARGET_PORT)
            awaitClosed()

            assertReply(awaitReply(), 0x05)
            assertEquals(SocksState.Closed, conn.state)
            assertEquals(listOf(TARGET_HOST to TARGET_PORT), factory.created)
        } finally {
            conn.close()
        }
    }

    @Test
    fun `tunnel connect returning false replies 0x05 and disconnects the channel once`() {
        val tunnel = RecordingTunnel(RecordingTunnel.Outcome.REFUSED)
        val conn = newConnection(factory = RecordingFactory(tunnel))
        try {
            conn.beginConnect(TARGET_HOST, TARGET_PORT)
            awaitClosed()

            assertReply(awaitReply(), 0x05)
            assertEquals(SocksState.Closed, conn.state)
            assertEquals("connect is attempted exactly once", 1, tunnel.connectCalls.get())
            assertEquals(
                "the opened tunnel must be released exactly once",
                1,
                tunnel.disconnectCalls.get(),
            )
        } finally {
            conn.close()
        }
    }

    @Test
    fun `tunnel connect throwing replies 0x05 and disconnects the channel once`() {
        val tunnel = RecordingTunnel(RecordingTunnel.Outcome.THROWS)
        val conn = newConnection(factory = RecordingFactory(tunnel))
        try {
            conn.beginConnect(TARGET_HOST, TARGET_PORT)
            awaitClosed()

            assertReply(awaitReply(), 0x05)
            assertEquals(SocksState.Closed, conn.state)
            assertEquals("connect is attempted exactly once", 1, tunnel.connectCalls.get())
            assertEquals(
                "the exception path must release the opened tunnel exactly once",
                1,
                tunnel.disconnectCalls.get(),
            )
        } finally {
            conn.close()
        }
    }

    // ---- 控制组 -------------------------------------------------------------

    @Test
    fun `successful connect registers the tunnel and replies 0x00`() {
        val tunnel = RecordingTunnel(RecordingTunnel.Outcome.CONNECTED)
        val factory = RecordingFactory(tunnel)
        val conn = newConnection(factory = factory)
        try {
            conn.beginConnect(TARGET_HOST, TARGET_PORT)

            assertReply(awaitReply(), 0x00)
            assertEquals(SocksState.Relaying, conn.state)
            assertEquals("connect is attempted exactly once", 1, tunnel.connectCalls.get())
            assertSame("the opened tunnel is handed to the connection", tunnel, conn.targetTunnel)
            assertEquals(listOf(TARGET_HOST to TARGET_PORT), factory.created)
            assertEquals(TARGET_HOST, conn.resolvedRemoteHost)

            conn.close()
            assertEquals(SocksState.Closed, conn.state)
            assertEquals(
                "close releases the registered tunnel exactly once",
                1,
                tunnel.disconnectCalls.get(),
            )
        } finally {
            conn.close()
        }
    }

    // ---- 装置 ---------------------------------------------------------------

    private fun newConnection(
        factory: SshChannelFactory? = null,
        lookup: ((String) -> String?)? = null,
        dispatcher: SshIoDispatcher = SshIoDispatcher(),
    ): Socks5Connection =
        Socks5Connection(
            id = 1L,
            channel = channel,
            sshChannelFactory = factory,
            sshIoDispatcher = dispatcher,
            onClosed = { _, _ -> closed.countDown() },
            ipToDomainLookup = lookup,
        )

    /** 对齐 processRequest 的现场: 目标已解析、状态 Connecting、buffer 已 flip 且无预读数据。 */
    private fun Socks5Connection.beginConnect(
        host: String,
        port: Int,
    ) {
        remoteHost = host
        remotePort = port
        state = SocksState.Connecting
        // processRequest 调用 connectToTarget 时 buffer 已 flip、请求记录被消费完; 不 flip 的话
        // extractPendingConnectData 会把 32KB 的空 buffer 当成预读数据。
        buffer.flip()
        connectToTarget()
    }

    private fun awaitReply(): ByteArray {
        val reply = replies.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertNotNull("a reply must be written within ${TIMEOUT_SECONDS}s", reply)
        return reply!!
    }

    private fun awaitClosed() {
        assertTrue(
            "the connection must run close() within ${TIMEOUT_SECONDS}s",
            closed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
    }

    /** 精确的 10 字节 IPv4 应答: VER REP RSV ATYP=IPv4 BND.ADDR=0.0.0.0 BND.PORT=0。 */
    private fun assertReply(
        reply: ByteArray,
        rep: Int,
    ) {
        val expected =
            byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        assertArrayEquals("exact reply bytes for REP=0x${rep.toString(16)}", expected, reply)
    }

    /** 池饱和在单测里造不出来 (要真起 176 条线程), 用 [SshIoDispatcher.isSaturated] 这个 open 入口替身。 */
    private class SaturatedDispatcher : SshIoDispatcher() {
        override fun isSaturated(): Boolean = true
    }

    /** 记录每次建通道请求的工厂; 返回注入的隧道 (null = 模拟开通道失败)。 */
    private class RecordingFactory(
        private val tunnel: TunnelChannel?,
    ) : SshChannelFactory {
        val created = CopyOnWriteArrayList<Pair<String, Int>>()

        override fun createDirectChannel(
            host: String,
            port: Int,
        ): TunnelChannel? {
            created += host to port
            return tunnel
        }

        override suspend fun connect(config: ServerConfig): SshChannelFactory.ConnectionResult =
            SshChannelFactory.ConnectionResult(success = true)

        override suspend fun disconnect(): Boolean = true
    }

    /**
     * 假隧道: 只实现建连结果与释放计数。两条流都是 null, 于是 onTargetConnected 起的
     * 回程/写协程直接返回, 测试不留下任何阻塞线程。
     */
    private class RecordingTunnel(
        private val outcome: Outcome,
    ) : TunnelChannel {
        enum class Outcome { CONNECTED, REFUSED, THROWS }

        val connectCalls = AtomicInteger(0)
        val disconnectCalls = AtomicInteger(0)

        override fun connect(timeoutMs: Int): Boolean {
            connectCalls.incrementAndGet()
            return when (outcome) {
                Outcome.CONNECTED -> true
                Outcome.REFUSED -> false
                Outcome.THROWS -> error("tunnel connect exploded")
            }
        }

        override val inputStream: InputStream? = null
        override val outputStream: OutputStream? = null
        override val isConnected: Boolean get() = true

        override fun disconnect() {
            disconnectCalls.incrementAndGet()
        }
    }

    private companion object {
        const val TARGET_HOST = "example.test"
        const val TARGET_PORT = 443
        const val FAKE_IP = "198.18.7.7"
        const val TIMEOUT_SECONDS = 10L
    }
}
