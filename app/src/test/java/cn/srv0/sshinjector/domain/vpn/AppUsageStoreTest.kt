package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.data.local.RoomAppUsagePersistence
import cn.srv0.sshinjector.data.local.dao.AppUsageDao
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.data.local.entity.AppUsageEntity
import cn.srv0.sshinjector.domain.model.AppCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * `AppUsageStore` 的合并/清除/刷盘语义 (2026-11-30 审计 P1/P2)。
 *
 * 重点锁死:
 * - 「留空 = 跟随」必须真的清除 (旧实现 merge 后旧值保留, 自动撤销永远不生效);
 * - 只改上限/只改分类时互不清除;
 * - 自动优化不得把手动行降级成 AUTO;
 * - 写库失败不能丢数据 (回填内存, 下次再刷);
 * - 90 天保留/MAX_ROWS 有界清理不被"无新用量"跳过, 失败不置位;
 * - 单轮淘汰没清完 (上限用尽 / deleteOldestDay 无进展 / 抛异常) 必须留欠账, 下一轮 flush 继续,
 *   而 90 天删除仍按自然日只跑一次;
 * - 门控日与保留截止日来自同一次时钟读数;
 * - 并发累加不丢更新。
 */
class AppUsageStoreTest {
    /** 线程安全: 并发写用例 (~800 次 recordClose + limits 读写) 直接打在这上面。 */
    private class FakeDao : AppUsageDao {
        private val lock = Any()
        val rows = HashMap<Pair<Int, Int>, AppUsageEntity>()
        val limits = HashMap<Int, AppLimitEntity>()
        var failNextAdd = false
        var failAddWith: Throwable? = null
        var failNextDeleteBefore = false
        var deletedBefore: Int? = null
        var deleteBeforeCalls = 0
        var oldestDayDeletes = 0

        override suspend fun add(
            uid: Int,
            day: Int,
            up: Long,
            down: Long,
            conns: Int,
            peak: Int,
            activeMs: Long,
            pkg: String?,
            now: Long,
        ) = synchronized(lock) {
            if (failNextAdd) {
                failNextAdd = false
                error("db down")
            }
            val pendingFailure = failAddWith
            if (pendingFailure != null) {
                failAddWith = null
                throw pendingFailure
            }
            val key = uid to day
            val old = rows[key]
            rows[key] =
                AppUsageEntity(
                    uid = uid,
                    day = day,
                    upBytes = (old?.upBytes ?: 0) + up,
                    downBytes = (old?.downBytes ?: 0) + down,
                    conns = (old?.conns ?: 0) + conns,
                    peakConns = maxOf(old?.peakConns ?: 0, peak),
                    activeMs = (old?.activeMs ?: 0) + activeMs,
                    pkg = pkg ?: old?.pkg,
                    lastSeen = now,
                )
        }

        override suspend fun since(fromDay: Int): List<AppUsageEntity> =
            synchronized(lock) {
                rows.values.filter { it.day >= fromDay }
            }

        override suspend fun countAll(): Int = synchronized(lock) { rows.size }

        override suspend fun deleteBefore(beforeDay: Int): Int =
            synchronized(lock) {
                deleteBeforeCalls++
                if (failNextDeleteBefore) {
                    failNextDeleteBefore = false
                    error("retention failed")
                }
                deletedBefore = beforeDay
                val victims = rows.keys.filter { it.second < beforeDay }
                victims.forEach { rows.remove(it) }
                victims.size
            }

        override suspend fun deleteOldestDay(): Int =
            synchronized(lock) {
                val oldest = rows.keys.minOfOrNull { it.second } ?: return@synchronized 0
                val victims = rows.keys.filter { it.second == oldest }
                victims.forEach { rows.remove(it) }
                oldestDayDeletes++
                victims.size
            }

        override suspend fun limits(): List<AppLimitEntity> = synchronized(lock) { limits.values.toList() }

        override suspend fun upsertLimits(rows: List<AppLimitEntity>) {
            synchronized(lock) { rows.forEach { limits[it.uid] = it } }
        }

        override suspend fun deleteLimits(uids: List<Int>) {
            synchronized(lock) { uids.forEach { limits.remove(it) } }
        }
    }

