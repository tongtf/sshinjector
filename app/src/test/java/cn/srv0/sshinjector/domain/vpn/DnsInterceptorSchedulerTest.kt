package cn.srv0.sshinjector.domain.vpn

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xbill.DNS.DClass
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Type
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * `DnsInterceptor` 30s 维护任务的生命周期 (资源泄漏流 L45)。
 *
 * 旧实现: 每个实例在 `init` 里建一个 `ScheduledThreadPoolExecutor` 并排一个永不取消的周期任务
 * → 每个实例一条常驻 `dns-cleanup` 线程, 且任务强引用实例 = 未 close 的实例连同整张对象图
 * 活到进程结束 (测试里直接 new 的实例成百上千)。
 *
 * 新实现: 进程级共享调度器 (单 daemon 线程) + 每实例一个弱引用 [DnsInterceptor.CleanupTask]
 * + `close()` 取消句柄。本测试全部确定性, 不等 30s、不 sleep、不依赖 GC:
 * - 线程数: 数 `dns-cleanup` 线程;
 * - 任务语义: 直接驱动真实任务体 ([DnsInterceptor.runHousekeeping] 的确定时钟);
 * - 取消: 断言 future 被取消 (JDK 保证取消后的周期任务不再执行);
 * - 回收机制: 用"owner 已为 null"的 [DnsInterceptor.CleanupTask] + 真 future 做确定性替身,
 *   并对生产任务做结构断言 (字段只能是 `WeakReference`, 不得有强引用字段)。
 */
class DnsInterceptorSchedulerTest {
    private val created = mutableListOf<DnsInterceptor>()

    @After
    fun closeCreated() {
        created.forEach { it.close() }
        created.clear()
    }

    private fun newInterceptor(): DnsInterceptor = DnsInterceptor().also { created += it }

    @Test
    fun `many instances share one dns-cleanup thread`() {
        repeat(8) { newInterceptor() }

        val cleanupThreads = Thread.getAllStackTraces().keys.filter { it.name == "dns-cleanup" }

        assertEquals(
            "调度器必须是进程级共享的: 8 个实例只允许一条 dns-cleanup 线程 (旧实现每实例一条)",
            1,
            cleanupThreads.size,
        )
    }

    @Test
    fun `the scheduled task still runs the 30s housekeeping on a live instance`() {
        val dns = newInterceptor()
        val now = System.currentTimeMillis()

        val staleQuery = 11
        val freshQuery = 12
        dns.pendingQueries[staleQuery] =
            pendingQuery(staleQuery, now - DnsInterceptor.PENDING_QUERY_TIMEOUT_MS - 1_000)
        dns.pendingQueries[freshQuery] = pendingQuery(freshQuery, now)

        val staleCacheKey = "t|stale.example.${Type.A}"
        val freshCacheKey = "t|fresh.example.${Type.A}"
        dns.dnsCache[staleCacheKey] = DnsInterceptor.CacheEntry(emptyList(), now - 1_000)
        dns.dnsCache[freshCacheKey] = DnsInterceptor.CacheEntry(emptyList(), now + 60_000)

        dns.seedFakeIpMappingForTest("198.18.0.9", "released.example")
        dns.pendingFakeIpRelease["198.18.0.9"] = now - 1_000

        // LRU 淘汰: 小表灌超容量, 一轮维护后必须压回容量 (trim 只在低频任务里, 不在热路径)。
        dns.realIpToDomain = LruStringMap(2)
        repeat(3) { dns.seedRealIpMappingForTest("10.0.0.$it", "real$it.example") }

        // 计数器对齐: 正向表里的号码大于计数器时, 维护后计数器必须抬到它。
        dns.domainToIp.put("aligned.example.${Type.A}", "198.18.0.42")
        dns.fakeIpCounter.set(DnsInterceptor.FAKE_IP_BASE)

        // 驱动真实任务 (含弱引用闸门), 不是手抄一份任务体。
        dns.cleanupTaskForTest().run()

        assertFalse("超时在途查询必须清掉", dns.pendingQueries.containsKey(staleQuery))
        assertTrue("未超时在途查询必须保留", dns.pendingQueries.containsKey(freshQuery))
        assertFalse("过期缓存必须清掉", dns.dnsCache.containsKey(staleCacheKey))
        assertTrue("新鲜缓存必须保留", dns.dnsCache.containsKey(freshCacheKey))
        assertTrue("宽限期满的登记必须摘除", dns.pendingFakeIpRelease.isEmpty())
        assertNull("摘除登记时必须同时删掉反查映射", dns.lookupDomain("198.18.0.9"))
        assertEquals("LRU trim 必须把表压回容量", 2, dns.realIpToDomain.size)
        assertEquals(
            "假 IP 计数器必须对齐到剩余映射的最大值",
            (198 shl 24) or (18 shl 16) or 42,
            dns.fakeIpCounter.get(),
        )
        assertFalse("活实例的任务不得自取消", dns.cleanupFutureForTest().isCancelled)
    }

