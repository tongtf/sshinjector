package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.data.local.dao.ServerDao
import cn.srv0.sshinjector.data.local.dao.WhitelistDao
import cn.srv0.sshinjector.data.local.entity.DnsMode
import cn.srv0.sshinjector.data.local.entity.ServerEntity
import cn.srv0.sshinjector.data.local.entity.WhitelistAppEntity
import cn.srv0.sshinjector.data.remote.ssh.CredentialCrypto
import cn.srv0.sshinjector.data.repository.ServerRepositoryImpl
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.WhitelistApp
import cn.srv0.sshinjector.testing.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.util.Date

/**
 * ServerRepository.saveServerEdit 的凭据加密与不可编辑字段保留契约。
 *
 * 入参为 domain 层 [ServerConfig]（UI 不再接触 Entity）；本测试用真实 Repository +
 * mock DAO/Crypto 锁定行为，含"密码未变则保留原密文字节"这一关键不变量。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerRepositoryTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private lateinit var serverDao: ServerDao
    private lateinit var whitelistDao: WhitelistDao
    private lateinit var credentialCrypto: CredentialCrypto
    private lateinit var repository: ServerRepository

    /** 形态合法的密文 (前缀 + base64 ≥ IV+tag), 供"真密文按字节保留"用例使用。 */
    private val storedCipher: String =
        "enc:v1:" +
            java.util.Base64
                .getEncoder()
                .encodeToString(ByteArray(32))

    @Before
    fun setUp() {
        serverDao = mock()
        whitelistDao = mock()
        credentialCrypto = mock()
        whenever(credentialCrypto.encrypt(any())).thenAnswer { inv ->
            inv.getArgument<String?>(0)?.let { "enc:v1:$it" }
        }
        // 用真实加解密语义模拟: 无前缀 = 明文直通; 前缀但解不开 (非法 base64 / 短于 IV+tag) = null。
        // 这样"前缀却是明文"的用例才能区分"真密文"与"只是长得像密文"。
        whenever(credentialCrypto.decrypt(any())).thenAnswer { inv ->
            val stored = inv.getArgument<String?>(0)
            when {
                stored.isNullOrEmpty() -> stored
                !stored.startsWith("enc:v1:") -> stored
                else ->
                    runCatching {
                        val payload =
                            java.util.Base64
                                .getDecoder()
                                .decode(stored.removePrefix("enc:v1:"))
                        if (payload.size >= 28) "decrypted" else null
                    }.getOrNull()
            }
        }
        // L7: 事务方法在测试里执行真实 DAO 语义, 使 verify(insert/update/setActive) 继续生效;
        // clearFingerprint 参数在同一事务里调用 clearHostKeyFingerprint (与生产实现一致)。
        serverDao.stub {
            onBlocking { insertOrUpdateAndActivate(any(), any(), any(), any()) } doSuspendableAnswer { inv ->
                val server = inv.getArgument<ServerEntity>(0)
                val existingId = inv.getArgument<Long>(1)
                val activate = inv.getArgument<Boolean>(2)
                val clearFingerprint = inv.getArgument<Boolean>(3)
                val id =
                    if (existingId == -1L) {
                        serverDao.insert(server)
                    } else {
                        serverDao.update(server)
                        existingId
                    }
                if (clearFingerprint) {
                    serverDao.clearHostKeyFingerprint(id)
                }
                if (activate) {
                    serverDao.setActive(id)
                }
                id
            }
        }
        repository = ServerRepositoryImpl(serverDao, whitelistDao, credentialCrypto)
    }

    private fun config(
        id: Long = 0,
        name: String = "vps",
        host: String = "example.com",
        password: String? = null,
        hostKeyFingerprint: String? = null,
    ) = ServerConfig(
        id = id,
        name = name,
        host = host,
        username = "root",
        keyAlias = "k",
        password = password,
        hostKeyFingerprint = hostKeyFingerprint,
    )

    @Test
    fun `new server insert encrypts password`() =
        mainRule.runRuleTest {
            whenever(serverDao.insert(any())).thenReturn(1L)

            repository.saveServerEdit(-1L, config(password = "secret"), setAsDefault = false)

            val captor = argumentCaptor<ServerEntity>()
            verify(serverDao).insert(captor.capture())
            assertEquals("enc:v1:secret", captor.firstValue.password)
            assertEquals(false, captor.firstValue.isActive)
        }

    @Test
    fun `edit preserves stored password and uneditable fields`() =
        mainRule.runRuleTest {
            val stored =
                ServerEntity(
                    id = 7,
                    name = "old",
                    host = "a.com",
                    port = 2222,
                    username = "u",
                    keyAlias = "k",
                    keyAlgorithm = "Ed25519",
                    keyPassphrase = "pp-enc",
                    password = storedCipher,
                    hostKeyFingerprint = "SHA256:abc",
                    dnsMode = DnsMode.LOCAL,
                    remoteDnsServer = "1.1.1.1",
                    allowedPackages = "[\"com.a\"]",
                    excludedRoutes = "10.0.0.0/8",
                    createdAt = Date(12345),
                )
            whenever(serverDao.getByIdBlocking(7)).thenReturn(stored)

            repository.saveServerEdit(7, config(id = 7, name = "new name", host = "b.com"), setAsDefault = false)

            val captor = argumentCaptor<ServerEntity>()
            verify(serverDao).update(captor.capture())
            val saved = captor.firstValue
            // 可编辑字段来自 incoming
            assertEquals("new name", saved.name)
            assertEquals("b.com", saved.host)
            // 密码未提供 → 保留原密文（字节稳定）
            assertEquals(storedCipher, saved.password)
            // 不可编辑字段沿用既有值
            assertEquals("Ed25519", saved.keyAlgorithm)
            assertEquals("pp-enc", saved.keyPassphrase)
            // host 变了: 旧指纹不能带到新主机 (否则新主机会被判 CHANGED), 且要显式清 DB
            assertEquals(null, saved.hostKeyFingerprint)
            verify(serverDao).clearHostKeyFingerprint(7)
            assertEquals(DnsMode.LOCAL, saved.dnsMode)
            assertEquals("1.1.1.1", saved.remoteDnsServer)
            assertEquals("[\"com.a\"]", saved.allowedPackages)
            assertEquals("10.0.0.0/8", saved.excludedRoutes)
            assertEquals(Date(12345), saved.createdAt)
        }

    @Test
    fun `edit with unchanged endpoint keeps the stored fingerprint`() =
        mainRule.runRuleTest {
            whenever(serverDao.getByIdBlocking(7)).thenReturn(
                ServerEntity(
                    id = 7,
                    name = "old",
                    host = "a.com",
                    port = 22,
                    username = "u",
                    keyAlias = "k",
                    hostKeyFingerprint = "SHA256:abc",
                ),
            )

            repository.saveServerEdit(7, config(id = 7, name = "new", host = "a.com"), setAsDefault = false)

            val captor = argumentCaptor<ServerEntity>()
            verify(serverDao).update(captor.capture())
            assertEquals("host 未变时必须保留已固定指纹", "SHA256:abc", captor.firstValue.hostKeyFingerprint)
            verify(serverDao, times(0)).clearHostKeyFingerprint(7)
        }

    @Test
    fun `edit with new password encrypts it before update`() =
        mainRule.runRuleTest {
            whenever(serverDao.getByIdBlocking(7)).thenReturn(
                ServerEntity(id = 7, name = "x", host = "h", username = "u", keyAlias = "k", password = "enc:v1:old"),
            )

            repository.saveServerEdit(7, config(id = 7, password = "new-secret"), setAsDefault = false)

            val captor = argumentCaptor<ServerEntity>()
            verify(serverDao).update(captor.capture())
            assertEquals("enc:v1:new-secret", captor.firstValue.password)
        }

    @Test
    fun `setAsDefault activates the saved server`() =
        mainRule.runRuleTest {
            whenever(serverDao.getByIdBlocking(7)).thenReturn(
                ServerEntity(id = 7, name = "x", host = "h", username = "u", keyAlias = "k"),
            )

            repository.saveServerEdit(7, config(id = 7), setAsDefault = true)

            verify(serverDao).setActive(7)
        }

    @Test
    fun `wizard path inserts new server without activating`() =
        mainRule.runRuleTest {
            whenever(serverDao.insert(any())).thenReturn(1L)

            repository.saveServerEdit(-1L, config(name = "wiz", host = "h.com"), setAsDefault = false)

            val captor = argumentCaptor<ServerEntity>()
            verify(serverDao).insert(captor.capture())
            assertEquals("wiz", captor.firstValue.name)
            verify(serverDao, never()).setActive(any())
        }

    @Test
    fun `zero id is treated as a new server insert`() =
        mainRule.runRuleTest {
            whenever(serverDao.insert(any())).thenReturn(1L)

            repository.saveServerEdit(0L, config(password = "secret"), setAsDefault = false)

            verify(serverDao).insert(any())
            verify(serverDao, never()).update(any())
        }

    @Test
    fun `wizard insert keeps the provisioned host key fingerprint`() =
        mainRule.runRuleTest {
            // 向导在 provisioning 成功后把本次 KEX 接受的主机密钥指纹带进 ServerConfig:
            // 新建分支必须原样落库 (mergeForEdit 不参与), 否则首次建隧道又弹确认。
            whenever(serverDao.insert(any())).thenReturn(1L)

            repository.saveServerEdit(-1L, config(hostKeyFingerprint = "SHA256:x"), setAsDefault = false)

            val captor = argumentCaptor<ServerEntity>()
            verify(serverDao).insert(captor.capture())
            assertEquals("SHA256:x", captor.firstValue.hostKeyFingerprint)
            verify(serverDao, never()).clearHostKeyFingerprint(any())
        }

    @Test
    fun `saved host key fingerprint round trips back into the domain config`() =
        mainRule.runRuleTest {
            // 下次连接读的就是这条往返路径: DB 指纹进 ServerConfig → 信任判定 TRUSTED (不弹框)
            whenever(serverDao.getByIdBlocking(7)).thenReturn(
                ServerEntity(
                    id = 7,
                    name = "vps",
                    host = "example.com",
                    username = "root",
                    keyAlias = "k",
                    hostKeyFingerprint = "SHA256:x",
                ),
            )

            val loaded = repository.getServerById(7)

            assertEquals("SHA256:x", loaded?.hostKeyFingerprint)
        }

    @Test
    fun `edit on a concurrently deleted row throws instead of silently succeeding`() =
        mainRule.runRuleTest {
            // I-7/R9: 行已被并发删除 (另一个入口删了服务器) → 不能静默返回 id 让 UI 当成功关页
            whenever(serverDao.getByIdBlocking(7)).thenReturn(null)

            val thrown =
                runCatching {
                    repository.saveServerEdit(7, config(id = 7, name = "edited"), setAsDefault = false)
                }.exceptionOrNull()

            assertEquals("服务器已被删除", thrown?.message)
            verify(serverDao, never()).insert(any())
            verify(serverDao, never()).update(any())
            verify(serverDao, never()).setActive(any())
        }

    @Test
    fun `legacy plaintext password is re-encrypted on save without new password`() =
        mainRule.runRuleTest {
            whenever(serverDao.getByIdBlocking(7)).thenReturn(
                ServerEntity(id = 7, name = "x", host = "h", username = "u", keyAlias = "k", password = "legacy-plain"),
            )

            repository.saveServerEdit(7, config(id = 7), setAsDefault = false)

            val captor = argumentCaptor<ServerEntity>()
            verify(serverDao).update(captor.capture())
            assertEquals("enc:v1:legacy-plain", captor.firstValue.password)
        }

    @Test
    fun `plaintext that only starts with the encrypted prefix is re-encrypted on save`() =
        mainRule.runRuleTest {
            // 前缀相同但解不开: 只看前缀的旧逻辑会原样保留 → 读端永远 decrypt 失败 (凭据被抹掉)
            val prefixOnly = "enc:v1:not-a-real-ciphertext"
            whenever(serverDao.getByIdBlocking(7)).thenReturn(
                ServerEntity(id = 7, name = "x", host = "h", username = "u", keyAlias = "k", password = prefixOnly),
            )

            repository.saveServerEdit(7, config(id = 7), setAsDefault = false)

            val captor = argumentCaptor<ServerEntity>()
            verify(serverDao).update(captor.capture())
            assertEquals("必须重新加密而不是原样当成密文保存", "enc:v1:$prefixOnly", captor.firstValue.password)
            verify(credentialCrypto).encrypt(prefixOnly)
        }

    @Test
    fun `migration re-encrypts prefix-only plaintext and skips real ciphertext`() =
        mainRule.runRuleTest {
            val prefixOnly = "enc:v1:not-a-real-ciphertext"
            whenever(serverDao.getAllBlocking()).thenReturn(
                listOf(
                    ServerEntity(
                        id = 1,
                        name = "real",
                        host = "h",
                        username = "u",
                        keyAlias = "k",
                        password = storedCipher,
                    ),
                    ServerEntity(
                        id = 2,
                        name = "looks-encrypted",
                        host = "h",
                        username = "u",
                        keyAlias = "k",
                        password = prefixOnly,
                    ),
                    ServerEntity(
                        id = 3,
                        name = "plain",
                        host = "h",
                        username = "u",
                        keyAlias = "k",
                        password = "legacy",
                    ),
                ),
            )
            whenever(serverDao.updatePasswordIfUnchanged(any(), any(), any())).thenReturn(1)

            val migrated = repository.migrateLegacyPlaintextPasswords()

            // 真密文跳过 (字节稳定), 另外两条 (前缀明文 / 纯明文) 都要迁移
            assertEquals(2, migrated)
            val idCaptor = argumentCaptor<Long>()
            verify(serverDao, times(2)).updatePasswordIfUnchanged(idCaptor.capture(), any(), any())
            assertEquals(listOf(2L, 3L), idCaptor.allValues)
        }

    @Test
    fun `encrypt failure aborts save and never writes plaintext`() =
        mainRule.runRuleTest {
            whenever(credentialCrypto.encrypt(any())).thenThrow(RuntimeException("keystore down"))

            val thrown =
                runCatching {
                    repository.saveServerEdit(-1L, config(password = "secret"), setAsDefault = false)
                }.exceptionOrNull()

            assertEquals("keystore down", thrown?.message)
            verify(serverDao, never()).insert(any())
            verify(serverDao, never()).update(any())
            verify(serverDao, never()).setActive(any())
        }

    @Test
    fun `resetHostKeyFingerprint clears the authoritative db column`() =
        mainRule.runRuleTest {
            repository.resetHostKeyFingerprint(7)

            verify(serverDao).clearHostKeyFingerprint(7)
        }

    @Test
    fun `resetHostKeyFingerprint ignores non-positive id`() =
        mainRule.runRuleTest {
            repository.resetHostKeyFingerprint(-1L)
            repository.resetHostKeyFingerprint(0L)

            verify(serverDao, never()).clearHostKeyFingerprint(any())
        }

    @Test
    fun `batch whitelist enable is one write per chunk so the vpn rebuild fires once`() =
        mainRule.runRuleTest {
            val apps = (1..1200).map { WhitelistApp("p$it", "A$it") }

            repository.setWhitelistPackages(apps, enabled = true)

            // 逐条写会让 SshVpnService 的 collectLatest 观察者重建 TUN 1200 次
            val captor = argumentCaptor<List<WhitelistAppEntity>>()
            verify(whitelistDao, times(3)).insertAll(captor.capture())
            assertEquals(listOf(500, 500, 200), captor.allValues.map { it.size })
        }

    @Test
    fun `batch whitelist disable also writes per chunk`() =
        mainRule.runRuleTest {
            val apps = (1..600).map { WhitelistApp("p$it", "A$it") }

            repository.setWhitelistPackages(apps, enabled = false)

            val captor = argumentCaptor<List<String>>()
            verify(whitelistDao, times(2)).deleteAll(captor.capture())
            assertEquals(listOf(500, 100), captor.allValues.map { it.size })
        }
}
