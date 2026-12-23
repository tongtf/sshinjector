package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Type
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * DNS 拦截与远端解析
 *
 * 拦截 VPN 接口中的 UDP:53 流量
 * REMOTE 模式：解析 DNS 查询，通过 SSH 隧道 (SOCKS5 TCP) 发送到 SSH 服务器本地 DNS 解析
 * SYSTEM 模式：绕过 VPN 使用保护 socket 发送到系统 DNS
 * 接收响应后封装回 TUN 接口
 */
@Singleton
class DnsInterceptor
    @Inject
    constructor() {
        companion object {
            internal const val TAG = "DnsInterceptor"
            internal const val CONNECT_TIMEOUT = 5000

            // IPv4 假 IP 池: 198.18.0.0/15 (RFC 2544 benchmarking range, 不会与真实 IP 冲突)
            internal const val FAKE_IP_BASE = (198 shl 24) or (18 shl 16) // 198.18.0.0
            internal const val FAKE_IP_MAX = (198 shl 24) or (19 shl 16) or 0xFFFF // 198.19.255.255
            internal const val UNSIGNED_INT_MASK = 0xFFFF_FFFFL

            // IPv6 假 IP 池: fd00::2 ~ fd00::ffff:ffff (VPN 网关 fd00::1/64 范围内)
            // 用递增计数器生成 fd00::N 形式的假 IPv6 地址
            internal const val FAKE_IPV6_BASE = 2 // fd00::2 开始 (fd00::1 是 VPN 网关)
            internal const val FAKE_IPV6_MAX = 0xFFFF

            /**
             * 假 IP 分配锁: "取号 → 写两张映射表" 必须是一个原子操作, 否则并发查询同一域名
             * 会各分配一张假 IP (客户端拿到一张, CONNECT 反查却命中另一张 → 串号),
             * 并发触发池耗尽重建时也会互相踩踏 (重建后各自 retry 会重复取号)。
             * 计数器仍是 AtomicInteger, 但 incrementAndGet 与 put 的复合操作靠本锁串行。
             */
            internal val fakeIpAllocLock = Any()

            // 映射表大小限制，防止长时间运行 OOM (LRU 淘汰, 见 LruStringMap)
            internal const val MAX_IP_DOMAIN_MAP_SIZE = 16384

            // 真实 IP → 域名 (SYSTEM / DOMAIN_SPLIT 未命中路径的 DNS 回包) 只用于
            // 连接日志反查域名, 单独一张小表: 与假 IP 表共用 16384 会被真实 IP 撑满并
            // 逐出假 IP 映射 → 后续假 IP CONNECT 拿不到域名 → SOCKS 0x03 → 下载卡"连接中"
            internal const val MAX_REAL_IP_MAP_SIZE = 8192
            internal const val MAX_DOMAIN_IP_MAP_SIZE = 16384
            internal const val MAX_DNS_CACHE_SIZE = 512

            /**
             * 假 IP 应答 TTL (秒)。必须短: 进程/会话重启后映射表清空, 而客户端 (Play 等)
             * 仍缓存着旧假 IP 并直接 CONNECT — 收到 SOCKS 0x03 后不会重新解析, 不会重试下载。
             * TTL=300 时该故障形态 ("点下载无反应") 会持续最长 5 分钟; 5s 把窗口压到秒级。
             */
            internal const val FAKE_IP_TTL_SECONDS = 5L

            /** DNS 缓存条目策略标签: 本次查询走隧道 (回假 IP)。 */
            internal const val CACHE_TAG_TUNNEL = "t"

            /** DNS 缓存条目策略标签: 本次查询走直连 (回真实 IP)。 */
            internal const val CACHE_TAG_DIRECT = "d"

            /**
             * 连接全部关闭后的假 IP 摘除宽限期 (毫秒)。
             *
             * "活动连接数归零" ≠ "客户端不会再用这个 IP": 客户端自己 (App 内的 DNS 缓存) 常常
             * 不遵守我们应答里的 5s TTL, 现场实测会在归零后 ~6s 拿同一张假 IP 再发起新连接。
             * 归零瞬间就删映射 → 这些重试全部拿到 SOCKS 0x03 秒拒 (日志: 假 IP 映射失效),
             * 而客户端不会重新查 DNS 就直接重试 → 反复失败直到它自己的缓存过期,
             * 现场表现为"下载卡连接中 / 点安装无反应"。宽限期内映射完全可用,
             * 期满由 30s cleanupScheduler 摘除 (另有 16384 LRU 兜底, 池不会被撑满)。
             * 语义 = "最后一次连接关闭后再保留 60s", 取 60s 覆盖 6s 实测值留足余量。
             */
            internal const val FAKE_IP_RELEASE_GRACE_MS = 60_000L

            // 定期清理过期待处理查询
            internal const val PENDING_QUERY_TIMEOUT_MS = 30_000L

            /**
             * DNS 头部 ID 的上限 (16 位)。内部查询 ID 必须落在 1..65535 并在此回绕 (F1)。
             * 常量声明而非字面量: detekt MagicNumber 白名单只覆盖 0..4096, 且常量为单点来源。
             */
            internal const val MAX_DNS_QUERY_ID = 0xFFFF

            /**
             * 待投递 DNS 应答队列上限 (I-14)。
             *
             * 必须是**有界** Channel: UNLIMITED 时一旦投递端停摆 (TUN 写拥堵 / 客户端已离开),
             * 应答对象会无限堆积。2048 远高于正常并发 (一次突发通常几十条), 溢出说明投递端
             * 已经跟不上, 由 [offerDnsResponse] 计数 + 节流 WARNING 暴露, 客户端自行重试。
             */
            internal const val PENDING_RESPONSE_CAPACITY = 2048

            /**
             * 域名统计的"解析真实 IP"旁路查询超时 (毫秒)。3s 覆盖一般移动网络 RTT, 又不会让设置页
             * 的"解析中"转圈过久; A / AAAA 两次查询各自计时, 最坏约 2× 该值。
             */
            internal const val LOCAL_RESOLVE_TIMEOUT_MS = 3000

            // 本地解析要查的记录类型 (顺序即结果顺序): 先 A 后 AAAA
            internal val LOCAL_RESOLVE_TYPES = intArrayOf(Type.A, Type.AAAA)

            /**
             * dnsjava 的 [Name] **必须是绝对名** (结尾带点)。域名来自网络 (DNS 应答/用户点选),
             * 不能假定它带尾点 —— `Name.fromString(name)` 对相对名直接抛 `RelativeNameException`,
             * 于是查询**根本发不出去** (2026-10-19 真机: 点「解析真实 IP」每次都只有
             * `本地解析查询失败 · <域名> (type=1) — RelativeNameException: … is not an absolute name`,
             * 0 个包发出 → "解析不到 IP")。传 `Name.root` 作 origin 把相对名补成绝对名。
             */
            internal fun absoluteName(host: String): Name = Name.fromString(host.trim().trimEnd('.'), Name.root)

            // 旁路查询自身用的 DNS 服务端口; 4096 覆盖 A/AAAA 多记录应答
            internal const val DNS_QUERY_PORT = 53

            // DNS 报文 ID 上界 (16 位, 不包含): nextInt(1, 本值) 取有效非零 ID
            internal const val DNS_QUERY_ID_EXCLUSIVE_BOUND = 0x1_0000
            internal const val DNS_ANSWER_BUFFER_SIZE = 4096
        }

        enum class DnsTransport {
            REMOTE, // 全部流量走 TCP over SOCKS5 (SSH 隧道)
            SYSTEM, // 系统默认: DNS 用 DHCP 获取的 DNS，所有流量走物理网卡
            WHITELIST, // 白名单: 白名单应用走 REMOTE，其余走 SYSTEM
            DOMAIN_SPLIT, // 域名分流: 命中域名列表 → 假 IP(走隧道)，未命中 → 系统 DNS(直连)
        }

        @Volatile internal var transportMode = DnsTransport.REMOTE

        internal val fakeIpCounter = AtomicInteger(FAKE_IP_BASE)

        // 域名分流模式使用的列表管理器
        @Volatile internal var domainListManager: DomainListManager? = null

        fun setDomainListManager(manager: DomainListManager) {
            domainListManager = manager
        }

        /**
         * D-5: 域名有**出口规则**时, 即使不在域名分流名单里也强制走隧道 (假 IP)。
         *
         * 为什么需要: `DOMAIN_SPLIT` 下未命中名单的域名走系统 DNS → 拿到真实 IP → 真实 IP 没有
         * TUN 路由 → **根本不进 TUN**, 于是出口规则永远匹配不到 (设计 §6.4 约束 3)。
         * 只有域名规则能触发这个提升 (IP 规则在 DNS 阶段不可见)。
         *
         * 由 `VpnController.connect` 接线 (闭包读路由快照); null = 不提升 = 改造前行为。
         */
        @Volatile internal var exitDomainRulePredicate: ((String) -> Boolean)? = null

        fun setExitDomainRulePredicate(predicate: ((String) -> Boolean)?) {
            exitDomainRulePredicate = predicate
        }

        /**
         * 该域名是否应走隧道: 域名分流名单命中 **或** 命中出口规则 (D-5 提升)。
         *
         * 只看名单以外的提升, 不改 REMOTE/WHITELIST 的判定 (它们对 A/AAAA 的 `cachePolicyTag`
         * 恒为 tunnel; 非 A/AAAA 一律直连, 见该函数)。
         */
        internal fun domainRoutesToTunnel(name: String): Boolean {
            if (domainListManager?.matches(name) == true) return true
            return exitDomainRulePredicate?.invoke(name) == true
        }

        // S5: IPv6 总开关 (connect 时注入); 关闭时 AAAA 回空应答, TUN 侧丢弃 v6 包
        @Volatile internal var enableIPv6 = true

        fun setEnableIPv6(enable: Boolean) {
            enableIPv6 = enable
        }

        // R5: daemon + 空闲回收 — 等价 newFixedThreadPool(2), 进程退出不被探测线程挂住
        internal val executor =
            ThreadPoolExecutor(
                2,
                2,
                60L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
                { r -> Thread(r, "dns-probe").apply { isDaemon = true } },
            ).apply { allowCoreThreadTimeOut(true) }
        internal val pendingQueries = ConcurrentHashMap<Int, DnsPendingQuery>()

        /**
         * 会话代际: disconnect/connect 都会自增。在途查询的应答返回时若代际已变, 直接丢弃 ——
         * 否则断连后 5s 内重连, 旧 DNS 应答会投给新 TUN (端口复用时甚至拿到错误 IP)。
         */
        internal val sessionGeneration = AtomicLong(0)
        internal val dnsCache = ConcurrentHashMap<String, CacheEntry>()

        /** 运行时容量 (P0 档位): 由 `applyMapLimits` 在连接时下发; 默认值与旧常量一致。 */
        @Volatile internal var dnsCacheCapacity = MAX_DNS_CACHE_SIZE

        /**
         * 待投递 DNS 应答队列 (有界, 见 [PENDING_RESPONSE_CAPACITY])。
         * 入队统一走 [offerDnsResponse], 溢出计数 + 节流 WARNING。
         */
        internal val pendingResponses =
            kotlinx.coroutines.channels.Channel<DnsResponse>(PENDING_RESPONSE_CAPACITY)

        /** 应答队列溢出的丢弃数 (进 `diagnostics()`; 非零 = 投递端跟不上或客户端已离开)。 */
        internal val droppedDnsResponses = AtomicLong(0)

        internal val queryIdCounter = AtomicInteger(0)

        // SYSTEM 模式使用的系统真实 DNS 服务器列表
        @Volatile internal var systemDnsServers: List<String> = emptyList()

        val queriesIntercepted =
            AtomicLong(0)
        val queriesResolved =
            AtomicLong(0)
        val cacheHits =
            AtomicLong(0)
        val cacheMisses =
            AtomicLong(0)

        // 广告拦截命中计数 (命中即回 0.0.0.0, 不进缓存 / 不解析)
        val adBlockCount =
            AtomicLong(0)

        // 定期清理过期待查 (R5: daemon, 不挂进程退出)
        internal val cleanupScheduler =
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "dns-cleanup").apply { isDaemon = true } }

        init {
            cleanupScheduler.scheduleAtFixedRate({
                val now = System.currentTimeMillis()
                // 清理超时 pendingQueries
                pendingQueries.entries.removeIf { (_, query) ->
                    now - query.timestamp > PENDING_QUERY_TIMEOUT_MS
                }
                // 清理过期缓存
                dnsCache.entries.removeIf { it.value.expireAt < now }
                // 宽限期满的假 IP 才真正摘除 (归零即删会让客户端的重试拿 0x03, 见 FAKE_IP_RELEASE_GRACE_MS)
                sweepPendingFakeIpRelease(now)
                // 映射表超限时按 LRU 淘汰最久未访问条目 (不随机清半, 防止客户端
                // 本地缓存的假 IP 失去映射 → 远端黑洞; 部分表失效互相独立, 下次查询即重建)
                ipToDomain.trim()
                realIpToDomain.trim()
                domainToIp.trim()
                // 驱逐后把假 IP 计数器对齐到剩余映射的最大值 (updateAndGet 只升不降, 防竞态回拨)
                resetFakeIpCounters()
            }, 30, 30, TimeUnit.SECONDS)
        }

        data class DnsPendingQuery(
            val queryId: Int,
            val originalQueryId: Int,
            val srcIp: InetAddress,
            val srcPort: Int,
            val dstIp: InetAddress?,
            val dstPort: Int,
            val question: Record,
            val timestamp: Long = System.currentTimeMillis(),
            /** 发起查询时的会话代际 (见 [resetSessionState])。 */
            val generation: Long = 0L,
        )

        data class CacheEntry(
            val records: List<Record>,
            val expireAt: Long,
        )

        data class DnsResponse(
            // DNS 服务器 IP (响应来源)
            val srcIp: InetAddress,
            // VPN 客户端 IP (响应目标)
            val dstIp: InetAddress,
            // VPN 客户端源端口
            val dstPort: Int,
            val data: ByteArray,
        )

        // IP → 域名映射: DNS 解析时建立，PacketProcessor 用于 SOCKS5 CONNECT 域名模式
        // 池耗尽全量重建时用新实例整体替换 (LruStringMap 无 clear() —— 改动约束不动该类),
        // @Volatile 让无锁读取 (lookupDomain) 尽快看到新表, 不会继续命中已被丢弃的旧映射。
        @Volatile internal var fakeMapCapacity = MAX_IP_DOMAIN_MAP_SIZE

        @Volatile internal var realMapCapacity = MAX_REAL_IP_MAP_SIZE

        @Volatile internal var domainMapCapacity = MAX_DOMAIN_IP_MAP_SIZE

        @Volatile internal var ipToDomain = LruStringMap(MAX_IP_DOMAIN_MAP_SIZE)

        /** 真实 IP → 域名, 只由 [lookupDomain] 作兜底读取, 不参与假 IP 生命周期。 */
        @Volatile internal var realIpToDomain = LruStringMap(MAX_REAL_IP_MAP_SIZE)

        // key: "$qname.$qtype", value: 假 IP (同样在池耗尽重建时整体替换)
        @Volatile internal var domainToIp = LruStringMap(MAX_DOMAIN_IP_MAP_SIZE)

        /**
         * 查询 IP → 域名映射 (命中刷新 LRU 访问时间)。
         * fake IP 映射缺失时调用方必须快速失败 (拒绝 CONNECT), 不能把假 IP 当真实主机连远端。
         *
         * 优先查假 IP 表 (受假 IP 生命周期管理), 未命中再看真实 IP 表 ——
         * 分表的目的见 [MAX_REAL_IP_MAP_SIZE], 两张表的淘汰互不影响。
         */
        fun lookupDomain(ip: String): String? = ipToDomain.get(ip) ?: realIpToDomain.get(ip)

        /**
         * 仅供单测: 直接种一条假 IP → 域名映射 (生产路径必须走 DNS 查询)。
         * 用于锁死"映射按活动连接数释放" —— `TcpWindowGateTest` 不发真 DNS 报文。
         */
        internal fun seedFakeIpMappingForTest(
            ip: String,
            domain: String,
        ) {
            ipToDomain.put(ip, domain)
        }

        /**
         * 归零但仍在摘除宽限期内的假 IP → 摘除截止时刻; 到期由 cleanupScheduler 真正删除。
         * 期间映射保持可解析 (客户端可能仍持有这张假 IP), 见 [FAKE_IP_RELEASE_GRACE_MS]。
         */
        internal val pendingFakeIpRelease = ConcurrentHashMap<String, Long>()

        /**
         * 释放假 IP 映射 (连接全部关闭后调用)。
         *
         * 调用方必须**按活动连接数**判定, 不能在单条 TCP 连接关闭时就动: 同一域名
         * 常有多条并发 TCP (HTTP/2 多路复用尤其如此), 先关的那条会把仍在用的映射摘掉,
         * 后续 CONNECT 拿到 0x03 直接被拒 —— 这正是"下载卡在连接中"的成因之一。
         *
         * 归零后也**不立即删**: 进入 [FAKE_IP_RELEASE_GRACE_MS] 宽限期, 由 30s 定时任务摘除。
         * 宽限期内 [lookupDomain] 仍能解析, 因此本函数只做登记, [domainToIp] 的反向条目
         * 一并保留 —— 否则同一域名下次查询会换一个新假 IP, 与客户端手里那张对不上。
         *
         * 反向表按**值**删除 (在摘除时): domainToIp 的 key 含 qtype, 仅有域名无法还原全部 key。
         */
        fun releaseFakeIp(ip: String): Boolean {
            val domain = ipToDomain.get(ip) ?: return false
            pendingFakeIpRelease[ip] = System.currentTimeMillis() + FAKE_IP_RELEASE_GRACE_MS
            VpnController.appLogThrottled(
                "假 IP 归零 · $ip ← $domain — 摘除宽限 ${FAKE_IP_RELEASE_GRACE_MS / 1000}s " +
                    "(期内 CONNECT 照常解析) · 剩余映射 ${ipToDomain.size}",
                level = LogLevel.INFO,
                throttleKey = "假 IP 归零",
            )
            return true
        }

        internal val fakeIpv6Counter = AtomicInteger(FAKE_IPV6_BASE) // fd00::2 开始 (fd00::1 是 VPN 网关)

        // 用于绕过 VPN 的 socket 保护函数 (由 VpnService 提供)
        @Volatile internal var protectSocket: ((DatagramSocket) -> Boolean)? = null

        fun setProtectFunction(protectSocket: ((DatagramSocket) -> Boolean)?) {
            this.protectSocket = protectSocket
        }

        // 广告过滤匹配器 (由 VpnController 连接时注入, 无参构造默认 null → 单测安全放行)
        @Volatile internal var adBlocker: AdBlocker? = null

        fun setAdBlocker(blocker: AdBlocker?) {
            adBlocker = blocker
        }

        // 设置广告过滤总开关, 由 DnsInterceptor 在连接时注入; 作用于全部 DNS 传输模式。
        fun setEnabledAdBlock(enabled: Boolean) {
            adBlocker?.setEnabled(enabled)
        }

        /**
         * 设置 DNS 传输模式
         */
        fun setTransportMode(mode: DnsTransport) {
            transportMode = mode
            Log.d(TAG, "DNS transport mode set to: $mode")
        }

        /**
         * 设置 SYSTEM 模式使用的系统真实 DNS 服务器列表
         */
        fun setSystemDnsServers(servers: List<String>) {
            systemDnsServers = servers
            Log.d(TAG, "System DNS servers set to: $servers")
        }

        /** 假 IP 分配结果: [display] 为日志/应答用的原始写法, [address] 为解析后的地址。 */
        internal class FakeIpAllocation(
            val display: String,
            val address: InetAddress,
        )
    }

data class DnsStats(
    val queriesIntercepted: Long,
    val queriesResolved: Long,
    val cacheHits: Long,
    val cacheMisses: Long,
    val adBlockCount: Long = 0L,
    val pendingQueries: Int,
    val cacheSize: Int,
)
