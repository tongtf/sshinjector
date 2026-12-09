package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import com.jcraft.jsch.HostKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.whenever
import java.io.File

/**
 * KnownHostsManager 的 TOFU 记录增删逻辑测试。
 * 用 mock Context 指向临时目录，不依赖 Android 运行时。
 */
class KnownHostsManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var manager: KnownHostsManager

    @Before
    fun setUp() {
        val context = Mockito.mock(Context::class.java)
        whenever(context.filesDir).thenReturn(tmp.root)
        manager = KnownHostsManager(context)
    }

    private fun knownHostsFile(): File = File(tmp.root, "known_hosts")

    private fun writeKnownHosts(vararg lines: String) {
        knownHostsFile().writeText(lines.joinToString("\n"))
    }

    @Test
    fun `removeHostKey deletes only the matching host-port line`() {
        writeKnownHosts(
            "old.example,22 ecdsa-sha2-nistp256 AAAA SHA256:old",
            "other.example,22 ecdsa-sha2-nistp256 BBBB SHA256:other",
        )
        assertTrue(manager.removeHostKey("old.example", 22))
        val content = knownHostsFile().readText()
        assertTrue(content.contains("other.example,22"))
        assertFalse(content.contains("old.example,22"))
    }

    @Test
    fun `removeHostKey keeps other ports of the same host`() {
        writeKnownHosts(
            "host.example,22 ecdsa-sha2-nistp256 AAAA SHA256:a",
            "host.example,2222 ecdsa-sha2-nistp256 BBBB SHA256:b",
        )
        assertTrue(manager.removeHostKey("host.example", 22))
        val content = knownHostsFile().readText()
        assertTrue(content.contains("host.example,2222"))
        assertFalse(content.contains("host.example,22 "))
    }

    @Test
    fun `removeHostKey returns false when no matching record`() {
        writeKnownHosts("other.example,22 ecdsa-sha2-nistp256 AAAA SHA256:a")
        assertFalse(manager.removeHostKey("missing.example", 22))
    }

    @Test
    fun `saveHostKey writes record again after removal (re-TOFU)`() {
        writeKnownHosts("host.example,22 ecdsa-sha2-nistp256 AAAA SHA256:old")
        manager.removeHostKey("host.example", 22)

        val freshKey = "ssh-ed25519 AAAAAC3NzaC1lZDI1NTE5AAAAIG2K1rQwC0kQhVtBzQyXb3b1b3b1b3b1b3b1b3b1b3b1b3b1b comment"
        val hostKey = Mockito.mock(HostKey::class.java)
        whenever(hostKey.getKey()).thenReturn(freshKey)
        whenever(hostKey.type).thenReturn("ssh-ed25519")

        // 删除后可重新保存（TOFU 重签）
        manager.saveHostKey("host.example", 22, hostKey)
        val content = knownHostsFile().readText()
        assertTrue(content.contains("host.example,22 "))
        assertFalse(content.contains("SHA256:old"))
    }

    @Test
    fun `host key type survives known_hosts deletion`() {
        val freshKey = "ssh-ed25519 AAAAAC3NzaC1lZDI1NTE5AAAAIG2K1rQwC0kQhVtBzQyXb3b1b3b1b3b1b3b1b3b1b3b"
        val hostKey = Mockito.mock(HostKey::class.java)
        whenever(hostKey.getKey()).thenReturn(freshKey)
        whenever(hostKey.type).thenReturn("ssh-ed25519")

        manager.saveHostKey("host.example", 33567, hostKey)
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("host.example", 33567))

        // 模拟 known_hosts 被删但 DB 指纹还在: 必须仍拿得到类型, 否则会按旧版 p256 优先
        // 协商出另一种主机密钥 → 指纹 CHANGED → 存量服务器连不上 (OCR 2026-12-09)
        assertTrue(knownHostsFile().delete())
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("host.example", 33567))
    }

    @Test
    fun `removeHostKey clears the stored host key type too`() {
        val hostKey = Mockito.mock(HostKey::class.java)
        whenever(hostKey.getKey()).thenReturn("AAAA")
        whenever(hostKey.type).thenReturn("ecdsa-sha2-nistp256")
        manager.saveHostKey("host.example", 22, hostKey)

        assertTrue(manager.removeHostKey("host.example", 22))
        assertEquals(null, manager.getStoredHostKeyType("host.example", 22))
    }
}
