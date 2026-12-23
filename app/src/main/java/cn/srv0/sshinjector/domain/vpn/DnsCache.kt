package cn.srv0.sshinjector.domain.vpn

import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Type

// F12-d: DNS 缓存/假 IP 映射键的唯一构造 — Name.toString(true) 无尾点 + "." + 类型;
// 读 (查询命中) 与写 (真实响应/假 IP 两处) 必须一致, 否则缓存永远 miss
internal fun DnsInterceptor.dnsCacheKey(
    q: org.xbill.DNS.Name,
    type: Int,
) = "${q.toString(true)}.$type"

/**
 * 缓存条目键 = 策略标签 + [dnsCacheKey]。缓存里装的是"假 IP"还是"真实 IP"完全由
 * **本次查询走隧道还是直连**决定 (DNS 模式 + 域名列表成员), 与域名本身无关。
 * 键带上标签后, 模式切换/列表变更自动 miss —— 此前缓存无任何失效入口,
 * 用户改完设置要在整个 TTL 内继续拿到旧策略的应答。
 * 写入侧固定标签: 真实应答永远 [CACHE_TAG_DIRECT] (onDnsResponse), 假 IP 应答永远
 * [CACHE_TAG_TUNNEL] (handleRemoteDnsFakery); 读取侧按当前策略算 → 判定一变即 miss。
 */
internal fun DnsInterceptor.cacheEntryKey(
    dnsKey: String,
    tag: String,
) = "$tag|$dnsKey"

/**
 * 当前策略下该查询应走隧道还是直连 (仅用于读取侧缓存键, 与 useSystemDns 同判定)。
 *
 * **非 A/AAAA (MX/TXT/PTR…) 恒为直连**: 它们在所有传输模式下都落到
 * [handleRemoteDnsFakery] 的"改走系统 DNS"分支 (受保护 socket 真实解析),
 * 应答由 [onDnsResponse] 固定写 [CACHE_TAG_DIRECT]。若这里仍按模式判成 tunnel,
 * 写入/读取标签不一致, 这类应答**永远命中不了缓存** (每次查询都要真解析一遍)。
 */
internal fun DnsInterceptor.cachePolicyTag(question: Record): String {
    if (question.type != Type.A && question.type != Type.AAAA) return DnsInterceptor.CACHE_TAG_DIRECT
    return when (transportMode) {
        DnsInterceptor.DnsTransport.SYSTEM -> DnsInterceptor.CACHE_TAG_DIRECT
        DnsInterceptor.DnsTransport.DOMAIN_SPLIT ->
            if (domainRoutesToTunnel(question.name.toString(true))) {
                DnsInterceptor.CACHE_TAG_TUNNEL
            } else {
                DnsInterceptor.CACHE_TAG_DIRECT
            }
        else -> DnsInterceptor.CACHE_TAG_TUNNEL
    }
}

/**
 * DNS 应答缓存: 有界、线程安全、**真正 LRU** 的小表。
 *
 * 旧实现是裸 `ConcurrentHashMap` + 超容量时"按迭代顺序删前缀": CHM 的迭代顺序既不是插入
 * 顺序也不是访问顺序 (按 hash 分桶), 于是热条目和冷条目被同等对待 —— 一个刚被读过的应答
 * 完全可能先于一年没碰的条目被淘汰, 而 JVM 上又没有任何办法把"淘汰策略"写成确定性断言。
 *
 * 本实现用 `LinkedHashMap(accessOrder = true)` (get/put 都把条目移到队尾, 队首恒为最久
 * 未访问) + 一把私有锁:
 * - 所有读写都持锁: `LinkedHashMap` 不是线程安全的, 访问序链表在并发 get 下会直接损坏。
 * - 淘汰永远从队首开始, 且"写入 + 裁剪"在同一临界区内完成 → 并发写入者也不可能越过容量。
 * - 过期条目先于 LRU 被清 (严格 `expireAt < now`, 与旧 `removeIf` 的判据逐字一致):
 *   过期条目留着只会占位, 先清它们能让新鲜条目多活一轮。
 *
 * 容量本身仍由 [DnsInterceptor.dnsCacheCapacity] (档位下发) 持有, 以参数传入各操作。
 */
internal class DnsResponseCache {
    private val lock = Any()

