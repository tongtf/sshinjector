package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.xbill.DNS.DClass
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Type
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `dns-probe` 探测池的饱和策略 (R2): 有界队列 + 拒绝即结算。
 *
 * 旧实现: 无界 `LinkedBlockingQueue` + 默认 `AbortPolicy`。持续负载下队列无界增长, 且
 * `RejectedExecutionException` 冒到 `processDnsQuery` 被记成 ERROR 时 pending 仍留到 30s 超时。
 *
 * 新实现: 队列上限 [DnsInterceptor.PROBE_QUEUE_CAPACITY]; 拒绝时计数 + 一条节流 WARNING
 * (静态键) + 只结算被拒查询 ([DnsInterceptor.ProbeTask] 携带 queryId, 见
 * `DnsInterceptor.onProbeTaskRejected`); 认不出被拒任务时退回整体结算。
 *
 * 全部确定性: 闩锁同步 + 有界等待, 无 sleep。
 */
class DnsProbeExecutorTest {
    private val created = mutableListOf<DnsInterceptor>()

    @Before
    fun resetProcessState() {
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    @After
    fun cleanup() {
        created.forEach {
            it.executor.shutdownNow()
            it.close()
        }
        created.clear()
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    private fun newInterceptor(): DnsInterceptor = DnsInterceptor().also { created += it }

    @Test
    fun `saturated probe pool rejects without blocking and settles pending queries`() {
        val dns = newInterceptor()
        assertEquals(
            "探测池必须是有界的 (空队列时剩余容量 = 上限)",
            DnsInterceptor.PROBE_QUEUE_CAPACITY,
            dns.executor.queue.remainingCapacity(),
        )
        val release = CountDownLatch(1)
        val running = CountDownLatch(2)
        val finished = CountDownLatch(2 + DnsInterceptor.PROBE_QUEUE_CAPACITY)

        repeat(2) { dns.executor.execute(GatedTask(running, release, finished)) }
        assertTrue("两条探测线程必须都进入运行态", running.await(10, TimeUnit.SECONDS))
        repeat(DnsInterceptor.PROBE_QUEUE_CAPACITY) { dns.executor.execute(GatedTask(null, release, finished)) }
        assertEquals("队列必须已被填满", DnsInterceptor.PROBE_QUEUE_CAPACITY, dns.executor.queue.size)

        val pendings = (1..3).map { seedPending(dns, queryId = 100 + it, originalId = 200 + it) }

        // 第 65 个任务: 队列满 → 拒绝。必须在 release 之前返回, 且不阻塞调用线程。
        val rejectedRan = AtomicBoolean(false)
        val startedAt = System.nanoTime()
        dns.executor.execute(Runnable { rejectedRan.set(true) })
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertTrue("拒绝不得阻塞提交线程 (实测 ${elapsedMs}ms)", elapsedMs < 5_000)
        assertEquals("拒绝必须计数", 1L, dns.rejectedProbeTaskCount())
        assertEquals("被拒任务不得入队", DnsInterceptor.PROBE_QUEUE_CAPACITY, dns.executor.queue.size)

        // 回退策略 (任务不带 queryId 时): 整体结算在途查询 (摘除 + SERVFAIL) ——
        // 处理器认不出被拒者, 整体结算保证被拒的那条一定在内。
        pendings.forEach { assertNull("pending 必须被摘除 (queryId=${it.queryId})", dns.pendingQueries[it.queryId]) }
        val served = drainResponses(dns)
        assertEquals("每条被结算的查询各回一条应答", pendings.size, served.size)
        assertEquals(
            "错误应答必须带原查询 ID",
            pendings.map { it.originalQueryId }.toSet(),
            served.map { Message(it.data).header.id }.toSet(),
        )
        assertTrue(
            "错误应答必须是 SERVFAIL (客户端才会快速重试)",
            served.all { Message(it.data).header.rcode == Rcode.SERVFAIL },
        )
        assertTrue("应答必须属于当前会话", served.all { it.generation == dns.sessionGenerationForTest() })

        // 释放后队列排空, 新任务照常执行 (未饱和语义不变)。
        release.countDown()
        assertTrue("排队任务必须在释放后全部结束", finished.await(10, TimeUnit.SECONDS))
        val ranAfterRelease = CountDownLatch(1)
        dns.executor.execute { ranAfterRelease.countDown() }
        assertTrue("释放后新任务必须被执行", ranAfterRelease.await(10, TimeUnit.SECONDS))
        assertFalse("被拒任务永远不得执行", rejectedRan.get())
    }

    @Test
    fun `rejecting a probe task settles only its own query and leaves the rest pending`() {
        val dns = newInterceptor()
        val release = CountDownLatch(1)
        val running = CountDownLatch(2)
        val finished = CountDownLatch(2 + DnsInterceptor.PROBE_QUEUE_CAPACITY)
        val rejected = seedPending(dns, queryId = 100, originalId = 200)
        val other = seedPending(dns, queryId = 101, originalId = 201)
        try {
            repeat(2) { dns.executor.execute(GatedTask(running, release, finished)) }
            assertTrue("两条探测线程必须都进入运行态", running.await(10, TimeUnit.SECONDS))
            repeat(DnsInterceptor.PROBE_QUEUE_CAPACITY) { dns.executor.execute(GatedTask(null, release, finished)) }

            // 队列满 → 拒绝。被拒任务带 queryId: 只中止它自己, 其余在途查询不受影响。
            val startedAt = System.nanoTime()
            dns.executor.execute(DnsInterceptor.ProbeTask(rejected.queryId) {})
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertTrue("拒绝不得阻塞提交线程 (实测 ${elapsedMs}ms)", elapsedMs < 5_000)
            assertEquals("拒绝必须计数", 1L, dns.rejectedProbeTaskCount())
            assertNull("被拒查询必须在拒绝当时结算", dns.pendingQueries[rejected.queryId])
            assertNotNull("运行中的查询不得被误杀", dns.pendingQueries[other.queryId])

            val served = drainResponses(dns)
            assertEquals("只允许被拒查询的一条应答", 1, served.size)
            assertEquals("应答必须带被拒查询的原 ID", rejected.originalQueryId, Message(served.single().data).header.id)
            assertEquals("被拒查询必须回 SERVFAIL", Rcode.SERVFAIL, Message(served.single().data).header.rcode)

            release.countDown()
            assertTrue("排队任务必须在释放后全部结束", finished.await(10, TimeUnit.SECONDS))
            assertEquals("释放后其它查询仍未被结算", other.queryId, dns.pendingQueries.keys.single())

            // 释放后再跑一条指向已结算 queryId 的任务: 生产 body 找不到 pending → 直接 no-op。
            val noOpRan = CountDownLatch(1)
            dns.executor.execute(
                DnsInterceptor.ProbeTask(rejected.queryId) {
                    if (dns.pendingQueries[rejected.queryId] == null) noOpRan.countDown()
                },
            )
            assertTrue("已结算查询的后续任务必须能空转退出", noOpRan.await(10, TimeUnit.SECONDS))
            assertTrue("不得补发第二条应答", drainResponses(dns).isEmpty())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `production submission path hands a ProbeTask to the rejection handler`() {
        val dns = newInterceptor()
        val release = CountDownLatch(1)
        val running = CountDownLatch(2)
        val finished = CountDownLatch(2 + DnsInterceptor.PROBE_QUEUE_CAPACITY)
        val rejected = seedPending(dns, queryId = 100, originalId = 200)
        val other = seedPending(dns, queryId = 101, originalId = 201)
        try {
            repeat(2) { dns.executor.execute(GatedTask(running, release, finished)) }
            assertTrue("两条探测线程必须都进入运行态", running.await(10, TimeUnit.SECONDS))
            repeat(DnsInterceptor.PROBE_QUEUE_CAPACITY) { dns.executor.execute(GatedTask(null, release, finished)) }

            // 真实提交点 (DnsSystemResolver.sendDnsOverProtectedSocket): 队列满时必须在调用
            // 线程上同步返回, 且处理器认得出被拒的 queryId (execute(ProbeTask), 不是 submit
            // 包出的 FutureTask) → 只结算这一条。旧实现 (submit) 会整体结算, 下面断言全失败。
            val query =
                Message.newQuery(Record.newRecord(Name.fromString("rejected.example."), Type.A, DClass.IN))
            val startedAt = System.nanoTime()
            dns.sendDnsOverProtectedSocket(query.toWire(), rejected.queryId)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertTrue("拒绝不得阻塞提交线程 (实测 ${elapsedMs}ms)", elapsedMs < 5_000)
            assertEquals("拒绝必须计数", 1L, dns.rejectedProbeTaskCount())
            assertNull("被拒查询必须在拒绝当时结算", dns.pendingQueries[rejected.queryId])
            assertNotNull("其它在途查询不得被误杀 (submit 提交时这里必然失败)", dns.pendingQueries[other.queryId])

            val served = drainResponses(dns)
            assertEquals("只允许被拒查询的一条应答", 1, served.size)
            assertEquals("应答必须带被拒查询的原 ID", rejected.originalQueryId, Message(served.single().data).header.id)
            assertEquals("被拒查询必须回 SERVFAIL", Rcode.SERVFAIL, Message(served.single().data).header.rcode)
        } finally {
            release.countDown()
            finished.await(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `rejection warning is throttled under one static key`() {
        var now = 1_000_000L
        AppLogHub.resetForTest { now }
        val dns = newInterceptor()
        val release = CountDownLatch(1)
        val running = CountDownLatch(2)
        val finished = CountDownLatch(2 + DnsInterceptor.PROBE_QUEUE_CAPACITY)
        try {
            repeat(2) { dns.executor.execute(GatedTask(running, release, finished)) }
            assertTrue(running.await(10, TimeUnit.SECONDS))
            repeat(DnsInterceptor.PROBE_QUEUE_CAPACITY) { dns.executor.execute(GatedTask(null, release, finished)) }

            dns.executor.execute(Runnable {})
            dns.executor.execute(Runnable {})
            assertEquals("两次拒绝都必须计数", 2L, dns.rejectedProbeTaskCount())
            assertEquals("同一节流窗口内只允许一条 WARNING", 1, rejectionWarnings())

            now += 10_000L
            dns.executor.execute(Runnable {})
            assertEquals("窗口过后放行下一条", 2, rejectionWarnings())
        } finally {
            release.countDown()
            finished.await(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `below capacity tasks run normally and nothing is rejected`() {
        val dns = newInterceptor()
        val ran = CountDownLatch(1)
        dns.executor.execute { ran.countDown() }
        assertTrue("未饱和时任务照常执行", ran.await(10, TimeUnit.SECONDS))
        assertEquals("未饱和时不得有拒绝", 0L, dns.rejectedProbeTaskCount())
    }

    /** 种一条在途查询 (显式时间戳/代际, 不依赖时钟)。 */
    private fun seedPending(
        dns: DnsInterceptor,
        queryId: Int,
        originalId: Int,
    ): DnsInterceptor.DnsPendingQuery =
        DnsInterceptor
            .DnsPendingQuery(
                queryId = queryId,
                originalQueryId = originalId,
                srcIp = InetAddress.getByName("10.0.0.2"),
                srcPort = 40_000 + queryId,
                dstIp = InetAddress.getByName("8.8.8.8"),
                dstPort = 53,
                question = Record.newRecord(Name.fromString("q$queryId.example."), Type.A, DClass.IN),
                timestamp = queryId.toLong(),
                generation = dns.sessionGenerationForTest(),
            ).also { dns.pendingQueries[queryId] = it }

    /** 取走当前全部待投递应答 (非阻塞, 不 sleep)。 */
    private fun drainResponses(dns: DnsInterceptor): List<DnsInterceptor.DnsResponse> =
        buildList {
            while (true) {
                val response = dns.pendingResponses.tryReceive().getOrNull() ?: break
                add(response)
            }
        }

    private fun rejectionWarnings(): Int = AppLogHub.auditSnapshot().count { it.message.startsWith("DNS 探测任务被拒") }

    /** 占住一条探测线程直到 [release]; [started] 只在需要确认"已进入运行态"时传入。 */
    private class GatedTask(
        private val started: CountDownLatch?,
        private val release: CountDownLatch,
        private val finished: CountDownLatch,
    ) : Runnable {
        override fun run() {
            try {
                started?.countDown()
                release.await(AWAIT_SECONDS, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                finished.countDown()
            }
        }
    }

    private companion object {
        /** 有界等待: 失败时最多等这么久, 不会挂住测试。 */
        const val AWAIT_SECONDS = 30L
    }
}
