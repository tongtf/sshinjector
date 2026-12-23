package cn.srv0.sshinjector.data.remote.ssh

import com.jcraft.jsch.HostKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * 主机密钥采集的纯映射: JSch [HostKey] → 展示型 [HostKeyPresentation]。
 *
 * 指纹公式必须与 OpenSSH 互通 (`ssh-keygen -lf`), 所以这里不引用生产实现里的同一函数:
 * golden 是真实 ed25519 公钥在 `ssh-keygen -lf` 下的一次性输出, 另用测试内独立实现
 * (MessageDigest + 无填充 Base64) 复算一遍。
 */
class HostKeyCaptureTest {
    /** 真实 ed25519 公钥 blob (ssh-keygen 生成, 仅公开部分)。 */
    private val ed25519BlobB64 = "AAAAC3NzaC1lZDI1NTE5AAAAIBOx2O4LwOtd6ReUivIZlA1Y0NVoUvnlpsoAaRVdETEf"

    /** `ssh-keygen -lf` 对上面那把公钥的输出 (一次性 golden, 与实现无关)。 */
    private val ed25519Golden = "SHA256:w89JdmFA6Al9Wr+KP9aXJPPN2lsz8FMK2127miRyIUs"

    private fun ed25519Blob(): ByteArray = Base64.getDecoder().decode(ed25519BlobB64)

    /** 测试内独立的 OpenSSH 标准指纹实现: SHA-256 over raw blob, base64 无填充。 */
    private fun standardFingerprint(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /** 旧版非标公式 (SHA-256 over base64(blob) ASCII, 带填充): 只用于断言新值与之不同。 */
    private fun legacyFingerprint(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(Base64.getEncoder().encodeToString(blob).toByteArray())
        return "SHA256:" + Base64.getEncoder().encodeToString(digest.digest())
    }

    /** 最小 RSA 公钥 blob: 长度前缀 + "ssh-rsa" + e + n (HostKey.GUESS 从 blob 解析类型)。 */
    private fun rsaBlob(): ByteArray =
        ByteArrayOutputStream()
            .apply {
                fun writeField(bytes: ByteArray) {
                    val len = bytes.size
                    write(
                        byteArrayOf(
                            (len ushr 24).toByte(),
                            (len ushr 16).toByte(),
                            (len ushr 8).toByte(),
                            len.toByte(),
                        ),
                    )
                    write(bytes)
                }
                writeField("ssh-rsa".toByteArray())
                writeField(byteArrayOf(0x01, 0x00, 0x01))
                writeField(ByteArray(32) { (it + 1).toByte() })
            }.toByteArray()

    @Test
    fun `ed25519 host key maps to openssh standard fingerprint`() {
        val blob = ed25519Blob()
        val key =
            hostKeyPresentationOf(
                host = "example.com",
                port = 2222,
                hostKey = HostKey("example.com", HostKey.GUESS, blob),
            ) ?: error("hostKeyPresentationOf returned null for a valid host key")

        assertEquals("example.com", key.host)
        assertEquals(2222, key.port)
        assertEquals("ssh-ed25519", key.keyType)
        // 三种口径必须一致: golden (ssh-keygen) / 测试内独立实现 / 生产映射。
        assertEquals(ed25519Golden, key.fingerprintSha256)
        assertEquals(standardFingerprint(blob), key.fingerprintSha256)
        assertNotEquals(
            "新写入必须是 OpenSSH 标准公式, 不能退回旧版非标公式",
            legacyFingerprint(blob),
            key.fingerprintSha256,
        )
    }

    @Test
    fun `rsa host key keeps ssh-rsa type`() {
        val blob = rsaBlob()
        val key =
            hostKeyPresentationOf("rsa.example", 22, HostKey("rsa.example", HostKey.GUESS, blob))
                ?: error("hostKeyPresentationOf returned null for a valid host key")

        // 提案阶段由 normalizeHostKeyType 映射成 rsa-sha2-512, 但展示/存储类型仍是 ssh-rsa
        assertEquals("ssh-rsa", key.keyType)
        assertEquals(standardFingerprint(blob), key.fingerprintSha256)
    }

    @Test
    fun `missing host key maps to null`() {
        assertNull(hostKeyPresentationOf("example.com", 22, null))
    }
}
