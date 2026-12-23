package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.whenever
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * KnownHostsManager 的 TOFU 记录增删与读取逻辑测试。
 * 用 mock Context 指向临时目录（JUnit4 里 @TempDir 的等价物是 TemporaryFolder），不依赖 Android 运行时。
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

    /** 合法 host key blob: 4 字节长度前缀 + "ssh-ed25519" + 32 字节载荷 (HostKey.GUESS 从 blob 解析类型)。 */
    private fun ed25519Blob(tag: Int): ByteArray {
        val type = "ssh-ed25519".toByteArray()
        val blob = ByteArray(4 + type.size + 32)
        blob[3] = type.size.toByte()
        type.copyInto(blob, 4)
        blob.fill(tag.toByte(), 4 + type.size)
        return blob
    }

    private fun hostKey(
        host: String,
        tag: Int = 1,
    ): HostKey = HostKey(host, HostKey.GUESS, ed25519Blob(tag))

    /** 独立复现 OpenSSH 标准指纹: SHA-256 over raw blob, base64 无填充。 */
    private fun standardFingerprint(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /** 旧版非标指纹 (SHA-256 over base64(blob) 的 ASCII, 带填充), 仅用于存量兼容断言。 */
    private fun legacyFingerprint(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(Base64.getEncoder().encodeToString(blob).toByteArray())
        return "SHA256:" + Base64.getEncoder().encodeToString(digest.digest())
    }

    @Test
    fun `saved host key exposes fingerprint and type for the same host port`() {
        manager.saveHostKey("saved.example", 22, hostKey("saved.example", 1))

        assertEquals(standardFingerprint(ed25519Blob(1)), manager.getStoredFingerprint("saved.example", 22))
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("saved.example", 22))
        assertNotNull(manager.getStoredHostKey("saved.example", 22))
        assertNull(manager.getStoredFingerprint("saved.example", 2222))
    }

    @Test
    fun `different host and port entries are isolated`() {
        manager.saveHostKey("multi.example", 22, hostKey("multi.example", 1))
        manager.saveHostKey("multi.example", 2222, hostKey("multi.example", 2))
        manager.saveHostKey("other.example", 22, hostKey("other.example", 3))

        val port22 = manager.getStoredFingerprint("multi.example", 22)
        val port2222 = manager.getStoredFingerprint("multi.example", 2222)
        val otherHost = manager.getStoredFingerprint("other.example", 22)

        assertEquals(standardFingerprint(ed25519Blob(1)), port22)
        assertEquals(standardFingerprint(ed25519Blob(2)), port2222)
        assertEquals(standardFingerprint(ed25519Blob(3)), otherHost)
        assertEquals(3, setOf(port22, port2222, otherHost).size)
    }

    @Test
    fun `host key type survives known_hosts deletion`() {
        manager.saveHostKey("host.example", 33567, hostKey("host.example", 1))
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("host.example", 33567))

        // 模拟 known_hosts 被删但 DB 指纹还在: 必须仍拿得到类型, 否则会按旧版 p256 优先
        // 协商出另一种主机密钥 → 指纹 CHANGED → 存量服务器连不上 (OCR 2026-12-09)
        assertTrue(knownHostsFile().delete())
        assertNull(manager.getStoredHostKey("host.example", 33567))
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("host.example", 33567))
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
    fun `removeHostKey clears the stored host key type too`() {
        manager.saveHostKey("host.example", 22, hostKey("host.example", 1))
        manager.saveHostKey("host.example", 2222, hostKey("host.example", 2))

        assertTrue(manager.removeHostKey("host.example", 22))

        assertNull(manager.getStoredFingerprint("host.example", 22))
        assertNull(manager.getStoredHostKeyType("host.example", 22))
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("host.example", 2222))
    }

    @Test
    fun `saveHostKey writes record again after removal (re-TOFU)`() {
        manager.saveHostKey("host.example", 22, hostKey("host.example", 1))
        assertTrue(manager.removeHostKey("host.example", 22))

        manager.saveHostKey("host.example", 22, hostKey("host.example", 2))
        assertEquals(standardFingerprint(ed25519Blob(2)), manager.getStoredFingerprint("host.example", 22))
    }

    @Test
    fun `chost forms are normalized when the repository adds a host key`() {
        val repository = KnownHostsHostKeyRepository(manager, "bound.example", 22, null)

        // 22 端口: JSch 传裸 host, 端口回退到构造时绑定的值
        repository.add(HostKey("plain.example", HostKey.GUESS, ed25519Blob(1)), null)
        assertNotNull(manager.getStoredFingerprint("plain.example", 22))

        // 非 22 端口: JSch 传 "[host]:port", 必须剥壳
        repository.add(HostKey("[bracket.example]:2200", HostKey.GUESS, ed25519Blob(2)), null)
        assertNotNull(manager.getStoredFingerprint("bracket.example", 2200))

        // IPv6 裸地址本身带冒号, 只有 "]:" 才是端口分隔符
        repository.add(HostKey("[2001:db8::5]:2222", HostKey.GUESS, ed25519Blob(3)), null)
        assertNotNull(manager.getStoredFingerprint("2001:db8::5", 2222))

        // 裸 "host:port" 不是 JSch 会给出的形态 (非 22 端口恒为 "[host]:port"), 按字面 host 存:
        // 盲目按最后一个冒号拆分会把 IPv6 地址拆坏, 所以这里刻意不拆。
        repository.add(HostKey("bare.example:2200", HostKey.GUESS, ed25519Blob(4)), null)
        assertNotNull(manager.getStoredFingerprint("bare.example:2200", 22))
    }

    @Test
    fun `malformed known_hosts line is ignored without crashing`() {
        manager.saveHostKey("good.example", 22, hostKey("good.example", 1))

        // 非记录行 / 空行 / 坏 base64 / 字段不足: 都不能影响已有记录, 也不能抛异常
        knownHostsFile().appendText(
            "this is not a known_hosts line\n" +
                "\n" +
                "broken.example,22 ssh-ed25519 !!!not-base64\n" +
                "truncated.example,22 ssh-ed25519\n",
        )

        assertEquals(standardFingerprint(ed25519Blob(1)), manager.getStoredFingerprint("good.example", 22))
        assertNull(manager.getStoredHostKey("broken.example", 22))
        assertNull(manager.getStoredHostKeyType("broken.example", 22))
        assertNull(manager.getStoredHostKey("truncated.example", 22))
    }

    @Test
    fun `legacy formatted record still matches the configured legacy fingerprint`() {
        val blob = ed25519Blob(1)
        val legacy = legacyFingerprint(blob)
        // 升级前落盘的行: 旧公式指纹 + 双重 base64 key
        writeKnownHosts(
            "legacy.example,2222 ssh-ed25519 " +
                Base64.getEncoder().encodeToString(Base64.getEncoder().encodeToString(blob).toByteArray()) +
                " " + legacy,
        )
        assertEquals(legacy, manager.getStoredFingerprint("legacy.example", 2222))

        var firstTrust: String? = null
        val configured =
            KnownHostsHostKeyRepository(
                manager,
                "legacy.example",
                2222,
                legacy,
                onFirstTrust = { firstTrust = it },
            )
        assertEquals(HostKeyRepository.OK, configured.check("[legacy.example]:2222", blob))
        assertNull("按配置指纹匹配时不得重新 TOFU", firstTrust)

        // 没有配置指纹时, 存量行里的旧公式指纹同样必须被接受
        val fromStored =
            KnownHostsHostKeyRepository(
                manager,
                "legacy.example",
                2222,
                null,
                onFirstTrust = { firstTrust = it },
            )
        assertEquals(HostKeyRepository.OK, fromStored.check("[legacy.example]:2222", blob))
        assertNull("存量旧指纹匹配时不得重新 TOFU", firstTrust)
    }
}
