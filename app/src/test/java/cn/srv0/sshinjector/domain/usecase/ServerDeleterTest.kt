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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [ServerDeleter] 的编排语义: 提升默认 / 清 lastServerId / 串行化 / 失败传播。
 *
 * 提升规则本身由 `ServerDeletionPlanTest` 覆盖; 这里锁的是"到底碰不碰两个 store、按什么顺序碰"。
 * 全部用虚拟时间 + 手写假件: 唯一的真实等待点是 `readGate` (CompletableDeferred), 没有 sleep。
 */
class ServerDeleterTest {
    @Test
    fun `deleting a non last server neither promotes nor clears`() =
        runTest(timeout = 30.seconds) {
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
        runTest(timeout = 30.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)

            ServerDeleter(servers, last).delete(1)

            // 顺序按实现锁定: 删行 → 提升 → 清 last (清在 finally 里, 提升失败也会执行)。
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
        runTest(timeout = 30.seconds) {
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
        runTest(timeout = 30.seconds) {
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
        runTest(timeout = 30.seconds) {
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
        runTest(timeout = 30.seconds) {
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
    fun `promotion failure propagates but last id is cleared because the row is already gone`() =
        runTest(timeout = 30.seconds) {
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

            // 行已删 (deleteServer 在前): 即使提升失败, finally 也必须清掉指向它的 lastServerId。
            assertEquals(listOf(2L), servers.ids())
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
            assertNull("lastServerId 不能悬空指向已删除的 1", last.state.value)
        }

    @Test
    fun `promotion failure leaves an unrelated last id untouched`() =
        runTest(timeout = 30.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(2L, log)
            val deleter = ServerDeleter(servers, last)
            servers.failOnSetActive = IllegalStateException("promote boom")

            try {
                deleter.delete(1)
                fail("setActiveServer 抛异常必须原样传播")
            } catch (expected: IllegalStateException) {
                assertEquals("promote boom", expected.message)
            }

            // 被删的不是 last (2 仍存在): finally 不得顺手清掉一个仍然有效的 lastServerId。
            assertFalse(log.snapshot().contains("clearLastServerId"))
            assertEquals(2L, last.state.value)
            assertEquals(listOf(2L), servers.ids())
        }

    @Test
    fun `clear failure propagates after promotion and leaves the dangling last id`() =
        runTest(timeout = 30.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)
            val deleter = ServerDeleter(servers, last)
            val boom = IllegalStateException("clear boom")
            last.failOnClear = boom

            try {
                deleter.delete(1)
                fail("clearLastServerId 抛异常必须原样传播")
            } catch (expected: IllegalStateException) {
                assertEquals(boom.message, expected.message)
            }

            // 行已删、提升已完成; 清失败只能让 last 保持悬空 (残余风险, 下一次成功连接会覆盖它)。
            assertEquals(listOf(2L), servers.ids())
            assertTrue("提升在清之前已执行", servers.current().single().isActive)
            assertEquals(1L, last.state.value)

            // 锁必须已释放: 去掉故障后重试同一条删除能补上清理。
            last.failOnClear = null
            deleter.delete(1)
            assertNull(last.state.value)
        }

    @Test
    fun `promotion failure is not masked by a double clear failure and carries it as suppressed`() =
        runTest(timeout = 30.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)
            val deleter = ServerDeleter(servers, last)
            val promoteBoom = IllegalStateException("promote boom")
            val firstClearBoom = IllegalStateException("clear boom 1")
            val retryClearBoom = IllegalStateException("clear boom 2")
            servers.failOnSetActive = promoteBoom
            last.pendingClearFailures.addLast(firstClearBoom)
            last.pendingClearFailures.addLast(retryClearBoom)

            try {
                deleter.delete(1)
                fail("双重失败必须上抛")
            } catch (expected: IllegalStateException) {
                // 主异常优先: 提升失败照常上抛, 清理失败只作 suppressed 附带。
                // withContext 边界会复制异常 (stack-trace recovery), 外层只能按类型/消息断言;
                // suppressed 链由下面的 mergeDeleteFailures 纯函数用例逐层锁死。
                assertEquals(IllegalStateException::class.java, expected.javaClass)
                assertEquals(promoteBoom.message, expected.message)
            }

            assertEquals(
                listOf(
                    "getServerById(1)",
                    "getAllServers",
                    "deleteServer(1)",
                    "setActiveServer(2)",
                    "clearLastServerId",
                    "clearLastServerId",
                ),
                log.snapshot(),
            )
            assertEquals(listOf(2L), servers.ids())
            assertEquals(1L, last.state.value)
        }

    @Test
    fun `mergeDeleteFailures keeps the primary and nests the clear chain`() {
        val promote = IllegalStateException("promote")
        val firstClear = IllegalStateException("clear 1")
        val retryClear = IllegalStateException("clear 2").apply { addSuppressed(firstClear) }

        val merged = mergeDeleteFailures(promote, retryClear)

        assertSame("主异常必须是提升失败", promote, merged)
        assertSame("第二次清理失败挂在主异常下", retryClear, merged?.suppressed?.single())
        assertSame("第一次清理失败挂在第二次之下", firstClear, retryClear.suppressed.single())
    }

    @Test
    fun `mergeDeleteFailures returns clear when there is no primary`() {
        val clear = IllegalStateException("clear only")
        assertSame(clear, mergeDeleteFailures(null, clear))
        assertNull(mergeDeleteFailures(null, null))
    }

    @Test
    fun `mergeDeleteFailures never self suppresses`() {
        val same = IllegalStateException("same")
        assertSame(same, mergeDeleteFailures(same, same))
        assertEquals(0, same.suppressed.size)
    }

    @Test
    fun `clear failure is retried once and the retry succeeds without propagating`() =
        runTest(timeout = 30.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)
            last.pendingClearFailures.addLast(IllegalStateException("clear boom once"))

            ServerDeleter(servers, last).delete(1)

            // 第一次清理失败后必须再试一次 (恰好一次), 成功则不再上抛。
            assertEquals(
                listOf(
                    "getServerById(1)",
                    "getAllServers",
                    "deleteServer(1)",
                    "setActiveServer(2)",
                    "clearLastServerId",
                    "clearLastServerId",
                ),
                log.snapshot(),
            )
            assertNull("重试成功后 lastServerId 必须清掉", last.state.value)
            assertEquals(listOf(2L), servers.ids())
            assertTrue(servers.current().single().isActive)
        }

    @Test
    fun `double clear failure without a primary exception propagates the retry failure`() =
        runTest(timeout = 30.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(2L, log)
            val deleter = ServerDeleter(servers, last)
            val firstClearBoom = IllegalStateException("clear boom 1")
            val retryClearBoom = IllegalStateException("clear boom 2")
            last.pendingClearFailures.addLast(firstClearBoom)
            last.pendingClearFailures.addLast(retryClearBoom)

            try {
                deleter.delete(2)
                fail("两次清理都失败必须上抛")
            } catch (expected: IllegalStateException) {
                assertEquals(IllegalStateException::class.java, expected.javaClass)
                assertEquals(retryClearBoom.message, expected.message)
            }

            assertEquals(
                listOf(
                    "getServerById(2)",
                    "getAllServers",
                    "deleteServer(2)",
                    "clearLastServerId",
                    "clearLastServerId",
                ),
                log.snapshot(),
            )
            assertEquals("两次清理都失败时 last 只能保持悬空 (残余风险)", 2L, last.state.value)
            assertTrue("已有默认服务器, 不得改选", servers.current().single().isActive)

            // 锁必须已释放: 下一次删除重新尝试清理并成功。
            deleter.delete(2)
            assertNull(last.state.value)
        }

    /**
     * 取消回归: 行已删, 提升挂在闸上时取消任务。
     *
     * `finally` 里的清 last 必须照样执行 —— 否则 lastServerId 永久悬空指向已删除的 1
     * (开机自启去连一个不存在的 id)。等待全部有界: 闸由假件确定性放行, 整体由
     * `runTest(timeout = 10.seconds)` 看门狗兜底。
     */
    @Test
    fun `cancelling a delete while promoting still clears the last id`() =
        runTest(timeout = 10.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)
            val deleter = ServerDeleter(servers, last)
            val promotion = CompletableDeferred<Unit>()
            servers.promoteGate = promotion

            val job = launch { deleter.delete(1) }
            servers.promoteGateReached.await()

            job.cancel()
            promotion.complete(Unit)
            job.join()

            assertTrue("任务必须因取消而结束", job.isCancelled)
            assertEquals("删行在提升之前, 取消不能撤回它", listOf(2L), servers.ids())
            assertEquals(
                "提升被中断, 但 finally 里的清理必须留下记录",
                listOf(
                    "getServerById(1)",
                    "getAllServers",
                    "deleteServer(1)",
                    "setActiveServer(2)",
                    "clearLastServerId",
                ),
                log.snapshot(),
            )
            assertNull("lastServerId 指向已删除的 1, 取消也必须清掉", last.state.value)
        }

    /**
     * 取消回归: 清 last 本身挂起 (慢 DataStore 写) 时取消任务。
     *
     * 清理包在 `NonCancellable` 里, 取消既不能跳过它, 也不能在它写完之前结束任务;
     * 闸放开后它必须真正落库 (state 变 null)。
     */
    @Test
    fun `cancelling while clearing the last id cannot skip the clear`() =
        runTest(timeout = 10.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)
            val deleter = ServerDeleter(servers, last)
            val clearGate = CompletableDeferred<Unit>()
            last.clearGate = clearGate

            val job = launch { deleter.delete(1) }
            last.clearGateReached.await()

            job.cancel()
            // 清理在 NonCancellable 里: 闸未放开前它不可能结束, 取消不得把它提前腰斩。
            assertFalse("清 last 被取消跳过 (说明没包 NonCancellable)", job.isCompleted)

            clearGate.complete(Unit)
            job.join()

            assertTrue("任务最终仍是取消态", job.isCancelled)
            assertEquals(listOf(2L), servers.ids())
            assertTrue("提升在清理之前已完成", servers.current().single().isActive)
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
            assertNull("取消不得跳过 NonCancellable 的清理", last.state.value)
        }

