package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.data.local.dao.AppUsageDao
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.data.local.entity.AppUsageEntity
import cn.srv0.sshinjector.domain.model.AppCategory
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
        private val dao: AppUsageDao,
        private val limits: ResourceLimits,
    ) {
        private data class Acc(
            var up: Long = 0,
            var down: Long = 0,
            var conns: Int = 0,
            var activeMs: Long = 0,
        )

        private val pending = ConcurrentHashMap<Int, Acc>()
        private val peakByUid = ConcurrentHashMap<Int, Int>()

        @Volatile
        private var lastRetentionDay: Int = 0

        /** 连接关闭时调用 (uid 未知 -> -1 直接跳过, 不建条目)。 */
        fun recordClose(
            uid: Int,
            upBytes: Long,
            downBytes: Long,
            lifetimeMs: Long,
        ) {
            if (uid < 0) return
            val acc = pending.computeIfAbsent(uid) { Acc() }
            synchronized(acc) {
                acc.up += upBytes.coerceAtLeast(0)
                acc.down += downBytes.coerceAtLeast(0)
                acc.conns += 1
                acc.activeMs += lifetimeMs.coerceAtLeast(0)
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
                pending.remove(uid)?.let { rows[uid] = it }
            }
            val peaks = HashMap<Int, Int>(peakByUid.size)
            peakByUid.keys.toList().forEach { uid ->
                peakByUid.remove(uid)?.let { peaks[uid] = it }
            }
            return Triple(rows, peaks, now)
        }

        /**
         * 把内存累计刷进 Room。失败只记日志 (统计不是功能可用性的一部分, 不能影响隧道)。
         * 90 天保留策略每天执行一次。
         */
        suspend fun flush() {
            val (rows, peaks, now) = drain()
            if (rows.isEmpty() && peaks.isEmpty()) return
            val day = todayKey()
            val uids = rows.keys + peaks.keys
            uids.forEach { uid ->
                val acc = rows[uid]
                val peak = peaks[uid] ?: 0
                if (acc == null && peak <= 0) return@forEach
                dao.add(
                    uid = uid,
                    day = day,
                    up = acc?.up ?: 0,
                    down = acc?.down ?: 0,
                    conns = acc?.conns ?: 0,
                    peak = peak,
                    activeMs = acc?.activeMs ?: 0,
                    pkg = null,
                    now = now,
                )
            }
            if (day != lastRetentionDay) {
                lastRetentionDay = day
                // 用日期运算算截止日: yyyyMMdd 是整数, 直接减天数会在跨月时算错 (20260131 - 89)
                val cutoff = dayKey(LocalDate.now().minusDays(RETENTION_DAYS.toLong() - 1))
                dao.deleteBefore(cutoff)
                // 兜底: 应用数 × 天数仍可能超过上限 (长期使用/多用户), 超了就从最旧的一天整天删,
                // 保证统计表**有界**而不是"永远不会无限增长"这种口头承诺。
                var rows = dao.countAll()
                var guard = 0
                while (rows > MAX_ROWS && guard < MAX_TRIM_DAYS_PER_CYCLE) {
                    if (dao.deleteOldestDay() <= 0) break
                    rows = dao.countAll()
                    guard++
                }
            }
        }

        /** 窗口内的按应用聚合 (days = 1/7/30), 已按总流量降序。 */
        suspend fun summaries(days: Int): List<AppUsageSummary> {
            val from = dayKey(LocalDate.now().minusDays((days - 1).toLong()))
            val rows = dao.since(from)
            return rows
                .groupBy { it.uid }
                .map { (uid, list) -> aggregate(uid, list) }
                .sortedByDescending { it.totalBytes }
        }

        /** 今日快照 (设置页展示用, 不落盘)。 */
        fun pendingSummary(): Map<Int, Long> =
            pending.entries.associate { (uid, acc) ->
                uid to synchronized(acc) { acc.up + acc.down }
            }

        suspend fun loadLimits(): List<AppLimitEntity> = dao.limits()

        /** 读 DB 覆盖并下发到 [ResourceLimits] (连接时 + 改完调用)。 */
        suspend fun refreshLimits() {
            val rows = dao.limits()
            limits.setAppCaps(
                rows.filter { it.maxConns > 0 }.associate { it.uid to it.maxConns },
            )
            limits.setAppCategories(
                rows
                    .mapNotNull { row -> row.category?.let { row.uid to AppCategory.fromName(it) } }
                    .toMap(),
            )
            limits.setManualAppUids(
                rows.filter { it.source == AppLimitEntity.SOURCE_MANUAL }.map { it.uid }.toSet(),
            )
        }

        /**
         * 手动设置单应用限制 (P3 的手动入口)。
         *
         * @param category null = 跟随自动分类
         * @param maxConns <= 0 = 跟随分类配额
         */
        suspend fun setAppLimit(
            uid: Int,
            category: AppCategory?,
            maxConns: Int,
            source: String = AppLimitEntity.SOURCE_MANUAL,
        ) {
            if (uid < 0) return
            val existing = dao.limits().firstOrNull { it.uid == uid }
            // 合并语义: 只改分类 (maxConns<=0) 或只改上限 (category=null) 时保留另一半,
            // 否则"自动分类"会把用户设的上限清掉、"自动上限"会把用户指定的分类清掉。
            val mergedCategory = category?.name ?: existing?.category
            val mergedMax = if (maxConns > 0) maxConns else (existing?.maxConns ?: -1).coerceAtLeast(-1)
            if (mergedCategory == null && mergedMax <= 0) {
                dao.deleteLimits(listOf(uid))
            } else {
                dao.upsertLimits(
                    listOf(
                        AppLimitEntity(
                            uid = uid,
                            category = mergedCategory,
                            maxConns = mergedMax,
                            source = source,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    ),
                )
            }
            refreshLimits()
        }

        suspend fun setLimit(
            uid: Int,
            maxConns: Int,
        ) {
            dao.upsertLimits(
                listOf(AppLimitEntity(uid = uid, maxConns = maxConns, updatedAt = System.currentTimeMillis())),
            )
            refreshLimits()
        }

        suspend fun clearLimits(uids: List<Int>) {
            if (uids.isEmpty()) return
            dao.deleteLimits(uids)
            refreshLimits()
        }

        private fun aggregate(
            uid: Int,
            rows: List<AppUsageEntity>,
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

            private fun dayKey(date: LocalDate): Int = date.format(DAY_FORMAT).toInt()

            /** 仅供单测/UI 展示。 */
            fun retentionDays(): Int = RETENTION_DAYS
        }
    }