    /**
     * accessOrder = true: 每次 get/put 都把条目移到队尾。`LinkedHashMap` 的访问序改动
     * 发生在 get 内部, 所以**读也必须持锁** (否则并发读会撕裂双向链表)。
     */
    private val map = LinkedHashMap<String, DnsInterceptor.CacheEntry>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    /** 读取并刷新 LRU 位置 (命中即"最近使用")。 */
    operator fun get(key: String): DnsInterceptor.CacheEntry? = synchronized(lock) { map[key] }

    /** 裸写入, 不做容量裁剪 (容量语义只在 [putAndTrim]/[trimToCapacity] 里)。 */
    operator fun set(
        key: String,
        entry: DnsInterceptor.CacheEntry,
    ) {
        synchronized(lock) { map[key] = entry }
    }

    val size: Int
        get() = synchronized(lock) { map.size }

    /** LRU 序快照 (队首 = 最久未访问): 副本, 调用方随便迭代。 */
    val keys: Set<String>
        get() = synchronized(lock) { LinkedHashSet(map.keys) }

    /** 值快照 (LRU 序), 仅供诊断/测试。 */
    val values: Collection<DnsInterceptor.CacheEntry>
        get() = synchronized(lock) { ArrayList(map.values) }

    fun isEmpty(): Boolean = synchronized(lock) { map.isEmpty() }

    fun containsKey(key: String): Boolean = synchronized(lock) { map.containsKey(key) }

    fun clear() {
        synchronized(lock) { map.clear() }
    }

    /**
     * 写入并维持容量上界: 超出 [capacity] 时先清全部过期条目, 仍超就按 LRU 精确压到
     * [capacity]。写入与裁剪同锁, 并发 put 不可能把表撑过容量。
     */
    fun putAndTrim(
        key: String,
        entry: DnsInterceptor.CacheEntry,
        capacity: Int,
        now: Long,
    ) {
        synchronized(lock) {
            map[key] = entry
            if (map.size > capacity) {
                removeExpiredLocked(now)
                evictToCapacityLocked(capacity)
            }
        }
    }

    /** 清掉全部过期条目 (定时清理), 返回删除数。 */
    fun removeExpired(now: Long): Int = synchronized(lock) { removeExpiredLocked(now) }

    /** 只裁剪不写入 (档位容量下发): 超容量时过期优先, 其余按 LRU, 精确压到 [capacity]。 */
    fun trimToCapacity(
        capacity: Int,
        now: Long,
    ) {
        synchronized(lock) {
            // 与 cacheDns 同一条件: 未超容量就不动表 (旧实现同样只在超限时才淘汰)。
            if (map.size > capacity) {
                removeExpiredLocked(now)
                evictToCapacityLocked(capacity)
            }
        }
    }

    /** 调用方必须持 [lock]。 */
    private fun removeExpiredLocked(now: Long): Int {
        val before = map.size
        val iterator = map.values.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().expireAt < now) iterator.remove()
        }
        return before - map.size
    }

    /**
     * 调用方必须持 [lock]。从 LRU 队首逐条删除, 共删 `size - capacity` 条。
     * 超出量必须一次算出: 每轮删除都在缩小 size, 写进循环条件等于每删一条目标减一。
     */
    private fun evictToCapacityLocked(capacity: Int) {
        var toRemove = map.size - capacity
        if (toRemove <= 0) return
        val iterator = map.keys.iterator()
        while (toRemove > 0 && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
            toRemove--
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}

internal fun DnsInterceptor.cacheDns(
    key: String,
    entry: DnsInterceptor.CacheEntry,
) {
    dnsCache.putAndTrim(key, entry, dnsCacheCapacity, System.currentTimeMillis())
}

/**
 * 内存压力下裁剪**可丢**的缓存 (P0 看门狗 / onTrimMemory 共用)。
 *
 * 只清 DNS 应答缓存 (未命中就重查, 语义安全), 映射表只做 LRU trim ——
 * 直接清映射会让活动连接的假 IP 反查失败 (SOCKS 0x03), 那是故障不是优化。
 */
internal fun DnsInterceptor.trimCachesForMemoryPressure() {
    dnsCache.clear()
    ipToDomain.trim()
    realIpToDomain.trim()
    domainToIp.trim()
}
