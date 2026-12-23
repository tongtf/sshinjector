package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Type
import java.lang.ref.WeakReference
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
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

            /**
             * `dns-probe` 探测池的有界队列容量 (R2)。
             *
             * 2 条线程 × 单次查询最长 [CONNECT_TIMEOUT]=5s, 所以"排队"本身不构成保护: 64 条
             * 已是 ~160s 的最坏积压, 远超客户端等待时长, 满队列时由拒绝策略直接结算 (见
             * `executor` 的 KDoc)。容量只约束内存 (每条任务持有查询报文与客户端地址, 最坏
             * ~64KB), 量级与 SshIoDispatcher 溢出处 (2 线程 + 64 队列) 一致。
             */
            internal const val PROBE_QUEUE_CAPACITY = 64

            // IPv4 假 IP 池: 198.18.0.0/15 (RFC 2544 benchmarking range, 不会与真实 IP 冲突)
            internal const val FAKE_IP_BASE = (198 shl 24) or (18 shl 16) // 198.18.0.0
            internal const val FAKE_IP_MAX = (198 shl 24) or (19 shl 16) or 0xFFFF // 198.19.255.255
            internal const val UNSIGNED_INT_MASK = 0xFFFF_FFFFL

            // IPv6 假 IP 池: fd00::2 ~ fd00::ffff:ffff (VPN 网关 fd00::1/64 范围内)
            // 用递增计数器生成 fd00::N 形式的假 IPv6 地址
            internal const val FAKE_IPV6_BASE = 2 // fd00::2 开始 (fd00::1 是 VPN 网关)
            internal const val FAKE_IPV6_MAX = 0xFFFF

            /**
             * 假 IP 分配锁: "取号 → 写两张映射表" 必须原子, 否则并发查询同一域名会各分配一张
             * 假 IP (客户端拿一张, CONNECT 反查命中另一张 → 串号), 池耗尽重建时也会重复取号。
             * 计数器仍是 AtomicInteger, 复合操作靠本锁串行。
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

            /** 30s 维护任务的周期 (秒); 首轮同样等一个周期再跑。 */
            internal const val CLEANUP_INTERVAL_SECONDS = 30L

            /**
             * 进程级共享的 30s 维护调度器 (单 daemon 线程 `dns-cleanup`, 生命周期 = 进程,
             * **刻意永不 shutdown**): 维护只做内存操作, 进程存活期间随时可能再排; 每实例一个
             * 调度器会让线程数随实例数线性增长 (旧实现)。`removeOnCancelPolicy` 让
             * [DnsInterceptor.close] 的取消立即从队列摘除, 不等到下一个 30s 周期。
             */
            private val sharedCleanupScheduler: ScheduledExecutorService by lazy {
                ScheduledThreadPoolExecutor(1) { r ->
                    Thread(r, "dns-cleanup").apply { isDaemon = true }
                }.apply { removeOnCancelPolicy = true }
            }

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
             * 期满由 30s 维护任务摘除 (另有 16384 LRU 兜底, 池不会被撑满)。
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

        /**
         * `dns-probe` 探测池: 2 条 daemon 线程 + **有界**队列 (R2) + 拒绝即结算。
         *
         * 旧实现是无界 `LinkedBlockingQueue`: 单条受保护查询最长阻塞 [CONNECT_TIMEOUT], 持续负载下
         * 队列无界增长 (每条任务持有查询报文与客户端地址), 且排在后面的客户端只能干等到自己的解析
         * 超时。现在队列最多 [PROBE_QUEUE_CAPACITY] 条, 满时走 [onProbeTaskRejected]。
         * 未饱和时语义不变: 2 条线程, 核心线程 60s 空闲回收 (R5: daemon, 不挂进程退出)。
         */
        internal val executor =
            ThreadPoolExecutor(
                2,
                2,
                60L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(PROBE_QUEUE_CAPACITY),
                { r -> Thread(r, "dns-probe").apply { isDaemon = true } },
                { task, _ -> onProbeTaskRejected(task) },
            ).apply { allowCoreThreadTimeOut(true) }

        /** 探测池拒绝次数 (队列满); 诊断/测试经 [rejectedProbeTaskCount] 读取。 */
        private val rejectedProbeTasks = AtomicLong(0)

        internal fun rejectedProbeTaskCount(): Long = rejectedProbeTasks.get()

        /** 携带 queryId 的探测任务: 拒绝处理器只凭它精确中止被拒查询, 见 [onProbeTaskRejected]。 */
        internal class ProbeTask(
            val queryId: Int,
            private val body: () -> Unit,
        ) : Runnable {
            override fun run() = body()
        }

        /**
         * 探测池拒绝策略 (在**提交线程**上同步执行, 可能就是 packetLoop)。
         *
         * 只做内存操作, 不阻塞、不抛异常: 计数 ([rejectedProbeTasks]) → 一条节流 WARNING
         * (静态节流键) → 只中止**被拒的那条**查询 ([abortPendingQuery] = 摘除 pending + SERVFAIL)。
         * 队列满只说明这一条进不了池, 2 条运行中的任务和队首仍可能在 [CONNECT_TIMEOUT] 内成功,
         * 整体结算会把健康查询打成 SERVFAIL。queryId 随任务到达处理器 ([ProbeTask]);
         * 认不出的任务 (匿名 lambda / `submit` 包出的 FutureTask) 退回保守整体结算 (提交点用 `execute(ProbeTask(...))`)。
         *
         * 旧行为 (AbortPolicy): RejectedExecutionException 冒到 `processDnsQuery` 被记成
         * "DNS 查询处理失败" ERROR, 而 pending 仍留到 30s 超时。
         */
        private fun onProbeTaskRejected(task: Runnable) {
            val rejected = rejectedProbeTasks.incrementAndGet()
            VpnController.appLogThrottled(
                "DNS 探测任务被拒 · 队列已满 (累计 $rejected) — 被拒查询已回 SERVFAIL, 客户端可立即重试",
                level = LogLevel.WARNING,
                throttleKey = "DNS 探测任务被拒",
            )
            val queryId = (task as? ProbeTask)?.queryId
            if (queryId != null) {
                abortPendingQuery(queryId, "探测队列饱和")
            } else {
                for (id in pendingQueries.keys) abortPendingQuery(id, "探测队列饱和")
            }
        }

        internal val pendingQueries = ConcurrentHashMap<Int, DnsPendingQuery>()

        /**
         * 会话代际: disconnect/connect 都会自增。在途查询的应答返回时若代际已变, 直接丢弃 ——
         * 否则断连后 5s 内重连, 旧 DNS 应答会投给新 TUN (端口复用时甚至拿到错误 IP)。
         *
         * 存储是进程级的 [dnsSessionGeneration]: [DnsResponse] 是嵌套类 (拿不到外层实例),
         * 而代际由各扩展函数经本别名读写; 生产单例下与实例字段无异。
         */
        internal val sessionGeneration: AtomicLong = dnsSessionGeneration

        /**
         * 会话边界锁: 代际判定与它保护的状态迁移必须彼此原子 (短临界区, 内部只做内存操作
         * 与非阻塞日志, 绝不允许挂起或阻塞 IO)。
         *
         * 三处状态迁移共用它:
         * - [resetSessionState]: 推进代际 → 清在途查询/缓存 → 排空待投递队列;
         * - [offerDnsResponse]: 比对 [DnsResponse.generation] → trySend;
         * - [commitDnsResponse]: 复查 pending 代际 → 写 dnsCache/realIpToDomain → 入队。
         *
         * 没有它时的窗口: 代际比对通过、尚未入队, 此时 reset 推进代际并排空队列,
         * 旧会话的应答随后入队 → 新会话的投递循环把它写到新 TUN (旧客户端的 5-tuple,
         * 端口复用时甚至答错查询); onDnsResponse 的缓存/真实 IP 映射写入同理。
         */
        internal val sessionLock = Any()

        /** 有界 LRU 应答缓存 (线程安全, 见 [DnsResponseCache]); 容量由 [dnsCacheCapacity] 下发。 */
        internal val dnsCache = DnsResponseCache()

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

        // 30s 维护任务 (R5: daemon, 不挂进程退出)。调度器全进程共享, 每实例只有一个弱引用任务。
        private val cleanupTask = CleanupTask(WeakReference(this))

        /**
         * 维护任务在共享调度器上的句柄; [close] 取消它。
         *
         * 生产单例**刻意不取消** (见 [close]); 测试在 @After 调 [close]。
         */
        private val cleanupFuture: ScheduledFuture<*> =
            sharedCleanupScheduler
                .scheduleAtFixedRate(
                    cleanupTask,
                    CLEANUP_INTERVAL_SECONDS,
                    CLEANUP_INTERVAL_SECONDS,
                    TimeUnit.SECONDS,
                ).also { cleanupTask.bind(it) }

        /**
         * 一轮 30s 维护 (旧 init 内联任务逐条搬来, 语义不变): 清超时在途查询、过期缓存、
         * 宽限期满的假 IP 摘除、三张映射表 LRU 淘汰、假 IP 计数器对齐。
         *
         * 由 [CleanupTask] 在共享调度器线程上调用; 单测传确定的 [now] 直接调。
         * 只做内存操作, 不阻塞、不做 IO。
         */
        internal fun runHousekeeping(now: Long) {
            // 清理超时 pendingQueries
            pendingQueries.entries.removeIf { (_, query) ->
                now - query.timestamp > PENDING_QUERY_TIMEOUT_MS
            }
            // 清理过期缓存 (过期条目无需等容量压力, 每轮定时清理)
            dnsCache.removeExpired(now)
            // 宽限期满的假 IP 才真正摘除 (归零即删会让客户端的重试拿 0x03, 见 FAKE_IP_RELEASE_GRACE_MS)
            sweepPendingFakeIpRelease(now)
            // 映射表超限时按 LRU 淘汰最久未访问条目 (不随机清半, 防止客户端
            // 本地缓存的假 IP 失去映射 → 远端黑洞; 部分表失效互相独立, 下次查询即重建)
            ipToDomain.trim()
            realIpToDomain.trim()
            domainToIp.trim()
            // 驱逐后把假 IP 计数器对齐到剩余映射的最大值 (updateAndGet 只升不降, 防竞态回拨)
            resetFakeIpCounters()
        }

        /**
         * 取消本实例的周期维护任务 (幂等)。
         *
         * **生产单例刻意不调用**: 30s 维护 (过期缓存 / 超时在途查询 / 假 IP 宽限摘除 / LRU 淘汰)
         * 必须活到进程结束, 单例本身也活到进程结束, 没有可取消的时刻。
         * 测试必须在 @After 调用, 否则任务会跨用例继续跑并持有实例。
         */
        internal fun close() {
            cleanupFuture.cancel(false)
        }

        /** 测试钩子: 本实例已排上的周期任务句柄 (断言 [close] 的取消效果)。 */
        internal fun cleanupFutureForTest(): ScheduledFuture<*> = cleanupFuture

        /** 测试钩子: 真实的维护任务 (含弱引用闸门), 用于确定性地驱动一轮。 */
        internal fun cleanupTaskForTest(): Runnable = cleanupTask

        /**
         * 30s 维护任务: 只经弱引用触达 [DnsInterceptor]。
         *
         * 共享调度器永久持有本任务, 所以它**绝不能强引用实例** —— 否则每个未 close 的实例
         * (测试里成百上千) 连同映射表/缓存/线程池一起活到进程结束。
         *
         * 实例被回收后 (`owner.get() == null`) 下一次运行取消自己 (self-removal), 不再空转占队列。
         * [bind] 与 [run] 的竞态由"弱引用一旦清空永不复活"兜住: 要么 run 看到 future 并取消,
         * 要么 bind 之后看到 owner 已空并取消, 两种交错都不会留下永久任务。
         */
        internal class CleanupTask(
            private val owner: WeakReference<out DnsInterceptor?>,
        ) : Runnable {
            @Volatile
            private var future: ScheduledFuture<*>? = null

            fun bind(scheduled: ScheduledFuture<*>) {
                future = scheduled
                if (owner.get() == null) scheduled.cancel(false)
            }

            override fun run() {
                val self = owner.get()
                if (self == null) {
                    future?.cancel(false)
                    return
                }
                self.runHousekeeping(System.currentTimeMillis())
            }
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
            /**
             * 组包时的会话代际 (见 [sessionGeneration])。
             *
             * **没有默认值, 每个构造点必须显式传入** (默认 `dnsSessionGeneration.get()`
             * 已删除: 它让"reset 之后才构造的旧查询应答"自动带上新代际, 从而骗过
             * [offerDnsResponse]/[acceptForDelivery] 的代际比对)。代际的归属:
             * - 由在途查询派生的应答 (成功/错误/中止) → `pending.generation`
             *   ([DnsPendingQuery.generation], 查询发出时捕获);
             * - 非在途路径 (广告拦截 / AAAA 关闭 / 缓存命中 / 假 IP) → `processDnsQuery`
             *   入口处**一次**捕获的查询代际, 沿途原样传递, 绝不在此刻重读。
             *
             * [offerDnsResponse] 在 [sessionLock] 内与该值比对并入队 (与 resetSessionState
             * 互斥), 关掉 "takePendingQueryOrNull 已校验、resetSessionState 之后才入队"
             * 的跨会话窗口。
             */
            val generation: Long,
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
         * 归零但仍在摘除宽限期内的假 IP → 摘除截止时刻; 到期由 30s 维护任务真正删除。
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

/**
 * 会话代际的唯一存储 (进程级)。
 *
 * [DnsInterceptor.DnsResponse] 是嵌套 (非 inner) 类, 它的 `generation` 由每个构造点
 * **显式传入** (不再有"构造时读当前值"的默认参数); 代际本身仍集中在这里, 由
 * [DnsInterceptor.sessionGeneration] 别名读写。生产上 [DnsInterceptor] 是 @Singleton,
 * 进程内只有一个实例, 所以"进程级代际"与"实例级代际"完全等价; 既有调用点
 * (扩展函数里的 `sessionGeneration.get()`) 全部不变。
 */
internal val dnsSessionGeneration = AtomicLong(0)

data class DnsStats(
    val queriesIntercepted: Long,
    val queriesResolved: Long,
    val cacheHits: Long,
    val cacheMisses: Long,
    val adBlockCount: Long = 0L,
    val pendingQueries: Int,
    val cacheSize: Int,
)