    /**
     * 直接实现 [AppUsagePersistence] 的记录型假端: 断言的是 store 对端口**调用了什么**
     * (参数/次数/行数), 行删除的 SQL 语义仍由 [FakeDao] 与 Room 实现覆盖。
     * 行数用可调计数模拟, 不为 2 万行上限分配真数据。
     */
    private class FakePersistence : AppUsagePersistence {
        val added = mutableListOf<AppUsageDelta>()
        var rows = 0
        var rowsPerOldestDay = 1
        var deleteBeforeCalls = 0
        var lastDeleteBefore: Int? = null
        var countAllCalls = 0
        var oldestDayDeletes = 0
        var trimCalls = 0
        var lastTrimMaxRows: Int? = null
        var lastTrimMaxDays: Int? = null
        var failNextAdd = false
        var failDeleteBeforeWith: Throwable? = null
        var failDeleteOldestWith: Throwable? = null
        var failTrimWith: Throwable? = null

        override suspend fun add(delta: AppUsageDelta) {
            if (failNextAdd) {
                failNextAdd = false
                error("db down")
            }
            added += delta
        }

        override suspend fun since(fromDay: Int): List<AppUsageDailyRow> = emptyList()

        override suspend fun deleteBefore(beforeDay: Int): Int {
            deleteBeforeCalls++
            lastDeleteBefore = beforeDay
            failDeleteBeforeWith?.let {
                failDeleteBeforeWith = null
                throw it
            }
            return 0
        }

        override suspend fun countAll(): Int {
            countAllCalls++
            return rows
        }

        /**
         * 在副本上淘汰, 失败一行不提交 —— 与 Room 事务的回滚语义一致。
         * [oldestDayDeletes] 按"尝试删除一次整天"累加 (含返回 0 / 抛异常的那次),
         * 与旧假端口径一致。
         */
        override suspend fun trimToMaxRows(
            maxRows: Int,
            maxDays: Int,
        ): TrimOutcome {
            trimCalls++
            lastTrimMaxRows = maxRows
            lastTrimMaxDays = maxDays
            failTrimWith?.let {
                failTrimWith = null
                throw it
            }
            var remaining = rows
            var deletedDays = 0
            while (remaining > maxRows && deletedDays < maxDays) {
                oldestDayDeletes++
                failDeleteOldestWith?.let {
                    failDeleteOldestWith = null
                    throw it
                }
                if (rowsPerOldestDay <= 0) break
                remaining -= minOf(rowsPerOldestDay, remaining)
                deletedDays++
            }
            rows = remaining
            return TrimOutcome(deletedDays = deletedDays, remainingRows = remaining)
        }

        override suspend fun deleteOldestDay(): Int {
            oldestDayDeletes++
            failDeleteOldestWith?.let {
                failDeleteOldestWith = null
                throw it
            }
            val removed = minOf(rowsPerOldestDay, rows)
            rows -= removed
            return removed
        }

        override suspend fun limits(): List<AppLimitOverride> = emptyList()

        override suspend fun upsertLimits(overrides: List<AppLimitOverride>) = Unit

        override suspend fun deleteLimits(uids: List<Int>) = Unit
    }

    private fun newStore(): Pair<FakeDao, AppUsageStore> {
        val dao = FakeDao()
        return dao to AppUsageStore(RoomAppUsagePersistence(dao), ResourceLimits())
    }

    private fun newStoreWithRecordingPersistence(): Pair<FakePersistence, AppUsageStore> {
        val persistence = FakePersistence()
        return persistence to AppUsageStore(persistence, ResourceLimits())
    }

    /** `lastRetentionDay` 是私有的自然日门; 跨天用例只能直接改它来模拟午夜。 */
    private fun lastRetentionDay(store: AppUsageStore): Int =
        AppUsageStore::class.java
            .getDeclaredField("lastRetentionDay")
            .apply { isAccessible = true }
            .getInt(store)

    private fun setLastRetentionDay(
        store: AppUsageStore,
        day: Int,
    ) {
        AppUsageStore::class.java
            .getDeclaredField("lastRetentionDay")
            .apply { isAccessible = true }
            .setInt(store, day)
    }

    /** `trimBacklog` 是私有的 MAX_ROWS 淘汰欠账标志; 断言"下一轮是否还会继续"只能直接读它。 */
    private fun trimBacklog(store: AppUsageStore): Boolean =
        AppUsageStore::class.java
            .getDeclaredField("trimBacklog")
            .apply { isAccessible = true }
            .getBoolean(store)

