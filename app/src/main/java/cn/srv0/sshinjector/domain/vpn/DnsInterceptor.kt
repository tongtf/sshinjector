package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import androidx.annotation.VisibleForTesting
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Opcode
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadLocalRandom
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
@Suppress("TooManyFunctions") // 已 39 个: 本地解析必须复用本类私有的 protectSocket / 系统 DNS 配置, 拆出去要另开通道
class DnsInterceptor
    @Inject
    constructor() {
        companion object {
            private const val TAG = "DnsInterceptor"
            private const val CONNECT_TIMEOUT = 5000

            // IPv4 假 IP 池: 198.18.0.0/15 (RFC 2544 benchmarking range, 不会与真实 IP 冲突)
            private const val FAKE_IP_BASE = (198 shl 24) or (18 shl 16) // 198.18.0.0
            private const val FAKE_IP_MAX = (198 shl 24) or (19 shl 16) or 0xFFFF // 198.19.255.255
            private const val UNSIGNED_INT_MASK = 0xFFFF_FFFFL

            // IPv6 假 IP 池: fd00::2 ~ fd00::ffff:ffff (VPN 网关 fd00::1/64 范围内)
            // 用递增计数器生成 fd00::N 形式的假 IPv6 地址
            private const val FAKE_IPV6_BASE = 2 // fd00::2 开始 (fd00::1 是 VPN 网关)
            private const val FAKE_IPV6_MAX = 0xFFFF

            /**
             * 假 IP 分配锁: "取号 → 写两张映射表" 必须是一个原子操作, 否则并发查询同一域名
             * 会各分配一张假 IP (客户端拿到一张, CONNECT 反查却命中另一张 → 串号),
             * 并发触发池耗尽重建时也会互相踩踏 (重建后各自 retry 会重复取号)。
             * 计数器仍是 AtomicInteger, 但 incrementAndGet 与 put 的复合操作靠本锁串行。
             */
            private val fakeIpAllocLock = Any()

            // 映射表大小限制，防止长时间运行 OOM (LRU 淘汰, 见 LruStringMap)
            private const val MAX_IP_DOMAIN_MAP_SIZE = 16384

            // 真实 IP → 域名 (SYSTEM / DOMAIN_SPLIT 未命中路径的 DNS 回包) 只用于
            // 连接日志反查域名, 单独一张小表: 与假 IP 表共用 16384 会被真实 IP 撑满并
            // 逐出假 IP 映射 → 后续假 IP CONNECT 拿不到域名 → SOCKS 0x03 → 下载卡"连接中"
            private const val MAX_REAL_IP_MAP_SIZE = 8192
            private const val MAX_DOMAIN_IP_MAP_SIZE = 16384
            private const val MAX_DNS_CACHE_SIZE = 512

            /**
             * 假 IP 应答 TTL (秒)。必须短: 进程/会话重启后映射表清空, 而客户端 (Play 等)
             * 仍缓存着旧假 IP 并直接 CONNECT — 收到 SOCKS 0x03 后不会重新解析, 不会重试下载。
             * TTL=300 时该故障形态 ("点下载无反应") 会持续最长 5 分钟; 5s 把窗口压到秒级。
             */
            private const val FAKE_IP_TTL_SECONDS = 5L

            /** DNS 缓存条目策略标签: 本次查询走隧道 (回假 IP)。 */
            private const val CACHE_TAG_TUNNEL = "t"

            /** DNS 缓存条目策略标签: 本次查询走直连 (回真实 IP)。 */
            private const val CACHE_TAG_DIRECT = "d"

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
            private const val FAKE_IP_RELEASE_GRACE_MS = 60_000L

            // 定期清理过期待处理查询
            private const val PENDING_QUERY_TIMEOUT_MS = 30_000L

            /**
             * DNS 头部 ID 的上限 (16 位)。内部查询 ID 必须落在 1..65535 并在此回绕 (F1)。
             * 常量声明而非字面量: detekt MagicNumber 白名单只覆盖 0..4096, 且常量为单点来源。
             */
            private const val MAX_DNS_QUERY_ID = 0xFFFF

            /**
             * 待投递 DNS 应答队列上限 (I-14)。
             *
             * 必须是**有界** Channel: UNLIMITED 时一旦投递端停摆 (TUN 写拥堵 / 客户端已离开),
             * 应答对象会无限堆积。2048 远高于正常并发 (一次突发通常几十条), 溢出说明投递端
             * 已经跟不上, 由 [offerDnsResponse] 计数 + 节流 WARNING 暴露, 客户端自行重试。
             */
            private const val PENDING_RESPONSE_CAPACITY = 2048

            /**
             * 域名统计的"解析真实 IP"旁路查询超时 (毫秒)。3s 覆盖一般移动网络 RTT, 又不会让设置页
             * 的"解析中"转圈过久; A / AAAA 两次查询各自计时, 最坏约 2× 该值。
             */
            private const val LOCAL_RESOLVE_TIMEOUT_MS = 3000

            // 本地解析要查的记录类型 (顺序即结果顺序): 先 A 后 AAAA
            private val LOCAL_RESOLVE_TYPES = intArrayOf(Type.A, Type.AAAA)

            /**
             * dnsjava 的 [Name] **必须是绝对名** (结尾带点)。域名来自网络 (DNS 应答/用户点选),
             * 不能假定它带尾点 —— `Name.fromString(name)` 对相对名直接抛 `RelativeNameException`,
             * 于是查询**根本发不出去** (2026-10-19 真机: 点「解析真实 IP」每次都只有
             * `本地解析查询失败 · <域名> (type=1) — RelativeNameException: … is not an absolute name`,
             * 0 个包发出 → "解析不到 IP")。传 `Name.root` 作 origin 把相对名补成绝对名。
             */
            internal fun absoluteName(host: String): Name = Name.fromString(host.trim().trimEnd('.'), Name.root)

            // 旁路查询自身用的 DNS 服务端口; 4096 覆盖 A/AAAA 多记录应答
            private const val DNS_QUERY_PORT = 53

            // DNS 报文 ID 上界 (16 位, 不包含): nextInt(1, 本值) 取有效非零 ID
            private const val DNS_QUERY_ID_EXCLUSIVE_BOUND = 0x1_0000
            private const val DNS_ANSWER_BUFFER_SIZE = 4096
        }

        enum class DnsTransport {
            REMOTE, // 全部流量走 TCP over SOCKS5 (SSH 隧道)
            SYSTEM, // 系统默认: DNS 用 DHCP 获取的 DNS，所有流量走物理网卡
            WHITELIST, // 白名单: 白名单应用走 REMOTE，其余走 SYSTEM
            DOMAIN_SPLIT, // 域名分流: 命中域名列表 → 假 IP(走隧道)，未命中 → 系统 DNS(直连)
        }

        // 域名分流模式使用的列表管理器
        @Volatile private var domainListManager: DomainListManager? = null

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
        @Volatile private var exitDomainRulePredicate: ((String) -> Boolean)? = null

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
        @Volatile private var enableIPv6 = true

        fun setEnableIPv6(enable: Boolean) {
            enableIPv6 = enable
        }

        // R5: daemon + 空闲回收 — 等价 newFixedThreadPool(2), 进程退出不被探测线程挂住
        private val executor =
            ThreadPoolExecutor(
                2,
                2,
                60L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
                { r -> Thread(r, "dns-probe").apply { isDaemon = true } },
            ).apply { allowCoreThreadTimeOut(true) }
        private val pendingQueries = ConcurrentHashMap<Int, DnsPendingQuery>()

        /**
         * 会话代际: disconnect/connect 都会自增。在途查询的应答返回时若代际已变, 直接丢弃 ——
         * 否则断连后 5s 内重连, 旧 DNS 应答会投给新 TUN (端口复用时甚至拿到错误 IP)。
         */
        private val sessionGeneration = AtomicLong(0)
        private val dnsCache = ConcurrentHashMap<String, CacheEntry>()

        /** 运行时容量 (P0 档位): 由 `applyMapLimits` 在连接时下发; 默认值与旧常量一致。 */
        @Volatile private var dnsCacheCapacity = MAX_DNS_CACHE_SIZE

        // F12-d: DNS 缓存/假 IP 映射键的唯一构造 — Name.toString(true) 无尾点 + "." + 类型;
        // 读 (查询命中) 与写 (真实响应/假 IP 两处) 必须一致, 否则缓存永远 miss
        private fun dnsCacheKey(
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
        private fun cacheEntryKey(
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
        private fun cachePolicyTag(question: Record): String {
            if (question.type != Type.A && question.type != Type.AAAA) return CACHE_TAG_DIRECT
            return when (transportMode) {
                DnsTransport.SYSTEM -> CACHE_TAG_DIRECT
                DnsTransport.DOMAIN_SPLIT ->
                    if (domainRoutesToTunnel(question.name.toString(true))) {
                        CACHE_TAG_TUNNEL
                    } else {
                        CACHE_TAG_DIRECT
                    }
                else -> CACHE_TAG_TUNNEL
            }
        }

        private fun cacheDns(
            key: String,
            entry: CacheEntry,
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
         * 待投递 DNS 应答队列 (有界, 见 [PENDING_RESPONSE_CAPACITY])。
         * 入队统一走 [offerDnsResponse], 溢出计数 + 节流 WARNING。
         */
        private val pendingResponses =
            kotlinx.coroutines.channels.Channel<DnsResponse>(PENDING_RESPONSE_CAPACITY)

        /** 应答队列溢出的丢弃数 (进 `diagnostics()`; 非零 = 投递端跟不上或客户端已离开)。 */
        private val droppedDnsResponses = AtomicLong(0)

        private val queryIdCounter = AtomicInteger(0)

        /**
         * 分配下一个内部查询 ID, 值域 **1..65535** (F1)。
         *
         * DNS 头部 ID 只有 16 位: 旧实现 `incrementAndGet()` 会越过 65535 写到 65536..,
         * 写入头部时被 dnsjava 截断成低位 (65536 → 0), 之后每次自增都截断成 0 ——
         * 所有在途查询共用一个 ID, `pendingQueries` 互相覆盖、应答被投给错误的问题
         * (客户端拿到 ID 不符的应答直接丢弃 → 解析超时)。回绕到 1 后与在途查询重号的
         * 概率可忽略: 在途上限受 30s [PENDING_QUERY_TIMEOUT_MS] 清理约束, 远小于 65535。
         */
        private fun nextQueryId(): Int = queryIdCounter.updateAndGet { if (it >= MAX_DNS_QUERY_ID) 1 else it + 1 }

        // 当前传输模式
        @Volatile private var transportMode = DnsTransport.REMOTE

        // SYSTEM 模式使用的系统真实 DNS 服务器列表
        @Volatile private var systemDnsServers: List<String> = emptyList()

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
        private val cleanupScheduler =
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

        /**
         * 把假 IP 计数器**对齐到**剩余映射中的最大值 —— 仅抬高上界, **不回收**。
         *
         * 计数器在进程存活期内只增不减: 已发出去的号码不会重发给别的域名。若把未分配
         * 区间回收再复用, 客户端本地缓存的旧假 IP 就会在新的 CONNECT 里连到**错误目标**
         * (跨域名串号)。真正需要回收时只走 [resetAllFakeIpsLocked] 的**全量重建** (仅池耗尽时)。
         */
        private fun resetFakeIpCounters() {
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
         */
        internal fun clampFakeIpCounter(
            cur: Int,
            maxSeen: Long,
        ): Int = maxOf(cur.toLong() and UNSIGNED_INT_MASK, maxSeen, FAKE_IP_BASE.toLong() and UNSIGNED_INT_MASK).toInt()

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
        @Volatile private var fakeMapCapacity = MAX_IP_DOMAIN_MAP_SIZE

        @Volatile private var realMapCapacity = MAX_REAL_IP_MAP_SIZE

        @Volatile private var domainMapCapacity = MAX_DOMAIN_IP_MAP_SIZE

        @Volatile private var ipToDomain = LruStringMap(MAX_IP_DOMAIN_MAP_SIZE)

        /** 真实 IP → 域名, 只由 [lookupDomain] 作兜底读取, 不参与假 IP 生命周期。 */
        @Volatile private var realIpToDomain = LruStringMap(MAX_REAL_IP_MAP_SIZE)

        // key: "$qname.$qtype", value: 假 IP (同样在池耗尽重建时整体替换)
        @Volatile private var domainToIp = LruStringMap(MAX_DOMAIN_IP_MAP_SIZE)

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
         * 仅供单测: 往**真实 IP** 表种一条映射, 并触发一次 LRU 淘汰。
         * 用于锁死"真实 IP 表的淘汰不得波及假 IP 表" (分表原因见 MAX_REAL_IP_MAP_SIZE)。
         */
        internal fun seedRealIpMappingForTest(
            ip: String,
            domain: String,
        ) {
            realIpToDomain.put(ip, domain)
        }

        /** 仅供单测: 立刻执行一次本该由 30s 定时任务做的 LRU 淘汰。 */
        internal fun trimMappingsForTest() {
            ipToDomain.trim()
            realIpToDomain.trim()
            domainToIp.trim()
        }

        /**
         * DNS 侧资源占用 (周期快照用): 假 IP 映射/真实 IP 映射/待摘除各自与上限的比例。
         *
         * 假 IP 池打满是"后续 CONNECT 全 0x03 → 卡连接中"的成因, 而它在日志里只表现为
         * 一堆分散的失败行; 这里给出**当前占用**, 一眼看出是不是快满了。
         */
        fun diagnostics(): String =
            "假 IP 映射 ${ipToDomain.size}/$fakeMapCapacity · " +
                "待摘除 ${pendingFakeIpRelease.size} · " +
                "真实 IP 映射 ${realIpToDomain.size}/$realMapCapacity · " +
                "域名→IP ${domainToIp.size}/$domainMapCapacity · " +
                // 应答队列溢出: 非零 = TUN 投递端停摆 (断连瞬间/客户端不收包), 队列 2048 被打满
                "应答丢弃 ${droppedDnsResponses.get()}"

        /**
         * 归零但仍在摘除宽限期内的假 IP → 摘除截止时刻; 到期由 cleanupScheduler 真正删除。
         * 期间映射保持可解析 (客户端可能仍持有这张假 IP), 见 [FAKE_IP_RELEASE_GRACE_MS]。
         */
        private val pendingFakeIpRelease = ConcurrentHashMap<String, Long>()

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

        /**
         * 撤销待摘除登记 (宽限期内**新连接复用了同一张假 IP** 时由 `TcpStateMachine.acquireFakeIp` 调用)。
         *
         * 只靠 60s 宽限不够: 归零后登记摘除, 而客户端本地有 DNS 缓存, 期间不会重新查询,
         * 于是新连接直接复用表里那张假 IP → 不撤销就会在宽限期满时被扫掉, **而连接还活着**。
         * 现场指纹: 连接关闭日志打印裸 `198.18.0.x:443` 而不是域名 (`lookupDomain` 已 null),
         * 且此后 60s 内该域名的新 CONNECT 会拿 SOCKS 0x03 (客户端缓存里是已被删掉的假 IP)。
         */
        fun cancelFakeIpRelease(ip: String) {
            pendingFakeIpRelease.remove(ip)
        }

        /**
         * 按档位设置映射表容量 (P0)。**只在会话边界调用** (connect, 无活跃连接):
         * 容量变化时整表重建 (丢掉的映射由下一次 DNS 查询重建), 与逐条淘汰相比更简单且不会误留旧上限。
         */
        fun applyMapLimits(
            fake: Int,
            real: Int,
            cache: Int,
        ) {
            if (fake <= 0 || real <= 0 || cache <= 0) return
            synchronized(fakeIpAllocLock) {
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
                    while (iter.hasNext() && removed < dnsCache.size - cache) {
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
        private fun sweepPendingFakeIpRelease(now: Long) {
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
        internal fun sweepPendingFakeIpReleaseForTest(now: Long = System.currentTimeMillis()) {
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
        private fun resetAllFakeIpsLocked() {
            // LruStringMap 没有 clear(), 用新实例整体替换等价于清空; 逐条 removeByValue 在
            // 16384 条时是 O(n^2), 而重建发生在分配热路径上, 必须 O(1)。
            ipToDomain = LruStringMap(fakeMapCapacity)
            domainToIp = LruStringMap(domainMapCapacity)
            pendingFakeIpRelease.clear()
            fakeIpCounter.set(FAKE_IP_BASE)
            fakeIpv6Counter.set(FAKE_IPV6_BASE)
            Log.w(TAG, "REMOTE 假IP: 池耗尽, 已重建全部假 IP 映射")
            VpnController.appLogThrottled(
                "假 IP 池耗尽 · 已重建映射，将重新分配",
                level = LogLevel.ERROR,
                throttleKey = "假 IP 池耗尽",
            )
        }

        /** 仅供单测: 直接触发一次假 IP 池全量重建 (生产路径只在池耗尽时调用)。 */
        @VisibleForTesting
        internal fun resetAllFakeIpsForTest() {
            synchronized(fakeIpAllocLock) { resetAllFakeIpsLocked() }
        }

        /** 仅供单测: 把 IPv4 假 IP 计数器推到池上限 —— 下一次分配即判定"池耗尽"。 */
        @VisibleForTesting
        internal fun exhaustFakeIpCounterForTest() {
            fakeIpCounter.set(FAKE_IP_MAX)
        }

        /** 仅供单测: 读当前 IPv4 假 IP 计数器值 (断言自愈后回落到 base 之上的首个号码)。 */
        @VisibleForTesting
        internal fun fakeIpCounterForTest(): Int = fakeIpCounter.get()

        private val fakeIpCounter = AtomicInteger(FAKE_IP_BASE)
        private val fakeIpv6Counter = AtomicInteger(FAKE_IPV6_BASE) // fd00::2 开始 (fd00::1 是 VPN 网关)

        // 用于绕过 VPN 的 socket 保护函数 (由 VpnService 提供)
        @Volatile private var protectSocket: ((DatagramSocket) -> Boolean)? = null

        fun setProtectFunction(protectSocket: ((DatagramSocket) -> Boolean)?) {
            this.protectSocket = protectSocket
        }

        // 广告过滤匹配器 (由 VpnController 连接时注入, 无参构造默认 null → 单测安全放行)
        @Volatile private var adBlocker: AdBlocker? = null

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

        /**
         * 处理 DNS 查询包
         * @return true 表示已拦截，false 表示丢弃（未拦截/解析失败；回注是黑洞，无透传语义）
         */
        fun processDnsQuery(
            buffer: java.nio.ByteBuffer,
            srcIp: InetAddress,
            dstIp: InetAddress,
            srcPort: Int,
            dstPort: Int,
        ): Boolean {
            try {
                val queryData = ByteArray(buffer.remaining())
                buffer.get(queryData)

                val message = Message(queryData)

                // 只处理标准查询
                if (message.header.opcode != Opcode.QUERY) {
                    Log.d(
                        TAG,
                        ">>> [DnsInterceptor] processDnsQuery: not QUERY opcode != QUERY, returning false",
                    )
                    return false
                }
                if (message.header.rcode != Rcode.NOERROR) {
                    Log.d(TAG, ">>> [DnsInterceptor] processDnsQuery: rcode != NOERROR, returning false")
                    return false
                }

                val questions = message.getSection(Section.QUESTION)
                if (questions.isEmpty()) {
                    Log.d(TAG, ">>> [DnsInterceptor] processDnsQuery: no questions, returning false")
                    return false
                }

                val question = questions[0]
                val originalQueryId = message.header.id
                queriesIntercepted.incrementAndGet()

                // ★ 广告过滤: 对所有 DNS 传输模式统一生效。
                //   在判定走隧道(假 IP)/系统 DNS、分配假 IP、真实解析之前拦截,
                //   命中即回 0.0.0.0(A) / 空答案(AAAA), 不进缓存、不消耗任何通道资源。
                val adQname = question.name.toString(true)
                // 捕获为局部 val, 避免 @Volatile var 上无法 smart cast
                val blocker = adBlocker
                val blockedAd =
                    blocker != null &&
                        blocker.isBlocked(adQname) == true &&
                        (question.type == org.xbill.DNS.Type.A || question.type == org.xbill.DNS.Type.AAAA)
                if (blockedAd) {
                    val blockedResponse =
                        Message(originalQueryId).apply {
                            header.setFlag(Flags.QR.toInt())
                            header.setFlag(Flags.RD.toInt())
                            header.setFlag(Flags.RA.toInt())
                            header.setRcode(Rcode.NOERROR)
                        }
                    blockedResponse.addRecord(question, Section.QUESTION)
                    if (question.type == org.xbill.DNS.Type.A) {
                        // A 记录统一回 0.0.0.0 (黑洞); 客户端连该地址即失败, 达到拦截目的
                        blockedResponse.addRecord(
                            org.xbill.DNS.ARecord(
                                question.name,
                                org.xbill.DNS.Type.A,
                                0,
                                InetAddress.getByName("0.0.0.0"),
                            ),
                            Section.ANSWER,
                        )
                    }
                    // AAAA: 不回 IPv4 的 0.0.0.0, 回空答案集逼客户端回落 A 记录
                    offerDnsResponse(
                        DnsResponse(
                            srcIp = dstIp,
                            dstIp = srcIp,
                            dstPort = srcPort,
                            data = blockedResponse.toWire(),
                        ),
                    )
                    adBlockCount.incrementAndGet()
                    Log.d(TAG, "广告域名命中拦截: $adQname (type=${question.type})")
                    return true
                }

                // S5: IPv6 关闭 → AAAA 一律回空应答 (不分配/不读缓存/不真实解析 fd00 假 IP)。
                // 应用回落 A 记录走 IPv4; 若超时式丢弃, getaddrinfo 会卡到解析超时
                if (question.type == org.xbill.DNS.Type.AAAA && !enableIPv6) {
                    val response = Message(originalQueryId)
                    response.header.setFlag(Flags.QR.toInt())
                    response.header.setFlag(Flags.RD.toInt())
                    response.header.setFlag(Flags.RA.toInt())
                    response.header.setRcode(Rcode.NOERROR)
                    response.addRecord(question, Section.QUESTION)
                    offerDnsResponse(
                        DnsResponse(
                            srcIp = dstIp,
                            dstIp = srcIp,
                            dstPort = srcPort,
                            data = response.toWire(),
                        ),
                    )
                    queriesResolved.incrementAndGet()
                    return true
                }

                // 检查缓存 (键带策略标签, 见 cacheEntryKey — 策略一变即 miss)
                val dnsKey = dnsCacheKey(question.name, question.type)
                val cacheKey = cacheEntryKey(dnsKey, cachePolicyTag(question))
                val cached = dnsCache[cacheKey]
                if (cached != null && cached.expireAt > System.currentTimeMillis()) {
                    cacheHits.incrementAndGet()
                    rebuildFakeIpMappings(question, cached.records, dnsKey)
                    // F10: 源 IP = 本次查询的目标 DNS 服务器, 目的 = 客户端
                    offerDnsResponse(
                        DnsResponse(
                            srcIp = dstIp,
                            dstIp = srcIp,
                            dstPort = srcPort,
                            data = sendCachedResponse(question, cached.records, originalQueryId).toWire(),
                        ),
                    )
                    return true
                }

                cacheMisses.incrementAndGet()

                // 判断本次查询走隧道(假 IP)还是系统 DNS(直连)
                val useSystemDns =
                    when (transportMode) {
                        DnsTransport.SYSTEM -> true
                        DnsTransport.DOMAIN_SPLIT -> {
                            val qname = question.name.toString(true)
                            val toTunnel = domainRoutesToTunnel(qname)
                            Log.d(TAG, "DOMAIN_SPLIT: $qname -> ${if (toTunnel) "tunnel" else "direct"}")
                            !toTunnel
                        }
                        else -> false
                    }

                // 走隧道: 不做真实 DNS 解析, 分配假 IP, CONNECT 时用域名让 SSH 服务器解析
                if (!useSystemDns) {
                    return handleRemoteDnsFakery(question, originalQueryId, srcIp, dstIp, srcPort)
                }

                // 系统 DNS 模式: 正常 DNS 解析
                val queryId = nextQueryId()

                val pending =
                    DnsPendingQuery(
                        queryId = queryId,
                        originalQueryId = originalQueryId,
                        srcIp = srcIp,
                        srcPort = srcPort,
                        dstIp = dstIp,
                        dstPort = dstPort,
                        question = question,
                        generation = sessionGeneration.get(),
                    )

                pendingQueries[queryId] = pending

                // 修改查询 ID 为我们的内部 ID，通过隧道发送
                message.header.setID(queryId)

                // 异步发送到远程 DNS (根据传输模式)
                sendDnsQuery(message.toWire(), queryId)
                Log.d(TAG, ">>> [DnsInterceptor] sendDnsQuery 调用完成，返回 true")

                return true
            } catch (e: Exception) {
                Log.e(TAG, "processDnsQuery failed: ${e.message}", e)
                VpnController.appLogThrottled(
                    "DNS 查询处理失败 — ${e.message}",
                    level = LogLevel.ERROR,
                    throttleKey = "DNS 查询处理失败",
                )
                return false
            }
        }

        /**
         * 根据传输模式发送 DNS 查询 (仅 SYSTEM 模式使用)
         */
        private fun sendDnsQuery(
            queryData: ByteArray,
            queryId: Int,
        ) {
            // 仅 SYSTEM / DOMAIN_SPLIT(域名未命中列表) 到达此处, 均通过受保护 socket 直查; else(REMOTE) 不可达
            sendDnsOverProtectedSocket(queryData, queryId)
        }

        /**
         * SYSTEM 模式：使用受保护的 DatagramSocket 绕过 VPN 发送 DNS 查询
         * 使用 VpnService.protect() 让 socket 走物理网卡
         */
        private fun sendDnsOverProtectedSocket(
            queryData: ByteArray,
            queryId: Int,
        ) {
            executor.submit {
                val pending = pendingQueries[queryId]
                if (pending == null) {
                    Log.w(TAG, "[$queryId] No pending query found")
                    return@submit
                }

                // 获取系统真实 DNS 服务器 (pending.dstIp 是 VPN 网关 10.0.0.2，不是真实 DNS)
                val dnsServer =
                    systemDnsServers.firstOrNull()
                        ?: pending.dstIp?.hostAddress?.takeIf { it != VpnNetwork.TUN_IP }
                        ?: "8.8.8.8"

                try {
                    Log.d(TAG, "[$queryId] >>> SYSTEM 模式: 准备查询 $dnsServer:53")

                    // protectSocket 未注入 (未连接 / 平台拒绝) 时, 未保护的 socket 会把查询送回本 VPN
                    // 的 TUN (自环) 或被物理网络黑洞 —— 两者都只是白等一个超时。必须**终止该查询**
                    // (pending 已在表里, abortPendingQuery 回 SERVFAIL 让客户端快速失败), 不能只警告一条
                    // 然后照发: 白名单模式下发出的查询会绕回本栈自己的 TUN。
                    val protect = protectSocket
                    if (protect == null) {
                        Log.e(TAG, "[$queryId] protectSocket 为 null！VPN 保护函数未设置")
                        VpnController.appLogThrottled(
                            "DNS 保护函数未设置 · 查询已放弃 (未保护的 socket 会绕回 VPN)",
                            level = LogLevel.WARNING,
                            throttleKey = "DNS 保护函数未设置",
                        )
                        abortPendingQuery(queryId, "protectSocket 未设置")
                        return@submit
                    }

                    val socket = DatagramSocket()
                    try {
                        // 关键：使用 VpnService.protect() 让此 socket 绕过 VPN。
                        // 返回 false = socket 仍挂在 VPN 上, 发出去只会打到本机 TUN (自环) 或
                        // 物理网卡上不存在的上游 → 静默超时, 因此不发送。
                        if (!protect(socket)) {
                            Log.w(TAG, "[$queryId] VpnService.protect() 返回 false，socket 仍走 VPN")
                            VpnController.appLogThrottled(
                                "DNS protect 失败 · $dnsServer — 查询已放弃 (未保护的 socket 会绕回 VPN)",
                                level = LogLevel.WARNING,
                                throttleKey = "DNS protect 失败",
                            )
                            abortPendingQuery(queryId, "protect 失败")
                            return@submit
                        }

                        socket.soTimeout = CONNECT_TIMEOUT
                        val dstAddr = java.net.InetAddress.getByName(dnsServer)
                        val packet = java.net.DatagramPacket(queryData, queryData.size, dstAddr, 53)
                        socket.send(packet)

                        val responseBuf = ByteArray(4096)
                        val responsePacket = java.net.DatagramPacket(responseBuf, responseBuf.size)
                        socket.receive(responsePacket)
                        val responseData = responseBuf.copyOfRange(0, responsePacket.length)
                        onDnsResponse(queryId, responseData)
                    } finally {
                        socket.close()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "[$queryId] SYSTEM 模式 DNS 查询失败: ${e.message}", e)
                    VpnController.appLogThrottled(
                        "系统 DNS 查询失败 · $dnsServer — ${e.message}",
                        level = LogLevel.WARNING,
                        throttleKey = "系统 DNS 查询失败",
                    )
                    abortPendingQuery(queryId, "受保护查询失败")
                }
            }
        }

        /**
         * 本地视角解析 (受保护 socket, 不经隧道): 供域名统计的"解析真实 IP"用。
         *
         * **阻塞**调用, 必须在 IO 线程或挂起上下文中使用 (单查询 `timeoutMs` × 2 的最坏同步等待)。
         * 返回 A/AAAA 记录的字面量 (去重、保序); 失败 / 未连接返回空表。
         *
         * 纯旁路查询: 不写 [onDnsResponse]、不进 `dnsCache`、不动 `realIpToDomain`、不改 `transportMode`,
         * 因此对隧道数据面没有任何副作用。失败/不可用时返回空表, 并以 **INFO** 落一条应用内日志
         * (上游 + 失败原因) —— 无 adb 时这是唯一能看清"为什么解析不到"的通道; 用 INFO 而非 WARNING
         * 是因为"故障归因"只数 WARNING/ERROR, 用户在设置页点一次解析不该凭空多一类故障。
         */
        fun resolveLocally(
            host: String,
            timeoutMs: Int = LOCAL_RESOLVE_TIMEOUT_MS,
        ): List<String> {
            val name = host.trim().trimEnd('.')
            if (name.isEmpty()) return emptyList()
            // 未设置 = 未连接 (protectSocket 由 VpnService 连接时注入)
            if (protectSocket == null) {
                VpnController.appLog(
                    "本地解析不可用 · $name — 未连接 (protectSocket 未注入)",
                    level = LogLevel.INFO,
                )
                return emptyList()
            }
            // 上游必须**排除 VPN 自己的 DNS** (`VpnNetwork.TUN_IP`): 白名单模式下 App 自己也在隧道里,
            // `activeNetwork` 就是本 VPN, 它的 DNS 恒为 10.0.0.2 (`addDnsServer`); 受保护 socket 会把
            // 查询发到**物理链路**上的 10.0.0.2 —— 无人应答 → 静默超时 (2026-10-19 真机"解析不到 IP"
            // 的根因)。VpnController.getSystemDnsServers() 已按网络过滤过, 这里是第二道闸。
            val server = systemDnsServers.firstOrNull { it != VpnNetwork.TUN_IP }
            if (server == null) {
                VpnController.appLog(
                    "本地解析不可用 · $name — 无可用上游 DNS (当前 $systemDnsServers)",
                    level = LogLevel.INFO,
                )
                return emptyList()
            }

            // 每个类型一个独立 socket: 任一失败不影响另一个, 部分结果照常返回;
            // LinkedHashSet 去重保序 (A 在前)。姿势照抄 sendDnsOverProtectedSocket。
            val out = LinkedHashSet<String>()
            var protectFailed = false
            for (type in LOCAL_RESOLVE_TYPES) {
                val socket = DatagramSocket()
                try {
                    socket.soTimeout = timeoutMs
                    // protect=false 的 socket 仍走 VPN: 查询会送回本机 TUN 上游 (白名单模式下
                    // 就是自环), 一个报文都收不到。必须直接放弃 —— 旧实现忽略返回值, 用户看到
                    // 的是"解析不到 IP", 日志里却没有可归因的细节。
                    if (protectSocket?.invoke(socket) != true) {
                        protectFailed = true
                        VpnController.appLog(
                            "本地解析不可用 · $name — protect 失败 (查询未发出, 未保护的 socket 会绕回 VPN)" +
                                " · 上游 $server:$DNS_QUERY_PORT",
                            level = LogLevel.INFO,
                        )
                        break
                    }

                    // Message() + 随机 id + RD (递归请求) —— 与既有查询组包方式一致
                    val message = Message()
                    message.header.setID(ThreadLocalRandom.current().nextInt(1, DNS_QUERY_ID_EXCLUSIVE_BOUND))
                    message.header.setFlag(Flags.RD.toInt())
                    message.addRecord(Record.newRecord(absoluteName(name), type, DClass.IN), Section.QUESTION)

                    val query = message.toWire()
                    socket.send(DatagramPacket(query, query.size, InetAddress.getByName(server), DNS_QUERY_PORT))

                    val buffer = ByteArray(DNS_ANSWER_BUFFER_SIZE)
                    val responsePacket = DatagramPacket(buffer, buffer.size)
                    socket.receive(responsePacket)
                    val answers = Message(buffer.copyOfRange(0, responsePacket.length)).getSection(Section.ANSWER)
                    for (record in answers) {
                        when (record) {
                            is ARecord -> record.address.hostAddress?.let { out.add(it) }
                            is AAAARecord -> record.address.hostAddress?.let { out.add(it) }
                        }
                    }
                } catch (e: Exception) {
                    // INFO 级 (不是 WARNING/ERROR): 用户按需触发的一次失败, 必须能出现在默认导出的日志里
                    // (无 adb), 但绝不能进"故障归因" —— 那条口径只数 WARNING/ERROR。
                    VpnController.appLog(
                        "本地解析查询失败 · $name (type=$type) — " +
                            "${e.javaClass.simpleName}: ${e.message} · 上游 $server:$DNS_QUERY_PORT",
                        level = LogLevel.INFO,
                    )
                    Log.d(TAG, "本地解析失败 · $name (type=$type) — ${e.message}")
                } finally {
                    socket.close()
                }
            }
            if (out.isEmpty()) {
                // protect 失败时上面已给出成因 (INFO), 不能再补一条"无应答"误导成超时
                if (!protectFailed) {
                    VpnController.appLog(
                        "本地解析无结果 · $name — 上游 $server 无应答 (超时 ${timeoutMs}ms × ${LOCAL_RESOLVE_TYPES.size})",
                        level = LogLevel.INFO,
                    )
                }
            } else {
                VpnController.appLog("本地解析完成 · $name — ${out.joinToString()}", level = LogLevel.DEBUG)
            }
            return out.toList()
        }

        /**
         * 处理来自远程 DNS 的响应
         *
         * **必须先解析并校验报文头** (QR 已置位 + header.id == queryId) 再动任何状态:
         * 受保护 socket 上可能收到无关/伪造的应答, 只凭调用方传入的 queryId 就把它
         * 当成该 pending 查询的答案, 会污染 DNS 缓存与真实 IP 映射。校验失败直接丢弃,
         * 对应 pending 查询由 30s 超时清理兜底。
         */
        fun onDnsResponse(
            queryId: Int,
            responseData: ByteArray,
        ) {
            val response =
                try {
                    Message(responseData)
                } catch (e: Exception) {
                    // 空/损坏应答仍是本查询的终态, 回 SERVFAIL。注意: protect 失败/超时
                    // **不再**走这里 (见 abortPendingQuery) —— 给解析器喂空 ByteArray 会额外
                    // 产生 "DNS 响应解析失败"/"DNS 应答错误" 两条 WARNING, 污染故障归因。
                    takePendingQueryOrNull(queryId)?.let { pending ->
                        Log.e(TAG, ">>> [DnsInterceptor] [$queryId] onDnsResponse 解析失败: ${e.message}", e)
                        VpnController.appLogThrottled(
                            "DNS 响应解析失败 — ${e.message}",
                            level = LogLevel.WARNING,
                            throttleKey = "DNS 响应解析失败",
                        )
                        sendErrorResponse(pending, Rcode.SERVFAIL)
                    }
                    return
                }
            val isResponse = response.header.getFlag(Flags.QR.toInt())
            if (!isResponse || response.header.id != queryId) {
                Log.d(
                    TAG,
                    ">>> [DnsInterceptor] [$queryId] 应答头部与在途查询不匹配 " +
                        "(id=${response.header.id} qr=$isResponse), 已丢弃",
                )
                return
            }

            val pending = takePendingQueryOrNull(queryId) ?: return

            try {
                val records = response.getSection(Section.ANSWER)

                // 缓存结果 (真实 IP 应答固定直连标签)
                val cacheKey =
                    cacheEntryKey(
                        dnsCacheKey(pending.question.name, pending.question.type),
                        CACHE_TAG_DIRECT,
                    )
                // 只缓存成功且有答案的响应: NXDOMAIN/SERVFAIL/空 ANSWER 若按 300s 缓存,
                // 上游一次抖动会让域名在 5 分钟内一直"解析不到"。
                if (response.header.rcode == Rcode.NOERROR && records.isNotEmpty()) {
                    val minTtl = records.map { it.ttl }.minOrNull() ?: 300
                    cacheDns(
                        cacheKey,
                        CacheEntry(
                            records = records.toList(),
                            expireAt = System.currentTimeMillis() + minTtl.toLong() * 1000,
                        ),
                    )
                }

                // 建立 IP → 域名映射 (A/AAAA 记录)。
                // 本函数只由 sendDnsOverProtectedSocket 调用 (SYSTEM / DOMAIN_SPLIT 未命中),
                // 回包里的**都是真实 IP** —— 必须进 realIpToDomain 而不是假 IP 表,
                // 否则真实 IP 的巨大基数会把 16384 条假 IP 映射逐出 (策略同 rebuildFakeIpMappings)。
                val qname = pending.question.name.toString(true)
                for (record in records) {
                    val addr =
                        when (record) {
                            is org.xbill.DNS.ARecord -> record.address.hostAddress
                            is org.xbill.DNS.AAAARecord -> record.address.hostAddress
                            else -> null
                        }
                    if (addr != null) realIpToDomain.put(addr, qname)
                }

                // 恢复原始查询 ID
                response.header.setID(pending.originalQueryId)

                // 放入响应队列
                // pending.dstIp 是 DNS 服务器 IP (对于 SYSTEM 模式是物理网卡的 DNS，对于 REMOTE 是 8.8.8.8 等)
                offerDnsResponse(
                    DnsResponse(
                        srcIp = pending.dstIp ?: InetAddress.getByName("8.8.8.8"),
                        dstIp = pending.srcIp,
                        dstPort = pending.srcPort,
                        data = response.toWire(),
                    ),
                )

                queriesResolved.incrementAndGet()
            } catch (e: Exception) {
                Log.e(TAG, ">>> [DnsInterceptor] [$queryId] onDnsResponse 解析失败: ${e.message}", e)
                VpnController.appLogThrottled(
                    "DNS 响应解析失败 — ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "DNS 响应解析失败",
                )
                // 发送 SERVFAIL
                sendErrorResponse(pending, Rcode.SERVFAIL)
            }
        }

        /**
         * 显式中止一条在途查询 (protect 未注入 / protect 失败 / 受保护查询超时)。
         *
         * 不走 [onDnsResponse]: 该路径只接受**真实报文**, 空 ByteArray 会在解析器里抛异常,
         * 再叠一条 "DNS 响应解析失败" + "DNS 应答错误" —— protect 失败本身已有自己那条
         * WARNING, 重复两条只是把"故障归因"搅浑。这里直接摘除 pending 并回 SERVFAIL
         * (调用方已按真实成因记过日志, 所以不再重复记)。
         */
        private fun abortPendingQuery(
            queryId: Int,
            reason: String,
        ) {
            val pending = takePendingQueryOrNull(queryId) ?: return
            Log.w(TAG, ">>> [DnsInterceptor] [$queryId] 查询中止 ($reason), 回 SERVFAIL")
            sendErrorResponse(pending, Rcode.SERVFAIL, logAsFailure = false)
        }

        /**
         * 取出并校验在途查询 (remove 即消费); 会话已切换或已被清理时返回 null。
         *
         * 会话切换时 resetSessionState 会清空 pendingQueries, 在途应答在这里被丢弃是常态,
         * 不是故障 (WARN 会进"故障归因"并制造假噪声)。
         */
        private fun takePendingQueryOrNull(queryId: Int): DnsPendingQuery? {
            val pending = pendingQueries.remove(queryId)
            if (pending == null) {
                Log.d(TAG, ">>> [DnsInterceptor] [$queryId] onDnsResponse: pending already cleared")
                return null
            }
            if (pending.generation != sessionGeneration.get()) {
                // 跨会话应答: 旧 TUN 的 5-tuple, 投给新会话只会污染结果
                Log.d(TAG, ">>> [DnsInterceptor] [$queryId] stale response from previous session dropped")
                return null
            }
            return pending
        }

        /**
         * 解析或分配假 IP (A: 198.18.0.0/15, AAAA: fd00::N)。
         *
         * 快路径 (已有映射) 无锁; 未命中则持 [fakeIpAllocLock] 双检后分配 —— "取号 + 写两张映射表"
         * 必须原子, 否则并发查询同一域名会各分配一张假 IP (见 [fakeIpAllocLock])。
         *
         * 池耗尽 (IPv4 `rawIp > FAKE_IP_MAX` / IPv6 `> FAKE_IPV6_MAX`) 时在全量重建
         * (见 [resetAllFakeIpsLocked]) 后**重试一次**; 仍失败才返回 null。
         */
        private fun resolveOrAllocateFakeIp(
            dnsKey: String,
            qname: String,
            qtype: Int,
        ): FakeIpAllocation? {
            domainToIp.get(dnsKey)?.let { return reuseFakeIp(it, qname) }
            synchronized(fakeIpAllocLock) {
                // 双检: 并发同名查询时先持锁者已写入, 后来者必须复用, 不能各分配一张
                domainToIp.get(dnsKey)?.let { return reuseFakeIp(it, qname) }
                return allocateNewFakeIpLocked(dnsKey, qname, qtype)
            }
        }

        /** 复用已有假 IP 映射 (刷新两张表, 并撤销上一轮的待摘除登记)。 */
        private fun reuseFakeIp(
            ip: String,
            qname: String,
        ): FakeIpAllocation {
            val address = InetAddress.getByName(ip)
            val mappedIp = address.hostAddress ?: ip
            ipToDomain.put(mappedIp, qname)
            pendingFakeIpRelease.remove(mappedIp)
            return FakeIpAllocation(ip, address)
        }

        /** 持 [fakeIpAllocLock] 分配一张新假 IP; 池耗尽时全量重建后重试一次。 */
        private fun allocateNewFakeIpLocked(
            dnsKey: String,
            qname: String,
            qtype: Int,
        ): FakeIpAllocation? {
            val isV4 = qtype == org.xbill.DNS.Type.A
            val limit = if (isV4) FAKE_IP_MAX else FAKE_IPV6_MAX
            var raw = if (isV4) fakeIpCounter.incrementAndGet() else fakeIpv6Counter.incrementAndGet()
            if (raw > limit) {
                // 池耗尽: 全量重建映射 (清两表 + 计数复位) 后重试一次 —— 绝不按值回收旧号码
                resetAllFakeIpsLocked()
                raw = if (isV4) fakeIpCounter.incrementAndGet() else fakeIpv6Counter.incrementAndGet()
                if (raw > limit) {
                    Log.e(TAG, "REMOTE 假IP: ${if (isV4) "IPv4" else "IPv6"} 池已耗尽 (重建后重试仍失败)")
                    VpnController.appLogThrottled(
                        "假 IP 池耗尽 (${if (isV4) "IPv4 198.18.0.0/15" else "IPv6 fd00::/8"}) · 重建后仍无法分配",
                        level = LogLevel.ERROR,
                        throttleKey = "假 IP 池耗尽仍失败",
                    )
                    return null
                }
            }
            val display =
                if (isV4) {
                    "${(raw shr 24) and 0xFF}.${(raw shr 16) and 0xFF}." +
                        "${(raw shr 8) and 0xFF}.${raw and 0xFF}"
                } else {
                    String.format(Locale.ROOT, "fd00::%04x", raw)
                }
            val address = InetAddress.getByName(display)
            // 反向表存 InetAddress 的规范形 (IPv6 = fd00:0:0:0:0:0:0:42), 与 ipToDomain 的键
            // (hostAddress) 一致: releaseFakeIp 拿到的是 CONNECT 侧 hostAddress, 存 "fd00::0042"
            // 会让 removeByValue 永远 0 命中 → 反向表只进不出, 撑满 16384 后假 IP 池告急。
            val mappedIp = address.hostAddress ?: display
            domainToIp.put(dnsKey, mappedIp)
            ipToDomain.put(mappedIp, qname)
            pendingFakeIpRelease.remove(mappedIp)
            return FakeIpAllocation(display, address)
        }

        /** 假 IP 分配结果: [display] 为日志/应答用的原始写法, [address] 为解析后的地址。 */
        private class FakeIpAllocation(
            val display: String,
            val address: InetAddress,
        )

        /**
         * REMOTE 模式: 不做真实 DNS 解析, 分配假 IP
         * SOCKS5 CONNECT 时用域名, SSH 服务器自己解析
         *
         * A 查询:   返回 IPv4 假 IP (198.18.x.x)
         * AAAA 查询: 返回 IPv6 假 IP (fd00::N, 在 VPN fd00::1/64 范围内)
         */
        private fun handleRemoteDnsFakery(
            question: Record,
            originalQueryId: Int,
            srcIp: InetAddress,
            dstIp: InetAddress,
            srcPort: Int,
        ): Boolean {
            val qname = question.name.toString(true)
            val qtype = question.type

            // 非 A/AAAA 查询 (MX/TXT/PTR/ANY...): 走受保护 socket 直查系统 DNS 并回填,
            // 否则该查询会被吞掉导致解析必然失败
            if (qtype != org.xbill.DNS.Type.A && qtype != org.xbill.DNS.Type.AAAA) {
                if (protectSocket == null || systemDnsServers.isEmpty()) {
                    Log.w(TAG, "REMOTE 假IP: 不支持类型 $qtype 且无系统 DNS 可用, 跳过")
                    VpnController.appLogThrottled(
                        "DNS 查询类型不支持 · qtype=$qtype 无系统 DNS 可用, 已跳过 (应用解析将失败)",
                        level = LogLevel.WARNING,
                        throttleKey = "DNS 查询类型不支持",
                    )
                    return false
                }
                Log.d(TAG, "REMOTE 假IP: 非 A/AAAA 类型 $qtype, 改走系统 DNS 直查")
                val queryId = nextQueryId()
                pendingQueries[queryId] =
                    DnsPendingQuery(
                        queryId = queryId,
                        originalQueryId = originalQueryId,
                        srcIp = srcIp,
                        srcPort = srcPort,
                        dstIp = dstIp,
                        dstPort = 53,
                        question = question,
                        generation = sessionGeneration.get(),
                    )
                val msg = Message(originalQueryId)
                // 重建的查询**必须自己带上 RD** (递归期望): Message(id) 只建了空头部,
                // 旧实现漏了这一步 → 转发给系统 DNS 的查询 RD=0, 部分解析器对非递归查询
                // 直接回空答案 (REFUSED/SERVFAIL), 表现为 MX/TXT 一律解析失败。
                // 客户端原始查询里的 RD 不能直接照搬 (它可能带 AD/DO 等附加语义, 且本处
                // 只是原样转发问题段), 统一按递归查询处理。
                msg.header.setFlag(Flags.RD.toInt())
                msg.addRecord(question, Section.QUESTION)
                msg.header.setID(queryId)
                sendDnsOverProtectedSocket(msg.toWire(), queryId)
                return true
            }

            // 同一域名+类型返回相同假IP (key 包含类型, A 和 AAAA 独立分配)
            // 分配在 fakeIpAllocLock 内完成; 池耗尽时全量重建映射并重试一次 (见 resolveOrAllocateFakeIp)
            val dnsKey = dnsCacheKey(question.name, qtype)
            val allocation = resolveOrAllocateFakeIp(dnsKey, qname, qtype) ?: return false
            val fakeIp = allocation.display
            val fakeInetAddress = allocation.address

            Log.d(TAG, "REMOTE 假IP: $qname → $fakeIp (type=$qtype)")

            // 构建假 DNS 响应
            val response = Message(originalQueryId)
            response.header.setFlag(Flags.QR.toInt())
            response.header.setFlag(Flags.RD.toInt())
            response.header.setFlag(Flags.RA.toInt())
            response.header.setRcode(Rcode.NOERROR)
            response.addRecord(question, Section.QUESTION)

            val answer: Record =
                if (qtype == org.xbill.DNS.Type.A) {
                    org.xbill.DNS.ARecord(question.name, org.xbill.DNS.Type.A, FAKE_IP_TTL_SECONDS, fakeInetAddress)
                } else {
                    org.xbill.DNS.AAAARecord(
                        question.name,
                        org.xbill.DNS.Type.AAAA,
                        FAKE_IP_TTL_SECONDS,
                        fakeInetAddress,
                    )
                }
            response.addRecord(answer, Section.ANSWER)

            // 缓存 (TTL 与应答一致: 客户端过期重新查询时重新分配/复用假 IP 并重建映射)
            cacheDns(
                cacheEntryKey(dnsKey, CACHE_TAG_TUNNEL),
                CacheEntry(
                    records = listOf(answer),
                    expireAt = System.currentTimeMillis() + FAKE_IP_TTL_SECONDS * 1000L,
                ),
            )

            // F10: 源 IP = 查询的目标地址 (客户端实际查询的 VPN DNS), 非假 IP
            offerDnsResponse(
                DnsResponse(
                    srcIp = dstIp,
                    dstIp = srcIp,
                    dstPort = srcPort,
                    data = response.toWire(),
                ),
            )

            queriesResolved.incrementAndGet()
            return true
        }

        /**
         * dnsCache 与 ipToDomain/domainToIp 是独立 LRU (各自淘汰): 命中 DNS 缓存也必须
         * 重建假 IP ↔ 域名映射, 否则映射被逐出后, 客户端拿缓存里的假 IP CONNECT 会一直
         * 收到 SOCKS 0x03 (最长整个 cacheTtl 内反复失败)。只重建假 IP 条目 —
         * SYSTEM 模式缓存里的真实 IP 不进表, 避免污染有限的 LRU 容量。
         */
        private fun rebuildFakeIpMappings(
            question: Record,
            records: List<Record>,
            cacheKey: String,
        ) {
            if (question.type != org.xbill.DNS.Type.A && question.type != org.xbill.DNS.Type.AAAA) return
            val qname = question.name.toString(true)
            for (r in records) {
                val addr =
                    when (r) {
                        is org.xbill.DNS.ARecord -> r.address
                        is org.xbill.DNS.AAAARecord -> r.address
                        else -> null
                    }
                val ipStr = addr?.hostAddress
                if (addr == null || ipStr == null || !VpnController.isFakeIp(addr)) continue
                ipToDomain.put(ipStr, qname)
                domainToIp.put(cacheKey, ipStr)
                // 缓存命中重建 = 该假 IP 仍被使用, 撤销待摘除登记
                pendingFakeIpRelease.remove(ipStr)
            }
        }

        private fun sendCachedResponse(
            question: Record,
            records: List<Record>,
            originalId: Int,
        ): Message {
            val response = Message(originalId)
            response.header.setFlag(Flags.QR.toInt())
            response.header.setFlag(Flags.RD.toInt())
            response.header.setFlag(Flags.RA.toInt())
            response.header.setRcode(Rcode.NOERROR)
            response.addRecord(question, Section.QUESTION)
            records.forEach { r ->
                // 假 IP 记录回包时重写短 TTL: 缓存命中路径不能把原始 300s TTL 泄漏给客户端
                val answer =
                    when (r) {
                        is org.xbill.DNS.ARecord ->
                            if (VpnController.isFakeIp(r.address)) {
                                org.xbill.DNS.ARecord(r.name, r.type, FAKE_IP_TTL_SECONDS, r.address)
                            } else {
                                r
                            }
                        is org.xbill.DNS.AAAARecord ->
                            if (VpnController.isFakeIp(r.address)) {
                                org.xbill.DNS.AAAARecord(r.name, r.type, FAKE_IP_TTL_SECONDS, r.address)
                            } else {
                                r
                            }
                        else -> r
                    }
                response.addRecord(answer, Section.ANSWER)
            }
            return response
        }

        private fun sendErrorResponse(
            pending: DnsPendingQuery,
            rcode: Int,
            logAsFailure: Boolean = true,
        ) {
            // 分阶段健康: 错误应答 (超时/SERVFAIL) 计数, 供 StageHealthEvaluator 判 DNS 段
            StageCounters.onDnsError()
            if (logAsFailure) {
                VpnController.appLogThrottled(
                    "DNS 应答错误 · rcode=$rcode — 应用解析将失败 (超时/SERVFAIL)",
                    level = LogLevel.WARNING,
                    throttleKey = "DNS 应答错误",
                )
            }
            val response = Message(pending.originalQueryId)
            response.header.setFlag(Flags.QR.toInt())
            response.header.setFlag(Flags.RD.toInt())
            response.header.setFlag(Flags.RA.toInt())
            response.header.setRcode(rcode)
            response.addRecord(pending.question, Section.QUESTION)

            offerDnsResponse(
                DnsResponse(
                    srcIp = pending.dstIp ?: InetAddress.getByName("8.8.8.8"),
                    dstIp = pending.srcIp,
                    dstPort = pending.srcPort,
                    data = response.toWire(),
                ),
            )
        }

        /**
         * 把 DNS 应答放入待投递队列 (唯一入口, 见 [PENDING_RESPONSE_CAPACITY])。
         *
         * 队列满只**计数 + 节流 WARNING**, 不改变控制流: 调用点分布在上行解析/缓存/错误应答
         * 各路径, 抛异常或阻塞会污染 DNS 处理协程; 丢掉的应答由客户端重试自然补回。
         *
         * @return true = 已入队; false = 队列满, 已计入 [droppedDnsResponses]
         */
        private fun offerDnsResponse(resp: DnsResponse): Boolean {
            if (pendingResponses.trySend(resp).isSuccess) return true
            val dropped = droppedDnsResponses.incrementAndGet()
            VpnController.appLogThrottled(
                "DNS 应答丢弃 · 队列已满 (累计 $dropped)",
                level = LogLevel.WARNING,
                throttleKey = "DNS 应答丢弃",
            )
            return false
        }

        /** 仅供单测: 直接调用 [offerDnsResponse] (需要私有队列的满队列语义)。 */
        @VisibleForTesting
        internal fun offerDnsResponseForTest(resp: DnsResponse): Boolean = offerDnsResponse(resp)

        /** 仅供单测: 读应答队列溢出丢弃数 (断言"满队列必须计数")。 */
        @VisibleForTesting
        internal fun droppedDnsResponsesForTest(): Long = droppedDnsResponses.get()

        /** 仅供单测: 把内部查询 ID 计数器推到指定位 (断言 65535 → 1 回绕)。 */
        @VisibleForTesting
        internal fun setQueryIdCounterForTest(value: Int) {
            queryIdCounter.set(value)
        }

        /** 仅供单测: 取下一个内部查询 ID (生产路径在 [processDnsQuery]/假 IP 分支内调用)。 */
        @VisibleForTesting
        internal fun nextQueryIdForTest(): Int = nextQueryId()

        /**
         * 获取待发送的 DNS 响应
         * 由 VpnService 调用写回 TUN 接口
         */
        suspend fun pollResponse(): DnsResponse? = pendingResponses.receiveCatching().getOrNull()

        /**
         * 排空待发送 DNS 响应队列。
         * VPN 断开时调用: 避免旧会话残留响应在新会话的 dnsResponseDeliveryLoop 中被拾取,
         * 携带过期客户端地址写入新 TUN 接口。
         */
        fun clearPendingResponses() {
            while (pendingResponses.tryReceive().isSuccess) {
                // 丢弃残留响应
            }
        }

        /**
         * 内存压力下裁剪**可丢**的缓存 (P0 看门狗 / onTrimMemory 共用)。
         *
         * 只清 DNS 应答缓存 (未命中就重查, 语义安全), 映射表只做 LRU trim ——
         * 直接清映射会让活动连接的假 IP 反查失败 (SOCKS 0x03), 那是故障不是优化。
         */
        fun trimCachesForMemoryPressure() {
            dnsCache.entries.clear()
            ipToDomain.trim()
            realIpToDomain.trim()
            domainToIp.trim()
        }

        /**
         * 会话边界 (connect 与 disconnect 都调用): 在途查询、DNS 缓存、待投递应答全部作废。
         * 上次会话的应答留在缓存里会让网络切换后继续返回旧网络的真实 IP (最长 TTL)。
         */
        fun resetSessionState() {
            sessionGeneration.incrementAndGet()
            pendingQueries.clear()
            dnsCache.clear()
            clearPendingResponses()
        }

        /** 仅供单测: 种一条在途查询, 返回当前会话代际 (用于验证代际丢弃与成功缓存语义)。 */
        @VisibleForTesting
        internal fun seedPendingQueryForTest(
            queryId: Int,
            qname: String,
            qtype: Int = Type.A,
            generation: Long? = null,
        ): Long {
            pendingQueries[queryId] =
                DnsPendingQuery(
                    queryId = queryId,
                    originalQueryId = 0x1234,
                    srcIp = InetAddress.getByName("10.0.0.2"),
                    srcPort = 40000,
                    dstIp = InetAddress.getByName("8.8.8.8"),
                    dstPort = 53,
                    question = Record.newRecord(absoluteName(qname), qtype, DClass.IN, 0),
                    generation = generation ?: sessionGeneration.get(),
                )
            return sessionGeneration.get()
        }

        /** 仅供单测: 当前会话代际。 */
        @VisibleForTesting
        internal fun sessionGenerationForTest(): Long = sessionGeneration.get()

        fun getStats() =
            DnsStats(
                queriesIntercepted = queriesIntercepted.get(),
                queriesResolved = queriesResolved.get(),
                cacheHits = cacheHits.get(),
                cacheMisses = cacheMisses.get(),
                adBlockCount = adBlockCount.get(),
                pendingQueries = pendingQueries.size,
                cacheSize = dnsCache.size,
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
