package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.testing.TcpStateMachineFixture
import cn.srv0.sshinjector.testing.awaitCount
import cn.srv0.sshinjector.testing.awaitLatch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/**
 * L1 会话子协程生命周期: [TcpStateMachine.reset] 必须取消本会话在 `scope` 里派生的全部
 * 子协程 (SYN 转发 / 回程中继 / 异步排空), 否则每段会话都能滞留若干协程及其连接引用;
 * 但**不能**取消根 `SupervisorJob` —— reset 之后 (同一实例的下一个会话、或测试里重复 reset)
 * 仍必须能 `launch`。[TcpStateMachine.scope] 指向**当前会话**, 所以"可复用"= reset 之后
 * 在 `scope` 上 launch/async 照常工作 (见 [TcpSessionScope])。
 *
 * 3.1 (并发评审): reset 与"连接入表 → 启动握手"必须是一刀。SYN 路径在建连接前捕获会话句柄,
 * 启动时核对代际; reset 之后到达的旧句柄启动不了任何协程, 连接被幂等收尾。见下面两个用例。
 *
 * 另含 L18 残留 #1 的通道归属: [forwardThroughLocalSocks] 自己开的 `SocketChannel` 在
 * [TcpStateMachine.markEstablished] 之前只归握手函数, 取消时必须由 `finally` 关闭;
 * 建立之后它归连接 (由 `closeTcpConnection` 关闭), 握手不得再碰。L38 残留把同一纪律套到
 * [forwardThroughBypass] 的直连通道 (含 finishConnect 轮询期间的取消)。
 *
 * 并发等待一律有界 (闩锁 + 5s 超时), 不 sleep:
 * - 子协程用 `runInterruptible { latch.await() }` 真正停在闩锁上 (阻塞且无挂起点), 取消时
 *   线程被中断 → `InterruptedException` → `CancellationException`。普通 `latch.await()`
 *   不响应协程取消, 只能靠放行闩锁结束, 那样的用例证明不了"取消"。
 * - `parked` 在阻塞块内先倒数, 保证 reset 时子协程确实已进入等待 (而不是还没被调度)。
 */
class TcpSessionScopeTest {
    private val fixture = TcpStateMachineFixture()

    @Before
    fun setUp() {
        AppLogHub.resetForTest()
    }

    @After
    fun tearDown() {
        fixture.close()
        AppLogHub.resetForTest()
    }

    @Test
    fun `reset cancels parked children and keeps the scope reusable`() =
        runBlocking {
            val sm = fixture.newStateMachine()
            repeat(2) { round ->
                val gate = CountDownLatch(1) // 永不放行: 子协程只能靠取消退出
                val parked = CountDownLatch(1)
                val stopped = CountDownLatch(1)
                val child =
                    sm.scope.launch {
                        try {
                            runInterruptible {
                                parked.countDown()
                                gate.await()
                            }
                        } finally {
                            stopped.countDown()
                        }
                    }
                try {
                    assertTrue(
                        "round $round: child must park on the latch",
                        parked.await(5, TimeUnit.SECONDS),
                    )
                    sm.reset()
                    assertTrue(
                        "round $round: reset must cancel the parked child",
                        stopped.await(5, TimeUnit.SECONDS),
                    )
                    assertTrue("round $round: the child must report cancellation", child.isCancelled)
                } finally {
                    gate.countDown()
                    child.cancel()
                }
                assertTrue("round $round: reset must not cancel the shared scope", sm.scope.isActive)
            }

            // scope 仍可用: 若 reset 取消了根 Job, 这里会直接抛 CancellationException。
            val next = sm.scope.async { 42 }
            assertEquals(42, withTimeout(5_000) { next.await() })
        }

