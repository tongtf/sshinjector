package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.WhitelistApp
import cn.srv0.sshinjector.domain.repository.LastServerStore
import cn.srv0.sshinjector.domain.repository.ServerStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [ServerDeleter] 的编排语义: 提升默认 / 清 lastServerId / 串行化 / 失败传播。
 *
 * 提升规则本身由 `ServerDeletionPlanTest` 覆盖; 这里锁的是"到底碰不碰两个 store、按什么顺序碰"。
 * 全部用虚拟时间 + 手写假件: 唯一的真实等待点是 `readGate` (CompletableDeferred), 没有 sleep。
 */
class ServerDeleterTest {
    @Test
    fun `deleting a non last server neither promotes nor clears`() =
        runTest {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)

            ServerDeleter(servers, last).delete(2)

            assertEquals(
                "只读被删行 + 全量行, 然后删行; 不提升也不错清 last",
                listOf("getServerById(2)", "getAllServers", "deleteServer(2)"),
                log.snapshot(),
            )
            assertEquals(listOf(1L), servers.ids())
            assertEquals("lastServerId 仍指向存活的 1", 1L, last.state.value)
        }

    @Test
    fun `deleting the active and last server promotes exactly once then clears`() =
        runTest {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)

            ServerDeleter(servers, last).delete(1)

            // 顺序按当前实现锁定: 删行 → 提升 → 清 last。
            // (KDoc 第 22 行写的是"提升默认 → 删行", 与实现对不上, 见交付报告。)
            assertEquals(
                listOf(
                    "getServerById(1)",
                    "getAllServers",
                    "deleteServer(1)",
                    "setActiveServer(2)",
                    "clearLastServerId",
                ),
                log.snapshot(),
            )
            assertEquals("提升恰好一次", 1, log.snapshot().count { it.startsWith("setActiveServer") })
            assertEquals(listOf(2L), servers.ids())
            assertTrue(servers.current().single().isActive)
            assertNull("被删的 lastServerId 必须清掉", last.state.value)
        }

    @Test
    fun `deleting the last server keeps an existing default but still clears last id`() =
        runTest {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(2L, log)

            ServerDeleter(servers, last).delete(2)

            assertEquals(
                listOf("getServerById(2)", "getAllServers", "deleteServer(2)", "clearLastServerId"),
                log.snapshot(),
            )
            assertTrue("已有默认服务器, 不得改选", servers.current().single().isActive)
            assertNull(last.state.value)
        }

    @Test
    fun `deleting the only server clears last id without promoting`() =
        runTest {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(7, active = true)), log)
            val last = FakeLastServerStore(7L, log)

            ServerDeleter(servers, last).delete(7)

            assertEquals(
                listOf("getServerById(7)", "getAllServers", "deleteServer(7)", "clearLastServerId"),
                log.snapshot(),
            )
            assertEquals(emptyList<ServerConfig>(), servers.current())
            assertNull(last.state.value)
        }

    @Test
    fun `concurrent deletes cannot interleave their read modify write`() =
        runTest {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2), server(3)), log)
            val last = FakeLastServerStore(1L, log)
            val deleter = ServerDeleter(servers, last)
            val gate = CompletableDeferred<Unit>()
            servers.readGate = gate

            val first = launch { deleter.delete(1) }
            servers.readGateReached.await()
            val second = launch { deleter.delete(2) }
            // 让第二条真正开始执行 (它最多只能走到等锁那一步)。
            yield()

            // 第一条持锁挂在闸上: 正确实现下第二条一行都写不进 store (完整流水见下一条断言)。
            assertEquals(listOf("getServerById(1)"), log.snapshot())
            assertFalse(second.isCompleted)

            gate.complete(Unit)
            first.join()
            second.join()

            // 第二条的读-改-写整体排在第一条之后: 它读到的是删除后的 [2(已提升), 3]。
            // 无锁时两条会交错, 第二条可能拿着先删前的快照去提升一个即将被删的 id。
            assertEquals(
                listOf(
                    "getServerById(1)",
                    "getAllServers",
                    "deleteServer(1)",
                    "setActiveServer(2)",
                    "clearLastServerId",
                    "getServerById(2)",
                    "getAllServers",
                    "deleteServer(2)",
                    "setActiveServer(3)",
                ),
                log.snapshot(),
            )
            assertEquals(listOf(3L), servers.ids())
            assertTrue(servers.current().single().isActive)
            assertNull(last.state.value)
        }

    @Test
    fun `delete failure propagates and skips promotion and last id clear`() =
        runTest {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)
            val deleter = ServerDeleter(servers, last)
            val boom = IllegalStateException("delete boom")
            servers.failOnDelete = boom

            try {
                deleter.delete(1)
                fail("deleteServer 抛异常必须原样传播")
            } catch (expected: IllegalStateException) {
                assertEquals(boom.message, expected.message)
            }

            assertEquals(
                listOf("getServerById(1)", "getAllServers", "deleteServer(1)"),
                log.snapshot(),
            )
            assertEquals("行还在", listOf(1L, 2L), servers.ids())
            assertEquals("异常后不得清 last id", 1L, last.state.value)

            // 锁必须已释放: 去掉故障后同一条删除照常完成。
            servers.failOnDelete = null
            deleter.delete(1)
            assertEquals(listOf(2L), servers.ids())
            assertNull(last.state.value)
        }

    @Test
    fun `promotion failure propagates after the row is deleted and skips last id clear`() =
        runTest {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)
            val deleter = ServerDeleter(servers, last)
            val boom = IllegalStateException("promote boom")
            servers.failOnSetActive = boom

            try {
                deleter.delete(1)
                fail("setActiveServer 抛异常必须原样传播")
            } catch (expected: IllegalStateException) {
                assertEquals(boom.message, expected.message)
            }

            // 行已删 (deleteServer 在前), 提升失败 → 清 last 被跳过 → lastServerId 指向不存在的 1。
            assertEquals(listOf(2L), servers.ids())
            assertFalse(log.snapshot().contains("clearLastServerId"))
            assertEquals(1L, last.state.value)
        }

    private fun server(
        id: Long,
        active: Boolean = false,
    ) = ServerConfig(
        id = id,
        name = "server-$id",
        host = "10.0.0.$id",
        username = "user",
        keyAlias = "alias-$id",
        isActive = active,
    )
}

