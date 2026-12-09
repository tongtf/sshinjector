package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/** 生成器 comment 与别名: 短、单 token、带算法信息, 且不会撞名。 */
class SshKeyManagerCommentTest {
    private fun ecKey(curve: String) =
        KeyPairGenerator
            .getInstance("EC")
            .apply { initialize(ECGenParameterSpec(curve)) }
            .generateKeyPair()
            .public

    @Test
    fun `P-384 comment is short and self describing`() {
        val comment = generatedKeyComment(ecKey("secp384r1"))
        assertEquals("sshinjector-p384", comment)
        assertFalse(comment.any { it.isWhitespace() })
    }

    @Test
    fun `P-256 and RSA comments are distinguishable`() {
        assertEquals("sshinjector-p256", generatedKeyComment(ecKey("secp256r1")))
        val rsa =
            KeyPairGenerator
                .getInstance("RSA")
                .apply { initialize(2048) }
                .generateKeyPair()
                .public
        assertEquals("sshinjector-rsa2048", generatedKeyComment(rsa))
    }

    @Test
    fun `generated key alias is bounded and unique`() {
        val aliases =
            List(64) { newGeneratedKeyAlias("key_") } +
                List(64) { newGeneratedKeyAlias("server_key_") }
        aliases.forEach {
            assertTrue("别名过长: $it", it.length <= GENERATED_KEY_ALIAS_MAX_LENGTH)
            assertFalse(it.any { c -> c.isWhitespace() })
        }
        assertEquals("UUID 后缀必须唯一", aliases.size, aliases.toSet().size)
    }
}
