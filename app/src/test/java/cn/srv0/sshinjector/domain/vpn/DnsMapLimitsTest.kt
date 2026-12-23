package cn.srv0.sshinjector.domain.vpn

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xbill.DNS.Type

/**
 * `DnsInterceptor.applyMapLimits(fake, real, cache)` 的容量下发语义 (B7 补强)。
 *
 * 契约 (见 DnsFakeIp.kt 的 KDoc): 只在会话边界调用; 映射表容量**只要变化**
 * (增大或缩小都算) 就整表重建, 所以"缩到新容量"实际是"清空 + 换新上限", 不是逐条淘汰。
 * DNS 应答缓存是唯一按容量逐条淘汰的表, 且淘汰只看 ConcurrentHashMap 的迭代顺序。
 *
 * 所有用例都用真实 [DnsInterceptor]: 映射表与容量都是 companion 上的共享状态,
 * 因此每个用例先由 [baseline] 整体归零, 结束后由 [restoreDefaults] 还原,
 * 不依赖执行顺序。不发 DNS 报文、不建 socket、不 sleep。
 */
class DnsMapLimitsTest {
    @After
    fun restoreDefaults() {
        val dns = DnsInterceptor()
        installCapacities(
            dns,
            fake = DnsInterceptor.MAX_IP_DOMAIN_MAP_SIZE,
            real = DnsInterceptor.MAX_REAL_IP_MAP_SIZE,
            cache = DnsInterceptor.MAX_DNS_CACHE_SIZE,
        )
        dns.dnsCache.clear()
    }

    // ---- 用例 ----

    @Test
    fun `shrinking the fake table rebuilds it empty at exactly the new capacity`() {
        val dns = baseline(fake = 8)
        repeat(6) { i -> dns.seedFakeIpMappingForTest("198.18.0.${i + 1}", "f$i.example") }
        dns.domainToIp.put("f0.example.${Type.A}", "198.18.0.1")

        dns.applyMapLimits(fake = 3, real = 8, cache = 16)

        assertEquals("容量字段必须精确等于下发值", 3, dns.fakeMapCapacity)
        assertEquals("fake 参数同时决定正向表容量", 3, dns.domainMapCapacity)
        assertEquals("容量变化是整表重建, 不是逐条淘汰到 3 条", 0, dns.ipToDomain.size)
        assertEquals(0, dns.domainToIp.size)

        // 新上限真的生效: 再灌 5 条, trim 后压回 3
        repeat(5) { i -> dns.seedFakeIpMappingForTest("198.18.1.${i + 1}", "n$i.example") }
        dns.trimMappingsForTest()
        assertEquals(3, dns.ipToDomain.size)
    }

    @Test
    fun `growing capacity also rebuilds mapping tables`() {
        val dns = baseline(fake = 4, real = 2, cache = 4)
        dns.seedFakeIpMappingForTest("198.18.0.1", "grow.example")
        dns.seedRealIpMappingForTest("93.184.216.34", "grow-real.example")
        dns.cacheDns("t|grow.example.${Type.A}", freshEntry())

        dns.applyMapLimits(fake = 8, real = 4, cache = 8)

        assertEquals(8, dns.fakeMapCapacity)
        assertEquals(4, dns.realMapCapacity)
        assertEquals("增大同样整表重建 (判定是 !=, 不是 <)", 0, dns.ipToDomain.size)
        assertEquals(0, dns.realIpToDomain.size)
        assertEquals("DNS 缓存不参与映射表重建, 只受 cache 容量约束", 1, dns.dnsCache.size)
        assertEquals(8, dns.dnsCacheCapacity)
    }

    @Test
    fun `fake and real tables are capped independently`() {
        val dns = baseline(fake = 16, real = 16, cache = 16)
        dns.seedFakeIpMappingForTest("198.18.0.1", "fake.example")
        dns.seedRealIpMappingForTest("93.184.216.34", "real.example")

        dns.applyMapLimits(fake = 2, real = 16, cache = 16)

        assertNull("假 IP 表被重建", dns.lookupDomain("198.18.0.1"))
        assertEquals("真实 IP 表容量未变 → 不得重建", "real.example", dns.lookupDomain("93.184.216.34"))

        dns.seedFakeIpMappingForTest("198.18.0.2", "fake2.example")
        dns.applyMapLimits(fake = 2, real = 3, cache = 16)

        assertNull("真实 IP 表被重建", dns.lookupDomain("93.184.216.34"))
        assertEquals("假 IP 表容量未变 → 不得重建", "fake2.example", dns.lookupDomain("198.18.0.2"))
        assertEquals(3, dns.realMapCapacity)
        assertEquals(2, dns.fakeMapCapacity)
    }

