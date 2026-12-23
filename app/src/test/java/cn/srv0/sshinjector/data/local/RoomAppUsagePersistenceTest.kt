package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.dao.AppUsageDao
import cn.srv0.sshinjector.data.local.dao.AppUsageTrimResult
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.data.local.entity.AppUsageEntity
import cn.srv0.sshinjector.domain.vpn.AppLimitOverride
import cn.srv0.sshinjector.domain.vpn.AppUsageDelta
import cn.srv0.sshinjector.domain.vpn.TrimOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [RoomAppUsagePersistence] 的端口 ↔ DAO/实体映射 (B7 测试补强)。
 *
 * 只锁映射与委托, 不测 SQL 语义 (累加/90 天保留由 [AppUsageDao] 的单条语句保证, 真实 Room 行为在
 * instrumented 回归里验证):
 * - [AppUsageDelta] → `AppUsageDao.add` 的九个实参逐一对应, 包含改名
 *   `upBytes→up` / `downBytes→down` / `peakConns→peak` / `lastSeen→now`;
 * - `AppUsageEntity` → `AppUsageDailyRow` 全列映射, `pkg` 的 null / 非 null 都原样保留, 顺序不重排;
 * - `AppLimitEntity` ↔ [AppLimitOverride] 双向映射, `source` 字符串 (MANUAL/AUTO) 原样传递;
 * - 每个委托恰好调用一次 DAO: 参数与返回值原样转发, 空列表也照常转发。
 *
 * 手写假 DAO, 不起 Room / Android framework, 全部断言确定且无等待。
 */
class RoomAppUsagePersistenceTest {
    /** 记录每次调用的实参并返回预置结果; 不模拟任何数据库行为。 */
    private class FakeAppUsageDao : AppUsageDao {
        data class AddCall(
            val uid: Int,
            val day: Int,
            val up: Long,
            val down: Long,
            val conns: Int,
            val peak: Int,
            val activeMs: Long,
            val pkg: String?,
            val now: Long,
        )

        val addCalls = mutableListOf<AddCall>()
        val sinceCalls = mutableListOf<Int>()
        val deleteBeforeCalls = mutableListOf<Int>()
        val trimCalls = mutableListOf<Pair<Int, Int>>()
        var countAllCalls = 0
        var deleteOldestDayCalls = 0
        var limitsCalls = 0
        val upsertLimitsCalls = mutableListOf<List<AppLimitEntity>>()
        val deleteLimitsCalls = mutableListOf<List<Int>>()

        var sinceResult: List<AppUsageEntity> = emptyList()
        var deleteBeforeResult: Int = 0
        var trimResult: AppUsageTrimResult = AppUsageTrimResult(deletedDays = 0, remainingRows = 0)
        var countAllResult: Int = 0
        var deleteOldestDayResult: Int = 0
        var limitsResult: List<AppLimitEntity> = emptyList()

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
            addCalls += AddCall(uid, day, up, down, conns, peak, activeMs, pkg, now)
        }

        override suspend fun since(fromDay: Int): List<AppUsageEntity> {
            sinceCalls += fromDay
            return sinceResult
        }

        override suspend fun deleteBefore(beforeDay: Int): Int {
            deleteBeforeCalls += beforeDay
            return deleteBeforeResult
        }

        override suspend fun trimToMaxRows(
            maxRows: Int,
            maxDays: Int,
        ): AppUsageTrimResult {
            trimCalls += maxRows to maxDays
            return trimResult
        }

        override suspend fun countAll(): Int {
            countAllCalls++
            return countAllResult
        }

        override suspend fun deleteOldestDay(): Int {
            deleteOldestDayCalls++
            return deleteOldestDayResult
        }

        override suspend fun limits(): List<AppLimitEntity> {
            limitsCalls++
            return limitsResult
        }

        override suspend fun upsertLimits(rows: List<AppLimitEntity>) {
            upsertLimitsCalls += rows
        }