    @Test
    fun `close cancels the periodic future and is idempotent`() {
        val dns = newInterceptor()
        val future = dns.cleanupFutureForTest()
        assertFalse("构造后周期任务必须已排上", future.isCancelled || future.isDone)

        dns.close()

        assertTrue("close 必须取消周期任务 (取消后 JDK 保证不再执行)", future.isCancelled)

        dns.close()

        assertTrue("close 必须幂等", future.isCancelled)
    }

    @Test
    fun `a cleanup task whose owner is gone cancels itself`() {
        val executor = testScheduler()
        try {
            val future = executor.schedule({}, 1, TimeUnit.DAYS)
            val task = DnsInterceptor.CleanupTask(WeakReference<DnsInterceptor?>(null))

            task.bind(future)
            task.run()

            assertTrue("owner 已消失 (等价于被 GC) 时任务必须自取消, 否则每实例一个空任务永久占队列", future.isCancelled)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `binding a future after the task ran against a gone owner still cancels it`() {
        val executor = testScheduler()
        try {
            val future = executor.schedule({}, 1, TimeUnit.DAYS)
            val task = DnsInterceptor.CleanupTask(WeakReference<DnsInterceptor?>(null))

            // bind 与 run 的竞态: run 先执行时 future 还没绑定, 无法取消。
            task.run()
            task.bind(future)

            assertTrue("bind 必须补上 run 没来得及做的取消 (弱引用清空不可逆)", future.isCancelled)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `the scheduled task holds the instance only weakly`() {
        val dns = newInterceptor()
        val task = dns.cleanupTaskForTest()
        assertTrue("调度器上的任务必须是 CleanupTask: ${task.javaClass}", task is DnsInterceptor.CleanupTask)

        val fields = task.javaClass.declaredFields
        val ownerFields = fields.filter { it.type == WeakReference::class.java }
        assertEquals(
            "CleanupTask 必须恰好有一个 WeakReference 字段 (共享调度器永久持有任务): ${fields.map { it.type }}",
            1,
            ownerFields.size,
        )
        assertFalse(
            "CleanupTask 不得有能强引用 DnsInterceptor 的字段 (否则未 close 的实例永久驻留): " +
                "${fields.map { it.type }}",
            fields.any { it.type.isAssignableFrom(DnsInterceptor::class.java) },
        )

        val owner = ownerFields.single().apply { isAccessible = true }.get(task) as WeakReference<*>
        assertSame("弱引用当前必须指向本实例", dns, owner.get())
    }

    /** 单个 daemon 线程的测试调度器 (fake 用例专用; 名字刻意不与生产线程相同)。 */
    private fun testScheduler(): ScheduledThreadPoolExecutor =
        ScheduledThreadPoolExecutor(1) { r -> Thread(r, "dns-cleanup-test").apply { isDaemon = true } }

    private fun pendingQuery(
        id: Int,
        timestamp: Long,
    ): DnsInterceptor.DnsPendingQuery =
        DnsInterceptor.DnsPendingQuery(
            queryId = id,
            originalQueryId = id,
            srcIp = InetAddress.getLoopbackAddress(),
            srcPort = 5353,
            dstIp = null,
            dstPort = 53,
            question = Record.newRecord(Name.fromString("q$id.example."), Type.A, DClass.IN),
            timestamp = timestamp,
        )
}
