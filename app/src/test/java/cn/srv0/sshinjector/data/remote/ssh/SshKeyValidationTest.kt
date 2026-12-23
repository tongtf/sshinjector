package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec

/**
 * `SshKeyValidation` 的纯 JVM 契约 (不依赖 AndroidKeyStore / Context)。
 *
 * 覆盖: 生成算法闸门、导入落盘载荷上限 (写端与读端共用口径)、
 * 别名的长度预算与唯一性、公钥 comment 格式、Keystore 算法人话标签。
 * 刻意不覆盖: `SshKeyManager` 里依赖 AndroidKeyStore 的生成/导入/落盘/读取流程
 * (`generateKeyPair`/`importPrivateKey`/`persistImportedKey`/`loadImportedPem`)、
 * `getOrCreateImportWrapperKey` 与所有 Keystore 条目操作 —— 这些需要 Android Context/KeyStore,
 * 不是本文件的纯函数范围。
 */
class SshKeyValidationTest {
    // ---------- 生成算法闸门 ----------

    @Test
    fun `P-256 is rejected for generation and the message names the alternatives`() {
        val error =
            assertThrows(IllegalStateException::class.java) {
                requireGeneratableKeyAlgorithm(SshKeyManager.ALG_ECDSA_P256)
            }
        assertTrue("错误必须点名 P-256: ${error.message}", error.message.orEmpty().contains("P-256"))
        assertTrue("错误必须给出可用替代: ${error.message}", error.message.orEmpty().contains("P-384"))
    }

    @Test
    fun `every offered algorithm passes the generation gate`() {
        // 不抛异常即通过: 任一被误拒, 本用例立刻失败
        requireGeneratableKeyAlgorithm(SshKeyManager.ALG_ECDSA_P384)
        requireGeneratableKeyAlgorithm(SshKeyManager.ALG_RSA4096)
        requireGeneratableKeyAlgorithm(SshKeyManager.ALG_ED25519)
    }

    @Test
    fun `unknown algorithm values are rejected and echoed in the message`() {
        listOf(-1, 99).forEach { algorithm ->
            val error =
                assertThrows(IllegalStateException::class.java) {
                    requireGeneratableKeyAlgorithm(algorithm)
                }
            assertTrue(
                "错误必须带上具体算法值 $algorithm: ${error.message}",
                error.message.orEmpty().contains(algorithm.toString()),
            )
        }
    }

    // ---------- 导入落盘载荷大小 ----------

    @Test
    fun `payload is the 4 byte length field plus utf8 bytes of passphrase and pem`() {
        assertEquals("空 PEM/无口令仍占 4B 长度字段", 4, importedKeyPayloadSize("", null))
        assertEquals("空口令与无口令同为 0B", 4, importedKeyPayloadSize("", ""))
        assertEquals(4 + 5 + 3, importedKeyPayloadSize("abc", "12345"))
        assertEquals("汉字按 UTF-8 三字节计", 4 + 6, importedKeyPayloadSize("密码", null))
    }

    @Test
    fun `payload exactly at the limit passes and one byte more is rejected`() {
        assertEquals(64 * 1024, MAX_IMPORTED_KEY_SIZE)
        requirePayloadSize(MAX_IMPORTED_KEY_SIZE)

        val error =
            assertThrows(IllegalArgumentException::class.java) {
                requirePayloadSize(MAX_IMPORTED_KEY_SIZE + 1)
            }
        assertTrue("错误必须给出上限 KB: ${error.message}", error.message.orEmpty().contains("64KB"))
        assertTrue("错误必须给出实际大小: ${error.message}", error.message.orEmpty().contains("65537B"))
    }

    @Test
    fun `importable pem boundary is exact`() {
        // 载荷 = 4B 长度字段 + PEM 字节: MAX-4 恰好到上限
        requireImportableKeySize("A".repeat(MAX_IMPORTED_KEY_SIZE - 4), null)

        assertThrows(IllegalArgumentException::class.java) {
            requireImportableKeySize("A".repeat(MAX_IMPORTED_KEY_SIZE - 3), null)
        }
    }

    @Test
    fun `passphrase bytes can push an accepted pem over the limit`() {
        val pem = "A".repeat(MAX_IMPORTED_KEY_SIZE - 4)
        requireImportableKeySize(pem, null)

        val error =
            assertThrows(IllegalArgumentException::class.java) {
                requireImportableKeySize(pem, "x")
            }
        assertTrue("1B 口令也应计入: ${error.message}", error.message.orEmpty().contains("65537B"))
    }

    // ---------- 生成密钥别名 ----------