    @Test
    fun `dns cache is trimmed by iteration order down to the exact capacity`() {
        val dns = baseline(cache = 64)
        val seeded = (1..10).map { "t|e$it.example.${Type.A}" }
        seeded.forEach { dns.cacheDns(it, freshEntry()) }
        val fakeTable = dns.ipToDomain
        val iterationOrder = dns.dnsCache.keys.toList()

        dns.applyMapLimits(fake = 16, real = 8, cache = 4)

        assertEquals(4, dns.dnsCacheCapacity)
        assertSame("只回收缓存时不得重建映射表", fakeTable, dns.ipToDomain)
        // 超出量在循环前一次算出 (`toRemove = size - cache`), 不随每轮 remove 减半:
        assertEquals("必须精确压到新容量 (10 → 4)", 4, dns.dnsCache.size)
        assertEquals(6, seeded.count { !dns.dnsCache.containsKey(it) })
        assertEquals(
            "淘汰的是迭代序最前的条目, 保留的恰是迭代序最后的 4 条",
            iterationOrder.takeLast(4).toSet(),
            dns.dnsCache.keys.toSet(),
        )
        assertTrue("淘汰只能发生在已播种的键上", dns.dnsCache.keys.all { it in seeded })

        dns.applyMapLimits(fake = 16, real = 8, cache = 16)
        assertEquals("上调容量不得再淘汰", 4, dns.dnsCache.size)

        // 第二组尺寸 (12 → 5, 超出 7): 回归旧实现只删 ceil(7/2)=4 条停在 8 条的情形。
        dns.dnsCache.clear()
        val second = (1..12).map { "t|s$it.example.${Type.A}" }
        second.forEach { dns.cacheDns(it, freshEntry()) }
        dns.applyMapLimits(fake = 16, real = 8, cache = 5)
        assertEquals(5, dns.dnsCacheCapacity)
        assertEquals("12 → 5", 5, dns.dnsCache.size)
        assertEquals(7, second.count { !dns.dnsCache.containsKey(it) })
    }

    @Test
    fun `cache trim gives expired entries no priority`() {
        val dns = baseline(cache = 8)
        listOf("e1", "e2", "e3").forEach { dns.cacheDns(it, expiredEntry()) }

        dns.applyMapLimits(fake = 16, real = 8, cache = 2)

        // n=3, c=2 → 只淘汰 ceil(1/2)=1 条; 与 cacheDns 不同, 这里不清过期条目。
        assertEquals(2, dns.dnsCache.size)
        assertTrue(
            "applyMapLimits 只按迭代顺序淘汰, 不区分过期与否",
            dns.dnsCache.values.all { it.expireAt < System.currentTimeMillis() },
        )
    }

    @Test
    fun `non positive capacity ignores the whole call`() {
        val dns = baseline(fake = 8, real = 8, cache = 8)
        dns.seedFakeIpMappingForTest("198.18.0.1", "zero.example")
        dns.seedRealIpMappingForTest("93.184.216.34", "zero-real.example")
        dns.cacheDns("t|zero.example.${Type.A}", freshEntry())

        dns.applyMapLimits(fake = 0, real = 4, cache = 4)

        assertEquals("fake 非法 → real 也不得部分生效", 8, dns.realMapCapacity)
        assertEquals(8, dns.dnsCacheCapacity)

        dns.applyMapLimits(fake = 4, real = -1, cache = 0)

        assertEquals("real 非法同样整次忽略", 8, dns.fakeMapCapacity)
        assertEquals("cache 不做下限 clamp, 而是整次不生效", 8, dns.dnsCacheCapacity)
        assertEquals(1, dns.dnsCache.size)
        assertNotNull(dns.lookupDomain("198.18.0.1"))
        assertNotNull(dns.lookupDomain("93.184.216.34"))
    }

    @Test
    fun `repeated applyMapLimits with identical values does not rebuild again`() {
        val dns = baseline(fake = 8, real = 8, cache = 8)
        dns.applyMapLimits(fake = 4, real = 4, cache = 4)
        dns.seedFakeIpMappingForTest("198.18.0.5", "keep.example")
        dns.seedRealIpMappingForTest("93.184.216.40", "keep-real.example")
        dns.cacheDns("t|keep.example.${Type.A}", freshEntry())
        val fakeTable = dns.ipToDomain
        val realTable = dns.realIpToDomain

        dns.applyMapLimits(fake = 4, real = 4, cache = 4)
        dns.applyMapLimits(fake = 4, real = 4, cache = 4)

        assertSame("容量未变必须复用同一张表 (不重建)", fakeTable, dns.ipToDomain)
        assertSame(realTable, dns.realIpToDomain)
        assertEquals("keep.example", dns.lookupDomain("198.18.0.5"))
        assertEquals("keep-real.example", dns.lookupDomain("93.184.216.40"))
        assertTrue(dns.dnsCache.containsKey("t|keep.example.${Type.A}"))
    }

    // ---- helpers ----

    /** 共享状态归零: 每个用例从固定容量与空表开始, 不依赖执行顺序。 */
    private fun baseline(
        fake: Int = 16,
        real: Int = 8,
        cache: Int = 16,
    ): DnsInterceptor =
        DnsInterceptor().also {
            installCapacities(it, fake, real, cache)
            it.dnsCache.clear()
        }

    private fun installCapacities(
        dns: DnsInterceptor,
        fake: Int,
        real: Int,
        cache: Int,
    ) {
        dns.ipToDomain = LruStringMap(fake)
        dns.domainToIp = LruStringMap(fake)
        dns.realIpToDomain = LruStringMap(real)
        dns.fakeMapCapacity = fake
        dns.domainMapCapacity = fake
        dns.realMapCapacity = real
        dns.dnsCacheCapacity = cache
    }

    /** 过 `expireAt` 远在未来的条目 (容量淘汰只应关注过期与否)。 */
    private fun freshEntry() =
        DnsInterceptor.CacheEntry(
            records = emptyList(),
            expireAt = System.currentTimeMillis() + 60_000L,
        )

    /** 已过期的条目: 定时清理/`cacheDns` 都用严格小于比较 `expireAt < now`。 */
    private fun expiredEntry() =
        DnsInterceptor.CacheEntry(
            records = emptyList(),
            expireAt = System.currentTimeMillis() - 60_000L,
        )
}
