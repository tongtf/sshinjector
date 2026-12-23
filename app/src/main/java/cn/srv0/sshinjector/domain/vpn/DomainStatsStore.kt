package cn.srv0.sshinjector.domain.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.ArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** 连接关闭原因 (由 TcpStateMachine 的 `why` 映射; 只用于 failedConnCount 归类)。 */
enum class CloseKind {
    CLIENT_CLOSED,
    REMOTE_EOF,
    INTERNAL_FAILURE,
}

/** 不可变快照 (UI / 导出只读这个, 不读内部可变对象)。 */
data class DomainStatSnapshot(
    val domain: String,
    val isIpLiteral: Boolean,
    val connCount: Long,
    val failedConnCount: Long,
    val upBytes: Long,
    val downBytes: Long,
    val firstSeenAt: Long,
    val lastSeenAt: Long,
    val lastPort: Int,
    val realIp: String?,
    val realIp2: String?,
    /**
     * 最近一次解析拿到的**地址总数** (只留两槽, 这个数让"截断"在 UI 上可见 —— 设计 §7.3 的 `+N`)。
     * 0 = 从未解析过 / 解析无结果。
     */
    val realIpTotal: Int = 0,
    /**
     * 本域名已知的**发起方 uid** (最多 [DomainStatsStore.MAX_APP_UID_SLOTS] 槽, `-1` = 该槽空)。
     *
     * 与 [realIp] 同样的取舍: 只留固定几槽 (不引 `Set` —— 20000 条 × 空 `HashSet` 就是 1.4MB), 溢出
     * 由 [DomainStatsStore.appUidOverflow] 全局计数兜底; 每槽是**普通 Int**, 快照层零分配。
     */
    val appUid1: Int = -1,
    val appUid2: Int = -1,
    val appUid3: Int = -1,
)

/**
 * 域名访问统计的内存聚合器 (会话级; 纯 JVM 可测: 不碰 Android / 日志)。
 *
 * 采集点是 `TcpStateMachine.closeTcpConnection` (每连接一次, 非逐包), 热路径纪律:
 *  [recordClose] 命中已有条目时**零分配** (先查表, 未命中才建条目 + `putIfAbsent`; 不用
 *  `computeIfAbsent`, 那个 lambda 会捕获参数、每次调用都新建一个对象); 超限只置一次
 *  `@Volatile` 标志, 排序/淘汰**绝不**在调用线程上跑 (一次 20000 条排序 + 一个 20000 元素
 *  临时列表 = packetLoop 全连接停顿), 只由 [maybeTrim] 在低频巡检里**排到后台作用域**执行。
 *
 * 条目字段全是普通 `var`, 只在 `synchronized(entry)` 内读写 —— 产物含 32 位 ABI
 * (armeabi-v7a), 裸 `long` 读写在 32 位下非原子 (会撕出"下行 9.2EB"这类脏值), 多线程
 * `x += n` 还会丢更新。
 */
