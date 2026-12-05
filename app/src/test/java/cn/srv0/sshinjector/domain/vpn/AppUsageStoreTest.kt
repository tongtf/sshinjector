package cn.srv0.sshinjector.domain.vpn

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

    private fun newStore(): Pair<FakeDao, AppUsageStore> {
        val dao = FakeDao()
        return dao to AppUsageStore(dao, ResourceLimits())
    }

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
            store.recordClose(uid = 5, upBytes = 100, downBytes = 200, lifetimeMs = 1000)
            dao.failNextAdd = true
            store.flush()
            assertTrue("失败的写入必须回填, 不能丢", dao.rows.isEmpty())
            store.flush()
            val row = dao.rows.values.single()
            assertEquals(100L, row.upBytes)
            assertEquals(200L, row.downBytes)
            assertEquals(1, row.conns)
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
    fun `refreshLimits publishes caps categories and manual uids`() =
        runBlocking {
            val limits = ResourceLimits()
            val dao =
                FakeDao().also { dao ->
                    dao.limits[7] = AppLimitEntity(uid = 7, category = AppCategory.VIDEO.name, maxConns = 9)
                    dao.limits[8] = AppLimitEntity(uid = 8, source = AppLimitEntity.SOURCE_AUTO, maxConns = 4)
                }
            AppUsageStore(dao, limits).refreshLimits()
            assertEquals(9, limits.appCaps[7])
            assertEquals(AppCategory.VIDEO, limits.appCategories[7])
            assertTrue(7 in limits.manualAppUids)
            assertFalse("AUTO 行不算手动锁定", 8 in limits.manualAppUids)
        }
}
