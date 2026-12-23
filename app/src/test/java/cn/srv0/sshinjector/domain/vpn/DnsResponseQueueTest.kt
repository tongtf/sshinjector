package cn.srv0.sshinjector.domain.vpn

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xbill.DNS.Type
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * `DnsResponseQueue.kt` 的队列语义与测试钩子 (B7 补强)。
 *
 * 每个用例都用独立 [DnsInterceptor] 实例 (队列/计数器都是实例状态), 不建 socket、
 * 不发真实 DNS 报文、不用 sleep; 需要挂起语义的地方用 [runTest] 的虚拟时间。
 */
class DnsResponseQueueTest {
    private val clientIp: InetAddress = InetAddress.getByName("10.0.0.2")
    private val serverIp: InetAddress = InetAddress.getByName("8.8.8.8")

    /** 只带端口标识的应答; 队列语义不依赖报文内容, 所以 data 为空。 */
    private fun response(port: Int): DnsInterceptor.DnsResponse =
        DnsInterceptor.DnsResponse(
            srcIp = serverIp,
            dstIp = clientIp,
            dstPort = port,
            data = ByteArray(0),
            // 构造时显式捕获当前代际 (DnsResponse 已无默认值): 用例按"建包时的会话"断言。
            generation = dnsSessionGeneration.get(),
        )

    @Test
    fun `offer and poll keep FIFO order`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            assertTrue(dns.offerDnsResponseForTest(response(1)))
            assertTrue(dns.offerDnsResponseForTest(response(2)))
            assertTrue(dns.offerDnsResponseForTest(response(3)))

