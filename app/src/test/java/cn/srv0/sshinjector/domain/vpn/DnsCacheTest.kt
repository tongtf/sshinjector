package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xbill.DNS.DClass
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Type
import java.util.concurrent.ConcurrentHashMap

/**
 * `DnsCache.kt` 的键构造、容量淘汰与内存压力裁剪语义 (B7 补强)。
 *
 * 每个用例都用真实的 [DnsInterceptor] 实例: 这些函数都是实例扩展
 * (transportMode / 映射表都是实例状态)。不发 DNS 报文、不建 socket、不用 sleep。
 */
class DnsCacheTest {
    // ---- dnsCacheKey ----

    @Test
    fun `dns cache key is the trailing-dot-free name plus type`() {
        val dns = DnsInterceptor()
        val absolute = Name.fromString("example.com.")
        // 相对形态 (由 root origin 补成绝对名): toString(true) 相同 → 键必须相同
        val viaOrigin = Name.fromString("example.com", Name.root)

        assertEquals("example.com.${Type.A}", dns.dnsCacheKey(absolute, Type.A))
        assertEquals(
            "尾点形态不得产生第二个键 (读/写会互相 miss)",
            dns.dnsCacheKey(absolute, Type.A),
            dns.dnsCacheKey(viaOrigin, Type.A),
        )
        assertEquals(
            "a.b.example.com.${Type.AAAA}",
            dns.dnsCacheKey(Name.fromString("a.b.example.com."), Type.AAAA),
        )
        // dnsjava 的 Name.root.toString(true) 仍是 "." (root 只有一个标签, 省略尾点对它无效)
        // → 键里出现两个点。记录事实: root 是合法 Name, 键必须稳定, 哪怕写法不漂亮。
        assertEquals("..${Type.A}", dns.dnsCacheKey(Name.root, Type.A))
    }

    @Test
    fun `dns cache key separates record types for the same name`() {
        val dns = DnsInterceptor()
        val name = Name.fromString("example.com.")
        val keys = listOf(Type.A, Type.AAAA, Type.MX).map { dns.dnsCacheKey(name, it) }
        assertEquals("A/AAAA/MX 必须是三个不同的键", 3, keys.toSet().size)
    }

    // ---- cacheEntryKey ----

    @Test
    fun `cache entry key is tag plus separator plus dns key`() {
        val dns = DnsInterceptor()
        val dnsKey = "example.com.${Type.A}"

        assertEquals("t|$dnsKey", dns.cacheEntryKey(dnsKey, "t"))
        assertEquals("空标签也必须保留分隔符", "|$dnsKey", dns.cacheEntryKey(dnsKey, ""))
        assertEquals("空 DNS 键也必须保留标签", "t|", dns.cacheEntryKey("", "t"))
        assertTrue(
            "不同策略标签绝不能共用缓存条目",
            dns.cacheEntryKey(dnsKey, "t") != dns.cacheEntryKey(dnsKey, "d"),
        )
    }

    @Test
    fun `cache entry key is stable for identical input`() {
        val dns = DnsInterceptor()
        val first = dns.cacheEntryKey("example.com.${Type.AAAA}", DnsInterceptor.CACHE_TAG_TUNNEL)
        val second = dns.cacheEntryKey("example.com.${Type.AAAA}", DnsInterceptor.CACHE_TAG_TUNNEL)
        assertEquals(first, second)
    }

    // ---- cachePolicyTag ----

    @Test
    fun `policy tag follows transport mode for A and AAAA`() {
        val dns = DnsInterceptor()
        val a = question("example.com", Type.A)
        val aaaa = question("example.com", Type.AAAA)

        dns.setTransportMode(DnsInterceptor.DnsTransport.SYSTEM)
        assertEquals(DnsInterceptor.CACHE_TAG_DIRECT, dns.cachePolicyTag(a))
        assertEquals(DnsInterceptor.CACHE_TAG_DIRECT, dns.cachePolicyTag(aaaa))

        dns.setTransportMode(DnsInterceptor.DnsTransport.REMOTE)
        assertEquals(DnsInterceptor.CACHE_TAG_TUNNEL, dns.cachePolicyTag(a))

        dns.setTransportMode(DnsInterceptor.DnsTransport.WHITELIST)
        assertEquals(DnsInterceptor.CACHE_TAG_TUNNEL, dns.cachePolicyTag(aaaa))
    }

