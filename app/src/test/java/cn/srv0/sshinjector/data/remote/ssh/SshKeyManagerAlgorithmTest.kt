package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** P-256 不再提供生成: 存量密钥仍可用, 但新建入口必须挡住 (包括绕过 UI 的直接调用)。 */
class SshKeyManagerAlgorithmTest {
    @Test
    fun `default generated key is ecdsa p384`() {
        assertEquals(SshKeyManager.ALG_ECDSA_P384, SshKeyManager.DEFAULT_ALGORITHM)
    }

    @Test
    fun `P-256 generation is rejected instead of silently falling back to a weak curve`() {
        val error =
            assertThrows(IllegalStateException::class.java) {
                requireGeneratableKeyAlgorithm(SshKeyManager.ALG_ECDSA_P256)
            }
        assertTrue("错误必须点名 P-256", error.message?.contains("P-256") == true)
    }

    @Test
    fun `every offered algorithm is accepted`() {
        listOf(
            SshKeyManager.ALG_ECDSA_P384,
            SshKeyManager.ALG_RSA4096,
            SshKeyManager.ALG_ED25519,
        ).forEach { requireGeneratableKeyAlgorithm(it) }
    }

    @Test
    fun `unknown algorithm is rejected`() {
        assertThrows(IllegalStateException::class.java) { requireGeneratableKeyAlgorithm(99) }
    }
}
