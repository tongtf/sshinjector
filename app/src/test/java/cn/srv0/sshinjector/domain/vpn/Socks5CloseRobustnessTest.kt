package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import cn.srv0.sshinjector.testing.FakeTunnelChannel
import cn.srv0.sshinjector.testing.awaitUntil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * `Socks5Connection.close()` 的**失败语义** (并发评审 §2.4): 清理链上任一步抛异常都不能跳过后续步骤。
 *
 * 锁四条不变量:
 * - 通道 close 与 onClosed 同时失败时, selectionKey 取消/摘除、隧道断开、EOF 回调、onClosed
 *   仍然各执行一次, 两个失败汇总成**一条** WARNING (`本地代理关闭异常`);
 * - `CancellationException` 是"调用方被取消"而不是清理失败: 其余步骤照跑, 最后**原样**重抛;
 * - 正常关闭不变 (每步恰好一次、无失败日志), 第二次 close 是 no-op (失败之后同样如此);
 * - 目标 EOF 回调抛异常时, onClosed (连接预算 permit 的归还点) 仍必须执行;
 * - onClosed 自身 (Socks5ProxyServer 的回调执行体) 同样逐步隔离: 摘除步骤失败也必须归还 permit
 *   (恰好一次), 失败汇总成一条静态键的 WARNING, CancellationException 在清理后原样重抛。
 *
 * 全确定性: 通道是 Mockito 假件 (`close()` 可被注入抛出, 项目用 Mockito 5 的 inline mock maker,
 * final 方法同样可 stub), selectionKey 是真实注册的 key (直接断言 isValid/attachment), 没有 sleep,
 * 也不需要并发调度。
 */
class Socks5CloseRobustnessTest {
    private lateinit var dispatcher: SshIoDispatcher
    private lateinit var selector: Selector
    private lateinit var listeningChannel: ServerSocketChannel

    @Before
    fun setUp() {
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
        dispatcher = SshIoDispatcher()
        selector = Selector.open()
        listeningChannel = ServerSocketChannel.open().apply { configureBlocking(false) }
    }

    @After
    fun tearDown() {
        listeningChannel.close()
        selector.close()
        (dispatcher.dispatcher as ExecutorCoroutineDispatcher).close()
        AppMetrics.resetSession()
        AppLogHub.resetForTest()
    }

    // ---- 用例 ---------------------------------------------------------------

    @Test
    fun `failing channel close and onClosed are aggregated without skipping the rest`() {
        val channel = mock<SocketChannel>()
        doThrow(IOException("injected channel close failure")).whenever(channel).close()
        val onClosedCalls = AtomicInteger()
        val conn =
            newConnection(channel) { _, _ ->
                onClosedCalls.incrementAndGet()
                error("injected onClosed failure")
            }
        val key = attachSelectionKey(conn)
        val tunnel = attachTunnel(conn)
        val eof = mutableListOf<TargetEof>()
        conn.registerEofRecorder(eof)

        // 非 CancellationException 不外抛: 两个失败只汇总成一条 WARNING。
        conn.close()

        assertEquals(SocksState.Closed, conn.state)
        verify(channel, times(1)).close()
        assertFalse("selection key must still be cancelled", key.isValid)
        assertNull("selection key attachment must still be detached", key.attachment())
        assertEquals("tunnel must still be disconnected exactly once", 1, tunnel.disconnectCalls.get())
        assertEquals(listOf(TargetEof.LOCAL_ABORT), eof)
        assertEquals("onClosed must still run exactly once", 1, onClosedCalls.get())

        val warnings = closeWarnings()
        assertEquals("both failures must be summarised into exactly one line", 1, warnings.size)
        val warning = warnings.single()
        assertEquals(LogLevel.WARNING, warning.level)
        assertTrue(warning.message, warning.message.contains("injected channel close failure"))
        assertTrue(warning.message, warning.message.contains("injected onClosed failure"))

        // 失败之后 state 仍是终态: 第二次 close 什么都不再做。
        conn.close()
        assertEquals("second close is a no-op even after a failed close", 1, onClosedCalls.get())
        verify(channel, times(1)).close()
    }