    @Test
    fun `domain split tags by the tunnel predicate`() {
        val dns = DnsInterceptor()
        dns.setTransportMode(DnsInterceptor.DnsTransport.DOMAIN_SPLIT)
        dns.setExitDomainRulePredicate { it == "tunnel.example" }

        assertEquals(DnsInterceptor.CACHE_TAG_TUNNEL, dns.cachePolicyTag(question("tunnel.example", Type.A)))
        assertEquals(DnsInterceptor.CACHE_TAG_DIRECT, dns.cachePolicyTag(question("other.example", Type.A)))

        dns.setExitDomainRulePredicate(null)
        assertEquals(
            "撤销谓词后必须回到直连 (模式未变)",
            DnsInterceptor.CACHE_TAG_DIRECT,
            dns.cachePolicyTag(question("tunnel.example", Type.A)),
        )
    }

    @Test
    fun `non address records are always direct`() {
        val dns = DnsInterceptor()

        dns.setTransportMode(DnsInterceptor.DnsTransport.REMOTE)
        assertEquals(DnsInterceptor.CACHE_TAG_DIRECT, dns.cachePolicyTag(question("mail.example", Type.MX)))

        dns.setTransportMode(DnsInterceptor.DnsTransport.SYSTEM)
        assertEquals(DnsInterceptor.CACHE_TAG_DIRECT, dns.cachePolicyTag(question("txt.example", Type.TXT)))

        // PTR 在 DOMAIN_SPLIT 下即使谓词恒真也必须直连: 写入侧 (onDnsResponse) 固定写 d 标签
        dns.setTransportMode(DnsInterceptor.DnsTransport.DOMAIN_SPLIT)
        dns.setExitDomainRulePredicate { true }
        assertEquals(
            DnsInterceptor.CACHE_TAG_DIRECT,
            dns.cachePolicyTag(question("10.0.0.1.in-addr.arpa", Type.PTR)),
        )
    }

    // ---- trimCachesForMemoryPressure ----

    @Test
    fun `memory pressure clears the dns cache and trims mappings without wiping them`() {
        val dns = DnsInterceptor()
        repeat(3) { i ->
            dns.dnsCache["t|seed$i.example.${Type.A}"] =
                DnsInterceptor.CacheEntry(records = emptyList(), expireAt = Long.MAX_VALUE)
        }

        // 三张表各灌到容量 +1: trim 后必须仍在 (0, 容量] 区间, 即"淘汰过但不为空"。
        val fakeSeed = DnsInterceptor.MAX_IP_DOMAIN_MAP_SIZE + 1
        repeat(fakeSeed) { i ->
            dns.seedFakeIpMappingForTest("198.18.${(i shr 8) and 0xFF}.${i and 0xFF}", "f$i.example")
        }
        val realSeed = DnsInterceptor.MAX_REAL_IP_MAP_SIZE + 1
        repeat(realSeed) { i ->
            dns.seedRealIpMappingForTest(
                "10.${(i shr 16) and 0xFF}.${(i shr 8) and 0xFF}.${i and 0xFF}",
                "r$i.example",
            )
        }
        val domainSeed = DnsInterceptor.MAX_DOMAIN_IP_MAP_SIZE + 1
        repeat(domainSeed) { i ->
            dns.domainToIp.put("d$i.example.${Type.A}", "198.18.0.${i and 0xFF}")
        }

        dns.trimCachesForMemoryPressure()

        assertTrue("DNS 应答缓存是可丢缓存, 必须整体清空", dns.dnsCache.isEmpty())
        assertTrue(
            "假 IP 反查表只能 LRU 淘汰到容量内, 绝不能清空 (活动连接还在用它)",
            dns.ipToDomain.size in 1..DnsInterceptor.MAX_IP_DOMAIN_MAP_SIZE,
        )
        assertTrue(
            "真实 IP 表同样只 trim",
            dns.realIpToDomain.size in 1..DnsInterceptor.MAX_REAL_IP_MAP_SIZE,
        )
        assertTrue(
            "正向表同样只 trim",
            dns.domainToIp.size in 1..DnsInterceptor.MAX_DOMAIN_IP_MAP_SIZE,
        )
    }

