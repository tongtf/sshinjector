package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导入私钥大小闸门的纯逻辑契约 (SshKeyManager 本身依赖 AndroidKeyStore, 无法在 JVM 单测构造)。
 *
 * 关键不变量: 超限 PEM 必须在**落盘之前**被拒绝。只靠读取端 (loadImportedPem) 限制时,
 * 导入会先成功落盘, 之后每次认证都因超限解不开, 用户在导入当下看不到任何错误。
 */
class SshKeyManagerTest {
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
}
