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

internal fun DnsInterceptor.cacheDns(
    key: String,
    entry: DnsInterceptor.CacheEntry,
) {
    dnsCache[key] = entry
    if (dnsCache.size > dnsCacheCapacity) {
        dnsCache.entries.removeIf { it.value.expireAt < System.currentTimeMillis() }
        if (dnsCache.size > dnsCacheCapacity) {
            val iter = dnsCache.entries.iterator()
            var removed = 0
            val toRemove = dnsCache.size - dnsCacheCapacity
            while (iter.hasNext() && removed < toRemove) {
                iter.next()
                iter.remove()
                removed++
            }
        }
    }
}

/**
 * 内存压力下裁剪**可丢**的缓存 (P0 看门狗 / onTrimMemory 共用)。
 *
 * 只清 DNS 应答缓存 (未命中就重查, 语义安全), 映射表只做 LRU trim ——
 * 直接清映射会让活动连接的假 IP 反查失败 (SOCKS 0x03), 那是故障不是优化。
 */
internal fun DnsInterceptor.trimCachesForMemoryPressure() {
    dnsCache.entries.clear()
    ipToDomain.trim()
    realIpToDomain.trim()
    domainToIp.trim()
}