    /** 相对今天的合法 `yyyyMMdd`, 与 store 内部 `todayKey()` 同源 (避免硬编码日期落在保留窗之外)。 */
    private fun dayKey(daysAgo: Long): Int {
        val date = LocalDate.now().minusDays(daysAgo)
        return date.format(DateTimeFormatter.ofPattern("yyyyMMdd")).toInt()
    }

    @Test
    fun `category-only and cap-only writes merge`() =
        runBlocking {
            val (dao, store) = newStore()
            store.setAppLimit(1, AppCategory.BROWSER, -1)
            store.setAppLimit(1, null, 12)
            val row = dao.limits.getValue(1)
            assertEquals("分类不能被上限写入清掉", AppCategory.BROWSER.name, row.category)
            assertEquals(12, row.maxConns)
        }

    @Test
    fun `clearing cap keeps the category and vice versa`() =
        runBlocking {
            val (dao, store) = newStore()
            store.setAppLimit(2, AppCategory.VIDEO, 8)
            store.clearAppCap(2)
            assertEquals("只清上限时分类保留", AppCategory.VIDEO.name, dao.limits.getValue(2).category)
            assertEquals(-1, dao.limits.getValue(2).maxConns)

            store.setAppLimit(2, null, 5)
            store.setAppLimit(2, null, -1, clearCategory = true)
            assertNull("只清分类时上限保留", dao.limits.getValue(2).category)
            assertEquals(5, dao.limits.getValue(2).maxConns)
        }

    @Test
    fun `clearing both deletes the row`() =
        runBlocking {
            val (dao, store) = newStore()
            store.setAppLimit(3, AppCategory.SOCIAL, 6)
            store.setAppLimit(3, null, -1, clearCap = true, clearCategory = true)
            assertFalse("分类与上限都为空时整行删除", dao.limits.containsKey(3))
        }

    @Test
    fun `auto tuning never downgrades a manual row`() =
        runBlocking {
            val (dao, store) = newStore()
            store.setAppLimit(4, AppCategory.SOCIAL, 10, source = AppLimitEntity.SOURCE_MANUAL)
            store.setAppLimit(4, AppCategory.OTHER, -1, source = AppLimitEntity.SOURCE_AUTO)
            val row = dao.limits.getValue(4)
            assertEquals(
                "自动归类不得把手动行改成 AUTO",
                AppLimitEntity.SOURCE_MANUAL,
                row.source,
            )
            assertEquals("自动优化不得覆盖手动行的显式分类", AppCategory.SOCIAL.name, row.category)
            assertEquals("自动写入未指定上限时不得动已有上限", 10, row.maxConns)
        }

    @Test
    fun `auto tuning fills a manual row whose category is still following`() =
        runBlocking {
            val (dao, store) = newStore()
            // 手动只锁了上限, 分类仍是"跟随" → AUTO 可以补分类, 但 source/上限不得变
            store.setAppLimit(5, null, 8, source = AppLimitEntity.SOURCE_MANUAL)
            store.setAppLimit(5, AppCategory.DOWNLOAD, -1, source = AppLimitEntity.SOURCE_AUTO)
            val row = dao.limits.getValue(5)
            assertEquals(AppLimitEntity.SOURCE_MANUAL, row.source)
            assertEquals("分类为空 (= 跟随) 时自动优化可以补上", AppCategory.DOWNLOAD.name, row.category)
            assertEquals(8, row.maxConns)
        }

    @Test
    fun `flush requeues rows when the write fails`() =
        runBlocking {
            val (dao, store) = newStore()
            store.recordClose(uid = 5, pkg = "com.example.app", upBytes = 100, downBytes = 200, lifetimeMs = 1000)
            dao.failNextAdd = true
            store.flush()
            assertTrue("失败的写入必须回填, 不能丢", dao.rows.isEmpty())
            store.flush()
            val row = dao.rows.values.single()
            assertEquals(100L, row.upBytes)
            assertEquals(200L, row.downBytes)
            assertEquals(1, row.conns)
            assertEquals("回填重试也必须带上已解析的包名", "com.example.app", row.pkg)
        }