    @Test
    fun `cancellation from a cleanup step is rethrown only after every remaining step ran`() {
        val cancellation = CancellationException("caller was cancelled")
        val channel = mock<SocketChannel>()
        doThrow(cancellation).whenever(channel).close()
        val onClosedCalls = AtomicInteger()
        val conn = newConnection(channel) { _, _ -> onClosedCalls.incrementAndGet() }
        val key = attachSelectionKey(conn)
        val tunnel = attachTunnel(conn)
        val eof = mutableListOf<TargetEof>()
        conn.registerEofRecorder(eof)

        val thrown = assertThrows(CancellationException::class.java) { conn.close() }

        assertSame("the original cancellation must be rethrown unchanged", cancellation, thrown)
        assertEquals(SocksState.Closed, conn.state)
        verify(channel, times(1)).close()
        assertFalse(key.isValid)
        assertNull(key.attachment())
        assertEquals(1, tunnel.disconnectCalls.get())
        assertEquals(listOf(TargetEof.LOCAL_ABORT), eof)
        assertEquals("onClosed must run before the cancellation is rethrown", 1, onClosedCalls.get())
        assertTrue(
            "cancellation is surfaced by the rethrow, not logged as a cleanup failure",
            closeWarnings().isEmpty(),
        )
    }

    @Test
    fun `a throwing target EOF callback still lets onClosed release the connection`() {
        val onClosedCalls = AtomicInteger()
        // onClosed 是连接预算 permit 的归还点: EOF 回调抛异常绝不能把它跳过。
        val conn = newConnection(mock()) { _, _ -> onClosedCalls.incrementAndGet() }
        conn.tunCallbackKey = EOF_CALLBACK_KEY
        conn.pendingTargetEofCallbacksRef =
            ConcurrentHashMap<Int, (TargetEof) -> Unit>().apply {
                put(EOF_CALLBACK_KEY, { error("injected eof callback failure") })
            }

        conn.close()

        assertEquals("onClosed must run after a failed EOF callback", 1, onClosedCalls.get())
        val warning = closeWarnings().single()
        assertTrue(warning.message, warning.message.contains("injected eof callback failure"))
    }

    @Test
    fun `normal close runs every step exactly once and the second close is a no-op`() {
        val channel = mock<SocketChannel>()
        val onClosedCalls = AtomicInteger()
        val conn = newConnection(channel) { _, _ -> onClosedCalls.incrementAndGet() }
        val key = attachSelectionKey(conn)
        val tunnel = attachTunnel(conn)
        val eof = mutableListOf<TargetEof>()
        conn.registerEofRecorder(eof)

        conn.close()
        conn.close()

        assertEquals(SocksState.Closed, conn.state)
        verify(channel, times(1)).close()
        assertFalse(key.isValid)
        assertNull(key.attachment())
        assertEquals(1, tunnel.disconnectCalls.get())
        assertEquals(listOf(TargetEof.LOCAL_ABORT), eof)
        assertEquals(1, onClosedCalls.get())
        assertTrue("a clean close must not log a close failure", closeWarnings().isEmpty())
    }

    // ---- onClosed 执行体 (Socks5ProxyServer.handleConnectionClosed) ----------

    @Test
    fun `throwing removal steps still release the permit exactly once and are aggregated`() {
        val budget = mock<ConnectionBudget>()
        val server = newServer(budget)
        val budgetHeld = AtomicBoolean(true)
        val steps =
            listOf<() -> Unit>(
                { throw IOException("injected map removal failure") },
                { throw IllegalStateException("injected callback removal failure") },
            )

        server.handleConnectionClosed(
            connectionId = 7,
            budgetHeld = budgetHeld,
            upBytes = 11,
            downBytes = 22,
            removeSteps = steps,
        )

        assertFalse("the permit flag must be cleared even when removals fail", budgetHeld.get())
        verify(budget, times(1)).release()
        assertEquals("traffic accounting must still run", 11L, server.totalUpBytes)
        assertEquals("traffic accounting must still run", 22L, server.totalDownBytes)

        val warning = connectionCloseWarnings().single()
        assertEquals(LogLevel.WARNING, warning.level)
        assertTrue(warning.message, warning.message.contains("injected map removal failure"))
        assertTrue(warning.message, warning.message.contains("injected callback removal failure"))

        // 第二次调用: permit 已归还, 绝不能再次 release (预算会被凭空放大);
        // 同一静态节流键的失败行也不再重复记录。
        server.handleConnectionClosed(7, budgetHeld, 11, 22, steps)
        verify(budget, times(1)).release()
        assertEquals("failure log is throttled by a static key", 1, connectionCloseWarnings().size)
    }

    @Test
    fun `normal path removes registrations in order then releases the permit and records traffic`() {
        val budget = mock<ConnectionBudget>()
        val events = mutableListOf<String>()
        doAnswer { events += "release" }.whenever(budget).release()
        val server = newServer(budget)

        server.handleConnectionClosed(
            connectionId = 9,
            budgetHeld = AtomicBoolean(true),
            upBytes = 5,
            downBytes = 6,
            removeSteps =
                listOf(
                    { events += "connection" },
                    { events += "tun" },
                    { events += "eof" },
                ),
        )

        assertEquals(listOf("connection", "tun", "eof", "release"), events)
        assertEquals(5L, server.totalUpBytes)
        assertEquals(6L, server.totalDownBytes)
        assertTrue("a clean callback must not log a failure", connectionCloseWarnings().isEmpty())
    }

