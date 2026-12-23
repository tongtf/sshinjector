package cn.srv0.sshinjector.vpn

import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.WhitelistApp
import cn.srv0.sshinjector.domain.repository.ServerStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 开机自启前的 lastServerId 校验 (纯策略护栏)。
 *
 * BootReceiver 的"清记录 + 跳过自连"由本策略决定; 真正的 I/O (读 lastServerId、按 id 单查、
 * 清记录、启动服务) 需要 Android runtime, JVM 单测覆盖不到 —— 本文件只锁决策本身
 * (含查询次数: 开机校验只允许一次 getServerById, 绝不读全表):
 * - 没有记录 → NoOp (**不写盘**);
 * - 0/负数脏值 → Clear (不自连, 自愈成"无记录");
 * - id 存在 → Keep (原行为);
 * - id 不存在 → Clear (清一次后不再重复失败), 且绝不进入自连分支;
 * - **只判存在性**: id 被新服务器复用时照样 Keep。
 */
class LastServerBootstrapTest {
    @Test
    fun `null id is a no-op`() {
        assertEquals(
            "没有记录时不自连",
            LastServerResolution.NoOp,
            resolveLastServerId(null, emptySet()),
        )
        assertEquals(
            "没有记录时与服务列表无关",
            LastServerResolution.NoOp,
            resolveLastServerId(null, setOf(1L, 2L)),
        )
    }

    @Test
    fun `no-op carries no id to clear (caller performs no write)`() {
        val resolution = resolveLastServerId(null, setOf(1L))
        assertSame("NoOp 必须是单例对象", LastServerResolution.NoOp, resolution)
        assertNull(
            "NoOp 不得携带要清除的 id (只有 Clear 才写盘)",
            (resolution as? LastServerResolution.Clear)?.staleId,
        )
    }

    @Test
    fun `zero id is cleared without connecting`() {
        assertEquals(
            "0 不是合法服务器 id: 清脏值, 不自连",
            LastServerResolution.Clear(0L),
            resolveLastServerId(0L, setOf(1L, 2L)),
        )
    }

    @Test
    fun `negative id is cleared without connecting`() {
        assertEquals(
            "负数不是合法服务器 id: 清脏值, 不自连",
            LastServerResolution.Clear(-7L),
            resolveLastServerId(-7L, emptySet()),
        )
    }

    @Test
    fun `existing id is kept`() {
        assertEquals(
            "存在的 id 必须保持原行为",
            LastServerResolution.Keep(7L),
            resolveLastServerId(7L, setOf(3L, 7L, 9L)),
        )
    }

    @Test
    fun `missing id is cleared and skipped`() {
        val resolution = resolveLastServerId(7L, setOf(3L, 9L))
        assertEquals("悬空 id 必须被清除", LastServerResolution.Clear(7L), resolution)
        assertFalse("悬空 id 绝不能进入自连分支", resolution is LastServerResolution.Keep)
    }

    @Test
    fun `empty server list clears a positive id`() {
        assertEquals(
            "一台服务器都没有时, 任何正 id 都是悬空的",
            LastServerResolution.Clear(7L),
            resolveLastServerId(7L, emptySet()),
        )
    }

    @Test
    fun `reused id is kept because only existence matters`() {
        // 删除后 id 可能被新服务器复用: 策略只判存在性, 不关心它现在属于哪一台。
        assertEquals(
            "id 存在就 Keep, 不管是否被复用",
            LastServerResolution.Keep(7L),
            resolveLastServerId(7L, setOf(7L)),
        )
    }

    @Test
    fun `other ids in the set never keep a missing id`() {
        assertEquals(
            "集合里有别的 id 不代表 7 存在",
            LastServerResolution.Clear(7L),
            resolveLastServerId(7L, setOf(1L, 2L, 3L, 70L, 700L)),
        )
    }

