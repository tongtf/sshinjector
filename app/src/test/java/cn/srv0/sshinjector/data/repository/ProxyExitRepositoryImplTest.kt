package cn.srv0.sshinjector.data.repository

import cn.srv0.sshinjector.data.local.dao.ProxyExitDao
import cn.srv0.sshinjector.data.local.entity.ProxyExitEntity
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.repository.ProxyExitStore
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Date
import kotlin.time.Duration.Companion.seconds

/**
 * [ProxyExitRepositoryImpl] 的端口 ↔ DAO 映射与委托契约 (B7 测试补强)。
 *
 * 手写假 [ProxyExitDao], 不起 Room / Android framework, 不 sleep:
 * - entity → domain 全字段映射, DAO 顺序原样保持;
 * - `getEnabled` 只发一次查询并原样映射;
 * - `create` / `rename` / `setEnabled` / `delete` 的实参、返回值, 以及"没有多余 DAO 调用";
 * - 陈旧 id 必须变成 `Result.failure` + 一条 WARNING (旧实现的静默成功是回归点);
 * - `countRulesReferencing` 的文本级计数语义。
 *
 * 不测 SQL 语义 (唯一索引 / 外键级联 / ORDER BY): 那些由真实 Room 的 instrumented 回归负责,
 * 这里只锁仓储层的映射与委托。
 */
class ProxyExitRepositoryImplTest {
    /** 记录每次调用的实参并返回预置结果; 不模拟任何数据库行为。 */
    private class FakeProxyExitDao : ProxyExitDao {
        data class RenameCall(
            val id: Long,
            val name: String,
            val updatedAt: Date,
        )

        data class SetEnabledCall(
            val id: Long,
            val enabled: Boolean,
            val updatedAt: Date,
        )

        val calls = mutableListOf<String>()
        val insertCalls = mutableListOf<ProxyExitEntity>()
        val renameCalls = mutableListOf<RenameCall>()
        val setEnabledCalls = mutableListOf<SetEnabledCall>()
        val deleteCalls = mutableListOf<Long>()
        val getByNameCalls = mutableListOf<String>()

        var observeAllResult: List<ProxyExitEntity> = emptyList()
        var getEnabledBlockingResult: List<ProxyExitEntity> = emptyList()
        var getByNameResult: ProxyExitEntity? = null
        var insertResult: Long = 1L
        var insertFailure: Throwable? = null
        var renameResult: Int = 1
        var setEnabledResult: Int = 1
        var deleteResult: Int = 1

        override suspend fun insert(exit: ProxyExitEntity): Long {
            calls += "insert"
            insertCalls += exit
            insertFailure?.let { throw it }
            return insertResult
        }

        override suspend fun update(exit: ProxyExitEntity): Int {
            calls += "update"
            return 0
        }

        override suspend fun rename(
            id: Long,
            name: String,
            updatedAt: Date,
        ): Int {
            calls += "rename"
            renameCalls += RenameCall(id, name, updatedAt)
            return renameResult
        }

        override suspend fun delete(id: Long): Int {
            calls += "delete"
            deleteCalls += id
            return deleteResult
        }

        override fun observeAll(): Flow<List<ProxyExitEntity>> {
            calls += "observeAll"
            // 冷流: 收集时才读当前值, 方便用例在构造 repository 之后再设置结果。
            return flow { emit(observeAllResult) }
        }

        override suspend fun getAllBlocking(): List<ProxyExitEntity> {
            calls += "getAllBlocking"
            return emptyList()
        }

        override suspend fun getEnabledBlocking(): List<ProxyExitEntity> {
            calls += "getEnabledBlocking"
            return getEnabledBlockingResult
        }

        override suspend fun getByName(name: String): ProxyExitEntity? {
            calls += "getByName"
            getByNameCalls += name
            return getByNameResult
        }

        override suspend fun setEnabled(
            id: Long,
            enabled: Boolean,
            updatedAt: Date,
        ): Int {
            calls += "setEnabled"
            setEnabledCalls += SetEnabledCall(id, enabled, updatedAt)
            return setEnabledResult
        }

        override suspend fun setPriority(
            id: Long,
            priority: Int,
            updatedAt: Date,
        ): Int {
            calls += "setPriority"
            return 0
        }
    }