    @Test
    fun `cancellation from a removal step is rethrown only after the permit is released`() {
        val budget = mock<ConnectionBudget>()
        val released = AtomicInteger()
        doAnswer { released.incrementAndGet() }.whenever(budget).release()
        val server = newServer(budget)
        val cancellation = CancellationException("caller was cancelled")
        val after = mutableListOf<String>()

        val thrown =
            assertThrows(CancellationException::class.java) {
                server.handleConnectionClosed(
                    connectionId = 11,
                    budgetHeld = AtomicBoolean(true),
                    upBytes = 0,
                    downBytes = 0,
                    removeSteps =
                        listOf(
                            { throw cancellation },
                            { after += "later step" },
                        ),
                )
            }

        assertSame("the original cancellation must be rethrown unchanged", cancellation, thrown)
        assertEquals("the permit must be released before the cancellation is rethrown", 1, released.get())
        assertEquals("later steps must still run", listOf("later step"), after)
        assertTrue(
            "cancellation is surfaced by the rethrow, not logged as a cleanup failure",
            connectionCloseWarnings().isEmpty(),
        )
    }

    @Test
    fun `a real connection releases its budget permit when the client closes`() =
        runBlocking {
            // 接线级回归: handleAccept 必须在关闭路径上走 handleConnectionClosed。
            // 只测执行体本身证明不了生产回调仍然接在它上面。
            val budget = ConnectionBudget(1)
            val server = newServer(budget)
            val port = server.start(0, "127.0.0.1").getOrThrow()
            try {
                val client = SocketChannel.open()
                try {
                    client.connect(InetSocketAddress("127.0.0.1", port))
                    awaitUntil(description = "accept 必须占用一个预算名额") { budget.activeCount == 1 }
                } finally {
                    client.close()
                }
                awaitUntil(description = "onClosed 必须归还预算名额") { budget.activeCount == 0 }
            } finally {
                server.stop()
            }
        }

    // ---- 装置 ---------------------------------------------------------------

    private fun newConnection(
        channel: SocketChannel,
        onClosed: (Long, Long) -> Unit = { _, _ -> },
    ): Socks5Connection =
        Socks5Connection(
            id = 1L,
            channel = channel,
            sshChannelFactory = null,
            sshIoDispatcher = dispatcher,
            onClosed = onClosed,
        )

    /** 只测 onClosed 执行体: 构造依赖不参与该路径。 */
    private fun newServer(budget: ConnectionBudget? = null): Socks5ProxyServer =
        Socks5ProxyServer(
            sshChannelFactory = mock(),
            dnsInterceptor = DnsInterceptor(),
            sshIoDispatcher = dispatcher,
            budget = budget,
        )

    /** 真实注册的 selection key: close 之后可直接断言 isValid/attachment。 */
    private fun attachSelectionKey(conn: Socks5Connection): SelectionKey {
        val key = listeningChannel.register(selector, SelectionKey.OP_ACCEPT)
        key.attach("attachment")
        conn.selectionKey = key
        return key
    }

    private fun attachTunnel(conn: Socks5Connection): FakeTunnelChannel {
        val tunnel = FakeTunnelChannel(streamsAvailable = false)
        conn.targetTunnel = tunnel
        return tunnel
    }

    private fun Socks5Connection.registerEofRecorder(into: MutableList<TargetEof>) {
        tunCallbackKey = EOF_CALLBACK_KEY
        pendingTargetEofCallbacksRef =
            ConcurrentHashMap<Int, (TargetEof) -> Unit>().apply {
                put(tunCallbackKey, { into += it })
            }
    }

    /** 本类 close() 写出的失败汇总行 (静态前缀, 节流 key 同一来源)。 */
    private fun closeWarnings() = AppLogHub.auditSnapshot().filter { it.message.startsWith(CLOSE_FAILURE_KEY) }

    /** onClosed 执行体写出的失败汇总行 (静态前缀, 节流 key 同一来源)。 */
    private fun connectionCloseWarnings() = AppLogHub.auditSnapshot().filter { it.message.startsWith(CONNECTION_CLOSE_FAILURE_KEY) }

    private companion object {
        const val CLOSE_FAILURE_KEY = "本地代理关闭异常"
        const val CONNECTION_CLOSE_FAILURE_KEY = "本地代理连接关闭异常"
        const val EOF_CALLBACK_KEY = 4711
    }
}
