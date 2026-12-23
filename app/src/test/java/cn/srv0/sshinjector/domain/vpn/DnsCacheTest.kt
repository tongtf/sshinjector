package cn.srv0.sshinjector.domain.vpn

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.xbill.DNS.DClass
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Type
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * `DnsCache.kt` 的键构造、容量淘汰与内存压力裁剪语义 (B7 补强)。
 *
 * 每个用例都用真实的 [DnsInterceptor] 实例: 这些函数都是实例扩展
 * (transportMode / 映射表都是实例状态)。不发 DNS 报文、不建 socket、不用 sleep。
 *
 * 容量淘汰由 [DnsResponseCache] (`LinkedHashMap(accessOrder = true)` + 锁) 实现:
 * 淘汰顺序 = 真正的 LRU (最近读过的条目后淘汰), 过期条目优先清, 且精确压到容量。
 */
class DnsCacheTest {
    // dnsCache / dnsCacheCapacity 是 companion 级共享状态: 每个用例前后都归零, 不依赖执行顺序。
    @Before
    fun resetCacheState() = resetSharedCache()

    @After
    fun restoreCacheState() = resetSharedCache()

    private fun resetSharedCache() {
        val dns = DnsInterceptor()
        dns.dnsCache.clear()
        dns.dnsCacheCapacity = DnsInterceptor.MAX_DNS_CACHE_SIZE
    }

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
    fun `one entry over capacity evicts the least recently used entry`() {
        val dns = DnsInterceptor()
        dns.dnsCacheCapacity = 3
        val initial = listOf("k1.example.${Type.A}", "k2.example.${Type.A}", "k3.example.${Type.A}")
        initial.forEach { dns.cacheDns(it, freshEntry()) }
        val extra = "k4.example.${Type.A}"

        dns.cacheDns(extra, freshEntry())

        assertEquals("超出容量只淘汰差额, 必须停在容量上", 3, dns.dnsCache.size)
        assertEquals(
            "无访问时 LRU 序 = 插入序: 淘汰最旧的 k1, 保留 k2/k3/k4",
            setOf(initial[1], initial[2], extra),
            dns.dnsCache.keys.toSet(),
        )
        assertFalse("最久未访问的条目必须被淘汰", dns.dnsCache.containsKey(initial.first()))
    }

    @Test
    fun `a recently read entry survives while the oldest unread one is evicted`() {
        val dns = DnsInterceptor()
        dns.dnsCacheCapacity = 3
        val a = "a.example.${Type.A}"
        val b = "b.example.${Type.A}"
        val c = "c.example.${Type.A}"
        listOf(a, b, c).forEach { dns.cacheDns(it, freshEntry()) }

        assertNotNull("读取必须命中", dns.dnsCache[a]) // a 变成最近使用

        dns.cacheDns("d.example.${Type.A}", freshEntry())

        assertEquals(3, dns.dnsCache.size)
        assertTrue("刚读过的 a 必须存活 (旧实现按 hash 序可能先淘汰它)", dns.dnsCache.containsKey(a))
        assertFalse("被淘汰的是最久未访问的 b, 而不是插入最久的 a", dns.dnsCache.containsKey(b))
        assertTrue(dns.dnsCache.containsKey(c))
    }

    @Test
    fun `scheduled cleanup drops expired entries and keeps fresh ones`() {
        val dns = DnsInterceptor()
        seedUnbounded(
            dns,
            "e1.example.${Type.A}" to expiredEntry(),
            "f1.example.${Type.A}" to freshEntry(),
            "e2.example.${Type.A}" to expiredEntry(),
        )

        val removed = dns.dnsCache.removeExpired(System.currentTimeMillis())

        assertEquals("两条过期条目都必须被清掉", 2, removed)
        assertEquals(setOf("f1.example.${Type.A}"), dns.dnsCache.keys)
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

        // put 后 5 条 > 3: 先清 2 条过期 → 恰好 3 条, 不再按 LRU 淘汰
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

        // 过期清理一次清掉全部过期条目 (不是只清到容量为止): 4 条 → 2 条, 低于容量也不再补淘汰
        assertEquals(
            "只留两条新鲜条目",
            setOf("f1.example.${Type.A}", "f2.example.${Type.A}"),
            dns.dnsCache.keys,
        )
    }