    /**
     * 3.1 (2026-12-23 并发评审, CONFIRMED BUG): reset 与"连接入表 → 启动握手"必须是一刀。
     *
     * 确定性交错 (两把闸, 全部有界, 不 sleep):
     * 1. reset 线程先跑: 连接快照已取完, 停在关闭上一会话连接的 `recordClose` 里;
     * 2. SYN 线程建出新连接, 停在 uid 反查 (此刻新连接已入表, markSynSent/launch 都还没跑);
     * 3. 放行 reset: `clear()` 摘掉新连接 (它不在快照里, 不会被关闭), 换会话并取消旧会话;
     * 4. 放行 SYN: 修复前 launch 落在仍活跃的根 Job 上 → 握手跑进新会话并停在隧道读取;
     *    修复后句柄已过期 → 什么也不启动, 连接被幂等关闭。
     *
     * 判别力: 新连接必须 `Closed` 且新会话零子协程。修复前握手停在隧道闸上, state 仍是
     * `SynSent`、scope 下多一个子协程 → 两条断言都红。最后再发一个 SYN 证明新会话可用。
     */
    @Test
    fun `a SYN racing with reset must not start a handshake in the next session`() =
        runBlocking {
            val serverIp = InetAddress.getByName("93.184.216.34")

            // 闸 1: reset 关闭旧连接时停在 recordClose (快照之后、clear/rotate 之前)。
            val statsEntered = CountDownLatch(1)
            val statsRelease = CountDownLatch(1)
            val domainStats = mock<DomainStatsStore>()
            doAnswer {
                statsEntered.countDown()
                statsRelease.await(5, TimeUnit.SECONDS)
                null
            }.whenever(domainStats).recordClose(
                any(),
                anyBoolean(),
                anyInt(),
                anyLong(),
                anyLong(),
                anyLong(),
                any(),
                anyLong(),
            )

            // 闸 2: SYN 路径停在 uid 反查 (createTcpConnection 已把连接入表)。
            val synEntered = CountDownLatch(1)
            val synRelease = CountDownLatch(1)
            val resolver =
                object : AppUidResolver {
                    override fun request(
                        srcIp: ByteArray,
                        srcPort: Int,
                        dstIp: ByteArray,
                        dstPort: Int,
                    ): UidRequest {
                        synEntered.countDown()
                        synRelease.await(5, TimeUnit.SECONDS)
                        return UidRequest.completed(AppUidResolver.NO_UID)
                    }

                    override fun diagnostics(): String = "gated"
                }

            // 握手若被错误启动, 会停在隧道插件读取上, 不会自己关掉连接而掩盖现场。
            val tunnelEntered = CountDownLatch(1)
            val tunnelGate = CountDownLatch(1)
            whenever(fixture.tunnelManager.getActiveOrFallback()).thenAnswer {
                tunnelEntered.countDown()
                tunnelGate.await(5, TimeUnit.SECONDS)
                null
            }

            val sm = fixture.newStateMachine(appUidResolver = resolver, domainStats = domainStats)
            val old =
                TcpConnection(
                    id = 1L,
                    srcIp = InetAddress.getByName("10.0.0.2"),
                    dstIp = serverIp,
                    srcPort = 40000,
                    dstPort = 443,
                )
            sm.tcpConnections[old.key] = old

            val resetThread =
                Thread { sm.reset() }.apply {
                    isDaemon = true
                    start()
                }
            var synThread: Thread? = null
            try {
                awaitLatch(statsEntered, 5_000, "reset must park in the close loop of the previous connection")
                val syn =
                    Thread { sendSyn(sm, serverIp, 443, srcPort = 41010) }.apply {
                        isDaemon = true
                        start()
                    }
                synThread = syn
                awaitLatch(synEntered, 5_000, "the SYN path must park right after the connection entered the map")
                val escaping = sm.tcpConnections.values.single { it !== old }

                statsRelease.countDown() // reset 继续: clear (摘掉新连接) + rotate + cancel
                resetThread.join(5_000)
                assertFalse("reset must finish", resetThread.isAlive)

                synRelease.countDown()
                syn.join(5_000)
                assertFalse("the SYN thread must finish", syn.isAlive)

                assertEquals(
                    "a connection reset did not close must be closed by the SYN path, never resurrected",
                    TcpConnection.TcpState.Closed,
                    escaping.state,
                )
                assertEquals(
                    "no handshake may be launched into the new session",
                    0,
                    sm.scope.coroutineContext[Job]!!
                        .children
                        .count(),
                )

                // 新会话仍可用: reset 之后的 SYN 照常启动握手 (停在同一个隧道闸上)。
                sendSyn(sm, serverIp, 443, srcPort = 41011)
                awaitLatch(tunnelEntered, 5_000, "a SYN after reset must still start its handshake")
                // 放行隧道闸后, 这条握手会打一条 ERROR (`隧道插件异常 · 无活动插件`) 并关闭连接。
                // 必须等它真正跑完再离开本用例: AppLogHub 是进程级单例, 下个用例的 @Before
                // 只能清已经写进环的行, 挡不住仍在途的写入 —— 不等它就是"下个用例偶发看到
                // 本用例的 ERROR"的顺序依赖 (全类顺序运行时实测 2/5~4/5 失败)。
                // 取快照而不是 single(): 隧道 mock 自身也是 5s 有界等待, 极端慢机上它可能
                // 先超时让握手自行结束, 那时 children 为空 (日志已落在本用例窗口内)。
                val lateHandshakes =
                    sm.scope.coroutineContext[Job]!!
                        .children
                        .toList()
                tunnelGate.countDown()
                withTimeout(5_000) { lateHandshakes.forEach { it.join() } }
            } finally {
                statsRelease.countDown()
                synRelease.countDown()
                tunnelGate.countDown()
                resetThread.join(5_000)
                synThread?.join(5_000)
                // 失败路径兜底: 断言提前失败时握手可能仍挂在会话里, 放行闸门后有界收尾。
                // 这里刻意不断言 (finally 里抛异常会掩盖原始失败), 只用 5s 上界。
                withTimeoutOrNull(5_000) {
                    sm.scope.coroutineContext[Job]!!
                        .children
                        .forEach { it.join() }
                }
            }
        }