        override suspend fun deleteLimits(uids: List<Int>) {
            deleteLimitsCalls += uids
        }
    }

    private lateinit var dao: FakeAppUsageDao
    private lateinit var persistence: RoomAppUsagePersistence

    @Before
    fun setUp() {
        dao = FakeAppUsageDao()
        persistence = RoomAppUsagePersistence(dao)
    }

    @Test
    fun `add forwards every delta field to the dao`() =
        runBlocking {
            persistence.add(
                AppUsageDelta(
                    uid = 10_001,
                    day = 20_261_222,
                    upBytes = 1_234L,
                    downBytes = 5_678L,
                    conns = 3,
                    peakConns = 7,
                    activeMs = 42_000L,
                    pkg = "com.example.app",
                    lastSeen = 1_700_000_000_000L,
                ),
            )

            val call = dao.addCalls.single()
            assertEquals(10_001, call.uid)
            assertEquals(20_261_222, call.day)
            assertEquals(1_234L, call.up)
            assertEquals(5_678L, call.down)
            assertEquals(3, call.conns)
            assertEquals(7, call.peak)
            assertEquals(42_000L, call.activeMs)
            assertEquals("com.example.app", call.pkg)
            assertEquals(1_700_000_000_000L, call.now)
        }

    @Test
    fun `add forwards a null pkg without substituting`() =
        runBlocking {
            persistence.add(
                AppUsageDelta(
                    uid = 10_002,
                    day = 20_261_222,
                    upBytes = 0L,
                    downBytes = 0L,
                    conns = 0,
                    peakConns = 0,
                    activeMs = 0L,
                    pkg = null,
                    lastSeen = 1L,
                ),
            )

            assertNull(dao.addCalls.single().pkg)
        }

    @Test
    fun `since maps every entity column and forwards the threshold`() =
        runBlocking {
            dao.sinceResult =
                listOf(
                    AppUsageEntity(
                        uid = 10_001,
                        day = 20_261_222,
                        upBytes = 1_234L,
                        downBytes = 5_678L,
                        conns = 3,
                        peakConns = 7,
                        activeMs = 42_000L,
                        pkg = "com.example.app",
                        lastSeen = 1_700_000_000_000L,
                    ),
                )

            val row = persistence.since(20_260_101).single()
            assertEquals(listOf(20_260_101), dao.sinceCalls)
            assertEquals(10_001, row.uid)
            assertEquals(20_261_222, row.day)
            assertEquals(1_234L, row.upBytes)
            assertEquals(5_678L, row.downBytes)
            assertEquals(3, row.conns)
            assertEquals(7, row.peakConns)
            assertEquals(42_000L, row.activeMs)
            assertEquals("com.example.app", row.pkg)
            assertEquals(1_700_000_000_000L, row.lastSeen)
        }

    @Test
    fun `since keeps the dao ordering and maps pkg null and an empty result`() =
        runBlocking {
            dao.sinceResult =
                listOf(
                    AppUsageEntity(uid = 1, day = 20_261_222, pkg = "newer.example"),
                    AppUsageEntity(uid = 2, day = 20_261_221, pkg = null),
                )

            val rows = persistence.since(0)
            assertEquals(listOf(20_261_222, 20_261_221), rows.map { it.day })
            assertEquals(listOf("newer.example", null), rows.map { it.pkg })
            assertNull(rows[1].pkg)

            dao.sinceResult = emptyList()
            assertTrue(persistence.since(0).isEmpty())
        }

    @Test
    fun `deleteBefore forwards the cutoff and returns the deleted count`() =
        runBlocking {
            dao.deleteBeforeResult = 5

            assertEquals(5, persistence.deleteBefore(20_260_101))
            assertEquals(listOf(20_260_101), dao.deleteBeforeCalls)
        }

    @Test
    fun `countAll delegates to the dao`() =
        runBlocking {
            dao.countAllResult = 7

            assertEquals(7, persistence.countAll())
            assertEquals(1, dao.countAllCalls)
        }

    @Test
    fun `deleteOldestDay delegates to the dao`() =
        runBlocking {
            dao.deleteOldestDayResult = 3

            assertEquals(3, persistence.deleteOldestDay())
            assertEquals(1, dao.deleteOldestDayCalls)
        }

    @Test
    fun `trimToMaxRows forwards both budgets and maps the dao outcome`() =
        runBlocking {
            dao.trimResult = AppUsageTrimResult(deletedDays = 3, remainingRows = 19_500)

            val outcome = persistence.trimToMaxRows(20_000, 30)

            assertEquals(listOf(20_000 to 30), dao.trimCalls)
            assertEquals(TrimOutcome(deletedDays = 3, remainingRows = 19_500), outcome)
        }

    @Test
    fun `limits maps every entity column`() =
        runBlocking {
            dao.limitsResult =
                listOf(
                    AppLimitEntity(
                        uid = 10_001,
                        category = "DOWNLOAD",
                        maxConns = 4,
                        source = AppLimitEntity.SOURCE_AUTO,
                        updatedAt = 99L,
                    ),
                )

            val row = persistence.limits().single()
            assertEquals(1, dao.limitsCalls)
            assertEquals(10_001, row.uid)
            assertEquals("DOWNLOAD", row.category)
            assertEquals(4, row.maxConns)
            assertEquals("AUTO", row.source)
            assertEquals(99L, row.updatedAt)
        }

    @Test
    fun `limits preserves the manual default source and maps an empty table`() =
        runBlocking {
            dao.limitsResult = listOf(AppLimitEntity(uid = 7))

            val row = persistence.limits().single()
            assertEquals(AppLimitOverride.SOURCE_MANUAL, row.source)
            assertNull(row.category)
            assertEquals(-1, row.maxConns)

            dao.limitsResult = emptyList()
            assertTrue(persistence.limits().isEmpty())
        }

    @Test
    fun `upsertLimits maps every row to an entity in order`() =
        runBlocking {
            val manual = AppLimitOverride(uid = 10_001, category = "DOWNLOAD", maxConns = 4, updatedAt = 99L)
            val auto =
                AppLimitOverride(
                    uid = 10_002,
                    category = null,
                    maxConns = -1,
                    source = AppLimitOverride.SOURCE_AUTO,
                    updatedAt = 100L,
                )

            persistence.upsertLimits(listOf(manual, auto))

            assertEquals(
                listOf(
                    AppLimitEntity(
                        uid = 10_001,
                        category = "DOWNLOAD",
                        maxConns = 4,
                        source = "MANUAL",
                        updatedAt = 99L,
                    ),
                    AppLimitEntity(
                        uid = 10_002,
                        category = null,
                        maxConns = -1,
                        source = "AUTO",
                        updatedAt = 100L,
                    ),
                ),
                dao.upsertLimitsCalls.single(),
            )
            assertEquals("AUTO", dao.upsertLimitsCalls.single()[1].source)
        }

    @Test
    fun `upsertLimits forwards an empty batch`() =
        runBlocking {
            persistence.upsertLimits(emptyList())

            assertEquals(listOf(emptyList<AppLimitEntity>()), dao.upsertLimitsCalls)
        }

    @Test
    fun `deleteLimits forwards the uid list verbatim`() =
        runBlocking {
            persistence.deleteLimits(listOf(42, 7, 42))

            assertEquals(listOf(listOf(42, 7, 42)), dao.deleteLimitsCalls)
        }

    @Test
    fun `deleteLimits forwards an empty list`() =
        runBlocking {
            persistence.deleteLimits(emptyList())

            assertEquals(listOf(emptyList<Int>()), dao.deleteLimitsCalls)
        }
}
