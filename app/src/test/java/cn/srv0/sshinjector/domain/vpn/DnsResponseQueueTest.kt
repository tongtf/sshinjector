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
        )

    @Test
    fun `offer and poll keep FIFO order`() =
        runTest {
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
        runTest {
            val dns = DnsInterceptor()
            // 空且未关闭: receiveCatching 会一直挂起 → 用虚拟时间超时证明"没有任何残留应答"。
            assertNull(withTimeoutOrNull(1L) { dns.pollResponse() })
            // 关闭后 receiveCatching 走 closed 分支, getOrNull() 立即给 null。
            dns.pendingResponses.close()
            assertNull(dns.pollResponse())
        }

    @Test
    fun `bounded queue accepts 2048 responses and rejects the 2049th`() =
        runTest {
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
        runTest {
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
        runTest {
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
}