    @Test
    fun `flush cancellation requeues every remaining uid`() =
        runBlocking {
            val (dao, store) = newStore()
            store.recordClose(uid = 21, upBytes = 1, downBytes = 0, lifetimeMs = 1)
            store.recordClose(uid = 22, upBytes = 2, downBytes = 0, lifetimeMs = 1)
            // 第一个 uid 的写入就抛取消: 两个 uid 都已从内存摘除, 只回填当前那个会让另一行永久丢失
            dao.failAddWith = CancellationException("cancelled")

            var cancelled = false
            try {
                store.flush()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue("取消必须原样上抛", cancelled)
            assertTrue("取消时不能留下半截写入", dao.rows.isEmpty())

            store.flush()
            assertEquals(
                "取消后未处理的 uid 也必须回填, 下一轮全部写成功",
                setOf(21, 22),
                dao.rows.keys
                    .map { it.first }
                    .toSet(),
            )
            assertEquals(1L, dao.rows.getValue(21 to AppUsageStore.todayKey()).upBytes)
            assertEquals(2L, dao.rows.getValue(22 to AppUsageStore.todayKey()).upBytes)
        }

    @Test
    fun `retention runs even without new usage and only once per day`() =
        runBlocking {
            val (dao, store) = newStore()
            // 不 recordClose: 没有新用量也必须执行 90 天清理 (否则连续闲置几天表会长期超限)。
            store.flush()
            assertTrue("无新用量时清理仍要执行", dao.deletedBefore != null)
            assertEquals("无新用量时清理恰好一次", 1, dao.deleteBeforeCalls)

            store.flush()
            assertEquals("同一天第二次 flush 不得重复清理", 1, dao.deleteBeforeCalls)
        }

    @Test
    fun `retention failure is retried on the next flush`() =
        runBlocking {
            val (dao, store) = newStore()
            dao.failNextDeleteBefore = true
            // 第一次保留清理失败: flush 不得抛出 (它会跑在 disconnect 的清理链上)。
            store.flush()
            assertNull("清理失败不能置位", dao.deletedBefore)

            store.flush()
            assertTrue("下一次 flush 必须重试并成功", dao.deletedBefore != null)
            assertEquals(2, dao.deleteBeforeCalls)
        }

    @Test
    fun `flush enforces max rows by evicting whole oldest days`() =
        runBlocking {
            val (dao, store) = newStore()
            // 40 天 × 600 uid = 24000 行, 全部落在 90 天保留窗内 (不会先被 deleteBefore 清掉)。
            repeat(40) { day ->
                repeat(600) { uid ->
                    dao.rows[uid to dayKey(day.toLong())] =
                        AppUsageEntity(uid = uid, day = dayKey(day.toLong()), conns = 1)
                }
            }
            assertEquals(24_000, dao.countAll())

            store.flush()

            assertTrue("超过 2 万行必须整天淘汰", dao.oldestDayDeletes > 0)
            assertTrue("清理后必须回落到上限以内, 实际 ${dao.countAll()}", dao.countAll() <= 20_000)
        }

    @Test
    fun `summaries only include rows within the requested window`() =
        runBlocking {
            val (dao, store) = newStore()
            dao.rows[10 to dayKey(0)] = AppUsageEntity(uid = 10, day = dayKey(0), upBytes = 100, conns = 1)
            dao.rows[11 to dayKey(40)] = AppUsageEntity(uid = 11, day = dayKey(40), upBytes = 999, conns = 1)

            val summaries = store.summaries(7)

            assertEquals("7 天窗口外的行不得出现", listOf(10), summaries.map { it.uid })
            assertEquals(100L, summaries.single().upBytes)
        }

    @Test
    fun `concurrent recordClose and limit writes lose no updates`() =
        runBlocking {
            val (dao, store) = newStore()
            val n = 8
            val perCoroutine = 100
            coroutineScope {
                repeat(n) {
                    launch(Dispatchers.Default) {
                        repeat(perCoroutine) { i ->
                            store.recordClose(uid = 1, upBytes = 3, downBytes = 5, lifetimeMs = 7)
                            if (i % 20 == 0) {
                                store.setAppLimit(uid = 1, category = null, maxConns = 10)
                                store.clearAppCap(1)
                            }
                        }
                    }
                }
            }

            store.flush()

            val row = dao.rows.values.single()
            val expected = n * perCoroutine
            assertEquals("上行求和不得丢更新", (3L * expected), row.upBytes)
            assertEquals("下行求和不得丢更新", (5L * expected), row.downBytes)
            assertEquals("连接数不得丢更新", expected, row.conns)
            assertEquals("活跃时长不得丢更新", 7L * expected, row.activeMs)
        }

    @Test
    fun `flush persists the package name reported at close`() =
        runBlocking {
            val (dao, store) = newStore()
            store.recordClose(uid = 31, pkg = "com.example.browser", upBytes = 10, downBytes = 20, lifetimeMs = 30)

            store.flush()

            assertEquals(
                "recordClose 的 pkg 必须落库",
                "com.example.browser",
                dao.rows.values
                    .single()
                    .pkg,
            )
        }

    @Test
    fun `a null package never overwrites the persisted name`() =
        runBlocking {
            val (dao, store) = newStore()
            store.recordClose(uid = 32, pkg = "com.example.browser", upBytes = 1, downBytes = 0, lifetimeMs = 1)
            // 同一窗口内又来一条拿不到包名的连接: 内存合并不得把已有值抹成 null
            store.recordClose(uid = 32, pkg = null, upBytes = 1, downBytes = 0, lifetimeMs = 1)
            store.flush()
            assertEquals(
                "同窗口内 pkg=null 不得覆盖",
                "com.example.browser",
                dao.rows.values
                    .single()
                    .pkg,
            )

            // 下一个窗口只有 pkg=null: DAO 的 COALESCE(excluded.pkg, pkg) 必须保留旧值
            store.recordClose(uid = 32, pkg = null, upBytes = 1, downBytes = 0, lifetimeMs = 1)
            store.flush()
            assertEquals(
                "跨窗口 pkg=null 不得覆盖",
                "com.example.browser",
                dao.rows.values
                    .single()
                    .pkg,
            )
        }

    @Test
    fun `refreshLimits publishes caps categories and manual uids`() =
        runBlocking {
            val limits = ResourceLimits()
            val dao =
                FakeDao().also { dao ->
                    dao.limits[7] = AppLimitEntity(uid = 7, category = AppCategory.VIDEO.name, maxConns = 9)
                    dao.limits[8] = AppLimitEntity(uid = 8, source = AppLimitEntity.SOURCE_AUTO, maxConns = 4)
                }
            AppUsageStore(RoomAppUsagePersistence(dao), limits).refreshLimits()
            assertEquals(9, limits.appCaps[7])
            assertEquals(AppCategory.VIDEO, limits.appCategories[7])
            assertTrue(7 in limits.manualAppUids)
            assertFalse("AUTO 行不算手动锁定", 8 in limits.manualAppUids)
        }

    @Test
    fun `retention uses the 90 day cutoff and is gated per calendar day`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            assertEquals("会话开始时门是关着的", 0, lastRetentionDay(store))

            store.flush()

            // RETENTION_DAYS = 90: 保留最近 90 天 = 删 day < 今天-89。
            assertEquals(dayKey(89), persistence.lastDeleteBefore)
            assertEquals(1, persistence.deleteBeforeCalls)
            assertEquals(1, persistence.trimCalls)
            assertEquals("成功后记录当天", AppUsageStore.todayKey(), lastRetentionDay(store))

            store.flush()
            assertEquals("同一自然日不得重复清理", 1, persistence.deleteBeforeCalls)
            assertEquals("门挡住的应是整段清理 (含淘汰)", 1, persistence.trimCalls)
        }

