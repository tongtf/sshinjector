package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import androidx.annotation.VisibleForTesting
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController

/**
 * 把假 IP 计数器**对齐到**剩余映射中的最大值 —— 仅抬高上界, **不回收**。
 *
 * 计数器在进程存活期内只增不减: 已发出去的号码不会重发给别的域名。若把未分配
 * 区间回收再复用, 客户端本地缓存的旧假 IP 就会在新的 CONNECT 里连到**错误目标**
 * (跨域名串号)。真正需要回收时只走 [resetAllFakeIpsLocked] 的**全量重建** (仅池耗尽时)。
 */
internal fun DnsInterceptor.resetFakeIpCounters() {
    var max4 = 0L
    var max6 = 0L
    for (ip in domainToIp.values()) {
        val v4 = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (v4.size == 4) {
            val n =
                (v4[0].toLong() shl 24) or
                    (v4[1].toLong() shl 16) or
                    (v4[2].toLong() shl 8) or
                    v4[3].toLong()
            if (n > max4) max4 = n
        } else {
            val hex = ip.substringAfterLast(':').toIntOrNull(16)
            if (hex != null && hex > max6) max6 = hex.toLong()
        }
    }
    // 重置到剩余映射的最大值, 但不下探到分配基线以下:
    // IPv4 不低于 198.18.0.0 (段外会破坏 isFakeIp/路由判定),
    // IPv6 不低于 fd00::2 (fd00::1 是 VPN 网关)
    // 用 updateAndGet 取当前值与目标值较大者, 避免与数据包线程的
    // incrementAndGet 竞态导致计数器回拨、假 IP 重用。
    fakeIpCounter.updateAndGet { cur -> clampFakeIpCounter(cur, max4) }
    fakeIpv6Counter.updateAndGet { cur -> maxOf(cur.toLong(), max6, 2L).toInt() }
}

/**
 * IPv4 假 IP 计数器 clamp: 取当前值 / 剩余映射最大值 / 分配基址 三者较大者。
 *
 * **必须按无符号比较** —— 198.18.0.0 的高位是 1, 作为 [Int] 是负数:
 * `FAKE_IP_BASE.toLong()` / `cur.toLong()` 会符号扩展成负 long, 而 `maxSeen`
 * 是从字节拼出的正 long。`domainToIp` 里没有 IPv4 条目 (`maxSeen == 0`) 时,
 * 带符号的 `maxOf(负, 0, 负)` 恒等于 **0** → 计数器被打回 0 → 下一次分配
 * 拿到 0.0.0.1, `rawIp > FAKE_IP_MAX` 判为"池耗尽", REMOTE 模式所有 A 记录
 * 解析失败且**不自愈** (分配失败 → domainToIp 永远没有 IPv4 → 下轮再清零)。
 * 单测 `DnsInterceptorTest.resetFakeIpCounterNeverFallsBelowBase` 锁死此语义。
 *
 * `maxSeen` 虽是 [Long], 有效域只有低 32 位 (IPv4 四段拼装 ≤ 0xFFFF_FFFF):
 * **先掩码再比较**, 否则超过 32 位的值会在最后 `.toInt()` 截断
 * (0x1_0000_0000 → 0) 把计数器打回基线以下。单测 `FakeIpCounterClampTest` 锁死。
 */
internal fun DnsInterceptor.clampFakeIpCounter(
    cur: Int,
    maxSeen: Long,
): Int =
    maxOf(
        cur.toLong() and DnsInterceptor.UNSIGNED_INT_MASK,
        maxSeen and DnsInterceptor.UNSIGNED_INT_MASK,
        DnsInterceptor.FAKE_IP_BASE.toLong() and DnsInterceptor.UNSIGNED_INT_MASK,
    ).toInt()

/**
 * 仅供单测: 往**真实 IP** 表种一条映射, 并触发一次 LRU 淘汰。
 * 用于锁死"真实 IP 表的淘汰不得波及假 IP 表" (分表原因见 MAX_REAL_IP_MAP_SIZE)。
 */
internal fun DnsInterceptor.seedRealIpMappingForTest(
    ip: String,
    domain: String,
) {
    realIpToDomain.put(ip, domain)
}

/** 仅供单测: 立刻执行一次本该由 30s 定时任务做的 LRU 淘汰。 */
internal fun DnsInterceptor.trimMappingsForTest() {
    ipToDomain.trim()
    realIpToDomain.trim()
    domainToIp.trim()
}

/**
 * 撤销待摘除登记 (宽限期内**新连接复用了同一张假 IP** 时由 `TcpStateMachine.acquireFakeIp` 调用)。
 *
 * 只靠 60s 宽限不够: 归零后登记摘除, 而客户端本地有 DNS 缓存, 期间不会重新查询,
 * 于是新连接直接复用表里那张假 IP → 不撤销就会在宽限期满时被扫掉, **而连接还活着**。
 * 现场指纹: 连接关闭日志打印裸 `198.18.0.x:443` 而不是域名 (`lookupDomain` 已 null),
 * 且此后 60s 内该域名的新 CONNECT 会拿 SOCKS 0x03 (客户端缓存里是已被删掉的假 IP)。
 */
internal fun DnsInterceptor.cancelFakeIpRelease(ip: String) {
    pendingFakeIpRelease.remove(ip)
}

/**
 * 按档位设置映射表容量 (P0)。**只在会话边界调用** (connect, 无活跃连接):
 * 容量变化时整表重建 (丢掉的映射由下一次 DNS 查询重建), 与逐条淘汰相比更简单且不会误留旧上限。
 */