    /** 3.1 的协议面: reset 之前捕获的代际永远启动不了协程; 新会话照常。 */
    @Test
    fun `a handle captured before reset never launches into the next session`() =
        runBlocking {
            val sm = fixture.newStateMachine()
            val stale = sm.session.capture()
            val oldScope = sm.scope
            sm.reset()

            assertTrue(
                "reset must cancel the captured session",
                oldScope.coroutineContext[Job]!!.isCancelled,
            )
            val fresh = sm.session.capture()
            assertTrue("reset must advance the generation", fresh > stale)

            val ran = AtomicBoolean(false)
            assertNull("a stale handle must launch nothing", sm.session.launch(stale) { ran.set(true) })

            val job = sm.session.launch(fresh) { ran.set(true) }
            assertNotNull("the new session must accept launches", job)
            withTimeout(5_000) { job?.join() }
            assertTrue("the new session's launch must run", ran.get())
        }

    /**
     * OCR 14 (LOW): [TcpSessionScope.launch] 返回 Job 只代表协程**被受理**。
     *
     * 缝在哪: launch 在锁内把协程派发出去就返回, 协程体要到 IO 线程上才真正开始。
     * [TcpStateMachine.reset] 的 `rotate()` 若落在这两步之间, Job 被取消而协程体从未执行:
     * [forwardSynToTunnel] 里的 CancellationException catch 与 launch==null 的收尾都跑不到 →
     * 连接停在 SynSent, 同五元组重连被它挡住, 直到 300s 陈旧清理。
     *
     * 确定性构造: 会话 scope 换到 [HeldDispatcher] (先换调度器, 再 rotate 重建), 握手派发后被闩在
     * 队列里; 从线程断言它确实"已派发、未启动", 然后 reset 取消会话。**取消不同步完成协程**:
     * Job 只是 cancelling, 要等派发的任务被执行时才以 JobCancellationException 完成, 完成回调
     * 也才在那时运行 —— 所以先 [HeldDispatcher.runAll] 排空队列再断言。放行时 Job 已取消,
     * 协程体不执行 (隧道插件一次都不会被读); 完成回调幂等收尾。
     * 连接**刻意不入表**: 那正是 reset 的弱一致快照看不到它的现场 (入表的话 reset 的关闭循环会
     * 直接关掉它, 用例就失去判别力)。
     *
     * 判别力: 去掉完成回调兜底, reset 之后 conn 仍是 SynSent、recordClose 一次都没有 → 红。
     */
    @Test
    fun `a handshake cancelled before it starts is still settled exactly once`() =
        runBlocking<Unit> {
            val held = HeldDispatcher()
            val domainStats = mock<DomainStatsStore>()
            val sm = fixture.newStateMachine(domainStats = domainStats)
            // rotate 用当前 dispatcher 重建 scope: 先换调度器, 再让会话转一代。
            sm.session.dispatcher = held
            sm.reset()

            val conn =
                TcpConnection(
                    id = 11L,
                    srcIp = InetAddress.getByName("10.0.0.2"),
                    dstIp = InetAddress.getByName("93.184.216.34"),
                    srcPort = 41006,
                    dstPort = 443,
                )
            sm.forwardSynToTunnel(conn)

            assertEquals("the handshake must be dispatched but not started", 1, held.pending())
            assertEquals(TcpConnection.TcpState.SynSent, conn.state)

            sm.reset() // rotate 取消会话: 已派发的协程永远不会启动

            // 取消只把 Job 置为 cancelling; 协程以 JobCancellationException 完成 (完成回调随之运行)
            // 要等派发的任务被执行。HeldDispatcher 只有这里排空, 所以这一步是确定性的门槛。
            held.runAll() // 放行: 任务看到 Job 已取消, 协程体不执行
            assertEquals(
                "the completion handler must settle a handshake that never started",
                TcpConnection.TcpState.Closed,
                conn.state,
            )
            verify(domainStats, times(1)).recordClose(
                any(),
                anyBoolean(),
                anyInt(),
                anyLong(),
                anyLong(),
                anyLong(),
                any(),
                anyLong(),
            )
            verify(fixture.tunnelManager, never()).getActiveOrFallback()
        }

