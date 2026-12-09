package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * P-384 的“实际曲线/编码”和“UI 展示”必须一致。
 *
 * Android Keystore 的 `PublicKey.getAlgorithm()` 对 P-256/P-384 都是 "EC" —— 旧版直接展示它,
 * 于是新生成的 P-384 在密钥列表里看起来和旧 P-256 一样。本用例用真 Java EC 密钥钉住:
 * ① 曲线阶位数 → 人话标签; ② 公钥 blob 里的算法名/curve 名确实是 nistp384。
 */
class EcdsaP384EncodingTest {
    private fun ecKeyPair(curve: String) =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    private fun firstSshString(blob: ByteArray): String {
        val len = ByteBuffer.wrap(blob, 0, 4).int
        return String(blob, 4, len, Charsets.US_ASCII)
    }

    @Test
    fun `P-384 keypair is described as ECDSA P-384 not generic EC`() {
        val pair = ecKeyPair("secp384r1")
        assertEquals("ECDSA P-384", describeKeystoreKeyAlgorithm(pair.public, pair.private))
    }

    @Test
    fun `P-256 keypair remains distinguishable from P-384`() {
        val pair = ecKeyPair("secp256r1")
        assertEquals("ECDSA P-256", describeKeystoreKeyAlgorithm(pair.public, pair.private))
    }

    @Test
    fun `P-384 public key blob declares ecdsa-sha2-nistp384`() {
        val publicKey = ecKeyPair("secp384r1").public as ECPublicKey
        val blob = AndroidKeyStoreIdentity.buildEcdsaPublicKeyBlob(publicKey)
        assertEquals("ecdsa-sha2-nistp384", firstSshString(blob))
        assertTrue(String(blob, Charsets.ISO_8859_1).contains("nistp384"))
    }

    @Test
    fun `P-256 public key blob still declares ecdsa-sha2-nistp256`() {
        val publicKey = ecKeyPair("secp256r1").public as ECPublicKey
        val blob = AndroidKeyStoreIdentity.buildEcdsaPublicKeyBlob(publicKey)
        assertEquals("ecdsa-sha2-nistp256", firstSshString(blob))
    }
}