    @Test
    fun `alias keeps the caller prefix and respects the length budget`() {
        assertEquals(24, GENERATED_KEY_ALIAS_MAX_LENGTH)

        val alias = newGeneratedKeyAlias("server_key_")
        assertTrue("必须以调用方前缀开头: $alias", alias.startsWith("server_key_"))
        assertTrue("不得超过长度预算: ${alias.length}", alias.length <= GENERATED_KEY_ALIAS_MAX_LENGTH)

        // 边界: 前缀最长允许 MAX-8, 恰好留 8 hex 随机位
        val longestPrefix = "p".repeat(GENERATED_KEY_ALIAS_MAX_LENGTH - 8)
        val boundary = newGeneratedKeyAlias(longestPrefix)
        assertEquals(GENERATED_KEY_ALIAS_MAX_LENGTH, boundary.length)
        assertTrue(boundary.startsWith(longestPrefix))
    }

    @Test
    fun `alias rejects a prefix that leaves no room for randomness`() {
        val tooLong = "p".repeat(GENERATED_KEY_ALIAS_MAX_LENGTH - 8 + 1)

        val error =
            assertThrows(IllegalArgumentException::class.java) {
                newGeneratedKeyAlias(tooLong)
            }
        assertTrue(error.message.orEmpty().contains("密钥别名前缀过长"))
    }

    @Test
    fun `aliases are unique across rapid generation`() {
        val aliases = List(128) { newGeneratedKeyAlias("key_") }
        assertEquals("UUID 后缀必须避免同毫秒碰撞", aliases.size, aliases.toSet().size)
    }

    // ---------- 公钥 comment ----------

    @Test
    fun `comment is a single token that names EC and RSA algorithms`() {
        val p384 = generatedKeyComment(ecPair("secp384r1").public)
        assertEquals("sshinjector-p384", p384)
        assertTrue("authorized_keys 行不能被空格切段: $p384", p384.none { it.isWhitespace() })

        assertEquals("sshinjector-p256", generatedKeyComment(ecPair("secp256r1").public))
        assertEquals("sshinjector-rsa2048", generatedKeyComment(rsaPair(2048).public))
    }

    @Test
    fun `comment names Ed25519 and falls back for unknown algorithms`() {
        // JDK 的 Ed25519 公钥 getAlgorithm() 报 "EdDSA", 所以 Ed25519 分支用接口替身钉住
        assertEquals("sshinjector-ed25519", generatedKeyComment(StubKey("Ed25519")))
        assertEquals("sshinjector-key", generatedKeyComment(StubKey("DSA")))
    }

    // ---------- Keystore 算法人话标签 ----------

    @Test
    fun `describe derives the EC curve from key params instead of the generic EC name`() {
        val p384 = ecPair("secp384r1")
        assertEquals("ECDSA P-384", describeKeystoreKeyAlgorithm(p384.public, p384.private))
        // 私钥同样实现 ECKey: 只有私钥时曲线信息不丢
        assertEquals("ECDSA P-384", describeKeystoreKeyAlgorithm(null, p384.private))
        assertEquals("ECDSA P-256", describeKeystoreKeyAlgorithm(ecPair("secp256r1").public, null))
    }

    @Test
    fun `describe reports the RSA modulus size from the public key`() {
        assertEquals("RSA 2048", describeKeystoreKeyAlgorithm(rsaPair(2048).public, null))
    }

    @Test
    fun `describe recognizes Ed25519 case insensitively`() {
        assertEquals("Ed25519", describeKeystoreKeyAlgorithm(StubKey("Ed25519"), null))
        assertEquals("Ed25519", describeKeystoreKeyAlgorithm(null, StubKey("ed25519")))
    }

    @Test
    fun `describe returns null without keys and echoes unknown algorithm names`() {
        assertNull(describeKeystoreKeyAlgorithm(null, null))
        assertEquals("DSA", describeKeystoreKeyAlgorithm(StubKey("DSA"), null))
        assertEquals("DSA", describeKeystoreKeyAlgorithm(null, StubKey("DSA")))
    }

    // ---------- helpers ----------

    private fun ecPair(curve: String): KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply { initialize(ECGenParameterSpec(curve)) }
            .generateKeyPair()

    private fun rsaPair(bits: Int): KeyPair =
        KeyPairGenerator
            .getInstance("RSA")
            .apply { initialize(bits) }
            .generateKeyPair()

    /** 只带算法名的密钥替身: 覆盖 EC/RSA 之外的分支, 不依赖任何 provider。 */
    private class StubKey(
        private val name: String,
    ) : PublicKey,
        PrivateKey {
        override fun getAlgorithm() = name

        override fun getFormat() = null

        override fun getEncoded() = null
    }
}