    @Test
    fun `reset still closes and removes connections`() {
        val packets = CopyOnWriteArrayList<ByteArray>()
        val sm = fixture.newStateMachine(tunSink = tunSinkOf { packets.add(it) })
        val conn =
            TcpConnection(
                id = 1L,
                srcIp = InetAddress.getByName("10.0.0.2"),
                dstIp = InetAddress.getByName("93.184.216.34"),
                srcPort = 41000,
                dstPort = 443,
            )
        sm.tcpConnections[conn.key] = conn

        sm.reset()

        assertEquals(TcpConnection.TcpState.Closed, conn.state)
        assertTrue("reset must clear the connection map", sm.tcpConnections.isEmpty())
        assertTrue("notifyBrowser=false: reset must not write a close packet", packets.isEmpty())
        assertTrue("the scope must remain active", sm.scope.isActive)
    }

    /**
     * L1 残留 #1: reset 取消停在 SOCKS 握手上的 SYN 转发协程时, 取消必须原样上抛 —— 不能被
     * [forwardSynToTunnel] 的通用 catch 记成 `隧道转发失败` ERROR、累加错误计数并当故障关闭连接。
     *
     * 用真实入口 ([forwardSynToTunnel] → [forwardThroughLocalSocks] → `readSocksFully`):
     * [FakeSocksServer] 解析完 CONNECT 请求后由 [FakeSocksServer.stallConnectReply] 不应答, 客户端
     * 于是停在 CONNECT 应答读取的 `delay` 上 (预算 15s, 远大于本用例的等待)。全程闩锁同步, 不 sleep。
     *
     * 判别力 (去掉生产修复该用例必红): 旧实现的通用 catch 会吞掉取消 → 审计环里出现
     * `隧道转发失败` ERROR、`errors` 变成 1。Job 本身两种实现下都是 Cancelled (取消已请求,
     * 吞掉异常不会撤销它), 所以判别靠日志与计数, 不靠 `isCancelled`。
     */
    @Test
    fun `reset cancels a parked SYN forward without logging an error`() =
        runBlocking {
            FakeSocksServer().use { server ->
                server.stallConnectReply = true
                val sm = fixture.newStateMachine(plugin = FakeSocksPlugin(server.port))
                val conn =
                    TcpConnection(
                        id = 7L,
                        srcIp = InetAddress.getByName("10.0.0.2"),
                        dstIp = InetAddress.getByName("93.184.216.34"),
                        srcPort = 41001,
                        dstPort = 443,
                    )

                sm.forwardSynToTunnel(conn)
                assertTrue(
                    "the fake SOCKS server must receive the CONNECT request",
                    server.awaitConnect(5, TimeUnit.SECONDS),
                )
                val child =
                    sm.scope.coroutineContext[Job]!!
                        .children
                        .single()

                sm.reset()
                withTimeout(5_000) { child.join() }
                assertTrue("reset must cancel the SYN forward coroutine", child.isCancelled)

                val audit = AppLogHub.auditSnapshot()
                assertTrue(
                    "cancellation must not be logged as an ERROR: ${audit.map { it.message }}",
                    audit.none { it.level == LogLevel.ERROR },
                )
                assertTrue(
                    "the generic forward failure must not be logged on cancellation",
                    audit.none { it.message.contains("隧道转发失败") },
                )
                fixture.packetStats.syncToFlows()
                assertEquals("cancellation must not count as a packet error", 0L, fixture.packetStats.errors.value)
            }
        }