    @Test
    fun `retention cutoff derives from the same date as the gate`() {
        // 固定日期锁死"保留含今天在内的 90 天" = 截止日 = 今天-89, 覆盖跨年与闰日:
        // 截止日只由传入的日期决定, 不再有第二次时钟读数, 跨午夜不可能差一天。
        assertEquals(20260925, AppUsageStore.retentionCutoff(LocalDate.of(2026, 12, 23)))
        assertEquals(20231203, AppUsageStore.retentionCutoff(LocalDate.of(2024, 3, 1)))
        assertEquals(20231202, AppUsageStore.retentionCutoff(LocalDate.of(2024, 2, 29)))
        assertEquals(20241004, AppUsageStore.retentionCutoff(LocalDate.of(2025, 1, 1)))

        // 运行时口径: 门控日 (todayKey) 与截止日出自同一个 today, 且截止日严格早于门控日。
        val today = LocalDate.now()
        assertEquals(dayKey(89), AppUsageStore.retentionCutoff(today))
        assertTrue(
            "截止日必须早于门控日, 实际 ${AppUsageStore.retentionCutoff(today)} / ${AppUsageStore.todayKey()}",
            AppUsageStore.retentionCutoff(today) < AppUsageStore.todayKey(),
        )
    }

    @Test
    fun `retention failure keeps the day open and the window is still flushed`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.failDeleteBeforeWith = IllegalStateException("busy")
            store.recordClose(uid = 41, upBytes = 5, downBytes = 1, lifetimeMs = 2)