    @Test
    fun `positive id is kept exactly when it exists`() {
        val existing = setOf(2L, 4L, 8L)
        (1L..10L).forEach { id ->
            val resolution = resolveLastServerId(id, existing)
            if (id in existing) {
                assertEquals("id=$id 存在时必须 Keep", LastServerResolution.Keep(id), resolution)
            } else {
                assertEquals("id=$id 不存在时必须 Clear", LastServerResolution.Clear(id), resolution)
            }
        }
    }

    @Test
    fun `boot validates a dangling id with a single lookup`() =
        runBlocking {
            val store = RecordingServerStore(listOf(server(1L), server(2L)))

            assertEquals(LastServerResolution.Clear(7L), resolveLastServerById(7L, store))
            assertEquals("悬空 id 只查一次, 且绝不读全表", listOf("getServerById(7)"), store.calls())
        }

    @Test
    fun `boot keeps an existing id with a single lookup`() =
        runBlocking {
            val store = RecordingServerStore(listOf(server(7L), server(8L)))

            assertEquals(LastServerResolution.Keep(7L), resolveLastServerById(7L, store))
            assertEquals("存在性只判一次, 不需要整表", listOf("getServerById(7)"), store.calls())
        }

    @Test
    fun `boot never touches the store for a missing or dirty id`() =
        runBlocking {
            val store = RecordingServerStore(listOf(server(1L)))

            assertEquals(LastServerResolution.NoOp, resolveLastServerById(null, store))
            assertEquals(LastServerResolution.Clear(0L), resolveLastServerById(0L, store))
            assertEquals(LastServerResolution.Clear(-7L), resolveLastServerById(-7L, store))
            assertTrue("null/非正数不得查库: ${store.calls()}", store.calls().isEmpty())
        }

    private fun server(id: Long) =
        ServerConfig(
            id = id,
            name = "server-$id",
            host = "10.0.0.$id",
            username = "user",
            keyAlias = "alias-$id",
        )
}

/**
 * 记录调用流水的最小 [ServerStore] 假件: 开机校验只允许 `getServerById`, 一旦有人
 * 退回 `getAllServers` (逐行 Keystore 解密), 流水断言就会红。
 */
private class RecordingServerStore(
    private val servers: List<ServerConfig>,
) : ServerStore {
    private val calls = mutableListOf<String>()

    fun calls(): List<String> = synchronized(calls) { calls.toList() }

    override suspend fun getAllServers(): List<ServerConfig> {
        synchronized(calls) { calls += "getAllServers" }
        return servers
    }

    override suspend fun getServerById(id: Long): ServerConfig? {
        synchronized(calls) { calls += "getServerById($id)" }
        return servers.firstOrNull { it.id == id }
    }

    // 开机校验不使用其余成员, 显式拒绝以暴露误用。
    override val allServersFlow: Flow<List<ServerConfig>> get() = unused()

    override val activeServerFlow: Flow<ServerConfig?> get() = unused()

    override suspend fun saveServerEdit(
        existingId: Long,
        incoming: ServerConfig,
        setAsDefault: Boolean,
    ): Long = unused()

    override suspend fun migrateLegacyPlaintextPasswords(): Int = unused()

    override suspend fun resetHostKeyFingerprint(serverId: Long) = unused()

    override suspend fun deleteServer(id: Long) = unused()

    override suspend fun setActiveServer(id: Long) = unused()

    override suspend fun deactivateAllServers() = unused()

    override val enabledWhitelistFlow: Flow<List<WhitelistApp>> get() = unused()

    override suspend fun addToWhitelist(app: WhitelistApp) = unused()

    override suspend fun removeFromWhitelist(packageName: String) = unused()

    override suspend fun setWhitelistPackages(
        apps: List<WhitelistApp>,
        enabled: Boolean,
    ) = unused()

    override suspend fun getEnabledPackageNames(): List<String> = unused()
}

private fun unused(): Nothing = error("member not used by boot validation")
