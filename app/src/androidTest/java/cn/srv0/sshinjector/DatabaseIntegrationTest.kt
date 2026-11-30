package cn.srv0.sshinjector

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.srv0.sshinjector.data.local.dao.ServerDao
import cn.srv0.sshinjector.data.local.database.AppDatabase
import cn.srv0.sshinjector.data.local.entity.ServerEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ServerDao 集成测试 (真机/模拟器)。
 *
 * **CI 只编译 (`assembleDebugAndroidTest`), 发版前手动跑** —— 本项目 CI 无设备,
 * 这里能保证的只有"能编译且不腐烂"; 真正的 Room 行为验证靠 `connectedDebugAndroidTest`
 * 或发版前手动执行 (README / 质量加固计划 §7.3)。
 *
 * 纪律: 主键一律使用 `insert()` 的**返回值**, 不依赖实体上未回写的自增 id
 * (`ServerEntity.id` 在 insert 后仍是 0); 清理用同一个返回值删除。
 */
@RunWith(AndroidJUnit4::class)
class DatabaseIntegrationTest {
    private lateinit var db: AppDatabase
    private lateinit var serverDao: ServerDao

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db =
            Room
                .inMemoryDatabaseBuilder(context, AppDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        serverDao = db.serverDao()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun `test server CRUD`() =
        runBlocking {
            // Create
            val server =
                ServerEntity(
                    name = "Test Server",
                    host = "example.com",
                    port = 22,
                    username = "user",
                    keyAlias = "test_key",
                    isActive = false,
                )
            val id1 = serverDao.insert(server)
            assertTrue(id1 > 0)

            // Read
            val loaded = serverDao.getByIdBlocking(id1)
            assertNotNull(loaded)
            assertEquals("Test Server", loaded?.name)
            assertEquals("example.com", loaded?.host)

            // Update
            val updated = loaded!!.copy(name = "Updated Server")
            serverDao.update(updated)
            val loadedAfterUpdate = serverDao.getByIdBlocking(id1)
            assertEquals("Updated Server", loadedAfterUpdate?.name)

            // Delete —— 用 insert 返回值, 不依赖实体 id
            serverDao.delete(id1)
            val loadedAfterDelete = serverDao.getByIdBlocking(id1)
            assertNull(loadedAfterDelete)
        }

    @Test
    fun `test server list`() =
        runBlocking {
            // Insert multiple servers
            val server1 =
                ServerEntity(name = "Server 1", host = "host1.com", port = 22, username = "user1", keyAlias = "key1")
            val server2 =
                ServerEntity(name = "Server 2", host = "host2.com", port = 22, username = "user2", keyAlias = "key2")
            val id1 = serverDao.insert(server1)
            val id2 = serverDao.insert(server2)

            // Get all
            val servers = serverDao.getAllBlocking()
            assertEquals(2, servers.size)

            // Get active
            assertNull(serverDao.getActiveSync())

            // Cleanup —— 用 insert 返回值
            serverDao.delete(id1)
            serverDao.delete(id2)
            assertEquals(0, serverDao.getAllBlocking().size)
        }

    /**
     * CAS 语义 (ServerRepository 保守密码路径依赖它): 只有密码仍等于读取时的旧值才更新,
     * 否则返回 0 且不动任何列 —— 旧实现无条件 UPDATE 会覆盖用户刚改的新密码。
     */
    @Test
    fun `updatePasswordIfUnchanged only writes when the old value matches`() =
        runBlocking {
            val id =
                serverDao.insert(
                    ServerEntity(
                        name = "CAS",
                        host = "cas.example.com",
                        port = 22,
                        username = "user",
                        keyAlias = "key",
                        password = "old-ciphertext",
                    ),
                )

            // 旧值不匹配 → 0 行受影响, 密码保持原样
            val stale =
                serverDao.updatePasswordIfUnchanged(
                    id = id,
                    expectedOld = "stale-ciphertext",
                    password = "attacker-write",
                )
            assertEquals("旧值不匹配必须拒绝更新", 0, stale)
            assertEquals("old-ciphertext", serverDao.getByIdBlocking(id)?.password)

            // 旧值匹配 → 恰好 1 行
            val applied =
                serverDao.updatePasswordIfUnchanged(
                    id = id,
                    expectedOld = "old-ciphertext",
                    password = "new-ciphertext",
                )
            assertEquals("旧值匹配必须更新一行", 1, applied)
            assertEquals("new-ciphertext", serverDao.getByIdBlocking(id)?.password)
        }

    /**
     * `insertOrUpdateAndActivate` 是 @Transaction: 写入 + 激活必须原子, 且任何时刻
     * `isActive = 1` 的行唯一 (UI 的「设为默认」依赖这条)。
     */
    @Test
    fun `insertOrUpdateAndActivate keeps exactly one active row`() =
        runBlocking {
            val id1 =
                serverDao.insertOrUpdateAndActivate(
                    ServerEntity(name = "A", host = "a.example.com", port = 22, username = "u", keyAlias = "k"),
                    existingId = -1L,
                    activate = true,
                )
            assertTrue(id1 > 0)
            assertEquals("插入并激活后 active 必须是它", id1, serverDao.getActiveSync()?.id)
            assertEquals(1, serverDao.getAllBlocking().count { it.isActive })

            // 再插入一台并激活 → 原 active 必须被同一事务置 0
            val id2 =
                serverDao.insertOrUpdateAndActivate(
                    ServerEntity(name = "B", host = "b.example.com", port = 22, username = "u", keyAlias = "k"),
                    existingId = -1L,
                    activate = true,
                )
            assertEquals(id2, serverDao.getActiveSync()?.id)
            assertEquals("active 行必须唯一", 1, serverDao.getAllBlocking().count { it.isActive })
            assertFalse("旧 active 必须被清除", serverDao.getByIdBlocking(id1)?.isActive ?: true)
        }
}