    @Test
    fun `still over capacity after expired purge evicts least recently used fresh entries down to capacity`() {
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

        dns.cacheDns(extra, freshEntry())

        assertEquals("清过期后仍超容量, 必须精确淘汰到容量", 3, dns.dnsCache.size)
        assertFalse("过期条目先被清掉", dns.dnsCache.containsKey(seeded.first().first))
        assertEquals(
            "再按 LRU (= 无访问时的插入序) 淘汰最旧的新鲜条目 f1/f2",
            setOf("f3.example.${Type.A}", "f4.example.${Type.A}", extra),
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

    // ---- DnsResponseCache 基础 API: containsKey / isEmpty / size / clear ----

    @Test
    fun `cache reports emptiness size and membership across put overwrite and clear`() {
        val dns = DnsInterceptor()
        val key = "api.example.${Type.A}"
        val first = entryAt(1_000L)

        assertTrue("新表必须为空", dns.dnsCache.isEmpty())
        assertEquals(0, dns.dnsCache.size)
        assertFalse(dns.dnsCache.containsKey(key))

        dns.dnsCache[key] = first
        assertFalse(dns.dnsCache.isEmpty())
        assertEquals(1, dns.dnsCache.size)
        assertTrue(dns.dnsCache.containsKey(key))
        assertSame(first, dns.dnsCache[key])

        val second = entryAt(2_000L)
        dns.dnsCache[key] = second
        assertEquals("覆盖同一键不得增长", 1, dns.dnsCache.size)
        assertSame("覆盖必须换成新值", second, dns.dnsCache[key])

        dns.dnsCache.clear()
        assertTrue(dns.dnsCache.isEmpty())
        assertEquals(0, dns.dnsCache.size)
        assertFalse(dns.dnsCache.containsKey(key))
        assertNull("清空后不得再读到旧值", dns.dnsCache[key])
    }

    // ---- keys / values 是快照, 不是活视图 ----

    @Test
    fun `keys snapshot is immune to later gets puts and clear`() {
        val dns = DnsInterceptor()
        val a = "a.example.${Type.A}"
        val b = "b.example.${Type.A}"
        val c = "c.example.${Type.A}"
        listOf(a, b, c).forEach { dns.dnsCache[it] = entryAt(1_000L) }

        val snapshot = dns.dnsCache.keys
        assertEquals(
            "快照保留取快照时的 LRU 序 (队首 = 最久未访问)",
            listOf(a, b, c),
            snapshot.toList(),
        )

        assertNotNull("读取必须命中并刷新内部 LRU 位置", dns.dnsCache[a])
        dns.dnsCache["d.example.${Type.A}"] = entryAt(1_000L)
        dns.dnsCache.clear()

        assertEquals("已经返回的快照不得被后续 get/put/clear 改写", listOf(a, b, c), snapshot.toList())
        assertTrue("缓存本身必须已清空 (证明快照与内部表已脱钩)", dns.dnsCache.isEmpty())
    }

    @Test
    fun `values snapshot is immune to later puts and clear`() {
        val dns = DnsInterceptor()
        val first = entryAt(1_000L)
        dns.dnsCache["v1.example.${Type.A}"] = first
        val snapshot = dns.dnsCache.values

        dns.dnsCache["v2.example.${Type.A}"] = entryAt(2_000L)
        dns.dnsCache.clear()

        assertEquals("快照只含取快照时的条目", 1, snapshot.size)
        assertSame("快照持有的是条目本身 (不是后来写入的副本)", first, snapshot.first())
        assertTrue(dns.dnsCache.isEmpty())
    }

    // ---- removeExpired 的严格边界: expireAt < now ----

    @Test
    fun `removeExpired removes only entries strictly older than now`() {
        val dns = DnsInterceptor()
        val now = 1_000_000L
        assertEquals("空表无事可做", 0, dns.dnsCache.removeExpired(now))

        dns.dnsCache["older"] = entryAt(now - 1)
        dns.dnsCache["exact"] = entryAt(now)
        dns.dnsCache["newer"] = entryAt(now + 1)

        assertEquals("只有严格早于 now 的条目才算过期", 1, dns.dnsCache.removeExpired(now))
        assertFalse(dns.dnsCache.containsKey("older"))
        assertTrue("expireAt == now 必须存活 (严格小于)", dns.dnsCache.containsKey("exact"))
        assertTrue(dns.dnsCache.containsKey("newer"))
        assertEquals("第二次清理必须无事可做", 0, dns.dnsCache.removeExpired(now))
        assertEquals("边界推进 1ms 后 exact 才过期", 1, dns.dnsCache.removeExpired(now + 1))
        assertEquals(setOf("newer"), dns.dnsCache.keys)
    }

    // ---- trimToCapacity 的无操作边界 ----

    @Test
    fun `trim to capacity is a no-op at or below the limit`() {
        val dns = DnsInterceptor()
        val now = 1_000_000L
        val keys = listOf("t1.example.${Type.A}", "t2.example.${Type.A}", "t3.example.${Type.A}")
        keys.forEach { dns.dnsCache[it] = entryAt(now + 60_000L) }

        dns.dnsCache.trimToCapacity(3, now)
        assertEquals("恰好等于容量: 一条都不删", keys.toSet(), dns.dnsCache.keys.toSet())

        dns.dnsCache.trimToCapacity(4, now)
        dns.dnsCache.trimToCapacity(Int.MAX_VALUE, now)
        assertEquals("低于容量: 一条都不删", keys.toSet(), dns.dnsCache.keys.toSet())

        // 未超容量时连过期清理都不做 (过期由定时清理/写入路径负责, 见 DnsCache.kt KDoc)。
        dns.dnsCache["expired.example.${Type.A}"] = entryAt(now - 1)
        dns.dnsCache.trimToCapacity(dns.dnsCache.size, now)
        assertTrue(
            "no-op 分支不得顺手清过期条目",
            dns.dnsCache.containsKey("expired.example.${Type.A}"),
        )
    }

    /**
     * 并发写读：4 线程 × 500 次 put/get，容量 16 / 键空间 40。
     *
     * 断言三件事: 不抛异常 (LinkedHashMap 的访问序链表在无锁并发下会损坏, 典型是死循环/异常)、
     * 任意时刻 size 不越过容量 (写入与裁剪同锁)、终态稳定在容量上且全是有效条目。
     * 全部线程为 daemon 且等待有界 (照抄 Socks5BackpressureTest 的纪律)。
     */
    @Test
    fun `concurrent put and get never exceed capacity nor corrupt the cache`() {
        val dns = DnsInterceptor()
        dns.dnsCacheCapacity = 16
        val threads = 4
        val perThread = 500
        val keySpace = 40
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = ConcurrentLinkedQueue<String>()
        repeat(threads) { t ->
            Thread {
                try {
                    start.await()
                    repeat(perThread) { i ->
                        val key = "k${(t * perThread + i) % keySpace}.example.${Type.A}"
                        dns.cacheDns(key, freshEntry())
                        dns.dnsCache[key]?.let { entry ->
                            if (entry.expireAt < System.currentTimeMillis()) failures += "读到过期条目 $key"
                        }
                        val size = dns.dnsCache.size
                        if (size > 16) failures += "越界 size=$size"
                    }
                } catch (e: Throwable) {
                    failures += "线程 $t 抛出 $e"
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true }.start()
        }
        start.countDown()

        assertTrue("并发读写必须在有界时间内结束", done.await(30, TimeUnit.SECONDS))
        assertTrue("并发不得抛异常/越界/读到脏条目: $failures", failures.isEmpty())
        assertEquals("全部线程结束后必须稳定在容量上", 16, dns.dnsCache.size)
        assertTrue(
            "留下的条目必须都属于键空间且值有效",
            dns.dnsCache.keys.all { it.startsWith("k") && it.endsWith(".example.${Type.A}") } &&
                dns.dnsCache.values.all { it.expireAt > System.currentTimeMillis() },
        )
    }

    /**
     * 并发写 + 快照读：4 线程 × 300 次 put，每次 put 后取一次 `keys` 快照。
     *
     * 断言快照读不抛异常 (快照在锁内复制, 不会撞上 `LinkedHashMap` 的并发修改)、
     * 快照大小永不越过容量 (写入与裁剪同锁)、终态稳定在容量上。
     * 全部线程为 daemon 且等待有界 (与上一条并发用例同一纪律)。
     */
    @Test
    fun `concurrent put and keys snapshot never exceeds capacity nor throws`() {
        val dns = DnsInterceptor()
        dns.dnsCacheCapacity = 16
        val threads = 4
        val perThread = 300
        val keySpace = 40
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = ConcurrentLinkedQueue<String>()
        repeat(threads) { t ->
            Thread {
                try {
                    start.await()
                    repeat(perThread) { i ->
                        val key = "k${(t * perThread + i) % keySpace}.example.${Type.A}"
                        dns.cacheDns(key, freshEntry())
                        val snapshot = dns.dnsCache.keys
                        if (snapshot.size > 16) failures += "快照越过容量 size=${snapshot.size}"
                        if (snapshot.size != snapshot.toSet().size) failures += "快照含重复键"
                        if (snapshot.any { !it.startsWith("k") }) failures += "快照含非法键 $snapshot"
                    }
                } catch (e: Throwable) {
                    failures += "线程 $t 抛出 $e"
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true }.start()
        }
        start.countDown()

        assertTrue("并发读写必须在有界时间内结束", done.await(30, TimeUnit.SECONDS))
        assertTrue("并发不得抛异常/快照越界: $failures", failures.isEmpty())
        assertEquals("全部线程结束后必须稳定在容量上", 16, dns.dnsCache.size)
    }

    /** 指定过期时刻的条目 (边界用例不依赖墙钟)。 */
    private fun entryAt(expireAt: Long) =
        DnsInterceptor.CacheEntry(
            records = emptyList(),
            expireAt = expireAt,
        )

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

    /** 构造一个只用于键/策略判定的问题记录 (不需要真实报文)。 */
    private fun question(
        name: String,
        type: Int,
    ): Record = Record.newRecord(Name.fromString("$name."), type, DClass.IN)
}