@Singleton
class DomainStatsStore
    @Inject
    constructor() {
        companion object {
            const val MAX_DOMAINS: Int = 20000
            const val TRIM_INTERVAL_MS: Long = 30_000
            const val WINDOW_MS: Long = 7L * 24 * 3600 * 1000

            /** 每域名最多保留几个 uid 槽 (溢出计入 [appUidOverflow], 只用于诊断)。 */
            const val MAX_APP_UID_SLOTS: Int = 3

            /** 空 uid 槽的哨兵 (`-1` = `Process.INVALID_UID`, 也是平台"无归属"的返回值)。 */
            const val NO_UID: Int = -1

            /**
             * 进程级共享的淘汰作用域 (所有未注入作用域的实例共用这一个)。
             *
             * **生命周期 = 进程**: 它刻意**永不取消**。淘汰任务只是一次 O(n log n) 的短扫描
             * (见 [maybeTrim]), 进程存活期间随时可能再排; 取消它等于让淘汰永久停摆、表无界增长。
             * 每个实例各建一个 `SupervisorJob()` 则会让 scope (及其 Job 树) 随实例数累积
             * (单例生产只有一份, 但测试与将来多实例场景会线性增长), 所以统一收敛到这里。
             * `Dispatchers.Default` 本身是进程级单例, 共享 scope 不额外持有线程。
             */
            private val sharedTrimScope: CoroutineScope by lazy {
                CoroutineScope(SupervisorJob() + Dispatchers.Default)
            }
        }

        /** 运行时上限 (P0 档位): 默认等于 [MAX_DOMAINS], 连接时由 VpnController 下发。 */
        @Volatile
        var maxDomains: Int = MAX_DOMAINS

        /** 单个域名的可变聚合条目。普通 class (非 data class): 覆盖 11 个字段的 equals/toString 没有意义。 */
        private class Entry(
            val domain: String,
            val isIpLiteral: Boolean,
        ) {
            var connCount: Long = 0L
            var failedConnCount: Long = 0L
            var upBytes: Long = 0L
            var downBytes: Long = 0L
            var firstSeenAt: Long = 0L
            var lastSeenAt: Long = 0L
            var lastPort: Int = 0
            var realIp: String? = null
            var realIp2: String? = null
            var realIpTotal: Int = 0

            /**
             * 已知归属 uid 槽 (`null` = 尚未拿到任何一个)。**惰性分配**: 没有归属的条目 (多数)
             * 一个字节都不多花 —— 3 槽 × 4B + 头 ≈ 32B, 20000 条最坏 0.6MB。
             */
            var appUids: IntArray? = null

            /** 只在持有本对象监视器 (`synchronized(this)`) 时调用。 */
            @Suppress("LongParameterList") // 热路径累加器: 包成 config 对象会在每次连接关闭时多一次分配
            fun accumulate(
                dstPort: Int,
                addUpBytes: Long,
                addDownBytes: Long,
                startedAtMs: Long,
                kind: CloseKind,
                nowMs: Long,
            ) {
                if (connCount == 0L) firstSeenAt = startedAtMs
                connCount++
                if (kind == CloseKind.INTERNAL_FAILURE) failedConnCount++
                upBytes += addUpBytes
                downBytes += addDownBytes
                lastSeenAt = nowMs
                lastPort = dstPort
            }
        }

        private val map = ConcurrentHashMap<String, Entry>()

        /** 超限时只置这个标志 (一次 volatile 写), 排序/淘汰留给 [maybeTrim]。 */
        @Volatile
        private var trimPending: Boolean = false

        /** 淘汰累计 (含超窗清理), 供快照资源节读; [clear] 归零。 */
        private val trimmedTotalCount = AtomicLong(0L)

        /** 归属 uid 槽满被忽略的次数 (诊断: 出现非 0 说明 3 槽不够, 但绝不因此扩容)。 */
        private val appUidOverflowCount = AtomicLong(0L)

        /**
         * 淘汰任务的作用域 (默认 = 进程级共享的 [sharedTrimScope], 跑在 [Dispatchers.Default])。
         *
         * 淘汰含 O(n log n) 排序 + 临时列表, 绝不能同步跑在 packetLoop 上; 但也不能每个请求排一个,
         * 否则慢淘汰时任务会无界堆积 —— [maybeTrim] 在门控里合并并发请求, 同一时刻最多一个任务。
         *
         * **所有权**: 默认实例只是借用 [sharedTrimScope], 不拥有它、永不对它 cancel
         * (进程级, 活到进程结束); 内部次构造器注入的 scope 归**调用方**所有, 本类同样从不取消它
         * (测试用例自己 cancel, 见 `cancelling a queued trim ...`)。
         */
        private var trimScope: CoroutineScope = sharedTrimScope

        /** 测试注入点: 换掉淘汰作用域, 不改任何淘汰语义。 */
        internal constructor(trimScope: CoroutineScope) : this() {
            this.trimScope = trimScope
        }

        /** 测试钩子: 淘汰作用域的身份 (断言默认实例共享同一个、注入的 scope 不被替换)。 */
        internal fun trimScopeForTest(): CoroutineScope = trimScope

        /** [maybeTrim] 的间隔门控状态, 只在 [gate] 内访问。 */
        private val gate = Any()
        private var nextTrimAllowedAtMs: Long = 0L

        /** 是否有一次淘汰已排队/正在跑 (合并并发请求); 只在 [gate] 内访问。 */
        private var trimInFlight: Boolean = false

        /** 排队时被消费的门控值; 任务没跑就被取消时原样还回去。只在 [gate] 内访问。 */
        private var gateBeforeTrim: Long = 0L

        /** 在途扫描期间又被请求 (被合并) 的标志; 完成时据此补排一轮。只在 [gate] 内访问。 */
        private var trimRequested: Boolean = false

        /** 最近一次 [maybeTrim] 的 nowMs; 补排沿用同一个时钟, 不在后台线程读系统时间。只在 [gate] 内访问。 */
        private var lastTrimRequestMs: Long = 0L

        /**
         * 会话代际: [clear] 每次自增。淘汰任务在**排队时**捕获它, 落地前在 [gate] 内
         * 复核 —— 代际不符说明表已被清空重建, 这一轮既不能淘汰新条目, 也不能把淘汰数 /
         * 待淘汰标志写进新会话。只在 [gate] 内读写。
         */
        private var sessionEpoch: Long = 0L

        /** 热路径: 每次 TCP 连接结束调一次。禁止分配 / 禁止 IO / 禁止日志。 */
        @Suppress("LongParameterList") // §1.1 冻结的 8 参采集接口; 拆成 config 对象会在热路径多一次分配
        fun recordClose(
            domain: String,
            isIpLiteral: Boolean,
            dstPort: Int,
            upBytes: Long,
            downBytes: Long,
            startedAtMs: Long,
            kind: CloseKind,
            nowMs: Long,
        ) {
            // 命中是常态: 先查, 命中即就地累加并 return (零分配)。
            val existing = map[domain]
            if (existing != null) {
                synchronized(existing) { existing.accumulate(dstPort, upBytes, downBytes, startedAtMs, kind, nowMs) }
                return
            }
            val fresh = Entry(domain, isIpLiteral)
            synchronized(fresh) { fresh.accumulate(dstPort, upBytes, downBytes, startedAtMs, kind, nowMs) }
            val winner = map.putIfAbsent(domain, fresh)
            if (winner != null) {
                // 并发下别的线程先插入了: 累加到它身上, fresh 丢弃。
                synchronized(winner) { winner.accumulate(dstPort, upBytes, downBytes, startedAtMs, kind, nowMs) }
            } else if (map.size > maxDomains) {
                trimPending = true
            }
        }

        /**
         * 真实 IP 标注: 只更新**已存在**的条目 (不存在时什么都不做, 不新建 —— 保持
         * `connCount ≥ 1` = 真访问过的语义, 也避免把"解析了但没连"的域名灌进表)。
         *
         * **整对覆盖** (而不是往空槽里追加): 一次解析就是一次刷新, 结果要么全换要么不动 ——
         * 追加语义会让第二次解析的第二个地址永远进不来 (两槽早被上一次填满)。
         * 只留前两槽 (不引 `Set`), 但**无论落几槽都记 [DomainStatSnapshot.realIpTotal] = 总数**,
         * 让截断在 UI 上看得见 (设计 §7.3 `+N`)。只锁内读写 (32 位 ABI 防撕裂)。
         */
        fun attachRealIp(
            domain: String,
            ips: List<String>,
        ) {
            if (ips.isEmpty()) return
            val entry = map[domain] ?: return
            synchronized(entry) {
                entry.realIp = ips.getOrNull(0)
                entry.realIp2 = ips.getOrNull(1)
                entry.realIpTotal = ips.size
            }
        }

        /**
         * 归属 uid 标注 (④ 按应用归属): 与 [attachRealIp] 同纪律 —— 只更新**已存在**的条目
         * (不新建, 保持 `connCount ≥ 1` = 真访问过的语义), 去重后写入空槽, 槽满只计数。
         *
         * **不在数据面线程上调用**: 这是反查线程的回调 (`DomainStatsStore` 只保证线程安全与零分配,
         * 不保证快)。锁纪律同 [recordClose] (32 位 ABI 防撕裂)。
         */
        fun attachAppUid(
            domain: String,
            uid: Int,
        ) {
            if (uid < 0) return
            val entry = map[domain] ?: return
            var overflowed = false
            synchronized(entry) {
                val slots =
                    entry.appUids
                        ?: IntArray(MAX_APP_UID_SLOTS) { NO_UID }.also { entry.appUids = it }
                if (!slots.contains(uid)) {
                    val free = slots.indexOfFirst { it == NO_UID }
                    if (free < 0) {
                        overflowed = true
                    } else {
                        slots[free] = uid
                    }
                }
            }
            // 溢出计数在**条目锁外、gate 内**累加: 与 clear() 的复位同一临界区, 复位之后
            // 才落地的溢出绝不会被清零。两把锁不嵌套 (先放条目锁再取 gate), 而全仓也没有
            // 任何"持 gate 再取条目锁"的路径 (sweep 收集段在 gate 外, 提交段只碰 map)。
            if (overflowed) {
                synchronized(gate) { appUidOverflowCount.incrementAndGet() }
            }
        }

        /** 全量快照 (未排序); 每条在条目锁内读取 (32 位防撕裂读)。调用方在 Default 线程排序。 */
        fun snapshot(): List<DomainStatSnapshot> {
            val out = ArrayList<DomainStatSnapshot>(map.size)
            for (entry in map.values) {
                out.add(
                    synchronized(entry) {
                        val uids = entry.appUids
                        DomainStatSnapshot(
                            domain = entry.domain,
                            isIpLiteral = entry.isIpLiteral,
                            connCount = entry.connCount,
                            failedConnCount = entry.failedConnCount,
                            upBytes = entry.upBytes,
                            downBytes = entry.downBytes,
                            firstSeenAt = entry.firstSeenAt,
                            lastSeenAt = entry.lastSeenAt,
                            lastPort = entry.lastPort,
                            realIp = entry.realIp,
                            realIp2 = entry.realIp2,
                            realIpTotal = entry.realIpTotal,
                            appUid1 = uids?.get(0) ?: NO_UID,
                            appUid2 = uids?.get(1) ?: NO_UID,
                            appUid3 = uids?.get(2) ?: NO_UID,
                        )
                    },
                )
            }
            return out
        }

        fun size(): Int = map.size

        fun trimmedTotal(): Long = trimmedTotalCount.get()

        /** 归属 uid 槽满被忽略的累计次数 (诊断 / 单测)。 */
        fun appUidOverflow(): Long = appUidOverflowCount.get()

        fun clear() {
            // 先推进代际: 排队中的旧 sweep 一旦落地就会因代际不符整轮放弃, 它的完成回调
            // 也不会再碰新会话的门控 / 在途标记。
            synchronized(gate) {
                sessionEpoch++
                // 归零门控: 新会话的第一批域名必须能立刻触发清理 (否则上一会话的窗口会
                // 压住 post-clear 的突发流量, 表现与"trim 被跳过"相同)。
                // 旧会话遗留的补排请求一并丢弃, 免得在途任务的完成回调把它带回新会话。
                nextTrimAllowedAtMs = 0L
                trimRequested = false
                // 旧 sweep 的完成回调按代际跳过, 所以这里必须自己复位在途标记: 否则新会话
                // 的 maybeTrim 会一直被当成"合并", 再也排不出淘汰任务。
                trimInFlight = false
                // 诊断计数必须与代际在同一临界区复位: 新一代的 sweep 提交 (sweepAndTrim)
                // 与 uid 溢出累加 (attachAppUid) 都持 gate, 落在本块之后的累加绝不可能被
                // 清零。放在块外时, 新 sweep 的提交可以插在代际推进与 set(0) 之间被抹掉,
                // 快照的「淘汰 K」/「归属溢出」就少报 (并发复核 4.3)。
                trimmedTotalCount.set(0L)
                appUidOverflowCount.set(0L)
                // 表清空与待淘汰标志必须在同一临界区 (OCR 26): 放在块外时存在这个交错 ——
                // 代际已推进、gate 已释放、表还没清, 此刻被接受的 maybeTrim 捕获的是**新**
                // 代际, sweep 却收集到**旧**条目; 它的提交能通过代际复核, 把旧会话的淘汰数
                // 加进新会话的 trimmedTotalCount (旧条目也被它删掉, 表清空只是空操作)。
                // 锁序: gate 是外层锁, 块内只碰 CHM (clear/remove 取桶锁); 条目监视器是
                // 叶子锁, 从不与 gate 嵌套 (attachAppUid 先放条目锁再取 gate, sweep 收集段
                // 在 gate 外), 没有"持条目锁/桶锁再等 gate"的路径, 不会成环。
                map.clear()
                // 只是"提示"标志, 不是计数: 与 recordClose 的置位竞争 (它不持 gate) 最多
                // 丢一次提醒, 门控已归零、sweep 也会按 map.size 自查, 不会漏掉这一轮淘汰
                // (复核 4.2)。放进块内是为了不与"捕获新代际的 sweep"交错。
                trimPending = false
            }
        }

        /**
         * 低频: 只在 PacketProcessor 的 100ms 巡检里调。**只做门控 + 排一次短任务**, 真正的
         * O(n log n) 淘汰在 [trimScope] 上跑 (默认 [Dispatchers.Default]), 调用线程立即返回。
         *
         * 门控只用来压住**常规**超限的排序, 按 [TRIM_INTERVAL_MS] 开窗; 一旦明显超过容量
         * (`size > maxDomains * 1.25`) 或 [force] 就**绕过门控**立刻排队 —— 否则持续涌入的
         * 唯一域名会在 30s 窗口内无界增长 (每个新域名一次 `putIfAbsent`, 而淘汰被门控压住)。
         *
         * 并发请求被**合并**: 已有任务排队/在跑时直接返回, 不叠加任务; 被合并/被门控的请求
         * **不消费门控**。任务若在排队时被取消, 门控原样还回, 下一次巡检立刻可以再排。
         *
         * 被合并的请求若指向仍在超限的表, 会在任务完成时**重新开窗并补排恰好一轮** (不再等满
         * 下一个 30s 窗口); 补排同样受门控与合并约束, 表回到容量以内即停止, 不会自旋。
         *
         * @return true = 本次排了新任务; false = 被门控压住或被合并。
         */
        fun maybeTrim(
            nowMs: Long,
            force: Boolean = false,
        ): Boolean {
            val sweepEpoch: Long
            synchronized(gate) {
                lastTrimRequestMs = nowMs
                // 上限的 125%: 给"刚好超一点"的正常流量留余量, 避免每秒多次排序。
                val hardOverflow = map.size > maxDomains + maxDomains / 4
                if (!force && !hardOverflow && nowMs < nextTrimAllowedAtMs) return false
                if (trimInFlight) {
                    // 合并请求, 但不能丢: 本轮扫描可能来不及覆盖它要淘汰的条目, 完成时据此补排一轮。
                    if (trimPending || map.size > maxDomains) trimRequested = true
                    return false
                }
                trimInFlight = true
                gateBeforeTrim = nextTrimAllowedAtMs
                // 无论常规/紧急/强制, 本次真的排上之后就重新开一个窗口。
                nextTrimAllowedAtMs = nowMs + TRIM_INTERVAL_MS
                // 代际在排队时捕获 (不是任务开始跑时): 排队期间发生 clear 时, 本任务
                // 一定属于旧会话, 绝不能拿新表的 nowMs 去淘汰新条目。
                sweepEpoch = sessionEpoch
            }
            // 只有"根本没开始跑"的取消才退还门控; 已经开始扫的即使随后被取消, 淘汰也已发生。
            val started = AtomicBoolean(false)
            // 正常跑完才允许补排: 取消 / 抛出时补排会对着同一个坏状态自旋。
            val swept = AtomicBoolean(false)
            val job =
                try {
                    trimScope.launch {
                        started.set(true)
                        try {
                            sweepAndTrim(nowMs, sweepEpoch)
                            swept.set(true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 淘汰失败只丢这一轮 (trimPending 没被清掉时下一窗口重试), 绝不能打死会话。
                        }
                    }
                } catch (e: Exception) {
                    // 调度器拒绝 (已关停等): 门控不算消费, 下一次巡检重试。
                    // 同样按代际复查: 期间若发生 clear, 新会话的状态不归本任务复位。
                    synchronized(gate) {
                        if (sweepEpoch == sessionEpoch) {
                            trimInFlight = false
                            nextTrimAllowedAtMs = minOf(nextTrimAllowedAtMs, gateBeforeTrim)
                        }
                    }
                    return false
                }
            job.invokeOnCompletion { cause ->
                var followUp = false
                var followUpAtMs = 0L
                synchronized(gate) {
                    // clear() 之后本任务属于上一代: 不得复位新会话的在途标记 / 门控, 也不得
                    // 用旧会话的合并请求补排 (那会把上一代的待办带回新会话)。新会话的状态
                    // 由 clear() 与它自己的 sweep 负责。
                    if (sweepEpoch == sessionEpoch) {
                        trimInFlight = false
                        // 没真正跑 (排队时被取消): 门控不算消费。
                        if (cause != null && !started.get()) {
                            nextTrimAllowedAtMs = minOf(nextTrimAllowedAtMs, gateBeforeTrim)
                        }
                        // 完成时复核: 扫描期间到达的请求 (在途时被合并) / 仍超限的表 / 没被清掉的
                        // 待淘汰标志, 任何一条成立都重新开窗并补排恰好一轮; 否则保持正常窗口。
                        // 只在正常跑完时补排 —— 取消 / 抛出后 scope 可能已关, 重排只会自旋。
                        val needsFollowUp = trimRequested || trimPending || map.size > maxDomains
                        if (cause == null && swept.get() && needsFollowUp) {
                            trimRequested = false
                            nextTrimAllowedAtMs = 0L
                            followUp = true
                            followUpAtMs = lastTrimRequestMs
                        }
                    }
                }
                // 补排本身仍走 [maybeTrim] 的门控与合并, 不绕过任何一条纪律。
                if (followUp) maybeTrim(followUpAtMs)
            }
            return true
        }

        /**
         * 快照资源节用: "域名统计 123/20000(淘汰 0)"。
         *
         * **无归属溢出时字符串与 P0/P1 逐字一致** (真机验收清单 S12 拿它和页面数字对账); 有溢出的
         * 时候才追加一节 —— 那是"3 槽不够"的唯一可见信号。O(1)。
         */
        fun diagnostics(): String {
            val base = "域名统计 ${map.size}/$maxDomains(淘汰 ${trimmedTotalCount.get()})"
            val overflow = appUidOverflowCount.get()
            return if (overflow > 0L) "$base · 归属溢出 $overflow" else base
        }

        /** 测试钩子: 绕过 [TRIM_INTERVAL_MS] 门控立刻淘汰一次 (生产代码不要调)。 */
        internal fun trimNowForTest(nowMs: Long = System.currentTimeMillis()): Int =
            sweepAndTrim(nowMs, synchronized(gate) { sessionEpoch })

        /**
         * 真正的淘汰: 先清超窗条目 (`lastSeenAt < nowMs - WINDOW_MS`), 再在超限时按 `lastSeenAt`
         * 升序淘汰到容量的 90% (淘汰 5% 会被立刻填满, 形成周期性尖峰)。只在低频巡检 / 测试钩子里执行
         * —— 这里有一次 O(n log n) 排序 + 临时列表, 绝不能落到热路径。
         *
         * [epoch] 是排队时捕获的会话代际: 收集阶段只读表, 真正落地前在 [gate] 内复核。代际已变
         * (期间发生过 [clear]) 就整轮放弃 —— 一个新条目 / 一次 [trimmedTotalCount] 累加 /
         * 一次 `trimPending` 复位都不做。落地本身持 [gate], 与 [clear] 的「代际推进 + 表清空」
         * 同一临界区线性化: 要么本 sweep 先完成 (随后 clear 归零), 要么本 sweep 整轮作废
         * (clear 之后才捕获代际的 sweep 看到的已经是空表, 不可能把旧条目算进新会话)。
         */
        private fun sweepAndTrim(
            nowMs: Long,
            epoch: Long,
        ): Int {
            // 已换代: 连只读收集都不必做。
            if (!isCurrentEpoch(epoch)) return 0
            val expiredBefore = nowMs - WINDOW_MS
            val expired = ArrayList<Entry>()
            for (entry in map.values) {
                val lastSeen = synchronized(entry) { entry.lastSeenAt }
                if (lastSeen < expiredBefore) expired.add(entry)
            }
            val victims = ArrayList<Entry>()
            if (trimPending || map.size > maxDomains) {
                val target = maxDomains * 9 / 10
                val overflow = map.size - target
                if (overflow > 0) {
                    victims.addAll(map.values.sortedBy { synchronized(it) { it.lastSeenAt } }.take(overflow))
                }
            }
            synchronized(gate) {
                // 收集可能跑过了 clear(): 只有代际未变才允许把结果落到表上。
                if (sessionEpoch != epoch) return 0
                var removed = 0
                for (entry in expired) if (map.remove(entry.domain, entry)) removed++
                for (entry in victims) if (map.remove(entry.domain, entry)) removed++
                trimPending = false
                if (removed > 0) trimmedTotalCount.addAndGet(removed.toLong())
                return removed
            }
        }

        /** [epoch] 是否仍是当前会话; 代际只在 [gate] 内读写, 所以这里也必须持锁。 */
        private fun isCurrentEpoch(epoch: Long): Boolean = synchronized(gate) { sessionEpoch == epoch }
    }