            assertEquals(1, dns.pollResponse()?.dstPort)
            assertEquals(2, dns.pollResponse()?.dstPort)
            assertEquals(3, dns.pollResponse()?.dstPort)
        }

    @Test
    fun `poll on an empty queue returns null`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            // 空且未关闭: receiveCatching 会一直挂起 → 用虚拟时间超时证明"没有任何残留应答"。
            assertNull(withTimeoutOrNull(1L) { dns.pollResponse() })
            // 关闭后 receiveCatching 走 closed 分支, getOrNull() 立即给 null。
            dns.pendingResponses.close()
            assertNull(dns.pollResponse())
        }

    @Test
    fun `bounded queue accepts 2048 responses and rejects the 2049th`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            val shared = response(7) // 不可变对象复用: 2048 条只分配一次
            assertTrue(dns.offerDnsResponseForTest(response(1)))

            // 不写死容量: 一直塞到拒绝为止 (4096 只是防死循环的上界)。
            var accepted = 1
            while (accepted < 4096 && dns.offerDnsResponseForTest(shared)) {
                accepted++
            }
            assertEquals("有界队列容量必须是 2048 (见 PENDING_RESPONSE_CAPACITY)", 2048, accepted)
            assertEquals("循环里那次拒绝必须计数", 1, dns.droppedDnsResponsesForTest())

            assertFalse("满队列必须拒绝入队", dns.offerDnsResponseForTest(response(9)))
            assertEquals("每次拒绝都要累加丢弃数", 2, dns.droppedDnsResponsesForTest())

            assertEquals("最老的先出", 1, dns.pollResponse()?.dstPort)
            assertEquals(7, dns.pollResponse()?.dstPort)
            dns.clearPendingResponses()
        }

    @Test
    fun `clearPendingResponses drains the queue without closing it`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            repeat(3) { assertTrue(dns.offerDnsResponseForTest(response(it + 1))) }

            dns.clearPendingResponses()

            assertTrue("排空后队列必须为空", dns.pendingResponses.tryReceive().isFailure)
            assertNull("pollResponse 不得再取到旧会话的应答", withTimeoutOrNull(1L) { dns.pollResponse() })
            // 排空 ≠ 关闭: 后续应答仍可入队
            assertTrue(dns.offerDnsResponseForTest(response(4)))
            assertEquals(4, dns.pollResponse()?.dstPort)
        }

    @Test
    fun `query id wraps inside 1 to 65535`() {
        val dns = DnsInterceptor()

        dns.setQueryIdCounterForTest(0xFFFE)
        assertEquals("65535 仍是合法 ID", 0xFFFF, dns.nextQueryIdForTest())
        assertEquals("回绕目标是 1 (0 表示'未设置')", 1, dns.nextQueryIdForTest())
        assertEquals("回绕后继续递增", 2, dns.nextQueryIdForTest())

        dns.setQueryIdCounterForTest(0)
        assertEquals(1, dns.nextQueryIdForTest())

        dns.setQueryIdCounterForTest(0xFFFF)
        assertEquals(1, dns.nextQueryIdForTest())
    }

    @Test
    fun `resetSessionState advances the generation and clears queued responses`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            assertTrue(dns.offerDnsResponseForTest(response(1)))
            assertTrue(dns.offerDnsResponseForTest(response(2)))
            dns.seedPendingQueryForTest(queryId = 9001, qname = "session.example")
            val before = dns.sessionGenerationForTest()

            dns.resetSessionState()

            assertEquals("会话边界必须推进代际", before + 1, dns.sessionGenerationForTest())
            assertEquals("会话边界必须清在途查询", 0, dns.getStats().pendingQueries)
            assertNull("会话边界必须排空待投递应答", withTimeoutOrNull(1L) { dns.pollResponse() })

            dns.resetSessionState()
            assertEquals("每次 reset 都推进一代", before + 2, dns.sessionGenerationForTest())
        }

    @Test
    fun `response built before a session reset is rejected at offer after it`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            val stale = response(11) // 建包时捕获当前代际
            val staleBefore = dns.staleDnsResponsesForTest()
            val droppedBefore = dns.droppedDnsResponsesForTest()

            dns.resetSessionState() // 会话切换: 代际 +1, 队列排空

            assertFalse("旧会话组出的应答不得入队", dns.offerDnsResponseForTest(stale))
            assertEquals("跨会话拒绝必须单独计数", staleBefore + 1, dns.staleDnsResponsesForTest())
            assertEquals("不得混入队列满丢弃", droppedBefore, dns.droppedDnsResponsesForTest())
            assertNull("队列必须保持为空", withTimeoutOrNull(1L) { dns.pollResponse() })

            // 新代际的应答照常投递, 且不累计陈旧计数
            assertTrue(dns.offerDnsResponseForTest(response(12)))
            assertEquals(12, dns.pollResponse()?.dstPort)
            assertEquals("正常路径不得累计陈旧计数", staleBefore + 1, dns.staleDnsResponsesForTest())
        }

    // ---- 投递闸门: poll 之后、写 TUN 之前复查代际 (reset 竞态的残余窗口) ----

    @Test
    fun `a current generation response passes the delivery gate`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            val staleBefore = dns.staleDnsResponsesForTest()
            assertTrue(dns.offerDnsResponseForTest(response(41)))
            val inHand = dns.pollResponse()
            assertNotNull(inHand)

            assertTrue("当前代际的应答必须放行", dns.acceptForDelivery(inHand!!))
            assertEquals("放行不得累计陈旧计数", staleBefore, dns.staleDnsResponsesForTest())
        }

    /**
     * poll 已把应答取到手上、随后会话切换: reset 排空队列却管不到手上这条,
     * 投递前复核必须把它拦下 (= 不写 TUN), 并计入跨会话计数。
     * 单线程顺序确定, 不依赖调度。
     */
    @Test
    fun `a response polled before a session reset is dropped at the delivery gate`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            assertTrue(dns.offerDnsResponseForTest(response(42)))
            val inHand = dns.pollResponse() // 投递循环已取出
            assertNotNull(inHand)
            val staleBefore = dns.staleDnsResponsesForTest()
            val droppedBefore = dns.droppedDnsResponsesForTest()

            dns.resetSessionState() // 会话切换

            assertFalse("切换后不得再写 TUN", dns.acceptForDelivery(inHand!!))
            assertEquals("跨会话投递拒绝必须单独计数", staleBefore + 1, dns.staleDnsResponsesForTest())
            assertEquals("不得混入队列满丢弃", droppedBefore, dns.droppedDnsResponsesForTest())
            assertNull("队列必须保持为空", dns.pendingResponses.tryReceive().getOrNull())
        }

    /** 队列为空时投递循环走原路径: poll 拿不到条目, 也就不会触发代际复核/陈旧计数。 */
    @Test
    fun `enqueue then reset then poll yields nothing to deliver`() =
        runTest(timeout = 30.seconds) {
            val dns = DnsInterceptor()
            assertTrue(dns.offerDnsResponseForTest(response(43)))
            val staleBefore = dns.staleDnsResponsesForTest()

            dns.resetSessionState() // 排空队列

            assertNull("reset 之后 poll 不得再取到旧会话的应答", withTimeoutOrNull(1L) { dns.pollResponse() })
            assertEquals("没有可投递条目就不会累计陈旧计数", staleBefore, dns.staleDnsResponsesForTest())
        }

    @Test
    fun `seeded pending query is stored under the current generation and consumed once`() {
        val dns = DnsInterceptor()
        val generation = dns.seedPendingQueryForTest(queryId = 9002, qname = "seed.example", qtype = Type.AAAA)

        assertEquals("默认代际 = 当前会话代际", dns.sessionGenerationForTest(), generation)
        assertEquals(1, dns.getStats().pendingQueries)

        val pending = dns.takePendingQueryOrNull(9002)
        assertNotNull(pending)
        assertEquals("seed.example.", pending!!.question.name.toString())
        assertEquals(Type.AAAA, pending.question.type)
        assertNull("取出即消费, 第二次必须为空", dns.takePendingQueryOrNull(9002))
        assertEquals(0, dns.getStats().pendingQueries)
    }

    @Test
    fun `seeding the same query id overwrites instead of growing the map`() {
        val dns = DnsInterceptor()
        dns.seedPendingQueryForTest(queryId = 9003, qname = "first.example")
        dns.seedPendingQueryForTest(queryId = 9003, qname = "second.example")

        assertEquals(1, dns.getStats().pendingQueries)
        assertEquals(
            "second.example.",
            dns
                .takePendingQueryOrNull(9003)
                ?.question
                ?.name
                ?.toString(),
        )
    }

    @Test
    fun `a query seeded with a stale generation is dropped on take`() {
        val dns = DnsInterceptor()
        val current = dns.sessionGenerationForTest()
        dns.seedPendingQueryForTest(queryId = 9004, qname = "stale.example", generation = current - 1)

        assertNull("跨会话的在途查询必须被丢弃", dns.takePendingQueryOrNull(9004))
        assertEquals("丢弃也要 remove (不留在表里)", 0, dns.getStats().pendingQueries)
    }

    // ---- 会话锁: "比对代际 + 入队" 与 reset 互斥 (跨会话窗口的关闭证明) ----

    /**
     * offer 必须在 [DnsInterceptor.sessionLock] 内完成"比对代际 + 入队": 持锁期间它既不能
     * 完成, 也不能入队。没有这把锁时, 比对通过后插入一次 reset 就能把旧会话的应答留在
     * 新会话的队列里。
     *
     * 线程 daemon + 全部 [CountDownLatch.await] 都有界 (项目曾因无界等待挂死 CI 26 分钟)。
     * 断言只有一条时序方向: "持锁期间不得完成" 在任何调度下都不会误报 (它只可能漏报),
     * 释放后的完成断言则保证 offer 真的跑完了。
     */
    @Test
    fun `offer cannot enqueue while the session lock is held`() {
        val dns = DnsInterceptor()
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var accepted = false
        val thread =
            Thread {
                started.countDown()
                accepted = dns.offerDnsResponseForTest(response(21))
                finished.countDown()
            }.apply { isDaemon = true }

        synchronized(dns.sessionLock) {
            thread.start()
            assertTrue("offer 线程必须启动 (有界等待)", started.await(5, TimeUnit.SECONDS))
            assertFalse("持锁期间 offer 不得完成", finished.await(200, TimeUnit.MILLISECONDS))
            assertNull("持锁期间不得入队", dns.pendingResponses.tryReceive().getOrNull())
        }

        assertTrue("释放后 offer 必须完成 (有界等待)", finished.await(5, TimeUnit.SECONDS))
        assertTrue("正常代际的应答必须入队", accepted)
        assertEquals(
            21,
            dns.pendingResponses
                .tryReceive()
                .getOrNull()
                ?.dstPort,
        )
    }

    /** reset 同样在 [DnsInterceptor.sessionLock] 内: 持锁期间代际不得推进, 释放后恰好推进一代。 */
    @Test
    fun `reset cannot advance the generation while the session lock is held`() {
        val dns = DnsInterceptor()
        val before = dns.sessionGenerationForTest()
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val thread =
            Thread {
                started.countDown()
                dns.resetSessionState()
                finished.countDown()
            }.apply { isDaemon = true }

        synchronized(dns.sessionLock) {
            thread.start()
            assertTrue("reset 线程必须启动 (有界等待)", started.await(5, TimeUnit.SECONDS))
            assertFalse("持锁期间 reset 不得完成", finished.await(200, TimeUnit.MILLISECONDS))
            assertEquals("持锁期间代际不得推进", before, dns.sessionGenerationForTest())
        }

        assertTrue("释放后 reset 必须完成 (有界等待)", finished.await(5, TimeUnit.SECONDS))
        assertEquals("释放后必须恰好推进一代", before + 1, dns.sessionGenerationForTest())
    }

    /**
     * reset 先拿到锁: 等在锁上的旧代际应答必须被拒绝, 绝不能进入新会话的队列。
     *
     * 这是新设计下该竞争的唯一确定形态: offer 一旦持锁, reset 就只能排在它之后; 反之
     * reset 持锁时 offer 只能等 reset 完成后再判代际。本例用同线程可重入的 reset 精确
     * 制造 "offer 已等在锁上, 会话在它拿到锁之前结束" 的顺序, 结果不依赖调度。
     */
    @Test
    fun `reset that wins the lock rejects a waiting stale offer`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val stale = response(31) // 建包时捕获当前代际
        val staleBefore = dns.staleDnsResponsesForTest()
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var accepted = true
        val thread =
            Thread {
                started.countDown()
                accepted = dns.offerDnsResponseForTest(stale)
                finished.countDown()
            }.apply { isDaemon = true }

        synchronized(dns.sessionLock) {
            thread.start()
            assertTrue("offer 线程必须启动 (有界等待)", started.await(5, TimeUnit.SECONDS))
            // offer 已等在锁上; 会话在这里结束 (同线程可重入): 代际推进 + 队列排空
            dns.resetSessionState()
        }

        assertTrue("offer 必须结束 (有界等待)", finished.await(5, TimeUnit.SECONDS))
        assertFalse("旧代际应答不得入队", accepted)
        assertEquals("跨会话拒绝必须单独计数", staleBefore + 1, dns.staleDnsResponsesForTest())
        assertNull("队列必须保持为空", dns.pendingResponses.tryReceive().getOrNull())
    }

    /** 队列满只计 [DnsInterceptor.droppedDnsResponses], 绝不混入跨会话的 stale 计数。 */
    @Test
    fun `queue full rejection never touches the stale counter`() {
        val dns = DnsInterceptor()
        val shared = response(7)
        while (dns.offerDnsResponseForTest(shared)) {
            // 填到拒绝为止 (容量有界, 循环必然结束)
        }
        val staleBefore = dns.staleDnsResponsesForTest()
        val droppedBefore = dns.droppedDnsResponsesForTest()

        assertFalse(dns.offerDnsResponseForTest(response(8)))

        assertEquals("满队列必须计数", droppedBefore + 1, dns.droppedDnsResponsesForTest())
        assertEquals("满队列绝不算跨会话", staleBefore, dns.staleDnsResponsesForTest())
        dns.clearPendingResponses()
    }

    /**
     * 并发压力冒烟: 多线程交替 reset / 正常 offer / 陈旧 offer, 必须在有界时间内全部结束
     * (锁序无死锁), 且最后一次 reset 之后队列必然为空 —— reset 与 offer 互斥, 不会再有
     * 旧应答漏进新会话。
     */
    @Test
    fun `concurrent reset and offer terminate without deadlock and leave an empty queue`() {
        val dns = DnsInterceptor()
        val workers = 4
        val iterations = 500
        val start = CountDownLatch(1)
        val done = CountDownLatch(workers)
        val failures = ConcurrentLinkedQueue<Throwable>()

        repeat(workers) { w ->
            Thread {
                try {
                    assertTrue("worker 必须被同时放行", start.await(30, TimeUnit.SECONDS))
                    repeat(iterations) { i ->
                        when ((w + i) % 3) {
                            0 -> dns.resetSessionState()
                            1 -> dns.offerDnsResponseForTest(response(1000 + i))
                            else ->
                                dns.offerDnsResponseForTest(
                                    DnsInterceptor.DnsResponse(
                                        srcIp = serverIp,
                                        dstIp = clientIp,
                                        dstPort = i,
                                        data = ByteArray(0),
                                        generation = dns.sessionGenerationForTest() - 1,
                                    ),
                                )
                        }
                    }
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        start.countDown()
        assertTrue("并发 reset/offer 必须在有界时间内结束 (无死锁): $failures", done.await(30, TimeUnit.SECONDS))
        assertTrue("worker 不得抛异常: $failures", failures.isEmpty())

        val beforeFinal = dns.sessionGenerationForTest()
        dns.resetSessionState()
        assertEquals(beforeFinal + 1, dns.sessionGenerationForTest())
        assertNull("最终 reset 之后队列必须为空", dns.pendingResponses.tryReceive().getOrNull())
    }
}