    private lateinit var dao: FakeProxyExitDao
    private lateinit var repository: ProxyExitRepositoryImpl

    @Before
    fun setUp() {
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
        dao = FakeProxyExitDao()
        repository = ProxyExitRepositoryImpl(dao)
        // allExitsFlow 在构造期就订阅了 observeAll; 后续用例只看操作本身的调用。
        dao.calls.clear()
    }

    @After
    fun tearDown() {
        AppLogHub.clearLogs()
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    private fun entity(
        id: Long = 1L,
        name: String = "hk",
        serverId: Long = 2L,
        enabled: Boolean = true,
        priority: Int = 100,
    ) = ProxyExitEntity(
        id = id,
        name = name,
        serverId = serverId,
        enabled = enabled,
        priority = priority,
        createdAt = Date(1_000L),
        updatedAt = Date(2_000L),
    )

    private fun logs() = AppLogHub.logFlow.replayCache

    @Test
    fun `allExitsFlow maps every domain field from the entity`() =
        runTest(timeout = 30.seconds) {
            dao.observeAllResult =
                listOf(
                    ProxyExitEntity(
                        id = 42L,
                        name = "hk",
                        serverId = 7L,
                        enabled = false,
                        priority = 3,
                        createdAt = Date(111L),
                        updatedAt = Date(222L),
                    ),
                )

            val exit = repository.allExitsFlow.first().single()

            assertEquals(42L, exit.id)
            assertEquals("hk", exit.name)
            assertEquals(7L, exit.serverId)
            assertFalse(exit.enabled)
            assertEquals(3, exit.priority)
        }

    @Test
    fun `allExitsFlow preserves DAO order and maps an empty table`() =
        runTest(timeout = 30.seconds) {
            dao.observeAllResult =
                listOf(
                    entity(id = 1L, name = "b-second", priority = 10),
                    entity(id = 2L, name = "a-first", priority = 20),
                )

            val exits = repository.allExitsFlow.first()

            assertEquals(listOf("b-second", "a-first"), exits.map { it.name })
            assertEquals(listOf(10, 20), exits.map { it.priority })

            dao.observeAllResult = emptyList()
            assertTrue(repository.allExitsFlow.first().isEmpty())
        }

    @Test
    fun `getEnabled maps the query rows in order and makes exactly one call`() =
        runTest(timeout = 30.seconds) {
            dao.getEnabledBlockingResult =
                listOf(
                    entity(id = 3L, name = "jp", serverId = 9L, priority = 1),
                    entity(id = 4L, name = "us", serverId = 8L, priority = 2),
                )

            val exits = repository.getEnabled()

            assertEquals(
                listOf(
                    ProxyExit(id = 3L, name = "jp", serverId = 9L, enabled = true, priority = 1),
                    ProxyExit(id = 4L, name = "us", serverId = 8L, enabled = true, priority = 2),
                ),
                exits,
            )
            assertEquals(listOf("getEnabledBlocking"), dao.calls)
        }

    @Test
    fun `getEnabled maps an empty table to an empty list`() =
        runTest(timeout = 30.seconds) {
            assertTrue(repository.getEnabled().isEmpty())
            assertEquals(listOf("getEnabledBlocking"), dao.calls)
        }

    @Test
    fun `create normalizes the name and stamps one timestamp with the default priority`() =
        runTest(timeout = 30.seconds) {
            dao.insertResult = 9L

            val result = repository.create("  HK  ", serverId = 5L)

            assertEquals(9L, result.getOrNull())
            val inserted = dao.insertCalls.single()
            assertEquals("hk", inserted.name)
            assertEquals(5L, inserted.serverId)
            assertEquals(ProxyExitStore.DEFAULT_PRIORITY, inserted.priority)
            assertSame("createdAt 与 updatedAt 必须是同一个 now", inserted.createdAt, inserted.updatedAt)
            assertEquals(listOf("insert"), dao.calls)
        }

    @Test
    fun `create forwards an explicit priority and returns the DAO id`() =
        runTest(timeout = 30.seconds) {
            dao.insertResult = 77L

            val result = repository.create("jp", 2L, priority = 7)

            assertEquals(77L, result.getOrNull())
            assertEquals(7, dao.insertCalls.single().priority)
            assertEquals(listOf("insert"), dao.calls)
        }

    @Test
    fun `create rejects reserved blank and malformed names without touching the DAO`() =
        runTest(timeout = 30.seconds) {
            val reserved = repository.create("default", 1L)
            val blank = repository.create("   ", 1L)
            val malformed = repository.create("hk hk", 1L)

            assertTrue(reserved.isFailure)
            assertTrue(reserved.exceptionOrNull() is IllegalArgumentException)
            assertEquals("出口名非法", reserved.exceptionOrNull()?.message)
            assertTrue(blank.isFailure)
            assertTrue(malformed.isFailure)
            assertTrue(dao.calls.isEmpty())
        }

    @Test
    fun `create translates a DAO abort into a Result failure`() =
        runTest(timeout = 30.seconds) {
            val abort = IllegalStateException("UNIQUE constraint failed: proxy_exits.name")
            dao.insertFailure = abort

            val result = repository.create("hk", 1L)

            assertTrue(result.isFailure)
            assertSame("异常必须原样交给 UI, 不能静默吞掉", abort, result.exceptionOrNull())
            assertEquals(listOf("insert"), dao.calls)
        }

    @Test
    fun `create rethrows cancellation instead of folding it into Result`() =
        runTest(timeout = 30.seconds) {
            dao.insertFailure = CancellationException("cancelled")

            var thrown: CancellationException? = null
            try {
                repository.create("hk", 1L)
            } catch (e: CancellationException) {
                thrown = e
            }

            assertEquals("cancelled", thrown?.message)
            assertEquals(1, dao.insertCalls.size)
        }

    @Test
    fun `rename normalizes and issues exactly getByName plus the targeted update`() =
        runTest(timeout = 30.seconds) {
            val before = System.currentTimeMillis()
            val result = repository.rename(7L, "  HK  ")
            val after = System.currentTimeMillis()

            assertTrue(result.isSuccess)
            assertEquals(listOf("getByName", "rename"), dao.calls)
            assertEquals(listOf("hk"), dao.getByNameCalls)
            val call = dao.renameCalls.single()
            assertEquals(7L, call.id)
            assertEquals("hk", call.name)
            assertTrue("updatedAt 应是本次写入的时间", call.updatedAt.time in before..after)
        }

    @Test
    fun `rename rejects a name owned by another exit before updating`() =
        runTest(timeout = 30.seconds) {
            dao.getByNameResult = entity(id = 2L, name = "hk")

            val result = repository.rename(7L, "hk")

            assertTrue(result.isFailure)
            assertEquals("出口名已存在", result.exceptionOrNull()?.message)
            assertEquals(listOf("getByName"), dao.calls)
        }

    @Test
    fun `rename allows keeping the same name on the same id`() =
        runTest(timeout = 30.seconds) {
            dao.getByNameResult = entity(id = 7L, name = "hk")

            val result = repository.rename(7L, "hk")

            assertTrue(result.isSuccess)
            assertEquals(listOf("getByName", "rename"), dao.calls)
        }

    @Test
    fun `rename fails when the row disappeared`() =
        runTest(timeout = 30.seconds) {
            dao.renameResult = 0

            val result = repository.rename(7L, "hk")

            assertTrue(result.isFailure)
            assertEquals("出口不存在", result.exceptionOrNull()?.message)
        }

    @Test
    fun `rename rejects an illegal name without touching the DAO`() =
        runTest(timeout = 30.seconds) {
            val result = repository.rename(7L, "hk!")

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
            assertTrue(dao.calls.isEmpty())
        }

    @Test
    fun `setEnabled forwards id flag and timestamp and logs nothing on success`() =
        runTest(timeout = 30.seconds) {
            val before = System.currentTimeMillis()
            val result = repository.setEnabled(7L, false)
            val after = System.currentTimeMillis()

            assertTrue(result.isSuccess)
            val call = dao.setEnabledCalls.single()
            assertEquals(7L, call.id)
            assertFalse(call.enabled)
            assertTrue("updatedAt 应是本次写入的时间", call.updatedAt.time in before..after)
            assertEquals(listOf("setEnabled"), dao.calls)
            assertTrue("成功路径不写故障日志", logs().isEmpty())
        }

    @Test
    fun `setEnabled reports a stale id as one warning`() =
        runTest(timeout = 30.seconds) {
            dao.setEnabledResult = 0

            val result = repository.setEnabled(7L, true)

            assertTrue(result.isFailure)
            assertEquals("出口不存在", result.exceptionOrNull()?.message)
            val line = logs().single()
            assertEquals(LogLevel.WARNING, line.level)
            assertTrue(line.message.startsWith("出口启用/禁用失败 · id=7"))
        }

    @Test
    fun `repeated setEnabled failures share one throttle window across ids`() =
        runTest(timeout = 30.seconds) {
            dao.setEnabledResult = 0

            repository.setEnabled(7L, true)
            repository.setEnabled(8L, false)

            assertEquals("节流键必须是静态前缀, 不能把 id 拼进键", 1, logs().size)
            assertTrue(logs().single().message.startsWith("出口启用/禁用失败 · id=7"))
        }

    @Test
    fun `delete forwards the id and logs nothing on success`() =
        runTest(timeout = 30.seconds) {
            val result = repository.delete(7L)

            assertTrue(result.isSuccess)
            assertEquals(listOf(7L), dao.deleteCalls)
            assertEquals(listOf("delete"), dao.calls)
            assertTrue("成功路径不写故障日志", logs().isEmpty())
        }

    @Test
    fun `delete reports a stale id as one warning`() =
        runTest(timeout = 30.seconds) {
            dao.deleteResult = 0

            val result = repository.delete(9L)

            assertTrue(result.isFailure)
            assertEquals("出口不存在", result.exceptionOrNull()?.message)
            val line = logs().single()
            assertEquals(LogLevel.WARNING, line.level)
            assertTrue(line.message.startsWith("出口删除失败 · id=9"))
        }

    @Test
    fun `countRulesReferencing returns zero for empty or blank rules`() {
        assertEquals(0, ProxyExitStore.countRulesReferencing("", "hk"))
        assertEquals(0, ProxyExitStore.countRulesReferencing("   \n\t\n", "hk"))
    }

    @Test
    fun `countRulesReferencing matches the exact exit name on the arrow right side`() {
        val rules =
            """
            example.com -> hk
            example.com -> jp
            """.trimIndent()

        assertEquals(1, ProxyExitStore.countRulesReferencing(rules, "hk"))
        assertEquals(1, ProxyExitStore.countRulesReferencing(rules, " HK "))
        assertEquals(0, ProxyExitStore.countRulesReferencing(rules, "us"))
    }

    @Test
    fun `countRulesReferencing counts exception style and subdomain left sides`() {
        val rules =
            """
            @@||ads.example.com^ -> hk
            *.example.com -> hk
            deep.a.example.com -> hk
            """.trimIndent()

        assertEquals(
            "只看 -> 右侧的出口名, 左侧形态不参与判定",
            3,
            ProxyExitStore.countRulesReferencing(rules, "hk"),
        )
    }

    @Test
    fun `countRulesReferencing counts app rules like any other left side`() {
        val rules =
            """
            app:com.example.mail -> hk
            com.example.mail -> jp
            """.trimIndent()

        assertEquals(1, ProxyExitStore.countRulesReferencing(rules, "hk"))
    }

    @Test
    fun `countRulesReferencing counts lines not occurrences and requires the whole right side`() {
        val rules =
            """
            a.example.com -> hk
            b.example.com -> hk
            c.example.com -> hk -> hk
            -> hk
            """.trimIndent()

        assertEquals(
            "两行命中; 右侧不是恰好 hk 的行与箭头在行首的行都不算",
            2,
            ProxyExitStore.countRulesReferencing(rules, "hk"),
        )
    }

    @Test
    fun `countRulesReferencing ignores comments blank lines and blank exit names`() {
        val rules =
            """
            # x -> hk

            y.example.com -> hk   # 保留
            """.trimIndent()

        assertEquals(1, ProxyExitStore.countRulesReferencing(rules, "hk"))
        assertEquals(0, ProxyExitStore.countRulesReferencing(rules, "   "))
    }
}