    /**
     * L18 残留 #1 (归属): [forwardThroughLocalSocks] 自己打开的 `SocketChannel` 在
     * [TcpStateMachine.markEstablished] 之前只归握手函数所有。`reset()` 取消停在 CONNECT
     * 应答上的协程时, 它必须在 `finally` 里被关掉 (对端读到 EOF), 而不是丢给 GC cleaner。
     *
     * 观测点是服务端的 `read() == -1`: [EofObservingSocksServer] 解析完 CONNECT 后不应答并阻塞在
     * 读取上, 通道一关立刻读到 EOF。判别力: 去掉 finally 的关闭后通道仍打开, 服务端读不到 EOF,
     * 观测闩锁超时 → 用例必红 (观测窗口取得比 soTimeout 短, 不靠 GC 恰好发生)。
     */
    @Test
    fun `reset closes the handshake local channel of a parked SYN forward`() =
        runBlocking {
            EofObservingSocksServer().use { server ->
                val sm = fixture.newStateMachine(plugin = FakeSocksPlugin(server.port))
                val conn =
                    TcpConnection(
                        id = 8L,
                        srcIp = InetAddress.getByName("10.0.0.2"),
                        dstIp = InetAddress.getByName("93.184.216.34"),
                        srcPort = 41002,
                        dstPort = 443,
                    )
                sm.tcpConnections[conn.key] = conn

                sm.forwardSynToTunnel(conn)
                val child =
                    sm.scope.coroutineContext[Job]!!
                        .children
                        .single()
                assertTrue(
                    "the fake SOCKS server must receive the CONNECT request (server=${server.lastFailure})",
                    server.awaitConnect(5, TimeUnit.SECONDS),
                )

                sm.reset()
                withTimeout(5_000) { child.join() }

                assertTrue("reset must cancel the parked SYN forward", child.isCancelled)
                assertTrue(
                    "the handshake-local SocketChannel must be closed on cancellation (server read must see EOF)",
                    server.awaitClientEof(5, TimeUnit.SECONDS),
                )
                assertNull("no channel was ever handed to the connection", conn.socksChannel)
            }
        }

