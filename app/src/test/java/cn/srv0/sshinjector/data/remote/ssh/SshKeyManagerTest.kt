package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.File
import java.security.KeyStore
import java.util.Collections

/**
 * 导入私钥大小闸门的纯逻辑契约 (SshKeyManager 本身依赖 AndroidKeyStore, 无法在 JVM 单测构造)。
 *
 * 关键不变量: 超限 PEM 必须在**落盘之前**被拒绝。只靠读取端 (loadImportedPem) 限制时,
 * 导入会先成功落盘, 之后每次认证都因超限解不开, 用户在导入当下看不到任何错误。
 */
class SshKeyManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `payload size counts passphrase and utf8 bytes`() {
        assertEquals(4 + 5 + 3, importedKeyPayloadSize("abc", "12345"))
        assertEquals(4 + 3, importedKeyPayloadSize("abc", null))
        // UTF-8 字节数而非字符数 (每个汉字 3 字节)
        assertEquals(4 + 6, importedKeyPayloadSize("密码", null))
    }

    @Test
    fun `payload exactly at the limit is accepted`() {
        requireImportableKeySize("A".repeat(MAX_IMPORTED_KEY_SIZE - 4), null)
    }

    @Test
    fun `oversized pem is rejected before it can be persisted`() {
        val pem = "A".repeat(MAX_IMPORTED_KEY_SIZE - 4 + 1)

        val thrown = runCatching { requireImportableKeySize(pem, null) }.exceptionOrNull()

        assertNotNull("超限私钥必须在写入前被拒绝", thrown)
        assertTrue(thrown!!.message!!.contains("导入私钥过大"))
    }

    @Test
    fun `passphrase bytes count toward the limit`() {
        // 不带口令时正好到上限; 加 1 字节口令就越界
        val pem = "A".repeat(MAX_IMPORTED_KEY_SIZE - 4)
        requireImportableKeySize(pem, null)

        val thrown = runCatching { requireImportableKeySize(pem, "x") }.exceptionOrNull()

        assertNotNull("口令字节也必须计入落盘载荷上限", thrown)
    }

    // ===== listKeyAliases: 原子写临时文件不得成为幽灵别名 =====
    // 原子写 (JschKnownHosts.atomicWrite) 先在同目录落 `<目标名>.<random>.tmp` 再 rename。
    // 在途写或崩溃残留的 .tmp 若被列成别名: UI 出现幽灵条目, 对它删除还会与待执行的
    // rename 竞态 (源文件被删 → 那次写入必然失败)。

    @Test
    fun `stray atomic-write temp file is not listed as a key alias`() {
        val keysDir = tempFolder.newFolder("imported_keys")
        File(keysDir, "ssh_key_alpha.pub").writeText("ssh-ed25519 AAA")
        File(keysDir, "ssh_key_alpha.pub.meta").writeText("Ed25519\nssh-ed25519 AAA\n")
        // 崩溃残留: 密钥本体与 .meta 两种目标的临时文件都不带已知后缀
        File(keysDir, "ssh_key_alpha.pub.837462.tmp").writeText("half written")
        File(keysDir, "ssh_key_alpha.meta.129381.tmp").writeText("half written meta")
        val manager = newKeyManager(keysDir)

        assertEquals(listOf("alpha"), manager.listKeyAliases())
    }

    @Test
    fun `in-flight write is invisible until the rename lands`() {
        val keysDir = tempFolder.newFolder("imported_keys")
        val manager = newKeyManager(keysDir)
        // persistImportedKey 写到一半: 临时文件已落盘, rename 尚未发生
        val inFlight = File(keysDir, "ssh_key_beta.918273.tmp")
        inFlight.writeText("ciphertext")

        assertEquals("在途写的 .tmp 不是别名", emptyList<String>(), manager.listKeyAliases())

        // rename 完成后真正的别名才出现
        assertTrue(inFlight.renameTo(File(keysDir, "ssh_key_beta")))
        assertEquals(listOf("beta"), manager.listKeyAliases())
    }

    @Test
    fun `real aliases are still listed from keystore and files`() {
        val keysDir = tempFolder.newFolder("imported_keys")
        File(keysDir, "ssh_key_alpha.pub").writeText("ssh-ed25519 AAA")
        File(keysDir, "ssh_key_gamma").writeText("encrypted private key")
        File(keysDir, "ssh_key_delta.meta").writeText("encrypted meta only")
        val manager =
            newKeyManager(keysDir, keystoreAliases = listOf("ssh_key_alpha", "ssh_key_omega", "unrelated"))

        val aliases = manager.listKeyAliases()

        // 文件枚举顺序由文件系统决定, 只断言集合; keystore 里非前缀别名必须被滤掉
        assertEquals(setOf("alpha", "omega", "gamma"), aliases.toSet())
        assertEquals("keystore 与文件同名别名必须去重", 3, aliases.size)
    }

    /** listKeyAliases 只读这三个字段, 其余成员入口不参与。 */
    private fun newKeyManager(
        keysDir: File,
        keystoreAliases: List<String> = emptyList(),
    ): SshKeyManager {
        val stubKeyStore =
            mock<KeyStore> {
                on { aliases() } doReturn Collections.enumeration(keystoreAliases)
            }
        return mock {
            on { aliasPrefix } doReturn "ssh_key_"
            on { keyStore } doReturn stubKeyStore
            on { importedKeysDir } doReturn keysDir
        }
    }
}