            store.flush()

            assertEquals(1, persistence.deleteBeforeCalls)
            assertEquals("清理失败不能置位", 0, lastRetentionDay(store))
            assertEquals("清理失败不影响本窗口落盘", listOf(41), persistence.added.map { it.uid })

            store.flush()
            assertEquals("下一次 flush 必须重试", 2, persistence.deleteBeforeCalls)
            assertEquals("重试仍是同一个截止日", dayKey(89), persistence.lastDeleteBefore)
            assertEquals(AppUsageStore.todayKey(), lastRetentionDay(store))
        }

    @Test
    fun `retention cancellation is rethrown and retried later`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.failDeleteBeforeWith = CancellationException("cancelled")
            store.recordClose(uid = 42, upBytes = 1, downBytes = 0, lifetimeMs = 1)

            var cancelled = false
            try {
                store.flush()
            } catch (_: CancellationException) {
                cancelled = true
            }

            assertTrue("取消必须原样上抛", cancelled)
            assertEquals("取消不是失败: 不置位", 0, lastRetentionDay(store))
            assertTrue("取消时本窗口尚未 drain, 数据仍在内存", persistence.added.isEmpty())

            store.flush()
            assertEquals(2, persistence.deleteBeforeCalls)
            assertEquals(42, persistence.added.single().uid)
            assertEquals("重试的增量仍记在当天", AppUsageStore.todayKey(), persistence.added.single().day)
        }

    @Test
    fun `a failed write requeues without re-running retention`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            store.recordClose(uid = 51, upBytes = 7, downBytes = 0, lifetimeMs = 1)
            persistence.failNextAdd = true

            store.flush()

            assertEquals("保留已成功, 当天置位", 1, persistence.deleteBeforeCalls)
            assertTrue("写失败不得留下半截行", persistence.added.isEmpty())

            store.flush()

            assertEquals("写失败重试不得重复清理", 1, persistence.deleteBeforeCalls)
            val delta = persistence.added.single()
            assertEquals(51, delta.uid)
            assertEquals(7L, delta.upBytes)
            assertEquals(AppUsageStore.todayKey(), delta.day)
        }

    @Test
    fun `max rows eviction stops at the cap`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.rows = 23_500
            persistence.rowsPerOldestDay = 500

            store.flush()

            // 23500 -> 7 天 × 500 = 20000: 恰好到达上限即停 (判据是 > 而不是 >=)。
            assertEquals(7, persistence.oldestDayDeletes)
            assertEquals(20_000, persistence.rows)
            assertFalse("回落到上限内必须销账", trimBacklog(store))
            assertEquals("90 天删除的日门照常置位", AppUsageStore.todayKey(), lastRetentionDay(store))
        }

    @Test
    fun `max rows eviction is capped per cycle`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.rows = 100_000
            persistence.rowsPerOldestDay = 1

            store.flush()

            assertEquals("单次巡检最多淘汰 30 天", 30, persistence.oldestDayDeletes)
            assertEquals("到达单轮上限后即使仍超限也停下", 99_970, persistence.rows)
            assertTrue("仍超限 = 保留欠账", trimBacklog(store))

            store.flush()

            assertEquals("下一轮 flush 必须继续消化欠账, 不再等下一个自然日", 60, persistence.oldestDayDeletes)
            assertEquals(99_940, persistence.rows)
            assertEquals("90 天删除仍是一日一次, 不随淘汰重试重跑", 1, persistence.deleteBeforeCalls)
            assertTrue("仍未清完, 欠账保留", trimBacklog(store))
        }

    @Test
    fun `max rows eviction stops when the oldest day is already gone`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.rows = 25_000
            persistence.rowsPerOldestDay = 0

            store.flush()

            assertEquals("deleteOldestDay 返回 0 必须跳出, 不能空转", 1, persistence.oldestDayDeletes)
            assertTrue("无进展且仍超限 = 保留欠账", trimBacklog(store))

            store.flush()

            assertEquals("下一轮 flush 必须重试", 2, persistence.oldestDayDeletes)
            assertEquals("重试前仍无进展", 25_000, persistence.rows)

            persistence.rowsPerOldestDay = 500
            store.flush()

            assertEquals("恢复可删后清到上限内", 20_000, persistence.rows)
            assertFalse("清完必须销账", trimBacklog(store))

            store.flush()

            assertEquals("销账后不再无谓删除", 12, persistence.oldestDayDeletes)
            assertEquals("90 天删除也仍是一日一次", 1, persistence.deleteBeforeCalls)
        }

    @Test
    fun `trim failure keeps the backlog for the next flush`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.rows = 25_000
            persistence.rowsPerOldestDay = 500
            persistence.failDeleteOldestWith = IllegalStateException("busy")

            // 第一次淘汰抛异常: flush 不得抛出 (它在 disconnect 的清理链上)。
            store.flush()

            assertEquals(1, persistence.oldestDayDeletes)
            assertEquals("失败不得删行", 25_000, persistence.rows)
            assertTrue("淘汰失败也必须保留欠账", trimBacklog(store))
            assertEquals("90 天删除已成功, 日门已置", AppUsageStore.todayKey(), lastRetentionDay(store))

            store.flush()

            assertEquals("下一轮必须重试", 11, persistence.oldestDayDeletes)
            assertEquals("重试成功后清到上限内", 20_000, persistence.rows)
            assertFalse(trimBacklog(store))
            assertEquals("淘汰重试不得让 90 天删除重跑", 1, persistence.deleteBeforeCalls)
        }

    @Test
    fun `day rollover re-arms retention`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            store.flush()
            assertEquals(1, persistence.deleteBeforeCalls)

            // 模拟午夜: 上一次清理记在昨天。
            setLastRetentionDay(store, dayKey(1))
            store.flush()

            assertEquals("自然日变化必须重新清理", 2, persistence.deleteBeforeCalls)
            assertEquals(dayKey(89), persistence.lastDeleteBefore)
            assertEquals(AppUsageStore.todayKey(), lastRetentionDay(store))
        }

    @Test
    fun `trim is one port call carrying both budgets`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.rows = 20_500
            persistence.rowsPerOldestDay = 500

            store.flush()

            assertEquals("整段淘汰必须是一次端口调用", 1, persistence.trimCalls)
            assertEquals(20_000, persistence.lastTrimMaxRows)
            assertEquals(30, persistence.lastTrimMaxDays)
            assertEquals("剩余行数取事务返回值", 20_000, persistence.rows)
            assertFalse("回落到上限内必须销账", trimBacklog(store))
            assertEquals("store 不再自己 countAll", 0, persistence.countAllCalls)
        }

    @Test
    fun `trim at exactly the cap deletes nothing and clears the backlog`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.rows = 20_000

            store.flush()

            assertEquals(1, persistence.trimCalls)
            assertEquals("恰好等于上限不删 (判据是 > 而不是 >=)", 0, persistence.oldestDayDeletes)
            assertEquals(20_000, persistence.rows)
            assertFalse(trimBacklog(store))
        }

    @Test
    fun `trim failure leaves the backlog set and is retried next flush`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.rows = 25_000
            persistence.rowsPerOldestDay = 500
            persistence.failTrimWith = IllegalStateException("busy")

            store.flush()

            assertEquals(1, persistence.trimCalls)
            assertEquals("事务失败一行不删", 25_000, persistence.rows)
            assertTrue("失败必须保留欠账", trimBacklog(store))

            store.flush()

            assertEquals("下一轮必须重试", 2, persistence.trimCalls)
            assertEquals(20_000, persistence.rows)
            assertFalse(trimBacklog(store))
            assertEquals("淘汰重试不得让 90 天删除重跑", 1, persistence.deleteBeforeCalls)
        }

    @Test
    fun `trim removes whole days only and never leaves a partial day`() =
        runBlocking {
            val (persistence, store) = newStoreWithRecordingPersistence()
            persistence.rows = 21_000
            persistence.rowsPerOldestDay = 700

            store.flush()

            // 21000 -> 20300 (仍超) -> 19600: 淘汰的是整天, 不会只删 1000 行凑到恰好 20000。
            assertEquals(2, persistence.oldestDayDeletes)
            assertEquals(19_600, persistence.rows)
            assertFalse(trimBacklog(store))
        }
}