    /**
     * L18 残留 #1 (归属, 反方向): [TcpStateMachine.markEstablished] 成功后通道归连接所有,
     * 握手函数的 `finally` 绝不能关它。
     *
     * 判别力: 若 finally 不区分归属 (无条件 close), 握手一返回 `conn.socksChannel` 就已关闭 →
     * `isOpen` 断言失败, 或下面的 write 抛 `ClosedChannelException`; 通过时通道真的可用
     * (服务端收到字节), 且 `reset` 后由 `closeTcpConnection` 关闭, 不是被握手抢先关掉。
     */
    @Test
    fun `established channel is handed over to the connection and stays usable`() =
        runBlocking {
            FakeSocksServer().use { server ->
                val sm = fixture.newStateMachine()
                val conn =
                    TcpConnection(
                        id = 9L,
                        srcIp = InetAddress.getByName("10.0.0.2"),
                        dstIp = InetAddress.getByName("93.184.216.34"),
                        srcPort = 41003,
                        dstPort = 443,
                    )
                sm.tcpConnections[conn.key] = conn

                val outcome = sm.forwardThroughLocalSocks(conn, FakeSocksPlugin(server.port), server.port)
                assertEquals(ForwardOutcome.ESTABLISHED, outcome)

                val channel =
                    conn.socksChannel ?: error("markEstablished must register the channel on the connection")
                assertTrue("the handshake finally must not close a channel it handed over", channel.isOpen)
                // 真正可用 (不只 isOpen): 写一个字节, 服务端必须收到。已关闭通道的 write 会抛异常。
                channel.write(ByteBuffer.wrap(byteArrayOf(0x42)))
                awaitCount(1, description = "the fake server receives the uplink byte") { server.received().toInt() }

                sm.reset()
                assertFalse("closeTcpConnection owns the established channel now", channel.isOpen)
            }
        }

    /**
     * L38 残留 (旁路通道归属): [forwardThroughBypass] 自己开的 `SocketChannel` 在
     * [TcpStateMachine.markEstablished] 之前只归握手函数所有。connect 尚未完成
     * (finishConnect 轮询) 时 `reset()` 取消协程, 它必须在 `finally` 里被关掉。
     *
     * park 的构造: 对一个 backlog=1 的监听 socket 先灌满接受队列 (64 条非阻塞 connect,
     * 远大于任何平台的队列容量: macOS = backlog, Linux = backlog + 1), 内核此后丢弃新的 SYN →
     * 被测 connect 停在 finishConnect 轮询的 `delay` 上。通道由 protect 回调捕获
     * (它收到的正是 `sc.socket()`), 因此可以直接观测 `isClosed`。全程闩锁 + 有界等待, 不 sleep。
     *
     * 判别力: 旧实现只在 catch Exception 里关通道, 取消走的是 rethrow 分支 → 通道不关,
     * `socket.isClosed` 恒 false → 用例必红。`SocketChannel.close()` 本身幂等, "恰好一次"
     * 由单一 owner 分支保证; 可观测的一半是"取消后已关闭"与"交接前从未关闭"。
     */
    @Test
    fun `reset closes the bypass handshake channel parked in finishConnect polling`() =
        runBlocking {
            ServerSocket(0, 1).use { listener ->
                val fillers = fillAcceptQueue(listener)
                try {
                    val sm = fixture.newStateMachine()
                    val protectLatch = CountDownLatch(1)
                    val handshakeSocket = AtomicReference<Socket>()
                    sm.setBypass({ _, _ -> true }, { socket ->
                        handshakeSocket.set(socket)
                        protectLatch.countDown()
                        true
                    })

                    sendSyn(sm, InetAddress.getByName("127.0.0.1"), listener.localPort, srcPort = 41004)
                    assertTrue(
                        "the bypass handshake must reach protect() (and park in finishConnect afterwards)",
                        protectLatch.await(5, TimeUnit.SECONDS),
                    )
                    val conn = sm.tcpConnections.values.single()
                    val child =
                        sm.scope.coroutineContext[Job]!!
                            .children
                            .single()
                    val socket = handshakeSocket.get()
                    assertFalse("the channel still belongs to the handshake while parked", socket.isClosed)
                    assertFalse("connect must still be in progress (parked), not completed", socket.isConnected)
                    assertFalse("the handshake coroutine must still be parked", child.isCompleted)

                    sm.reset()
                    withTimeout(5_000) { child.join() }

                    assertTrue("reset must cancel the parked bypass handshake", child.isCancelled)
                    assertTrue(
                        "the handshake-local bypass channel must be closed on cancellation (finally owner)",
                        socket.isClosed,
                    )
                    assertNull("no channel was ever handed to the connection", conn.socksChannel)
                    fixture.packetStats.syncToFlows()
                    assertEquals("cancellation must not count as a packet error", 0L, fixture.packetStats.errors.value)
                } finally {
                    fillers.forEach { runCatching { it.close() } }
                }
            }
        }