    // ---- cacheDns 容量淘汰 ----

    @Test
    fun `filling exactly to capacity evicts nothing`() {
        val dns = DnsInterceptor()
        dns.dnsCacheCapacity = 3
        val keys = listOf("c1.example.${Type.A}", "c2.example.${Type.A}", "c3.example.${Type.A}")
        keys.forEach { dns.cacheDns(it, freshEntry()) }

        assertEquals("恰好等于容量时不得淘汰", 3, dns.dnsCache.size)
        assertTrue("三条都必须还在", dns.dnsCache.keys.containsAll(keys))
    }

    @Test
    fun `one entry over capacity evicts the oldest by iteration order`() {
        val dns = DnsInterceptor()
        dns.dnsCacheCapacity = 3
        val initial = listOf("k1.example.${Type.A}", "k2.example.${Type.A}", "k3.example.${Type.A}")
        initial.forEach { dns.cacheDns(it, freshEntry()) }
        val extra = "k4.example.${Type.A}"
        // 淘汰按 ConcurrentHashMap 的迭代顺序, 不是插入顺序/LRU → 预期也只能按该顺序算。
        val order = iterationOrder(initial + extra)

        dns.cacheDns(extra, freshEntry())

        assertEquals("超出容量只淘汰差额, 必须停在容量上", 3, dns.dnsCache.size)
        assertEquals(
            "淘汰迭代顺序的前缀, 保留后缀",
            order.takeLast(3).toSet(),
            dns.dnsCache.keys.toSet(),
        )
        assertFalse("迭代顺序第一条必须被淘汰", dns.dnsCache.containsKey(order.first()))
    }

    @Test
    fun `expired entries are purged before fresh ones on overflow`() {
        val dns = DnsInterceptor()
        seedUnbounded(
            dns,
            "e1.example.${Type.A}" to expiredEntry(),
            "f1.example.${Type.A}" to freshEntry(),
            "e2.example.${Type.A}" to expiredEntry(),
            "f2.example.${Type.A}" to freshEntry(),
        )
        dns.dnsCacheCapacity = 3

        dns.cacheDns("f3.example.${Type.A}", freshEntry())

        // put 后 5 条 > 3: 先清 2 条过期 → 恰好 3 条, 不再按迭代顺序淘汰
        assertEquals(3, dns.dnsCache.size)
        assertTrue(
            "过期条目必须先被清掉",
            listOf("e1.example.${Type.A}", "e2.example.${Type.A}").none { dns.dnsCache.containsKey(it) },
        )
        assertTrue(
            "新鲜条目一条都不能丢",
            listOf("f1.example.${Type.A}", "f2.example.${Type.A}", "f3.example.${Type.A}")
                .all { dns.dnsCache.containsKey(it) },
        )
    }

    @Test
    fun `expired purge removes all expired entries even when that undershoots capacity`() {
        val dns = DnsInterceptor()
        seedUnbounded(
            dns,
            "e1.example.${Type.A}" to expiredEntry(),
            "e2.example.${Type.A}" to expiredEntry(),
            "e3.example.${Type.A}" to expiredEntry(),
            "f1.example.${Type.A}" to freshEntry(),
        )
        dns.dnsCacheCapacity = 3

        dns.cacheDns("f2.example.${Type.A}", freshEntry())

        // removeIf 一次清掉全部过期条目 (不是只清到容量为止): 4 条 → 2 条, 低于容量也不再补淘汰
        assertEquals(
            "只留两条新鲜条目",
            setOf("f1.example.${Type.A}", "f2.example.${Type.A}"),
            dns.dnsCache.keys,
        )
    }

