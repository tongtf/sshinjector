package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** 一个应用在窗口内的聚合用量 (P2/P3 共用)。 */
data class AppUsageSummary(
    val uid: Int,
    val pkg: String?,
    val days: Int,
    val upBytes: Long,
    val downBytes: Long,
    val conns: Int,
    val peakConns: Int,
    val activeMs: Long,
    val lastSeen: Long,
) {
    val totalBytes: Long get() = upBytes + downBytes
}

/**
 * 应用用量采集与落盘 (P2)。
 *
 * 热路径 (`closeTcpConnection` / 连接建立) 只做**内存原子累加**, 由 [flush] 在 60s 巡检里
 * 批量写库 —— 与数据面"热路径只碰 AtomicLong"的纪律一致, 不给每个连接加一次 Room 写。
 *
 * [flush] 用单条 `INSERT ... ON CONFLICT DO UPDATE` 累加, 不做读改写 (会丢更新)。
 */
@Singleton
class AppUsageStore
    @Inject
    constructor(
        private val persistence: AppUsagePersistence,
        private val limits: ResourceLimits,
    ) {
        private data class Acc(
            var up: Long = 0,
            var down: Long = 0,
            var conns: Int = 0,
            var activeMs: Long = 0,
            var pkg: String? = null,
        )

        /** 所有 limits 写/flush 串行化: setAppLimit 是"读旧行 → 合并 → upsert", 并发会互相覆盖。 */
        private val writeLock = Mutex()

        private val pending = ConcurrentHashMap<Int, Acc>()
        private val peakByUid = ConcurrentHashMap<Int, Int>()

        /** 90 天删除的日门 (上一次成功执行的自然日); 只在 [writeLock] 内读写。 */
        @Volatile
        private var lastRetentionDay: Int = 0

        /**
         * [MAX_ROWS] 淘汰的欠账标志: 上一轮因单轮上限用尽或 [AppUsagePersistence.trimToMaxRows]
         * 的剩余行数仍超限而停下时为 true, 下一次 flush 继续淘汰。
         *
         * 与 [lastRetentionDay] 分开的理由: 重试淘汰**不能**让 90 天删除重跑 (那条仍是一日一次),
         * 而只用一个日门时"没清完"与"今天已清过"无法区分 → 表会一直超限到下一个自然日。
         * 只在 [writeLock] 内读写 (与 [lastRetentionDay] 同)。
         */
        @Volatile
        private var trimBacklog: Boolean = false

        /**
         * 连接关闭时调用 (uid 未知 -> -1 直接跳过, 不建条目)。
         *
         * [pkg] 由调用方 (`TcpStateMachine.closeTcpConnection`) 传 `AppIdentity.packageOf(uid)`,
         * 拿不到就是 null。null **不覆盖**已记录的名字 (同一 uid 的多条连接里只要有一条解析成功,
         * 本窗口就带着它落库; 跨窗口由 DAO 的 `COALESCE(excluded.pkg, pkg)` 兜住)。
         */
        fun recordClose(
            uid: Int,
            pkg: String? = null,
            upBytes: Long,
            downBytes: Long,
            lifetimeMs: Long,
        ) {
            if (uid < 0) return
            // 用 compute（按 key 原子）而不是 computeIfAbsent + 外部锁:
            // 否则 drain 可能在"取快照"与"从 map 摘除"之间让本次写入落进已摘除的对象 → 丢更新。
            pending.compute(uid) { _, cur ->
                val acc = cur ?: Acc()
                synchronized(acc) {
                    acc.up += upBytes.coerceAtLeast(0)
                    acc.down += downBytes.coerceAtLeast(0)
                    acc.conns += 1
                    acc.activeMs += lifetimeMs.coerceAtLeast(0)
                    if (pkg != null) acc.pkg = pkg
                }
                acc
            }
        }

        /** 连接建立时调用: 记录该 uid 的**并发峰值** (只需当日最大值)。 */
        fun recordActive(
            uid: Int,
            current: Int,
        ) {
            if (uid < 0) return
            peakByUid.merge(uid, current) { a, b -> if (a >= b) a else b }
        }

        /** 取走并清空当前累计 (供 60s 巡检刷盘; 也供断开时最后刷一次)。 */
        private fun drain(): Triple<Map<Int, Acc>, Map<Int, Int>, Long> {
            val now = System.currentTimeMillis()
            val rows = HashMap<Int, Acc>(pending.size)
            pending.keys.toList().forEach { uid ->
                // compute 返回 null = 原子摘除; 快照与摘除在同一 key 的临界区内完成,
                // 并发 recordClose 要么被计入快照, 要么在摘除后新建条目 (不会写进"已摘走"的对象)
                var snapshot: Acc? = null
                pending.compute(uid) { _, cur ->
                    if (cur != null) {
                        snapshot = synchronized(cur) { Acc(cur.up, cur.down, cur.conns, cur.activeMs, cur.pkg) }
                    }
                    null
                }
                snapshot?.let { rows[uid] = it }
            }
            val peaks = HashMap<Int, Int>(peakByUid.size)
            peakByUid.keys.toList().forEach { uid ->
                peakByUid.remove(uid)?.let { peaks[uid] = it }
            }
            return Triple(rows, peaks, now)
        }

        /**
         * 把内存累计刷进 Room。失败只记日志 (统计不是功能可用性的一部分, 不能影响隧道)。
         * 90 天保留策略每天执行一次; [MAX_ROWS] 淘汰若一轮没清完, 后续 flush 继续 (见 [trimBacklog])。
         */
        suspend fun flush() =
            writeLock.withLock {
                flushLocked()
            }

        private suspend fun flushLocked() {
            // 门控日与保留截止日必须来自**同一次**时钟读数: 跨午夜时两次 now() 会差一天,
            // 表现为同一天重复清理 (或该清的那天被门挡住)。
            val today = LocalDate.now()
            val day = dayKey(today)
            // 保留/有界清理**不能**被"本窗口没有新用量"跳过: 否则连续几天没连接时表会长期超限。
            // 90 天删除每个自然日至多一次; MAX_ROWS 淘汰有欠账时每轮都继续 (writeLock 内串行)。
            if (day != lastRetentionDay || trimBacklog) {
                pruneRetentionLocked(today)
            }
            val (rows, peaks, now) = drain()
            if (rows.isEmpty() && peaks.isEmpty()) return
            // 用索引遍历: 取消发生在第 i 个 uid 时必须回填 i..end 的**全部**剩余行 —— 它们
            // 都已从 pending/peakByUid 摘除, 只回填当前这个会让后面未处理的行永久丢失。
            val uids = (rows.keys + peaks.keys).toList()
            uids.forEachIndexed { index, uid ->
                val acc = rows[uid]
                val peak = peaks[uid] ?: 0
                if (acc == null && peak <= 0) return@forEachIndexed
                try {
                    persistence.add(
                        AppUsageDelta(
                            uid = uid,
                            day = day,
                            upBytes = acc?.up ?: 0,
                            downBytes = acc?.down ?: 0,
                            conns = acc?.conns ?: 0,
                            peakConns = peak,
                            activeMs = acc?.activeMs ?: 0,
                            // 调用方在关闭时解析好的包名; null = 本窗口没解析到, DAO 的
                            // `pkg = COALESCE(excluded.pkg, pkg)` 保留库里已有的值 (无需 schema 变更)。
                            pkg = acc?.pkg,
                            lastSeen = now,
                        ),
                    )
                } catch (e: CancellationException) {
                    // 取消不是写失败: 回填本 uid 及其后所有未处理的行后原样上抛, 否则断开/VM
                    // 清理会被当成统计错误继续写 Room, 且剩余行会静默丢一次。
                    for (i in index until uids.size) {
                        val pendingUid = uids[i]
                        requeue(pendingUid, rows[pendingUid], peaks[pendingUid] ?: 0)
                    }
                    throw e
                } catch (_: Exception) {
                    // 写失败不能丢数据: 回填内存, 下一次 30s 巡检再试 (统计不是功能可用性的一部分)
                    requeue(uid, acc, peak)
                }
            }
        }

        /**
         * 90 天保留 + [MAX_ROWS] 有界清理 (由 [flushLocked] 在 `writeLock` 内调用, 串行)。
         *
         * [today] 是 [flushLocked] 已取好的那一次时钟读数: 门控日与截止日都从它派生,
         * 这里**不得**再读时钟 (跨午夜会差一天)。
         *
         * 两条纪律:
         * 1. **无新用量也要跑** —— 调用点在 [drain] / 空表早退之前, 否则连续闲置几天表会长期超限;
         * 2. **失败不置位, 下次重试**; 但 `CancellationException` 必须原样上抛 (它不是"失败",
         *    吞掉会让已取消的 flush 继续往 Room 写)。
         *
         * 两条门是独立的:
         * - 90 天删除按自然日一次 ([lastRetentionDay]), 成功即置位;
         * - [MAX_ROWS] 淘汰按"是否清完" ([trimBacklog]): [AppUsagePersistence.trimToMaxRows]
         *   在单轮上限 [MAX_TRIM_DAYS_PER_CYCLE] 用尽、或无可删整天时仍可能超限, 此时**保留欠账**,
         *   下一次 flush 继续。只有真正回落到上限内才清账。
         *   不能"留到明天": 表上限是数据层边界, 拖一天就多一天的超限窗口 (行数还会继续增长),
         *   而每次重试至多 30 次整天删除, 成本有界。
         */
        private suspend fun pruneRetentionLocked(today: LocalDate) {
            try {
                val day = dayKey(today)
                if (day != lastRetentionDay) {
                    persistence.deleteBefore(retentionCutoff(today))
                    // 立即置位: 后面的淘汰失败/未清完不应让 90 天删除重跑
                    // (它是一日一次的日门)。
                    lastRetentionDay = day
                    // 新的一天至少做一次淘汰 (保持"每天一次巡检"的既有节奏)。
                    trimBacklog = true
                }
                if (!trimBacklog) return
                // 90 天窗内仍超硬上限时按"最旧的一天"整天淘汰; 单次最多
                // [MAX_TRIM_DAYS_PER_CYCLE] 天, 避免一次巡检删太多把 flush 拖到超时。
                // 整段淘汰是端口保证的一笔事务: 中途失败一行不删, 剩余行数即事务结束时的真实值。
                val outcome = persistence.trimToMaxRows(MAX_ROWS, MAX_TRIM_DAYS_PER_CYCLE)
                // 只有回落到上限内才算清完; 否则 (单轮用尽 / 无进展 / 两者叠加)
                // 留欠账给下一轮。
                trimBacklog = outcome.remainingRows > MAX_ROWS
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // busy / 磁盘满: 下次巡检再试; 绝不能中断调用方 (disconnect 的清理链)
            }
        }

        /** 窗口内的按应用聚合 (days = 1/7/30), 已按总流量降序。 */
        suspend fun summaries(days: Int): List<AppUsageSummary> {
            val from = dayKey(LocalDate.now().minusDays((days - 1).toLong()))
            val rows = persistence.since(from)
            return rows
                .groupBy { it.uid }
                .map { (uid, list) -> aggregate(uid, list) }
                .sortedByDescending { it.totalBytes }
        }

        suspend fun loadLimits(): List<AppLimitOverride> = persistence.limits()

        /** 读 DB 覆盖并下发到 [ResourceLimits] (连接时 + 改完调用)。 */
        suspend fun refreshLimits() =
            writeLock.withLock {
                refreshLimitsLocked()
            }

        private suspend fun refreshLimitsLocked() {
            val rows = persistence.limits()
            limits.setAppCaps(
                rows.filter { it.maxConns > 0 }.associate { it.uid to it.maxConns },
            )
            limits.setAppCategories(
                rows
                    .mapNotNull { row -> row.category?.let { row.uid to AppCategory.fromName(it) } }
                    .toMap(),
            )
            limits.setManualAppUids(
                rows.filter { it.source == AppLimitOverride.SOURCE_MANUAL }.map { it.uid }.toSet(),
            )
        }

        /**
         * 写一条单应用覆盖 (合并语义)。
         *
         * @param clearCap true = 明确清除上限 (与"未指定"区分: `maxConns<=0` 只是不改)
         * @param clearCategory true = 明确清除分类覆盖 (回到自动分类)
         * 二者都为空 → 删除整行。
         */
        @Suppress("LongParameterList") // 写一个覆盖行: uid/分类/上限/来源/两个 clear 标志
        suspend fun setAppLimit(
            uid: Int,
            category: AppCategory?,
            maxConns: Int,
            source: String = AppLimitOverride.SOURCE_MANUAL,
            clearCap: Boolean = false,
            clearCategory: Boolean = false,
        ) = writeLock.withLock {
            if (uid < 0) return@withLock
            val existing = persistence.limits().firstOrNull { it.uid == uid }
            // 自动优化不得把手动行降级成 AUTO (重点: 只设了上限、分类跟随的手动行)
            val effectiveSource =
                if (existing?.source == AppLimitOverride.SOURCE_MANUAL && source == AppLimitOverride.SOURCE_AUTO) {
                    AppLimitOverride.SOURCE_MANUAL
                } else {
                    source
                }
            val mergedCategory =
                when {
                    clearCategory -> null
                    // 自动优化不得覆盖手动行的显式分类 (与 source 同理: 自动只补空缺, 不改用户
                    // 明确选过的值)。旧实现由 AUTO 直接改 category, 用户锁定的分类每轮都被改写。
                    existing?.source == AppLimitOverride.SOURCE_MANUAL &&
                        source == AppLimitOverride.SOURCE_AUTO &&
                        existing.category != null -> existing.category
                    category != null -> category.name
                    else -> existing?.category
                }
            val mergedMax =
                when {
                    clearCap -> -1
                    maxConns > 0 -> maxConns
                    else -> (existing?.maxConns ?: -1).coerceAtLeast(-1)
                }
            if (mergedCategory == null && mergedMax <= 0) {
                persistence.deleteLimits(listOf(uid))
            } else {
                persistence.upsertLimits(
                    listOf(
                        AppLimitOverride(
                            uid = uid,
                            category = mergedCategory,
                            maxConns = mergedMax,
                            source = effectiveSource,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    ),
                )
            }
            refreshLimitsLocked()
        }

        /** 只清上限、保留分类覆盖 (UI 的「清除上限」/ 自动撤销)。 */
        suspend fun clearAppCap(
            uid: Int,
            source: String = AppLimitOverride.SOURCE_MANUAL,
        ) {
            setAppLimit(uid = uid, category = null, maxConns = -1, source = source, clearCap = true)
        }

        /** 旧入口: 只改上限, 保留分类 (推荐值应用)。 */
        suspend fun setLimit(
            uid: Int,
            maxConns: Int,
        ) {
            setAppLimit(uid = uid, category = null, maxConns = maxConns)
        }

        suspend fun clearLimits(uids: List<Int>) =
            writeLock.withLock {
                if (uids.isEmpty()) return@withLock
                persistence.deleteLimits(uids)
                refreshLimitsLocked()
            }

        /** 写失败回填 (只在 writeLock 内调用; recordClose 可能并发新建条目, 用 compute 合并)。 */
        private fun requeue(
            uid: Int,
            acc: Acc?,
            peak: Int,
        ) {
            if (acc != null) {
                pending.compute(uid) { _, cur ->
                    val target = cur ?: Acc()
                    synchronized(target) {
                        target.up += acc.up
                        target.down += acc.down
                        target.conns += acc.conns
                        target.activeMs += acc.activeMs
                        // 回填同样遵守"null 不覆盖": 失败重试不能把已解析的包名抹掉
                        if (acc.pkg != null) target.pkg = acc.pkg
                    }
                    target
                }
            }
            if (peak > 0) peakByUid.merge(uid, peak) { a, b -> if (a >= b) a else b }
        }

        private fun aggregate(
            uid: Int,
            rows: List<AppUsageDailyRow>,
        ): AppUsageSummary =
            AppUsageSummary(
                uid = uid,
                pkg = rows.firstNotNullOfOrNull { it.pkg },
                days = rows.size,
                upBytes = rows.sumOf { it.upBytes },
                downBytes = rows.sumOf { it.downBytes },
                conns = rows.sumOf { it.conns },
                peakConns = rows.maxOf { it.peakConns },
                activeMs = rows.sumOf { it.activeMs },
                lastSeen = rows.maxOf { it.lastSeen },
            )

        companion object {
            /** 保留 90 天日粒度 (更早的日行直接删, 不做月汇总: 推荐只看最近 30 天)。 */
            private const val RETENTION_DAYS = 90

            /** 统计表硬上限 (行数); 超出时按"最旧的一天"整天淘汰 (单行不到 100B, 2 万行 ≈ 2MB)。 */
            private const val MAX_ROWS = 20_000

            /** 单次巡检最多淘汰多少天, 避免一次删太多让 flush 超时。 */
            private const val MAX_TRIM_DAYS_PER_CYCLE = 30
            private val DAY_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd")

            fun todayKey(): Int = dayKey(LocalDate.now())

            /**
             * 保留截止日 (删 `day < cutoff`): [today] 往前 [RETENTION_DAYS]-1 天, 即保留含今天在内的
             * 90 天。纯函数, **不读时钟** —— 门控日与截止日必须由调用方同一次读数派生。
             */
            internal fun retentionCutoff(today: LocalDate): Int = dayKey(today.minusDays(RETENTION_DAYS.toLong() - 1))

            private fun dayKey(date: LocalDate): Int = date.format(DAY_FORMAT).toInt()
        }
    }