    /**
     * L38 残留 (归属, 反方向): [forwardThroughBypass] 的 [TcpStateMachine.markEstablished] 成功后
     * 通道归连接所有, 握手函数的 `finally` 绝不能关它。
     *
     * 判别力: 若 finally 不区分归属 (无条件 close), 握手一返回 `conn.socksChannel` 就已关闭 →
     * `isOpen` 断言失败, 或下面的 write 抛 `ClosedChannelException`; 通过时通道真的可用
     * (服务端收到字节), 且 `reset` 后由 `closeTcpConnection` 关闭, 不是被握手抢先关掉。
     */
    @Test
    fun `established bypass channel is handed over to the connection and stays usable`() =
        runBlocking {
            ServerSocket(0).use { listener ->
                listener.soTimeout = 5_000
                val sm = fixture.newStateMachine()
                val protectEntered = CountDownLatch(1)
                val releaseProtect = CountDownLatch(1)
                sm.setBypass({ _, _ -> true }, { _ ->
                    // 卡住建连线程: 测试先拿到唯一的握手 Job (此后才可能多出回程中继)。
                    protectEntered.countDown()
                    assertTrue("protect must be released", releaseProtect.await(5, TimeUnit.SECONDS))
                    true
                })

                sendSyn(sm, InetAddress.getByName("127.0.0.1"), listener.localPort, srcPort = 41005)
                assertTrue("the bypass handshake must reach protect()", protectEntered.await(5, TimeUnit.SECONDS))
                val conn = sm.tcpConnections.values.single()
                val forwardJob =
                    sm.scope.coroutineContext[Job]!!
                        .children
                        .single()
                releaseProtect.countDown()
                // join 返回 = forwardThroughBypass 已完整返回, finally 必然已执行。
                // 不等它就断言 isOpen, 只是"恰好还没跑到 finally"的时序赌博 (mutant 会存活)。
                withTimeout(5_000) { forwardJob.join() }
                assertFalse("the bypass handshake must not fail", forwardJob.isCancelled)

                val channel =
                    conn.socksChannel ?: error("markEstablished must register the bypass channel on the connection")
                assertTrue("the handshake finally must not close a channel it handed over", channel.isOpen)
                // 真正可用 (不只 isOpen): 写一个字节, 服务端必须收到。已关闭通道的 write 会抛异常。
                assertTrue(
                    "the handed-over channel must accept a write",
                    channel.write(ByteBuffer.wrap(byteArrayOf(0x42))) > 0,
                )
                val accepted = withContext(Dispatchers.IO) { listener.accept() }
                try {
                    accepted.soTimeout = 5_000
                    assertEquals("the peer must receive the uplink byte", 0x42, accepted.getInputStream().read())
                } finally {
                    accepted.close()
                }

                sm.reset()
                assertFalse("closeTcpConnection owns the established channel now", channel.isOpen)
            }
        }

