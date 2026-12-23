package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.whenever
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * KnownHostsManager 的 TOFU 记录增删与读取逻辑测试。
 * 用 mock Context 指向临时目录（JUnit4 里 @TempDir 的等价物是 TemporaryFolder），不依赖 Android 运行时。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KnownHostsManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context

    /**
     * 默认管理器: 迁移用同步调度器 (Dispatchers.Unconfined), 既有用例保持迁移前的时序语义。
     * 迁移异步语义的用例自己用 [StandardTestDispatcher] 构造管理器。
     */
    private val manager: KnownHostsManager by lazy { KnownHostsManager(context) }

    @Before
    fun setUp() {
        context = Mockito.mock(Context::class.java)
        whenever(context.filesDir).thenReturn(tmp.root)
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

    /** v1 行的 key 字段: 对 JSch base64 的二次编码 (旧写入器格式)。 */
    private fun v1KeyField(blob: ByteArray): String =
        Base64.getEncoder().encodeToString(Base64.getEncoder().encodeToString(blob).toByteArray())

    /** 旧版落盘行: `host,port type base64(base64(blob)) fingerprint`。 */
    private fun v1Line(
        host: String,
        port: Int,
        blob: ByteArray,
        fingerprint: String = standardFingerprint(blob),
    ): String = "$host,$port ssh-ed25519 ${v1KeyField(blob)} $fingerprint"

    private fun typesFile(): File = File(tmp.root, "known_hosts_types")

    private fun backupFile(): File = File(tmp.root, "known_hosts.bak-v1")

    /** 绑定 h.example:2222 的 repository, 可注入日志捕获与首次信任回调。 */
    private fun repository(
        expectedFingerprint: String? = null,
        logs: MutableList<Pair<String, LogLevel>>? = null,
        onFirstTrust: (String) -> Unit = {},
    ): KnownHostsHostKeyRepository =
        KnownHostsHostKeyRepository(
            manager,
            "h.example",
            2222,
            expectedFingerprint,
            appLog = { message, level -> logs?.add(message to level) },
            onFirstTrust = onFirstTrust,
        )

    @Test
    fun `saved host key exposes fingerprint and type for the same host port`() {
        manager.saveHostKey("saved.example", 22, hostKey("saved.example", 1))

        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(1))),
            manager.getStoredFingerprintState("saved.example", 22),
        )
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("saved.example", 22))
        assertNotNull(manager.getStoredHostKey("saved.example", 22))
        assertEquals(StoredFingerprint.Absent, manager.getStoredFingerprintState("saved.example", 2222))
    }

    @Test
    fun `different host and port entries are isolated`() {
        manager.saveHostKey("multi.example", 22, hostKey("multi.example", 1))
        manager.saveHostKey("multi.example", 2222, hostKey("multi.example", 2))
        manager.saveHostKey("other.example", 22, hostKey("other.example", 3))

        val port22 = manager.getStoredFingerprintState("multi.example", 22)
        val port2222 = manager.getStoredFingerprintState("multi.example", 2222)
        val otherHost = manager.getStoredFingerprintState("other.example", 22)

        assertEquals(StoredFingerprint.Present(standardFingerprint(ed25519Blob(1))), port22)
        assertEquals(StoredFingerprint.Present(standardFingerprint(ed25519Blob(2))), port2222)
        assertEquals(StoredFingerprint.Present(standardFingerprint(ed25519Blob(3))), otherHost)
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

        assertEquals(StoredFingerprint.Absent, manager.getStoredFingerprintState("host.example", 22))
        assertNull(manager.getStoredHostKeyType("host.example", 22))
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("host.example", 2222))
    }

    @Test
    fun `saveHostKey writes record again after removal (re-TOFU)`() {
        manager.saveHostKey("host.example", 22, hostKey("host.example", 1))
        assertTrue(manager.removeHostKey("host.example", 22))

        manager.saveHostKey("host.example", 22, hostKey("host.example", 2))
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(2))),
            manager.getStoredFingerprintState("host.example", 22),
        )
    }

    @Test
    fun `chost forms are normalized when the repository adds a host key`() {
        val repository = KnownHostsHostKeyRepository(manager, "bound.example", 22, null)

        // 22 端口: JSch 传裸 host, 端口回退到构造时绑定的值
        repository.add(HostKey("plain.example", HostKey.GUESS, ed25519Blob(1)), null)
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(1))),
            manager.getStoredFingerprintState("plain.example", 22),
        )

        // 非 22 端口: JSch 传 "[host]:port", 必须剥壳
        repository.add(HostKey("[bracket.example]:2200", HostKey.GUESS, ed25519Blob(2)), null)
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(2))),
            manager.getStoredFingerprintState("bracket.example", 2200),
        )

        // IPv6 裸地址本身带冒号, 只有 "]:" 才是端口分隔符
        repository.add(HostKey("[2001:db8::5]:2222", HostKey.GUESS, ed25519Blob(3)), null)
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(3))),
            manager.getStoredFingerprintState("2001:db8::5", 2222),
        )

        // 裸 "host:port" 不是 JSch 会给出的形态 (非 22 端口恒为 "[host]:port"), 按字面 host 存:
        // 盲目按最后一个冒号拆分会把 IPv6 地址拆坏, 所以这里刻意不拆。
        repository.add(HostKey("bare.example:2200", HostKey.GUESS, ed25519Blob(4)), null)
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(4))),
            manager.getStoredFingerprintState("bare.example:2200", 22),
        )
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

        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(1))),
            manager.getStoredFingerprintState("good.example", 22),
        )
        assertTrue(manager.getStoredFingerprintState("broken.example", 22) is StoredFingerprint.Malformed)
        assertTrue(manager.getStoredFingerprintState("truncated.example", 22) is StoredFingerprint.Malformed)
        assertNull(manager.getStoredHostKey("broken.example", 22))
        assertNull(manager.getStoredHostKeyType("broken.example", 22))
        assertNull(manager.getStoredHostKey("truncated.example", 22))
    }

    @Test
    fun `stored fingerprint accepts a valid OpenSSH token`() {
        val blob = ed25519Blob(1)
        val valid = standardFingerprint(blob)
        writeKnownHosts(v1Line("openssh.example", 22, blob, valid))

        assertEquals(StoredFingerprint.Present(valid), manager.getStoredFingerprintState("openssh.example", 22))
    }

    @Test
    fun `stored fingerprint accepts the legacy padded SHA256 token`() {
        val blob = ed25519Blob(1)
        val legacy = legacyFingerprint(blob)
        // 旧版非标格式带 base64 填充 (标准 OpenSSH 格式无填充) —— 迁移必须接受它
        assertTrue(legacy.endsWith("="))
        assertTrue(fingerprintMatches(legacy, blob))
        writeKnownHosts(v1Line("legacy-format.example", 2222, blob, legacy))

        // v2 只允许标准公式: 旧 token 被接受后规范化为标准 OpenSSH 指纹
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(blob)),
            manager.getStoredFingerprintState("legacy-format.example", 2222),
        )
    }

    @Test
    fun `stored fingerprint is null when the line has no fingerprint token`() {
        writeKnownHosts("missing-token.example,22 ssh-ed25519 AAAA")

        assertTrue(manager.getStoredFingerprintState("missing-token.example", 22) is StoredFingerprint.Malformed)
    }

    @Test
    fun `stored fingerprint is null for a non fingerprint trailing token`() {
        writeKnownHosts(
            "garbage.example,22 ssh-ed25519 AAAA !!!not-base64",
            "wrong-prefix.example,22 ssh-ed25519 AAAA MD5:aa:bb:cc:dd",
            "lowercase-prefix.example,22 ssh-ed25519 AAAA sha256:AAAA",
        )

        assertTrue(manager.getStoredFingerprintState("garbage.example", 22) is StoredFingerprint.Malformed)
        assertTrue(manager.getStoredFingerprintState("wrong-prefix.example", 22) is StoredFingerprint.Malformed)
        assertTrue(manager.getStoredFingerprintState("lowercase-prefix.example", 22) is StoredFingerprint.Malformed)
    }

    @Test
    fun `stored fingerprint is null when the SHA256 payload is malformed`() {
        writeKnownHosts(
            "empty-payload.example,22 ssh-ed25519 AAAA SHA256:",
            "broken-payload.example,22 ssh-ed25519 AAAA SHA256:!!!not-base64",
        )

        assertTrue(manager.getStoredFingerprintState("empty-payload.example", 22) is StoredFingerprint.Malformed)
        assertTrue(manager.getStoredFingerprintState("broken-payload.example", 22) is StoredFingerprint.Malformed)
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
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(blob)),
            manager.getStoredFingerprintState("legacy.example", 2222),
        )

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

    @Test
    fun `stored fingerprint state separates absent from malformed`() {
        assertEquals(StoredFingerprint.Absent, manager.getStoredFingerprintState("none.example", 22))

        writeKnownHosts("bad.example,22 ssh-ed25519 AAAA !!!not-base64")
        val malformed = manager.getStoredFingerprintState("bad.example", 22)
        assertTrue(malformed is StoredFingerprint.Malformed)
        // 损坏行必须带原因 (UI 与日志都依赖它), 不能被折叠成「没有记录」
        assertTrue((malformed as StoredFingerprint.Malformed).reason.isNotEmpty())

        val valid = standardFingerprint(ed25519Blob(1))
        writeKnownHosts(v1Line("ok.example", 22, ed25519Blob(1), valid))
        assertEquals(StoredFingerprint.Present(valid), manager.getStoredFingerprintState("ok.example", 22))
    }

    @Test
    fun `stored fingerprint state accepts both OpenSSH and legacy tokens`() {
        val standardBlob = ed25519Blob(1)
        val legacyBlob = ed25519Blob(2)
        val standard = standardFingerprint(standardBlob)
        val legacy = legacyFingerprint(legacyBlob)
        assertTrue(legacy.endsWith("="))
        writeKnownHosts(
            v1Line("standard.example", 22, standardBlob, standard),
            v1Line("legacy.example", 22, legacyBlob, legacy),
        )

        assertEquals(StoredFingerprint.Present(standard), manager.getStoredFingerprintState("standard.example", 22))
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(legacyBlob)),
            manager.getStoredFingerprintState("legacy.example", 22),
        )
    }

    @Test
    fun `check returns CHANGED for a malformed stored fingerprint instead of re-trusting`() {
        val blob = ed25519Blob(1)
        val line = "h.example,2222 ssh-ed25519 AAAA !!!not-base64"
        writeKnownHosts(line)
        var trusted: String? = null
        val logs = mutableListOf<Pair<String, LogLevel>>()

        val result = repository(logs = logs, onFirstTrust = { trusted = it }).check("[h.example]:2222", blob)

        assertEquals(HostKeyRepository.CHANGED, result)
        assertNull("损坏行绝不能触发 TOFU", trusted)
        val content = knownHostsFile().readText()
        assertTrue("损坏行必须原样保留 (不得被 TOFU 改写): $content", content.contains(line))
        assertEquals(1, logs.size)
        assertEquals(LogLevel.ERROR, logs.single().second)
        assertTrue(logs.single().first.contains("主机密钥记录损坏"))
    }

    @Test
    fun `check fails closed for empty corrupted and truncated SHA256 payloads`() {
        val blob = ed25519Blob(1)
        val lines =
            listOf(
                "h.example,2222 ssh-ed25519 AAAA SHA256:",
                "h.example,2222 ssh-ed25519 AAAA SHA256:!!!not-base64",
                "h.example,2222 ssh-ed25519",
            )
        for (line in lines) {
            writeKnownHosts(line)
            var trusted: String? = null

            val result = repository(onFirstTrust = { trusted = it }).check("h.example", blob)

            assertEquals("line=$line", HostKeyRepository.CHANGED, result)
            assertNull("line=$line", trusted)
            assertTrue("line=$line", knownHostsFile().readText().contains(line))
        }
    }

    @Test
    fun `check returns OK for a hand written valid stored fingerprint without re-trusting`() {
        val blob = ed25519Blob(1)
        writeKnownHosts(v1Line("h.example", 2222, blob))
        var trusted: String? = null

        assertEquals(HostKeyRepository.OK, repository(onFirstTrust = { trusted = it }).check("h.example", blob))
        assertNull(trusted)
    }

    @Test
    fun `check returns CHANGED when a stored line only pins another key`() {
        val blob = ed25519Blob(1)
        writeKnownHosts(v1Line("h.example", 2222, ed25519Blob(2)))
        var trusted: String? = null

        assertEquals(HostKeyRepository.CHANGED, repository(onFirstTrust = { trusted = it }).check("h.example", blob))
        assertNull(trusted)
    }

    @Test
    fun `malformed known_hosts line fails closed even when the db fingerprint matches`() {
        val blob = ed25519Blob(1)
        val malformed = "h.example,2222 ssh-ed25519 AAAA !!!not-base64"
        writeKnownHosts(malformed)
        var trusted: String? = null
        val logs = mutableListOf<Pair<String, LogLevel>>()

        val matching =
            repository(
                expectedFingerprint = standardFingerprint(blob),
                logs = logs,
                onFirstTrust = { trusted = it },
            )
        assertEquals(
            "DB 命中也不能盖过损坏行 (fail closed)",
            HostKeyRepository.CHANGED,
            matching.check("h.example", blob),
        )

        val mismatching =
            repository(
                expectedFingerprint = "SHA256:stale",
                logs = logs,
                onFirstTrust = { trusted = it },
            )
        assertEquals(HostKeyRepository.CHANGED, mismatching.check("h.example", blob))

        assertNull("损坏行绝不能触发信任/落库", trusted)
        assertEquals("两次检查都必须报损坏行", 2, logs.size)
        assertTrue(logs.all { it.second == LogLevel.ERROR && it.first.contains("主机密钥记录损坏") })
        assertTrue("损坏行必须原样保留", knownHostsFile().readText().contains(malformed))
    }

    // ---- v2 迁移与读取 (KnownHostsV2Codec 集成) ----

    @Test
    fun `first read migrates v1 to v2 and keeps a byte identical backup`() {
        val blob = ed25519Blob(1)
        val original = v1Line("migrate.example", 2222, blob) + "\n"
        knownHostsFile().writeText(original)

        val state = manager.getStoredFingerprintState("migrate.example", 2222)

        assertEquals(StoredFingerprint.Present(standardFingerprint(blob)), state)
        assertEquals("备份必须是迁移前的原文", original, backupFile().readText())
        val migrated = knownHostsFile().readText()
        assertTrue("迁移后必须带 v2 头: $migrated", migrated.startsWith(KnownHostsV2Codec.V2_HEADER + "\n"))
        val parsed = KnownHostsV2Codec.decode(migrated) as V2DecodeResult.Parsed
        assertTrue(parsed.isClean)
        assertEquals("ssh-ed25519", parsed.entries.single().keyType)
    }

    @Test
    fun `second read is idempotent and never rewrites the file or backup`() {
        knownHostsFile().writeText(v1Line("idem.example", 22, ed25519Blob(1)) + "\n")
        manager.getStoredFingerprintState("idem.example", 22)
        val migrated = knownHostsFile().readText()
        val backup = backupFile().readText()

        manager.getStoredFingerprintState("idem.example", 22)
        manager.getStoredHostKeyType("idem.example", 22)

        assertEquals(migrated, knownHostsFile().readText())
        assertEquals("第二次读取不得用 v2 内容覆盖备份", backup, backupFile().readText())
    }

    @Test
    fun `migration preserves malformed lines verbatim and keeps them fail closed`() {
        val garbage = "this is not a known_hosts line"
        val badHost = "bad.example,22 ssh-ed25519 !!!not-base64 SHA256:AAAA"
        writeKnownHosts(v1Line("good.example", 22, ed25519Blob(1)), garbage, badHost)

        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(1))),
            manager.getStoredFingerprintState("good.example", 22),
        )

        val content = knownHostsFile().readText()
        assertTrue(content.contains(garbage))
        assertTrue(content.contains(badHost))
        assertTrue(manager.getStoredFingerprintState("bad.example", 22) is StoredFingerprint.Malformed)
    }

    @Test
    fun `migration drops superseded duplicate lines and keeps the last one`() {
        val first = ed25519Blob(1)
        val second = ed25519Blob(2)
        writeKnownHosts(v1Line("dup.example", 22, first), v1Line("dup.example", 22, second))

        assertEquals(
            StoredFingerprint.Present(standardFingerprint(second)),
            manager.getStoredFingerprintState("dup.example", 22),
        )

        val content = knownHostsFile().readText()
        assertEquals("被覆盖的行不得重新写回", 1, content.lines().count { it.startsWith("dup.example,22 ") })
        assertTrue((KnownHostsV2Codec.decode(content) as V2DecodeResult.Parsed).isClean)
    }

    @Test
    fun `migration fills the type sidecar without deleting existing entries`() {
        typesFile().writeText("kept.example,22 ecdsa-sha2-nistp256\nstale.example,22 ssh-rsa\n")
        knownHostsFile().writeText(v1Line("typed.example", 2222, ed25519Blob(1)) + "\n")

        manager.getStoredFingerprintState("typed.example", 2222)

        val types = typesFile().readLines()
        assertTrue(types.contains("typed.example,2222 ssh-ed25519"))
        assertTrue(types.contains("kept.example,22 ecdsa-sha2-nistp256"))
        assertTrue("旁路表只增不删: $types", types.contains("stale.example,22 ssh-rsa"))
    }

    @Test
    fun `failed migration leaves the v1 file untouched and keeps reading it`() {
        val blob = ed25519Blob(1)
        val original = v1Line("retry.example", 22, blob) + "\n"
        knownHostsFile().writeText(original)
        // 备份路径被非空目录占住: 原子替换必然失败 (与权限位无关, root 下同样确定)
        val blocker = backupFile()
        assertTrue(blocker.mkdirs())
        File(blocker, "keep").writeText("x")

        assertEquals(
            StoredFingerprint.Present(standardFingerprint(blob)),
            manager.getStoredFingerprintState("retry.example", 22),
        )

        assertEquals("迁移失败必须保留 v1 原文", original, knownHostsFile().readText())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `v2 malformed record for a host fails closed instead of trusting it`() {
        val bad = "h.example,2222 ssh-ed25519 !!!not-base64 SHA256:AAAA"
        knownHostsFile().writeText((listOf(KnownHostsV2Codec.V2_HEADER) + bad).joinToString("\n", postfix = "\n"))

        val state = manager.getStoredFingerprintState("h.example", 2222)

        assertTrue(state is StoredFingerprint.Malformed)
        assertTrue((state as StoredFingerprint.Malformed).reason.isNotEmpty())
    }

    @Test
    fun `v2 garbage for one host does not block an unrelated host`() {
        val good = V2Entry.of("good.example", 22, "ssh-ed25519", ed25519Blob(1))
        val bad = "broken.example,22 ssh-ed25519 !!!not-base64 SHA256:AAAA"
        knownHostsFile().writeText(KnownHostsV2Codec.encode(listOf(good), listOf(bad)))

        assertEquals(StoredFingerprint.Present(good.fingerprint), manager.getStoredFingerprintState("good.example", 22))
        assertTrue(manager.getStoredFingerprintState("broken.example", 22) is StoredFingerprint.Malformed)
        assertEquals(
            "不可归属的垃圾行不得影响别的 host",
            StoredFingerprint.Absent,
            manager.getStoredFingerprintState("other.example", 22),
        )
    }

    @Test
    fun `v2 issue lines with leading whitespace or tab separators still fail closed for their host`() {
        val leading = "  spaced.example,2222 ssh-ed25519 !!!not-base64 SHA256:AAAA"
        val tabbed = "tabbed.example,2222\tssh-ed25519\t!!!not-base64\tSHA256:AAAA"
        knownHostsFile().writeText(KnownHostsV2Codec.encode(emptyList(), listOf(leading, tabbed)))

        // codec 用 trim + 空格/制表符切分; 归属必须同口径, 否则损坏的固定值被当「首连」→ 确认后覆盖
        assertTrue(manager.getStoredFingerprintState("spaced.example", 2222) is StoredFingerprint.Malformed)
        assertTrue(manager.getStoredFingerprintState("tabbed.example", 2222) is StoredFingerprint.Malformed)
        assertEquals(
            "不可归属的垃圾行不得影响别的 host",
            StoredFingerprint.Absent,
            manager.getStoredFingerprintState("other.example", 2222),
        )
    }

    @Test
    fun `explicit save and remove clear issue lines with non canonical separators`() {
        val leading = "  saved.example,22 ssh-ed25519 !!!not-base64 SHA256:AAAA"
        val tabbed = "removed.example,22\tssh-ed25519\t!!!not-base64\tSHA256:AAAA"
        knownHostsFile().writeText(KnownHostsV2Codec.encode(emptyList(), listOf(leading, tabbed)))

        manager.saveHostKey("saved.example", 22, hostKey("saved.example", 1))
        val afterSave = KnownHostsV2Codec.decode(knownHostsFile().readText()) as V2DecodeResult.Parsed
        assertEquals("显式重写必须清掉该 host 的坏行, 其它 host 原样保留", listOf(tabbed), afterSave.issues.map { it.line })

        assertTrue(manager.removeHostKey("removed.example", 22))
        val afterRemove = KnownHostsV2Codec.decode(knownHostsFile().readText()) as V2DecodeResult.Parsed
        assertTrue("重置指纹必须能删掉非规范分隔的坏行: ${afterRemove.issues}", afterRemove.issues.isEmpty())
    }

    @Test
    fun `v2 record is readable as a single base64 key blob`() {
        val blob = ed25519Blob(3)
        val entry = V2Entry.of("v2read.example", 22, "ssh-ed25519", blob)
        knownHostsFile().writeText(KnownHostsV2Codec.encode(listOf(entry)))

        assertArrayEquals(blob, Base64.getDecoder().decode(manager.getStoredHostKey("v2read.example", 22)?.getKey()))
        assertEquals("ssh-ed25519", manager.getStoredHostKeyType("v2read.example", 22))
    }

    @Test
    fun `save after migration keeps the v2 header and never mixes in v1 lines`() {
        knownHostsFile().writeText(v1Line("old.example", 22, ed25519Blob(1)) + "\n")
        manager.getStoredFingerprintState("old.example", 22) // 触发迁移
        manager.saveHostKey("new.example", 22, hostKey("new.example", 2))

        val content = knownHostsFile().readText()
        assertTrue(content.startsWith(KnownHostsV2Codec.V2_HEADER))
        val parsed = KnownHostsV2Codec.decode(content) as V2DecodeResult.Parsed
        assertEquals(setOf("old.example", "new.example"), parsed.entries.map { it.host }.toSet())
        assertTrue("v2 文件里不得混入 v1 行: ${parsed.issues}", parsed.isClean)
    }

    @Test
    fun `remove after migration deletes only the target entry`() {
        knownHostsFile().writeText(
            v1Line("a.example", 22, ed25519Blob(1)) + "\n" + v1Line("b.example", 22, ed25519Blob(2)) + "\n",
        )
        manager.getStoredFingerprintState("a.example", 22) // 触发迁移

        assertTrue(manager.removeHostKey("a.example", 22))

        assertEquals(StoredFingerprint.Absent, manager.getStoredFingerprintState("a.example", 22))
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(2))),
            manager.getStoredFingerprintState("b.example", 22),
        )
        assertTrue(KnownHostsV2Codec.isV2(knownHostsFile().readText()))
    }

    @Test
    fun `migration survives an embedded v2 header line`() {
        writeKnownHosts(v1Line("h.example", 22, ed25519Blob(1)), KnownHostsV2Codec.V2_HEADER)

        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(1))),
            manager.getStoredFingerprintState("h.example", 22),
        )
        assertTrue(KnownHostsV2Codec.isV2(knownHostsFile().readText()))
    }

    /**
     * v1 文件里混入旧实现会静默丢弃的垃圾行: 与 v2 版本头相同的行、内嵌 CR/NUL 的行
     * (CR 在行中间, 不会触发 CRLF 归一化)。
     */
    private fun seedMigrationWithPreservableLines(): List<String> {
        val embeddedCr = "garbage\rwith-embedded-cr"
        val embeddedNul = "garbage\u0000with-nul"
        val preservable = listOf(KnownHostsV2Codec.V2_HEADER, embeddedCr, embeddedNul)
        writeKnownHosts(v1Line("h.example", 22, ed25519Blob(1)), *preservable.toTypedArray())
        return preservable
    }

    @Test
    fun `migration preserves body lines equal to the v2 header and lines with embedded CR or NUL`() {
        val preservable = seedMigrationWithPreservableLines()

        manager.getStoredFingerprintState("h.example", 22) // 触发迁移

        val content = knownHostsFile().readText()
        assertTrue(KnownHostsV2Codec.isV2(content))
        // 按 '\n' 切分: Kotlin 的 lines() 会把内嵌 CR 也当换行, 无法用来断言 CR 行完整
        val fileLines = content.split('\n')
        assertEquals("正文里的版本头行不得被静默丢弃: $content", 2, fileLines.count { it == KnownHostsV2Codec.V2_HEADER })
        assertTrue("内嵌 CR 的行必须原样保留: $content", fileLines.contains(preservable[1]))
        assertTrue("含 NUL 的行必须原样保留: $content", fileLines.contains(preservable[2]))

        // 正文里的第二个版本头只是 issue, 不会吞掉后续记录
        val parsed = KnownHostsV2Codec.decode(content) as V2DecodeResult.Parsed
        assertEquals(listOf("h.example"), parsed.entries.map { it.host })
        assertEquals(preservable, parsed.issues.map { it.line })
    }

    @Test
    fun `second read after migration is idempotent with preserved CR NUL and header lines`() {
        seedMigrationWithPreservableLines()
        manager.getStoredFingerprintState("h.example", 22)
        val migrated = knownHostsFile().readText()
        val backup = backupFile().readText()

        manager.getStoredFingerprintState("h.example", 22)
        manager.getStoredHostKeyType("h.example", 22)

        assertEquals(migrated, knownHostsFile().readText())
        assertEquals("第二次读取不得用 v2 内容覆盖备份", backup, backupFile().readText())
    }

    @Test
    fun `host attributable malformed line migrated to v2 still yields CHANGED`() {
        val blob = ed25519Blob(1)
        val malformed = "h.example,2222 ssh-ed25519 !!!not-base64 SHA256:AAAA"
        writeKnownHosts(v1Line("good.example", 22, blob), malformed)

        manager.getStoredFingerprintState("good.example", 22) // 触发迁移
        assertTrue(KnownHostsV2Codec.isV2(knownHostsFile().readText()))

        var trusted: String? = null
        assertEquals(
            HostKeyRepository.CHANGED,
            repository(onFirstTrust = { trusted = it }).check("[h.example]:2222", blob),
        )
        assertNull("迁移后的坏行绝不能触发 TOFU", trusted)
        assertTrue("坏行必须原样保留", knownHostsFile().readText().contains(malformed))
    }

    // ---- 原子写 (TM-02): 落盘格式与语义不变, 只保证替换过程不会留下半截文件 ----

    /** 同目录下遗留的临时文件 (原子写的中间产物), 成功与失败之后都必须为空。 */
    private fun tempFiles(): List<File> =
        tmp.root
            .listFiles()
            .orEmpty()
            .filter { it.name.endsWith(".tmp") }

    @Test
    fun `saveHostKey replaces the previous record for the same host and port`() {
        manager.saveHostKey("replace.example", 22, hostKey("replace.example", 1))
        manager.saveHostKey("replace.example", 22, hostKey("replace.example", 2))

        val matching = knownHostsFile().readLines().filter { it.startsWith("replace.example,22 ") }
        assertEquals(1, matching.size)
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(ed25519Blob(2))),
            manager.getStoredFingerprintState("replace.example", 22),
        )
    }

    @Test
    fun `saveHostKey keeps unrelated lines in their original order`() {
        writeKnownHosts(
            v1Line("first.example", 22, ed25519Blob(1)),
            v1Line("second.example", 22, ed25519Blob(2)),
        )

        manager.saveHostKey("third.example", 22, hostKey("third.example", 1))

        val content = knownHostsFile().readText()
        val first = content.indexOf("first.example,22 ")
        val second = content.indexOf("second.example,22 ")
        val third = content.indexOf("third.example,22 ")
        assertTrue("first 必须在 second 之前: $content", first in 0 until second)
        assertTrue("second 必须在 third 之前: $content", second in 0 until third)
    }

    @Test
    fun `type sidecar round trips through save and remove`() {
        val typesFile = File(tmp.root, "known_hosts_types")
        manager.saveHostKey("side.example", 2222, hostKey("side.example", 1))
        assertEquals(listOf("side.example,2222 ssh-ed25519"), typesFile.readLines())

        manager.saveHostKey("other.example", 22, hostKey("other.example", 2))
        assertTrue(manager.removeHostKey("side.example", 2222))
        assertEquals(listOf("other.example,22 ssh-ed25519"), typesFile.readLines())
    }

    @Test
    fun `successful saves and removes leave no temp files behind`() {
        manager.saveHostKey("tmpcheck.example", 22, hostKey("tmpcheck.example", 1))
        assertTrue(manager.removeHostKey("tmpcheck.example", 22))
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `atomic write failure leaves the target byte identical and deletes the temp file`() {
        val target = knownHostsFile()
        val original = "keep.example,22 ssh-ed25519 AAAA SHA256:keep\n"
        target.writeText(original)
        val before = target.readBytes()
        var attempts = 0

        try {
            atomicWriteText(target, "replacement\n") { _, _, _ ->
                attempts++
                throw IOException("simulated disk full")
            }
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("simulated disk full", e.message)
        }

        assertEquals(1, attempts)
        assertArrayEquals(before, target.readBytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `atomic write falls back to replace when ATOMIC_MOVE is unsupported`() {
        val target = knownHostsFile()
        target.writeText("old\n")
        var atomicAttempts = 0
        var fallbackAttempts = 0

        atomicWriteText(target, "new\n") { source, destination, atomic ->
            if (atomic) {
                atomicAttempts++
                throw AtomicMoveNotSupportedException(source.toString(), destination.toString(), "simulated")
            }
            fallbackAttempts++
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        }

        assertEquals(1, atomicAttempts)
        assertEquals(1, fallbackAttempts)
        assertEquals("new\n", target.readText())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `atomic text write encodes UTF-8 through the shared byte core`() {
        val target = File(tmp.root, "text.txt")

        atomicWriteText(target, "中文 abc\n")

        assertArrayEquals("中文 abc\n".toByteArray(Charsets.UTF_8), target.readBytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `atomic byte write round trips binary content without text decoding`() {
        val target = File(tmp.root, "payload.bin")
        // 0x80..0xFF 区间的任意字节序列不是合法 UTF-8: 走文本路径会被替换成 U+FFFD, 字节路径必须原样保留
        val payload = ByteArray(512) { (it * 37 + 0x80).toByte() }

        atomicWriteBytes(target, payload)

        assertArrayEquals(payload, target.readBytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `atomic byte write of an empty payload replaces the target with an empty file`() {
        val target = File(tmp.root, "empty.bin")
        target.writeBytes(byteArrayOf(1, 2, 3, 4))

        atomicWriteBytes(target, ByteArray(0))

        assertEquals(0L, target.length())
        assertArrayEquals(ByteArray(0), target.readBytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `atomic byte write failure leaves the target byte identical and deletes the temp file`() {
        val target = File(tmp.root, "payload.bin")
        val original = ByteArray(64) { it.toByte() }
        target.writeBytes(original)
        var attempts = 0

        try {
            atomicWriteBytes(target, ByteArray(8) { 0x7F }) { _, _, _ ->
                attempts++
                throw IOException("simulated rename failure")
            }
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("simulated rename failure", e.message)
        }

        assertEquals(1, attempts)
        assertArrayEquals(original, target.readBytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `atomic byte write falls back to replace when ATOMIC_MOVE is unsupported`() {
        val target = File(tmp.root, "payload.bin")
        target.writeBytes(byteArrayOf(9))
        var atomicAttempts = 0
        var fallbackAttempts = 0

        atomicWriteBytes(target, byteArrayOf(1, 2, 3)) { source, destination, atomic ->
            if (atomic) {
                atomicAttempts++
                throw AtomicMoveNotSupportedException(source.toString(), destination.toString(), "simulated")
            }
            fallbackAttempts++
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        }

        assertEquals(1, atomicAttempts)
        assertEquals(1, fallbackAttempts)
        assertArrayEquals(byteArrayOf(1, 2, 3), target.readBytes())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `atomic write deletes the temp file when the content producer fails`() {
        val target = knownHostsFile()
        val original = "keep.example,22 ssh-ed25519 AAAA SHA256:keep\n"
        target.writeText(original)

        try {
            atomicWrite(target, { _ -> throw IOException("simulated producer failure") })
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("simulated producer failure", e.message)
        }

        assertEquals(original, target.readText())
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `concurrent byte writes are only ever observed as a complete payload`() {
        val target = File(tmp.root, "concurrent.bin")
        val payloads = (0 until 4).map { tag -> ByteArray(8 * 1024) { tag.toByte() } }
        target.writeBytes(payloads[0])
        val pool = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        try {
            val writers =
                (0 until 2).map { index ->
                    pool.submit {
                        start.await()
                        repeat(50) { round ->
                            atomicWriteBytes(target, payloads[(index + round) % payloads.size])
                        }
                    }
                }
            val reader =
                pool.submit {
                    start.await()
                    repeat(200) {
                        val observed = target.readBytes()
                        assertTrue(
                            "读到半截内容: ${observed.size}B",
                            payloads.any { it.contentEquals(observed) },
                        )
                    }
                }
            start.countDown()
            (writers + reader).forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertTrue(
            "最终内容必须是某个完整载荷",
            payloads.any { it.contentEquals(target.readBytes()) },
        )
        assertTrue(tempFiles().isEmpty())
    }

    @Test
    fun `saveHostKey failure leaves the old file byte identical and no temp files`() {
        val original = "pinned.example,22 ssh-ed25519 AAAA SHA256:keep\n"
        knownHostsFile().writeText(original)
        val dir = tmp.root
        try {
            assertTrue("临时目录初始必须可写", dir.canWrite())
            assertTrue("chmod 必须成功", dir.setWritable(false))
            // root 无视权限位: 那种环境下由上面的注入失败用例覆盖同一条路径
            if (dir.canWrite()) return
            try {
                manager.saveHostKey("pinned.example", 22, hostKey("pinned.example", 1))
                fail("只读目录下的保存必须失败")
            } catch (_: IOException) {
                // expected
            }
            assertEquals(original, knownHostsFile().readText())
            assertTrue(tempFiles().isEmpty())
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun `concurrent saves and reads leave a consistent file`() {
        val hosts = (1..8).map { "concurrent$it.example" }
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val writers =
                hosts.map { host ->
                    pool.submit {
                        start.await()
                        repeat(10) { manager.saveHostKey(host, 22, hostKey(host, 1)) }
                    }
                }
            val reader =
                pool.submit {
                    start.await()
                    repeat(100) {
                        hosts.forEach { host -> manager.getStoredFingerprintState(host, 22) }
                    }
                }
            start.countDown()
            (writers + reader).forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        hosts.forEach { host ->
            assertEquals(
                StoredFingerprint.Present(standardFingerprint(ed25519Blob(1))),
                manager.getStoredFingerprintState(host, 22),
            )
        }
        // 原子替换保证每一行都是完整的: 空行 (旧实现的换行语义) 或 >=4 字段的记录
        assertTrue(
            "发现半截行: ${knownHostsFile().readLines()}",
            knownHostsFile().readLines().all { it.isEmpty() || it.split(" ").size >= 4 },
        )
        assertTrue(tempFiles().isEmpty())
    }

    // ---- 迁移后台化: 单线程调度器 + 请求合并 + 并发写复查 (虚拟时间, 无 sleep) ----

    /** 计数的调度器包装: 用来断言并发请求只投递一次迁移任务。 */
    private class CountingDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        val dispatched = AtomicInteger()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            dispatched.incrementAndGet()
            delegate.dispatch(context, block)
        }
    }

    /** 首次派发抛 [RejectedExecutionException] (模拟线程池拒绝), 之后正常投递。 */
    private class RejectOnceDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        val dispatched = AtomicInteger()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (dispatched.incrementAndGet() == 1) throw RejectedExecutionException("simulated rejection")
            delegate.dispatch(context, block)
        }
    }

    /** 虚拟时间调度器上的管理器: 迁移只在 `advanceUntilIdle()` 时执行。 */
    private fun managerOn(scheduler: TestCoroutineScheduler): KnownHostsManager =
        KnownHostsManager(context, StandardTestDispatcher(scheduler))

    @Test
    fun `managers constructed with the same scope share it instead of creating their own`() {
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(StandardTestDispatcher(scheduler))
        val first = KnownHostsManager(context, scope)
        val second = KnownHostsManager(context, scope)

        assertSame("第一个 manager 必须原样使用注入的 scope", scope, first.migrationScope)
        assertSame("第二个 manager 必须原样使用注入的 scope", scope, second.migrationScope)
        assertSame(
            "两个 manager 必须共用同一个 Job (不再各自新建 SupervisorJob)",
            scope.coroutineContext[Job],
            first.migrationScope.coroutineContext[Job],
        )
        assertSame(
            "两个 manager 的迁移必须落在同一个 scope 上",
            first.migrationScope,
            second.migrationScope,
        )
    }

    @Test
    fun `migrator uses the caller provided scope verbatim`() {
        val scope = CoroutineScope(StandardTestDispatcher(TestCoroutineScheduler()))
        val migrator = KnownHostsMigrator(knownHostsFile(), typesFile(), backupFile(), Any(), scope)

        assertSame("迁移器不得替换/包装调用方给的 scope", scope, migrator.scope)
    }

    @Test
    fun `init returns immediately and reads keep serving v1 until the dispatcher advances`() {
        val blob = ed25519Blob(1)
        val legacy = legacyFingerprint(blob)
        val original = v1Line("init.example", 22, blob, legacy) + "\n"
        knownHostsFile().writeText(original)
        val scheduler = TestCoroutineScheduler()

        val asyncManager = managerOn(scheduler)

        assertEquals("构造不得执行迁移 (虚拟时间未推进)", 0L, scheduler.currentTime)
        assertEquals("迁移完成前文件必须原样", original, knownHostsFile().readText())
        assertFalse("迁移完成前不得有备份", backupFile().exists())
        // 迁移排队期间读路径继续按 v1 服务: 拿到的是 v1 行里的旧版指纹, 不是迁移后的标准指纹
        assertEquals(
            StoredFingerprint.Present(legacy),
            asyncManager.getStoredFingerprintState("init.example", 22),
        )
        assertEquals("读路径不得推进迁移", 0L, scheduler.currentTime)

        scheduler.advanceUntilIdle()

        assertTrue(KnownHostsV2Codec.isV2(knownHostsFile().readText()))
        assertEquals("备份必须是迁移前的原文", original, backupFile().readText())
        assertEquals(
            StoredFingerprint.Present(standardFingerprint(blob)),
            asyncManager.getStoredFingerprintState("init.example", 22),
        )
    }

    @Test
    fun `write during migration is re-checked under the lock and never lost`() {
        val first = ed25519Blob(1)
        knownHostsFile().writeText(v1Line("first.example", 22, first) + "\n")
        val scheduler = TestCoroutineScheduler()
        val asyncManager = managerOn(scheduler)
        // 迁移已解析完旧快照、尚未取锁提交时插入一次写
        asyncManager.beforeMigrationCommit = {
            asyncManager.beforeMigrationCommit = null
            asyncManager.saveHostKey("second.example", 22, hostKey("second.example", 2))
        }

        scheduler.advanceUntilIdle()

        val afterAbort = knownHostsFile().readText()
        assertFalse("迁移必须因并发写而放弃本轮: $afterAbort", KnownHostsV2Codec.isV2(afterAbort))
        assertTrue("迁移期间的写不得丢失: $afterAbort", afterAbort.contains("second.example,22 "))

        // 下一次访问重新迁移, 两条记录都在
        asyncManager.getStoredFingerprintState("first.example", 22)
        scheduler.advanceUntilIdle()

        val parsed = KnownHostsV2Codec.decode(knownHostsFile().readText()) as V2DecodeResult.Parsed
        assertEquals(setOf("first.example", "second.example"), parsed.entries.map { it.host }.toSet())
    }

    @Test
    fun `failed migration keeps v1 and retries on a later access`() {
        val blob = ed25519Blob(1)
        val original = v1Line("retry.example", 22, blob) + "\n"
        knownHostsFile().writeText(original)
        // 备份路径被非空目录占住: 原子替换必然失败 (与权限位无关, root 下同样确定)
        val blocker = backupFile()
        assertTrue(blocker.mkdirs())
        File(blocker, "keep").writeText("x")
        val scheduler = TestCoroutineScheduler()
        val asyncManager = managerOn(scheduler)
        var attempts = 0
        asyncManager.beforeMigrationCommit = { attempts++ }

        asyncManager.getStoredFingerprintState("retry.example", 22)
        scheduler.advanceUntilIdle()

        assertEquals(1, attempts)
        assertEquals("迁移失败必须保留 v1 原文", original, knownHostsFile().readText())
        assertTrue(tempFiles().isEmpty())

        // 排除故障后, 下一次访问重新投递并成功
        assertTrue(File(blocker, "keep").delete())
        assertTrue(blocker.delete())
        asyncManager.getStoredFingerprintState("retry.example", 22)
        scheduler.advanceUntilIdle()

        assertEquals("失败后必须能重试", 2, attempts)
        assertTrue(KnownHostsV2Codec.isV2(knownHostsFile().readText()))
        assertEquals(original, backupFile().readText())
    }

    @Test
    fun `migration requests are coalesced and success is idempotent`() {
        knownHostsFile().writeText(v1Line("coalesce.example", 22, ed25519Blob(1)) + "\n")
        val scheduler = TestCoroutineScheduler()
        val counting = CountingDispatcher(StandardTestDispatcher(scheduler))
        val asyncManager = KnownHostsManager(context, counting)
        var commits = 0
        asyncManager.beforeMigrationCommit = { commits++ }

        repeat(5) { asyncManager.getStoredFingerprintState("coalesce.example", 22) }
        scheduler.advanceUntilIdle()

        assertEquals("并发请求必须合并成一次迁移", 1, commits)
        assertEquals("只允许投递一个迁移任务", 1, counting.dispatched.get())
        val backup = backupFile().readText()

        asyncManager.getStoredFingerprintState("coalesce.example", 22)
        asyncManager.saveHostKey("other.example", 22, hostKey("other.example", 2))
        scheduler.advanceUntilIdle()

        assertEquals("已有 v2 时不得再进入迁移", 1, commits)
        assertEquals("迁移后的写不得覆盖备份", backup, backupFile().readText())
        val parsed = KnownHostsV2Codec.decode(knownHostsFile().readText()) as V2DecodeResult.Parsed
        assertEquals(setOf("coalesce.example", "other.example"), parsed.entries.map { it.host }.toSet())
    }

    @Test
    fun `migration exception is logged as warning and retried on the next access`() {
        knownHostsFile().writeText(v1Line("crash.example", 22, ed25519Blob(1)) + "\n")
        val scheduler = TestCoroutineScheduler()
        val escaped = mutableListOf<Throwable>()
        val scope =
            CoroutineScope(
                StandardTestDispatcher(scheduler) + SupervisorJob() +
                    CoroutineExceptionHandler { _, t -> escaped += t },
            )
        val migrator = KnownHostsMigrator(knownHostsFile(), typesFile(), backupFile(), Any(), scope)
        var attempts = 0
        migrator.beforeCommit = {
            attempts++
            if (attempts == 1) error("simulated migration failure")
        }
        val log = Mockito.mockStatic(Log::class.java)
        try {
            migrator.request()
            scheduler.advanceUntilIdle()

            // 异常必须停在迁移协程内 (SupervisorJob 下逃出去就交给 uncaught handler, Android 上直接崩溃)
            assertTrue("迁移异常不得交给 uncaught/handler: $escaped", escaped.isEmpty())
            assertFalse("失败的一轮不得迁移", KnownHostsV2Codec.isV2(knownHostsFile().readText()))
            log.verify {
                Log.w(
                    "KnownHosts",
                    "known_hosts v2 迁移任务异常, 保留 v1 原文件并继续按 v1 读取: simulated migration failure",
                )
            }

            migrator.request()
            scheduler.advanceUntilIdle()

            assertEquals("失败后必须能重新投递", 2, attempts)
            assertTrue("重试必须完成迁移", KnownHostsV2Codec.isV2(knownHostsFile().readText()))
            assertTrue(escaped.isEmpty())
        } finally {
            log.close()
        }
    }

    @Test
    fun `cancelled migration scope does not wedge the scheduled flag`() {
        val scheduler = TestCoroutineScheduler()
        val counting = CountingDispatcher(StandardTestDispatcher(scheduler))
        val job = Job()
        val scope = CoroutineScope(counting + job)
        val migrator = KnownHostsMigrator(knownHostsFile(), typesFile(), backupFile(), Any(), scope)

        migrator.request()
        // 任务已投递但还没执行就被取消: 协程体 (旧的 finally 复位点) 永远不会跑
        job.cancel()
        scheduler.advanceUntilIdle()
        migrator.request()
        scheduler.advanceUntilIdle()

        assertEquals("被取消的 scope 不得让 scheduled 永久为 true", 2, counting.dispatched.get())
    }

    @Test
    fun `rejected migration dispatch does not wedge the scheduled flag`() {
        knownHostsFile().writeText(v1Line("retry.example", 22, ed25519Blob(1)) + "\n")
        val scheduler = TestCoroutineScheduler()
        val rejecting = RejectOnceDispatcher(StandardTestDispatcher(scheduler))
        val scope =
            CoroutineScope(
                rejecting + SupervisorJob() + CoroutineExceptionHandler { _, _ -> },
            )
        val migrator = KnownHostsMigrator(knownHostsFile(), typesFile(), backupFile(), Any(), scope)

        // kotlinx 1.10.1 的派发拒绝在完成协程后会同步重抛到 launch 调用点
        val rejection = runCatching { migrator.request() }.exceptionOrNull()
        assertTrue("派发拒绝必须重抛给调用点: $rejection", rejection is RejectedExecutionException)

        migrator.request()
        scheduler.advanceUntilIdle()

        assertEquals(2, rejecting.dispatched.get())
        assertTrue("拒绝后必须能重新投递并完成迁移", KnownHostsV2Codec.isV2(knownHostsFile().readText()))
    }

    @Test
    fun `unreadable known_hosts during init skips migration and retries once it becomes readable`() {
        val blob = ed25519Blob(1)
        val original = v1Line("recovered.example", 2222, blob) + "\n"
        // known_hosts 是目录: exists() 为 true 但 readText() 必失败 (与权限位无关, root 下同样确定)
        assertTrue(knownHostsFile().mkdirs())

        // 构造不得抛异常: 迁移读不出内容就静默放弃, 不产生备份/类型旁路表, 也不改动那个目录
        val recovered = KnownHostsManager(context)
        assertTrue("known_hosts 必须仍是那个目录", knownHostsFile().isDirectory)
        assertFalse("读不出来时不得迁移出备份", backupFile().exists())
        assertFalse("读不出来时不得写类型旁路表", typesFile().exists())

        // 读路径 fail closed: 文件存在但读不出来必须原样抛出, 绝不能当成「没有记录」去 TOFU
        try {
            recovered.getStoredFingerprintState("recovered.example", 2222)
            fail("读不出来必须 fail closed, 不能返回 Absent")
        } catch (e: IOException) {
            assertTrue("异常必须来自 known_hosts 读取: $e", e.message.orEmpty().contains("known_hosts"))
        }
        assertFalse("失败的读不得触发迁移", backupFile().exists())

        // 目录换成合法 v1 文件: 下一次访问重新投递迁移, 这次成功
        assertTrue(knownHostsFile().delete())
        knownHostsFile().writeText(original)

        assertEquals(
            StoredFingerprint.Present(standardFingerprint(blob)),
            recovered.getStoredFingerprintState("recovered.example", 2222),
        )
        assertTrue("恢复可读后必须迁移到 v2", KnownHostsV2Codec.isV2(knownHostsFile().readText()))
        assertEquals("备份必须是迁移前的 v1 原文", original, backupFile().readText())
    }
}
