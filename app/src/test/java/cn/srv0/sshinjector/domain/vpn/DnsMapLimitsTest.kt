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
 * DNS 应答缓存是唯一按容量逐条淘汰的表, 且淘汰与 `cacheDns` 同一套语义:
 * 过期条目优先, 其余按 LRU (最近读过的最后淘汰), 精确压到容量。
 *
 * 所有用例都用真实 [DnsInterceptor]: 映射表与容量都是 `DnsInterceptor` 的实例字段
 * (不是 companion 共享状态), 每个用例先由 [baseline] 新建自己的实例并从固定容量与空表开始,
 * 因此不依赖执行顺序; 结束后由 [restoreDefaults] 对新实例还原默认容量。
 * 不发 DNS 报文、不建 socket、不 sleep。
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
    fun `dns cache is trimmed by lru order down to the exact capacity`() {
        val dns = baseline(cache = 64)
        val seeded = (1..10).map { "t|e$it.example.${Type.A}" }
        seeded.forEach { dns.cacheDns(it, freshEntry()) }
        val fakeTable = dns.ipToDomain
        val insertionOrder = dns.dnsCache.keys.toList()

        dns.applyMapLimits(fake = 16, real = 8, cache = 4)

        assertEquals(4, dns.dnsCacheCapacity)
        assertSame("只回收缓存时不得重建映射表", fakeTable, dns.ipToDomain)
        // 超出量在淘汰前一次算出 (`toRemove = size - cache`), 不随每轮 remove 减半:
        assertEquals("必须精确压到新容量 (10 → 4)", 4, dns.dnsCache.size)
        assertEquals(6, seeded.count { !dns.dnsCache.containsKey(it) })
        assertEquals(
            "无访问时 LRU 序 = 插入序: 保留的恰是最后插入的 4 条",
            insertionOrder.takeLast(4).toSet(),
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
    fun `cache trim purges expired entries before lru eviction`() {
        val dns = baseline(cache = 8)
        // 过期条目即使插入更晚 (更"热") 也必须先被清掉。
        listOf("e1", "e2", "e3").forEach { dns.cacheDns(it, expiredEntry()) }
        dns.cacheDns("f1", freshEntry())
        dns.cacheDns("f2", freshEntry())

        dns.applyMapLimits(fake = 16, real = 8, cache = 2)

        assertEquals(2, dns.dnsCache.size)
        assertEquals("过期条目必须先清, 新鲜条目恰好压到容量", setOf("f1", "f2"), dns.dnsCache.keys)
        assertTrue(dns.dnsCache.values.all { it.expireAt > System.currentTimeMillis() })

        // 清完过期仍超容量: 再按 LRU 淘汰最旧的新鲜条目。
        dns.applyMapLimits(fake = 16, real = 8, cache = 8)
        dns.dnsCache.clear()
        dns.cacheDns("e1", expiredEntry())
        dns.cacheDns("g1", freshEntry())
        dns.cacheDns("g2", freshEntry())
        dns.cacheDns("g3", freshEntry())
        dns.applyMapLimits(fake = 16, real = 8, cache = 2)

        assertEquals("1 条过期清掉后 3 条新鲜仍超容量, 精确压到 2", 2, dns.dnsCache.size)
        assertEquals(setOf("g2", "g3"), dns.dnsCache.keys)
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

    /** 每个用例新建自己的实例: 从固定容量与空表开始, 不依赖执行顺序。 */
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