internal fun DnsInterceptor.applyMapLimits(
    fake: Int,
    real: Int,
    cache: Int,
) {
    if (fake <= 0 || real <= 0 || cache <= 0) return
    synchronized(DnsInterceptor.fakeIpAllocLock) {
        if (fake != fakeMapCapacity) {
            ipToDomain = LruStringMap(fake)
            domainToIp = LruStringMap(fake)
            fakeMapCapacity = fake
            domainMapCapacity = fake
        }
        if (real != realMapCapacity) {
            realIpToDomain = LruStringMap(real)
            realMapCapacity = real
        }
        dnsCacheCapacity = cache
        if (dnsCache.size > cache) {
            val iter = dnsCache.entries.iterator()
            var removed = 0
            // 超出量必须在循环前一次算出: 每轮 remove 都在缩小 dnsCache.size,
            // 写进循环条件等于每删一条就把目标减一 (n=10, c=4 只删 3 条停在 7)。
            val toRemove = dnsCache.size - cache
            while (iter.hasNext() && removed < toRemove) {
                iter.next()
                iter.remove()
                removed++
            }
        }
    }
}

/**
 * 宽限期满才真正摘除映射。由 30s cleanupScheduler 调用; 单测直接调用本函数。
 *
 * **登记与删除同属本函数** (别在别处直接 `ipToDomain.remove`, 否则 `pendingFakeIpRelease`
 * 里会留下悬空项)。删除必须用**两参** `remove(ip, deadline)`: 宽限期内新连接复用同一张
 * 假 IP 会走 [cancelFakeIpRelease] 撤销登记, 此刻本次删除必须失效, 否则摘掉的正是
 * 一条活连接还在用的映射。
 */
internal fun DnsInterceptor.sweepPendingFakeIpRelease(now: Long) {
    // 先快照再删: 直接在 entries.removeIf 里改表 (并发取消/重排) 是未定义行为。
    val expired =
        pendingFakeIpRelease.entries
            .map { it.key to it.value }
            .filter { it.second <= now }
    for ((ip, deadline) in expired) {
        // **两参 remove**: 只有登记仍是当初那个截止时刻才删。并发路径会撤销登记
        // (acquire 复用 / reuseFakeIp) 或重排, 取消成功则本次不得删除 —— 否则会把
        // 仍在使用的映射摘掉 (见 cancelFakeIpRelease 的现场指纹)。
        if (!pendingFakeIpRelease.remove(ip, deadline)) continue
        val domain = ipToDomain.remove(ip)
        if (domain != null) domainToIp.removeByValue(ip)
        VpnController.appLogThrottled(
            "假 IP 已摘除 · $ip ← $domain — 宽限期满 · 剩余映射 ${ipToDomain.size}",
            level = LogLevel.INFO,
            throttleKey = "假 IP 已摘除",
        )
    }
}

/** 仅供单测: 以给定时刻执行一次本该由 30s 定时任务做的宽限期摘除。 */
internal fun DnsInterceptor.sweepPendingFakeIpReleaseForTest(now: Long = System.currentTimeMillis()) {
    sweepPendingFakeIpRelease(now)
}

/**
 * 假 IP 池耗尽时的**全量重建**: 清空两张假 IP 映射表 + 待摘除登记, 两个计数器复位到基线。
 *
 * **绝不能改成"按值回收再复用"** —— 一个号码一旦重发给**别的**域名, 客户端本地缓存的
 * 旧假 IP 就会让 Socks5ProxyServer 连到错误目标 (跨域名串号)。全量重建会让旧域名的映射
 * 一并失效 (其 CONNECT 拿 SOCKS 0x03 后由客户端重新解析), 这是池耗尽时唯一安全的回收方式
 * (旧行为是"永久失败、不自愈")。必须持 [fakeIpAllocLock] 调用 (由 `...Locked` 后缀约定)。
 */
internal fun DnsInterceptor.resetAllFakeIpsLocked() {
    // LruStringMap 没有 clear(), 用新实例整体替换等价于清空; 逐条 removeByValue 在
    // 16384 条时是 O(n^2), 而重建发生在分配热路径上, 必须 O(1)。
    ipToDomain = LruStringMap(fakeMapCapacity)
    domainToIp = LruStringMap(domainMapCapacity)
    pendingFakeIpRelease.clear()
    fakeIpCounter.set(DnsInterceptor.FAKE_IP_BASE)
    fakeIpv6Counter.set(DnsInterceptor.FAKE_IPV6_BASE)
    Log.w(DnsInterceptor.TAG, "REMOTE 假IP: 池耗尽, 已重建全部假 IP 映射")
    VpnController.appLogThrottled(
        "假 IP 池耗尽 · 已重建映射，将重新分配",
        level = LogLevel.ERROR,
        throttleKey = "假 IP 池耗尽",
    )
}

/** 仅供单测: 直接触发一次假 IP 池全量重建 (生产路径只在池耗尽时调用)。 */
@VisibleForTesting
internal fun DnsInterceptor.resetAllFakeIpsForTest() {
    synchronized(DnsInterceptor.fakeIpAllocLock) { resetAllFakeIpsLocked() }
}

/** 仅供单测: 把 IPv4 假 IP 计数器推到池上限 —— 下一次分配即判定"池耗尽"。 */
@VisibleForTesting
internal fun DnsInterceptor.exhaustFakeIpCounterForTest() {
    fakeIpCounter.set(DnsInterceptor.FAKE_IP_MAX)
}

/** 仅供单测: 读当前 IPv4 假 IP 计数器值 (断言自愈后回落到 base 之上的首个号码)。 */
@VisibleForTesting
internal fun DnsInterceptor.fakeIpCounterForTest(): Int = fakeIpCounter.get()