/** 两个假 store 共用的调用流水: 跨 store 的相对顺序也要能断言 (调用发生在 IO 线程, 必须加锁)。 */
private class OpLog {
    private val lock = Any()
    private val ops = mutableListOf<String>()

    fun record(op: String) {
        synchronized(lock) { ops += op }
    }

    fun snapshot(): List<String> = synchronized(lock) { ops.toList() }
}

/**
 * 手写的 [ServerStore] 假件: 只实现 [ServerDeleter] 用到的成员。
 *
 * - [readGate] 非空时 `getServerById` 先完成 [readGateReached] 再等闸, 让测试能在
 *   "第一条删除持锁暂停"的精确时刻启动第二条;
 * - [failOnDelete] / [failOnSetActive] 在对应步骤注入异常。
 */
private class FakeServerStore(
    initial: List<ServerConfig>,
    private val log: OpLog,
) : ServerStore {
    private val state = MutableStateFlow(initial)

    var readGate: CompletableDeferred<Unit>? = null
    val readGateReached = CompletableDeferred<Unit>()
    var failOnDelete: RuntimeException? = null
    var failOnSetActive: RuntimeException? = null

    fun current(): List<ServerConfig> = state.value

    fun ids(): List<Long> = state.value.map { it.id }

    override suspend fun getServerById(id: Long): ServerConfig? {
        log.record("getServerById($id)")
        readGate?.let { gate ->
            readGateReached.complete(Unit)
            gate.await()
        }
        return state.value.firstOrNull { it.id == id }
    }

    override suspend fun getAllServers(): List<ServerConfig> {
        log.record("getAllServers")
        return state.value
    }

    override suspend fun deleteServer(id: Long) {
        log.record("deleteServer($id)")
        failOnDelete?.let { throw it }
        state.value = state.value.filterNot { it.id == id }
    }

    override suspend fun setActiveServer(id: Long) {
        log.record("setActiveServer($id)")
        failOnSetActive?.let { throw it }
        state.value = state.value.map { it.copy(isActive = it.id == id) }
    }

    // ServerDeleter 不使用其余成员, 显式拒绝以暴露误用。
    override val allServersFlow: Flow<List<ServerConfig>>
        get() = unused()

    override val activeServerFlow: Flow<ServerConfig?>
        get() = unused()

    override suspend fun saveServerEdit(
        existingId: Long,
        incoming: ServerConfig,
        setAsDefault: Boolean,
    ): Long = unused()

    override suspend fun migrateLegacyPlaintextPasswords(): Int = unused()

    override suspend fun resetHostKeyFingerprint(serverId: Long) = unused()

    override suspend fun deactivateAllServers() = unused()

    override val enabledWhitelistFlow: Flow<List<WhitelistApp>>
        get() = unused()

    override suspend fun addToWhitelist(app: WhitelistApp) = unused()

    override suspend fun removeFromWhitelist(packageName: String) = unused()

    override suspend fun setWhitelistPackages(
        apps: List<WhitelistApp>,
        enabled: Boolean,
    ) = unused()

    override suspend fun getEnabledPackageNames(): List<String> = unused()
}

/** 手写的 [LastServerStore] 假件: StateFlow 承载当前值, 写操作进共享流水。 */
private class FakeLastServerStore(
    initial: Long?,
    private val log: OpLog,
) : LastServerStore {
    val state = MutableStateFlow(initial)

    override val lastServerId: Flow<Long?> = state

    override suspend fun setLastServerId(id: Long) {
        log.record("setLastServerId($id)")
        state.value = id
    }

    override suspend fun clearLastServerId() {
        log.record("clearLastServerId")
        state.value = null
    }
}

private fun unused(): Nothing = error("fake store member not used by ServerDeleter")