    @Test
    fun `still over capacity after expired purge evicts oldest fresh entries down to capacity`() {
        val dns = DnsInterceptor()
        val seeded =
            listOf(
                "e1.example.${Type.A}" to expiredEntry(),
                "f1.example.${Type.A}" to freshEntry(),
                "f2.example.${Type.A}" to freshEntry(),
                "f3.example.${Type.A}" to freshEntry(),
                "f4.example.${Type.A}" to freshEntry(),
            )
        seedUnbounded(dns, *seeded.toTypedArray())
        dns.dnsCacheCapacity = 3
        val extra = "f5.example.${Type.A}"
        // 过期条目被 removeIf 摘掉后, 其余条目的迭代相对顺序不变 → 从副本顺序里过滤掉它即可。
        val freshOrder = iterationOrder(seeded.map { it.first } + extra).filter { it != seeded.first().first }

        dns.cacheDns(extra, freshEntry())

        assertEquals("清过期后仍超容量, 必须精确淘汰到容量", 3, dns.dnsCache.size)
        assertFalse("过期条目先被清掉", dns.dnsCache.containsKey(seeded.first().first))
        assertEquals(
            "再按迭代顺序淘汰新鲜条目的前缀",
            freshOrder.takeLast(3).toSet(),
            dns.dnsCache.keys.toSet(),
        )
    }

    @Test
    fun `overwriting an existing key does not grow the map or evict`() {
        val dns = DnsInterceptor()
        dns.dnsCacheCapacity = 2
        dns.cacheDns("a.example.${Type.A}", freshEntry())
        dns.cacheDns("b.example.${Type.A}", freshEntry())
        val replacement = freshEntry()

        dns.cacheDns("a.example.${Type.A}", replacement)

        assertEquals("覆盖已有键不得增长, 也不得触发淘汰", 2, dns.dnsCache.size)
        assertSame("覆盖必须写入新值", replacement, dns.dnsCache["a.example.${Type.A}"])
        assertTrue("另一个键不得被连带淘汰", dns.dnsCache.containsKey("b.example.${Type.A}"))
    }

    /** 过 `expireAt` 远在未来的条目 (容量淘汰只应关注过期与否)。 */
    private fun freshEntry() =
        DnsInterceptor.CacheEntry(
            records = emptyList(),
            expireAt = System.currentTimeMillis() + 60_000L,
        )

    /** 已过期的条目: `cacheDns`/定时清理用严格小于比较 `expireAt < now`。 */
    private fun expiredEntry() =
        DnsInterceptor.CacheEntry(
            records = emptyList(),
            expireAt = System.currentTimeMillis() - 60_000L,
        )

    /** 容量拉到上限后播种 (走生产写入路径, 但播种期间不会触发淘汰), 由调用方随后调回小容量。 */
    private fun seedUnbounded(
        dns: DnsInterceptor,
        vararg entries: Pair<String, DnsInterceptor.CacheEntry>,
    ) {
        dns.dnsCacheCapacity = Int.MAX_VALUE
        entries.forEach { (key, entry) -> dns.cacheDns(key, entry) }
    }

    /**
     * 复刻 `ConcurrentHashMap` 的迭代顺序。
     *
     * `cacheDns` 超容量时淘汰的是**迭代顺序**最前面的条目, 而 CHM 的顺序既不是插入顺序也不是
     * LRU (按 hash 分桶)。用同一组 key 按同一顺序插进副本表读出顺序, 断言才能精确钉住
     * "淘汰前缀、保留后缀" 而不依赖任何具体的 hash 结果。
     */
    private fun iterationOrder(keysInInsertionOrder: List<String>): List<String> {
        val replica = ConcurrentHashMap<String, Unit>()
        keysInInsertionOrder.forEach { replica[it] = Unit }
        return replica.keys.toList()
    }

    /** 构造一个只用于键/策略判定的问题记录 (不需要真实报文)。 */
    private fun question(
        name: String,
        type: Int,
    ): Record = Record.newRecord(Name.fromString("$name."), type, DClass.IN)
}