    /**
     * 取消回归: 取消路径必须释放 deleteMutex。
     *
     * 锁在 `withLock` 的 finally 里释放; 若取消路径漏放, 第二次删除会永远挂住
     * (由 `runTest` 的 10s 看门狗判失败), 而不是静默成功。
     */
    @Test
    fun `the delete mutex is released after cancellation so the next delete succeeds`() =
        runTest(timeout = 10.seconds) {
            val log = OpLog()
            val servers = FakeServerStore(listOf(server(1, active = true), server(2)), log)
            val last = FakeLastServerStore(1L, log)
            val deleter = ServerDeleter(servers, last)
            val promotion = CompletableDeferred<Unit>()
            servers.promoteGate = promotion

            val cancelled = launch { deleter.delete(1) }
            servers.promoteGateReached.await()
            cancelled.cancel()
            promotion.complete(Unit)
            cancelled.join()
            assertTrue(cancelled.isCancelled)

            // 锁若在取消路径上泄漏, 这里会挂到看门狗超时。
            deleter.delete(2)

            assertEquals(emptyList<Long>(), servers.ids())
            assertEquals(
                "第二次删除完整跑完 (它不提升也不清 last, 因为 1 已删、last 已清)",
                listOf(
                    "getServerById(1)",
                    "getAllServers",
                    "deleteServer(1)",
                    "setActiveServer(2)",
                    "clearLastServerId",
                    "getServerById(2)",
                    "getAllServers",
                    "deleteServer(2)",
                ),
                log.snapshot(),
            )
            assertNull(last.state.value)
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
 * - [promoteGate] 非空时 `setActiveServer` 先完成 [promoteGateReached] 再等闸, 让取消落在
 *   "行已删、提升进行中"的窗口里;
 * - [failOnDelete] / [failOnSetActive] 在对应步骤注入异常。
 */
private class FakeServerStore(
    initial: List<ServerConfig>,
    private val log: OpLog,
) : ServerStore {
    private val state = MutableStateFlow(initial)

    var readGate: CompletableDeferred<Unit>? = null
    val readGateReached = CompletableDeferred<Unit>()
    var promoteGate: CompletableDeferred<Unit>? = null
    val promoteGateReached = CompletableDeferred<Unit>()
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
        promoteGate?.let { gate ->
            promoteGateReached.complete(Unit)
            gate.await()
        }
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

/**
 * 手写的 [LastServerStore] 假件: StateFlow 承载当前值, 写操作进共享流水。
 *
 * [clearGate] 非空时 `clearLastServerId` 先完成 [clearGateReached] 再等闸 (模拟慢 DataStore 写)。
 * [pendingClearFailures] 按**尝试次数**注入失败 (先弹先抛), 用尽后回落到持续失败的 [failOnClear];
 * 两者都在**记录调用之后**抛异常: 失败用例仍能断言"清理被尝试过"的跨 store 顺序。
 */
private class FakeLastServerStore(
    initial: Long?,
    private val log: OpLog,
) : LastServerStore {
    val state = MutableStateFlow(initial)
    var failOnClear: RuntimeException? = null
    val pendingClearFailures = ArrayDeque<RuntimeException>()
    var clearGate: CompletableDeferred<Unit>? = null
    val clearGateReached = CompletableDeferred<Unit>()

    override val lastServerId: Flow<Long?> = state

    override suspend fun setLastServerId(id: Long) {
        log.record("setLastServerId($id)")
        state.value = id
    }

    override suspend fun clearLastServerId() {
        log.record("clearLastServerId")
        clearGate?.let { gate ->
            clearGateReached.complete(Unit)
            gate.await()
        }
        pendingClearFailures.removeFirstOrNull()?.let { throw it }
        failOnClear?.let { throw it }
        state.value = null
    }
}

private fun unused(): Nothing = error("fake store member not used by ServerDeleter")
