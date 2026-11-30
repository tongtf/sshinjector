package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.data.local.dao.AppUsageDao
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.data.local.entity.AppUsageEntity
import cn.srv0.sshinjector.domain.model.AppCategory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `AppUsageStore` 的合并/清除/刷盘语义 (2026-11-30 审计 P1/P2)。
 *
 * 重点锁死:
 * - 「留空 = 跟随」必须真的清除 (旧实现 merge 后旧值保留, 自动撤销永远不生效);
 * - 只改上限/只改分类时互不清除;
 * - 自动优化不得把手动行降级成 AUTO;
 * - 写库失败不能丢数据 (回填内存, 下次再刷)。
 */
class AppUsageStoreTest {
    private class FakeDao : AppUsageDao {
        val rows = HashMap<Pair<Int, Int>, AppUsageEntity>()
        val limits = HashMap<Int, AppLimitEntity>()
        var failNextAdd = false
        var deletedBefore: Int? = null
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
        ) {
            if (failNextAdd) {
                failNextAdd = false
                error("db down")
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

        override suspend fun since(fromDay: Int): List<AppUsageEntity> = rows.values.filter { it.day >= fromDay }

        override suspend fun countAll(): Int = rows.size

        override suspend fun deleteBefore(beforeDay: Int): Int {
            deletedBefore = beforeDay
            val victims = rows.keys.filter { it.second < beforeDay }
            victims.forEach { rows.remove(it) }
            return victims.size
        }

        override suspend fun deleteOldestDay(): Int {
            val oldest = rows.keys.minOfOrNull { it.second } ?: return 0
            val victims = rows.keys.filter { it.second == oldest }
            victims.forEach { rows.remove(it) }
            oldestDayDeletes++
            return victims.size
        }

        override suspend fun limits(): List<AppLimitEntity> = limits.values.toList()

        override suspend fun upsertLimits(rows: List<AppLimitEntity>) {
            rows.forEach { limits[it.uid] = it }
        }

        override suspend fun deleteLimits(uids: List<Int>) {
            uids.forEach { limits.remove(it) }
        }
    }

    private fun newStore(): Pair<FakeDao, AppUsageStore> {
        val dao = FakeDao()
        return dao to AppUsageStore(dao, ResourceLimits())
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
            store.setAppLimit(4, null, 10, source = AppLimitEntity.SOURCE_MANUAL)
            store.setAppLimit(4, AppCategory.OTHER, -1, source = AppLimitEntity.SOURCE_AUTO)
            assertEquals(
                "自动归类不得把手动行改成 AUTO",
                AppLimitEntity.SOURCE_MANUAL,
                dao.limits.getValue(4).source,
            )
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
    fun `summaries aggregate and sort by bytes`() =
        runBlocking {
            val (dao, store) = newStore()
            store.recordClose(1, 100, 100, 10)
            store.recordClose(2, 10_000, 10_000, 10)
            store.flush()
            val summaries = store.summaries(7)
            assertEquals(listOf(2, 1), summaries.map { it.uid })
            assertEquals(20_000L, summaries.first().totalBytes)
            assertEquals(1, summaries.first().conns)
        }

    @Test
    fun `refreshLimits publishes caps categories and manual uids`() =
        runBlocking {
            val (_, store) = newStore()
            val limits = ResourceLimits()
            val s =
                AppUsageStore(
                    FakeDao().also { dao ->
                        dao.limits[7] = AppLimitEntity(uid = 7, category = AppCategory.VIDEO.name, maxConns = 9)
                        dao.limits[8] = AppLimitEntity(uid = 8, source = AppLimitEntity.SOURCE_AUTO, maxConns = 4)
                    },
                    limits,
                )
            s.refreshLimits()
            assertEquals(9, limits.appCaps[7])
            assertEquals(AppCategory.VIDEO, limits.appCategories[7])
            assertTrue(7 in limits.manualAppUids)
            assertFalse("AUTO 行不算手动锁定", 8 in limits.manualAppUids)
            assertNotNull(store)
        }
}