    /** 发一个 SYN 进数据面, 让 [TcpStateMachine] 建出连接并启动握手 (与真实包路径同入口)。 */
    private fun sendSyn(
        sm: TcpStateMachine,
        dstIp: InetAddress,
        dstPort: Int,
        srcPort: Int,
    ) {
        val pkt = buildTcpPacket(flags = 0x02, seq = 12345, ack = 0, srcPort = srcPort, dstPort = dstPort)
        sm.processTcpPacket(
            ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN),
            IpPacketParser.ParsedPacket(InetAddress.getByName("10.0.0.2"), dstIp, 6, 0, pkt.size),
        )
    }

    /** 纯 TCP 头 (无 IP 层), 字段与 [TcpCloseBannerTest] 的最小 SYN 构造同形。 */
    private fun buildTcpPacket(
        flags: Int,
        seq: Int,
        ack: Int,
        srcPort: Int,
        dstPort: Int,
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
                putShort(65535.toShort())
                putShort(0)
                putShort(0)
            }.array()

    /**
     * 灌满 [listener] 的接受队列: 之后新的 connect 的 SYN 会被内核丢弃 (不再回 SYN-ACK),
     * finishConnect 恒 false。用非阻塞 connect 一次发起 [count] 条、不等任何一条:
     * 队列容量 (macOS = backlog, Linux = backlog + 1) 远小于 [count], 因此不需要知道平台语义。
     * 返回的通道归调用方关闭。
     */
    private fun fillAcceptQueue(
        listener: ServerSocket,
        count: Int = 64,
    ): List<SocketChannel> =
        (1..count).map {
            SocketChannel.open().apply {
                configureBlocking(false)
                runCatching { connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listener.localPort)) }
            }
        }
}

/**
 * 关闭观测用的最小 SOCKS5 服务端 (只服务一条连接)。
 *
 * 完成方法协商/认证/CONNECT 解析后**刻意不应答 CONNECT**, 并阻塞在输入读取上:
 * 被测握手只能停在 CONNECT 应答读取 (或取消退出)。随后:
 * - 被测侧关闭本地通道 → `read()` 返回 -1 → [eofLatch] 放行 (用例断言的核心事实);
 * - 通道仍打开 → `read()` 阻塞到 `soTimeout`, 闩锁不放行。
 *
 * 不复用 [FakeSocksServer] 是因为它没有"对端已关闭"的观测点, 而本用例要区分的正是
 * "通道被关掉"与"交给 GC cleaner 慢慢关"。
 */
private class EofObservingSocksServer : AutoCloseable {
    private val serverSocket = ServerSocket(0)
    val port: Int get() = serverSocket.localPort
    private val connectLatch = CountDownLatch(1)
    private val eofLatch = CountDownLatch(1)

    /** 处理线程的异常文本 (诊断用: 断言失败时一并展示)。 */
    @Volatile var lastFailure: String? = null
        private set

    init {
        Thread {
            try {
                serverSocket.accept().use { socket ->
                    socket.soTimeout = 10_000
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    input.read()
                    repeat(input.read()) { input.read() }
                    output.write(byteArrayOf(0x05, 0x02))
                    output.flush()
                    input.read()
                    repeat(input.read()) { input.read() }
                    repeat(input.read()) { input.read() }
                    output.write(byteArrayOf(0x01, 0x00))
                    output.flush()
                    repeat(3) { input.read() }
                    when (input.read()) {
                        0x01 -> repeat(6) { input.read() }
                        0x04 -> repeat(18) { input.read() }
                        0x03 -> {
                            val length = input.read()
                            repeat(length + 2) { input.read() }
                        }
                        else -> return@use
                    }
                    connectLatch.countDown()
                    // 不应答 CONNECT: 被测方停在应答读取。对端 (被测的本地通道) 关闭时 read 返回 -1。
                    if (input.read() < 0) eofLatch.countDown()
                }
            } catch (e: Exception) {
                // 用例失败由闩锁超时体现; close() 关掉 serverSocket 也会走到这里。
                lastFailure = "${e::class.simpleName}: ${e.message}"
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun awaitConnect(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = connectLatch.await(timeout, unit)

    fun awaitClientEof(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = eofLatch.await(timeout, unit)

    override fun close() {
        runCatching { serverSocket.close() }
    }
}

/**
 * 可闩住的调度器: 派发的任务只入队, 由用例显式 [runAll] 放行。
 * 用它把"已 launch、尚未启动"变成可断言的确定性状态 (真实 `Dispatchers.IO` 停不住)。
 */
private class HeldDispatcher : CoroutineDispatcher() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        tasks.add(block)
    }

    /** 已派发但尚未执行的任务数。 */
    fun pending(): Int = tasks.size

    /** 按派发顺序执行已入队任务, 直到队列为空。 */
    fun runAll() {
        while (true) {
            (tasks.poll() ?: return).run()
        }
    }
}
