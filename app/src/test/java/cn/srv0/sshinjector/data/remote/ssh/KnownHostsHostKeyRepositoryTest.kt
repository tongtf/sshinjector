package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import cn.srv0.sshinjector.domain.obs.LogLevel
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.mockito.kotlin.isA
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * KnownHostsHostKeyRepository 的 check() 返回值矩阵——JSch KEX 前置校验契约
 * (StrictHostKeyChecking=yes: OK 放行 / CHANGED 中止认证 / NOT_INCLUDED 中止认证)。
 */
class KnownHostsHostKeyRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var knownHosts: KnownHostsManager
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = Mockito.mock(Context::class.java)
        whenever(context.filesDir).thenReturn(tmp.root)
        knownHosts = KnownHostsManager(context)
    }

    /** 合法 host key blob：4 字节长度前缀 + "ssh-ed25519" + 载荷（HostKey.GUESS 读 key[8]/key[10]）。 */
    private fun blob(tag: Int): ByteArray {
        val type = "ssh-ed25519".toByteArray()
        val out = ByteArray(4 + type.size + 32)
        out[3] = type.size.toByte()
        type.copyInto(out, 4)
        out.fill(tag.toByte(), 4 + type.size)
        return out
    }

    /** 独立复现 OpenSSH 标准指纹公式：SHA256 over raw blob, base64 无填充。 */
    private fun fingerprint(key: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /** 旧版非标公式 (SHA256 over base64(blob) ASCII, 带填充)：升级前入库的指纹仍须被接受。 */
    private fun legacyFingerprint(key: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(Base64.getEncoder().encodeToString(key).toByteArray())
        return "SHA256:" + Base64.getEncoder().encodeToString(digest.digest())
    }

    /**
     * 首次信任现在必须显式确认 (不再静默 TOFU): 本文件聚焦记录读写,
     * 用恒批准的 UI 保留原用例语义; 拒绝/超时/冲突路径见 `HostKeyTrustWiringTest`。
     */
    private fun approvingTrust(): HostKeyTrustCoordinator = HostKeyTrustCoordinator(HostKeyTrustUi { true })

    private fun repo(
        expectedFingerprint: String? = null,
        onFirstTrust: (String) -> Unit = {},
        appLog: (String, LogLevel) -> Unit = { _, _ -> },
    ) = KnownHostsHostKeyRepository(
        knownHosts,
        "h.example",
        2222,
        expectedFingerprint,
        hostKeyTrust = approvingTrust(),
        onFirstTrust = onFirstTrust,
        appLog = appLog,
    )

    @Test
    fun `check returns OK when configured fingerprint matches`() {
        val key = blob(1)
        assertEquals(HostKeyRepository.OK, repo(fingerprint(key)).check("h.example", key))
    }

    @Test
    fun `check returns CHANGED when configured fingerprint mismatches`() {
        assertEquals(HostKeyRepository.CHANGED, repo("SHA256:stale").check("h.example", blob(1)))
    }

    @Test
    fun `check accepts legacy non-standard fingerprint configured before upgrade`() {
        // 升级前用户按旧公式核对并配置的指纹必须继续有效, 否则存量服务器全部 CHANGED
        assertEquals(HostKeyRepository.OK, repo(legacyFingerprint(blob(1))).check("h.example", blob(1)))
    }

    @Test
    fun `check accepts legacy stored tofu record from before upgrade`() {
        val key = blob(1)
        // 模拟升级前落盘的 known_hosts 行 (旧公式指纹 + 双重 base64 key)
        val line =
            "h.example,2222 ssh-ed25519 " +
                Base64.getEncoder().encodeToString(Base64.getEncoder().encodeToString(key).toByteArray()) +
                " " + legacyFingerprint(key)
        File(tmp.root, "known_hosts").writeText(line)

        var trusted: String? = null
        val result = repo(onFirstTrust = { trusted = it }).check("h.example", key)
        assertEquals(HostKeyRepository.OK, result)
        assertEquals(null, trusted) // 不得当作陌生人重新 TOFU
    }

    @Test
    fun `new tofu record uses openssh standard fingerprint`() {
        var trusted: String? = null
        val key = blob(1)
        repo(onFirstTrust = { trusted = it }).check("h.example", key)
        // 可与 ssh-keygen -lf 输出带外对账的标准格式 (raw blob 摘要 + 无填充)
        assertEquals(fingerprint(key), trusted)
        assertTrue(trusted!!.matches(Regex("SHA256:[A-Za-z0-9+/]{43}")))
    }

    @Test
    fun `check accepts unknown host with TOFU and saves record`() {
        var trusted: String? = null
        val key = blob(1)
        val result = repo(onFirstTrust = { trusted = it }).check("h.example", key)

        assertEquals(HostKeyRepository.OK, result)
        assertEquals(fingerprint(key), trusted)
        assertTrue(File(tmp.root, "known_hosts").readText().contains("h.example,2222 "))
    }

    @Test
    fun `check returns OK for stored matching key without re-trusting`() {
        val key = blob(1)
        repo().check("h.example", key)

        var trusted: String? = null
        val result = repo(onFirstTrust = { trusted = it }).check("h.example", key)

        assertEquals(HostKeyRepository.OK, result)
        assertEquals(null, trusted)
    }

    @Test
    fun `check returns CHANGED when stored key differs`() {
        repo().check("h.example", blob(1))
        assertEquals(HostKeyRepository.CHANGED, repo().check("h.example", blob(2)))
    }

    @Test
    fun `check binds host-port so bracketed chost from jsch still matches`() {
        repo().check("[h.example]:2222", blob(1))
        assertEquals(HostKeyRepository.OK, repo().check("h.example", blob(1)))
        assertEquals(HostKeyRepository.CHANGED, repo().check("[h.example]:2222", blob(2)))
    }

    @Test
    fun `getHostKey returns empty array instead of null before any record`() {
        // JSch 在 check==OK 后对返回值直接取 .length——null 会 NPE
        assertEquals(0, repo().getHostKey("[h.example]:2222", "ssh-ed25519").size)
    }

    @Test
    fun `first trust emits visible app log`() {
        val key = blob(1)
        val logs = mutableListOf<String>()
        val repository =
            KnownHostsHostKeyRepository(
                knownHosts,
                "h.example",
                2222,
                null,
                hostKeyTrust = approvingTrust(),
                onFirstTrust = {},
                appLog = { message, _ -> logs.add(message) },
            )

        assertEquals(HostKeyRepository.OK, repository.check("h.example", key))

        assertEquals(1, logs.size)
        assertTrue(logs.first().contains("主机密钥首次信任"))
        assertTrue(logs.first().contains(fingerprint(key)))
    }

    @Test
    fun `already trusted key does not re-emit first trust log`() {
        repo().check("h.example", blob(1))

        val logs = mutableListOf<String>()
        val repository =
            KnownHostsHostKeyRepository(
                knownHosts,
                "h.example",
                2222,
                null,
                onFirstTrust = {},
                appLog = { message, _ -> logs.add(message) },
            )
        assertEquals(HostKeyRepository.OK, repository.check("h.example", blob(1)))

        assertTrue(logs.isEmpty())
    }

    @Test
    fun `add stores key readable through getHostKey`() {
        val key = HostKey("h.example", HostKey.GUESS, blob(1))
        repo().add(key, null)

        val keys = repo().getHostKey(null, "ssh-ed25519")
        assertEquals(1, keys.size)
        assertArrayEquals(blob(1), Base64.getDecoder().decode(keys[0].getKey()))
    }

    @Test
    fun `unreadable known_hosts fails closed instead of re-trusting the host`() {
        // 文件存在但不可读 (这里是目录) → 不能当作"陌生主机"静默 TOFU 放行并改写记录。
        // 只能把异常冒泡出去让 KEX 中止 (fail-closed); 只有"文件不存在"才允许首连 TOFU。
        File(tmp.root, "known_hosts").delete()
        File(tmp.root, "known_hosts").mkdirs()
        val broken = KnownHostsManager(context)

        var trusted: String? = null
        val thrown =
            runCatching {
                KnownHostsHostKeyRepository(broken, "h.example", 2222, null, onFirstTrust = { trusted = it })
                    .check("h.example", blob(1))
            }.exceptionOrNull()

        assertNotNull("读不出来的 known_hosts 必须让 check() 失败 (不能返回 OK/TOFU)", thrown)
        assertEquals("读不出来时不得 TOFU 保存", null, trusted)
    }

    // ---- DB↔文件回填 (healIfAbsent): DB 已核实密钥而文件无记录时补写一次 ----

    private fun knownHostsFile(): File = File(tmp.root, "known_hosts")

    private fun typesFile(): File = File(tmp.root, "known_hosts_types")

    private fun capturedLogs(): MutableList<Pair<String, LogLevel>> = mutableListOf()

    @Test
    fun `db verified key is healed into an empty known_hosts exactly once`() {
        val key = blob(1)
        val logs = capturedLogs()
        var trusted: String? = null

        val result =
            repo(fingerprint(key), onFirstTrust = { trusted = it }, appLog = { m, l -> logs += m to l })
                .check("h.example", key)

        assertEquals(HostKeyRepository.OK, result)
        assertEquals("DB 命中不是首次信任, 不得回调 onFirstTrust", null, trusted)
        assertEquals(
            StoredFingerprint.Present(fingerprint(key)),
            knownHosts.getStoredFingerprintState("h.example", 2222),
        )
        assertEquals(1, logs.size)
        assertEquals(LogLevel.INFO, logs.single().second)
        assertEquals("已回填主机指纹到 known_hosts · h.example:2222", logs.single().first)
    }

    @Test
    fun `heal writes the key type sidecar when known`() {
        assertEquals(HostKeyRepository.OK, repo(fingerprint(blob(1))).check("h.example", blob(1)))
        assertTrue(typesFile().readText().contains("h.example,2222 ssh-ed25519"))
    }

    @Test
    fun `second check after heal does not rewrite known_hosts`() {
        val key = blob(1)
        repo(fingerprint(key)).check("h.example", key)
        // 先读一次让 v1→v2 迁移发生 (迁移是既有读路径行为, 不属于回填), 之后文件才稳定
        knownHosts.getStoredFingerprintState("h.example", 2222)
        val afterHeal = knownHostsFile().readText()

        val logs = capturedLogs()
        val result = repo(fingerprint(key), appLog = { m, l -> logs += m to l }).check("h.example", key)

        assertEquals(HostKeyRepository.OK, result)
        assertEquals(afterHeal, knownHostsFile().readText())
        assertTrue("已有记录不得再回填: $logs", logs.isEmpty())
    }

    @Test
    fun `db fingerprint mismatch never heals`() {
        val logs = capturedLogs()
        val result = repo("SHA256:stale", appLog = { m, l -> logs += m to l }).check("h.example", blob(1))

        assertEquals(HostKeyRepository.CHANGED, result)
        assertEquals("", knownHostsFile().readText())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `malformed known_hosts record is never healed even when db matches`() {
        val malformed = "h.example,2222 ssh-ed25519 AAAA !!!not-base64"
        knownHostsFile().writeText(malformed)
        val logs = capturedLogs()

        val result =
            repo(fingerprint(blob(1)), appLog = { m, l -> logs += m to l }).check("h.example", blob(1))

        assertEquals(HostKeyRepository.CHANGED, result)
        assertEquals("损坏行必须原样保留", malformed, knownHostsFile().readText())
        assertEquals(1, logs.size)
        assertEquals(LogLevel.ERROR, logs.single().second)
        assertTrue(logs.single().first.contains("主机密钥记录损坏"))
    }

    @Test
    fun `issue line with leading whitespace or tab separator still fails closed instead of first trust`() {
        val key = blob(1)
        val lines =
            listOf(
                "  h.example,2222 ssh-ed25519 !!!not-base64 SHA256:AAAA",
                "h.example,2222\tssh-ed25519\t!!!not-base64\tSHA256:AAAA",
            )
        for (line in lines) {
            knownHostsFile().writeText(KnownHostsV2Codec.encode(emptyList(), listOf(line)))
            var trusted: String? = null
            val logs = capturedLogs()

            val result =
                repo(onFirstTrust = { trusted = it }, appLog = { m, l -> logs += m to l })
                    .check("h.example", key)

            assertEquals("line=$line", HostKeyRepository.CHANGED, result)
            assertNull("line=$line 损坏行绝不能触发 TOFU", trusted)
            assertTrue("line=$line", logs.single().first.contains("主机密钥记录损坏"))
        }
    }

    @Test
    fun `existing mismatched file entry is never overwritten by heal`() {
        knownHosts.saveHostKey("h.example", 2222, HostKey("h.example", HostKey.GUESS, blob(2)))
        // 先读一次完成 v1→v2 迁移, 之后文件内容才只可能被写路径改变
        knownHosts.getStoredFingerprintState("h.example", 2222)
        val before = knownHostsFile().readText()
        val logs = capturedLogs()

        val result =
            repo(fingerprint(blob(1)), appLog = { m, l -> logs += m to l }).check("h.example", blob(1))

        assertEquals(HostKeyRepository.CHANGED, result)
        assertEquals(before, knownHostsFile().readText())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `heal write failure still returns OK with one warning and leaves the file untouched`() {
        val dir = tmp.root
        try {
            assertTrue("临时目录初始必须可写", dir.canWrite())
            assertTrue("chmod 必须成功", dir.setWritable(false))
            // root 无视权限位: 那种环境下无法注入写失败 (与 KnownHostsManagerTest 同一处理)
            if (dir.canWrite()) return

            val logs = capturedLogs()
            val result =
                repo(fingerprint(blob(1)), appLog = { m, l -> logs += m to l }).check("h.example", blob(1))

            assertEquals("DB 已核实: 回填失败不得把连接判成 CHANGED/TOFU", HostKeyRepository.OK, result)
            assertEquals("", knownHostsFile().readText())
            assertEquals(1, logs.size)
            assertEquals(LogLevel.WARNING, logs.single().second)
            assertTrue(logs.single().first.contains("主机指纹回填 known_hosts 失败"))
        } finally {
            dir.setWritable(true)
        }
    }

    // ---- 回填未生效的归因: saveIfAbsent 返回 null 后只读重查一次, 不再写 ----

    /**
     * [saveIfAbsent] 返回 null (文件锁内复查发现已有记录) 的归因用例:
     * [states] 依次是 check 入口的那次读取与回填后的重查结果; 断言只尝试写一次。
     */
    private fun checkWithSkippedHeal(
        presented: String,
        states: List<StoredFingerprint>,
        logs: MutableList<Pair<String, LogLevel>>,
    ): Int {
        val mocked: KnownHostsManager = mock()
        whenever(mocked.getStoredFingerprintState("h.example", 2222))
            .thenReturn(states.first(), *states.drop(1).toTypedArray())
        whenever(mocked.saveIfAbsent(anyString(), anyInt(), isA<HostKey>())).thenReturn(null)
        val result =
            KnownHostsHostKeyRepository(
                mocked,
                "h.example",
                2222,
                presented,
                hostKeyTrust = approvingTrust(),
                appLog = { message, level -> logs += message to level },
            ).check("h.example", blob(1))
        verify(mocked, times(1)).saveIfAbsent(anyString(), anyInt(), isA<HostKey>())
        return result
    }

    @Test
    fun `heal skipped by a different stored fingerprint logs one warning and never overwrites`() {
        val key = blob(1)
        val presented = fingerprint(key)
        val different = fingerprint(blob(2))
        val logs = capturedLogs()

        val result =
            checkWithSkippedHeal(
                presented,
                listOf(StoredFingerprint.Absent, StoredFingerprint.Present(different)),
                logs,
            )

        assertEquals("DB 已核实: 文件出现不同指纹不得把连接判成 CHANGED/TOFU", HostKeyRepository.OK, result)
        assertEquals(1, logs.size)
        assertEquals(LogLevel.WARNING, logs.single().second)
        val message = logs.single().first
        assertTrue("必须指明未覆盖: $message", message.startsWith("known_hosts 已存在不同指纹，未覆盖 · h.example:2222"))
        assertTrue("必须带已有值: $message", message.contains(different))
        assertTrue("必须带本次呈现值: $message", message.contains(presented))
    }

    @Test
    fun `heal skipped by a malformed record logs one warning`() {
        val presented = fingerprint(blob(1))
        val logs = capturedLogs()

        val result =
            checkWithSkippedHeal(
                presented,
                listOf(
                    StoredFingerprint.Absent,
                    StoredFingerprint.Malformed("MALFORMED: 条目 blob 被截断"),
                ),
                logs,
            )

        assertEquals(HostKeyRepository.OK, result)
        assertEquals(1, logs.size)
        assertEquals(LogLevel.WARNING, logs.single().second)
        assertEquals("known_hosts 记录损坏，未回填 · h.example:2222", logs.single().first)
    }

    @Test
    fun `heal that leaves the record absent logs one warning`() {
        val presented = fingerprint(blob(1))
        val logs = capturedLogs()

        val result =
            checkWithSkippedHeal(
                presented,
                listOf(StoredFingerprint.Absent, StoredFingerprint.Absent),
                logs,
            )

        assertEquals(HostKeyRepository.OK, result)
        assertEquals(listOf("回填未生效 · h.example:2222" to LogLevel.WARNING), logs.toList())
    }

    @Test
    fun `heal skipped because an equal record appeared logs nothing`() {
        val presented = fingerprint(blob(1))
        val logs = capturedLogs()

        val result =
            checkWithSkippedHeal(
                presented,
                listOf(StoredFingerprint.Absent, StoredFingerprint.Present(presented)),
                logs,
            )

        assertEquals(HostKeyRepository.OK, result)
        assertTrue("同指纹由并发写者保存: 不得记日志: $logs", logs.isEmpty())
    }

    @Test
    fun `heal skipped by a legacy padded token of the same fingerprint logs nothing`() {
        // 旧版非标 token = 同一 digest 的带填充 base64: 与标准无填充写法只差尾部 '=', 不是冲突
        val presented = fingerprint(blob(1))
        val legacyPadded = "$presented="
        val logs = capturedLogs()

        val result =
            checkWithSkippedHeal(
                presented,
                listOf(StoredFingerprint.Absent, StoredFingerprint.Present(legacyPadded)),
                logs,
            )

        assertEquals(HostKeyRepository.OK, result)
        assertTrue("同一 digest 的旧版带填充 token 不得误报「不同指纹」: $logs", logs.isEmpty())
    }

    @Test
    fun `heal skipped by a whitespace wrapped token of the same fingerprint logs nothing`() {
        val presented = fingerprint(blob(1))
        val logs = capturedLogs()

        val result =
            checkWithSkippedHeal(
                presented,
                listOf(StoredFingerprint.Absent, StoredFingerprint.Present(" $presented ")),
                logs,
            )

        assertEquals(HostKeyRepository.OK, result)
        assertTrue("首尾空白不是指纹差异: $logs", logs.isEmpty())
    }

    @Test
    fun `heal skipped by a padded different fingerprint warns with both raw values`() {
        // 归一只能抹掉填充: 不同 digest 仍必须告警, 且日志打印原文 (带填充), 不是归一后的形式
        val presented = fingerprint(blob(1))
        val differentRaw = fingerprint(blob(2)) + "="
        val logs = capturedLogs()

        val result =
            checkWithSkippedHeal(
                presented,
                listOf(StoredFingerprint.Absent, StoredFingerprint.Present(differentRaw)),
                logs,
            )

        assertEquals(HostKeyRepository.OK, result)
        assertEquals(
            listOf(
                "known_hosts 已存在不同指纹，未覆盖 · h.example:2222" +
                    " — 已有 $differentRaw / 本次呈现 $presented" to LogLevel.WARNING,
            ),
            logs.toList(),
        )
    }

    @Test
    fun `heal re-read failure logs one warning and still returns OK`() {
        val presented = fingerprint(blob(1))
        val mocked: KnownHostsManager = mock()
        whenever(mocked.getStoredFingerprintState("h.example", 2222))
            .thenReturn(StoredFingerprint.Absent)
            .thenThrow(RuntimeException("known_hosts unreadable"))
        whenever(mocked.saveIfAbsent(anyString(), anyInt(), isA<HostKey>())).thenReturn(null)
        val logs = capturedLogs()

        val result =
            KnownHostsHostKeyRepository(
                mocked,
                "h.example",
                2222,
                presented,
                hostKeyTrust = approvingTrust(),
                appLog = { message, level -> logs += message to level },
            ).check("h.example", blob(1))

        assertEquals(HostKeyRepository.OK, result)
        assertEquals(1, logs.size)
        assertEquals(LogLevel.WARNING, logs.single().second)
        assertTrue(logs.single().first.startsWith("回填未生效 · h.example:2222"))
        verify(mocked, times(1)).saveIfAbsent(anyString(), anyInt(), isA<HostKey>())
    }

    // ---- 并发回填: 两条 KEX 同时 heal, 文件锁内只能有一个真正写入 ----

    /**
     * 并发回填: 两个 check() 同时看到「DB 指纹命中 + known_hosts 无记录」。
     *
     * 交错由 mock 钉死而不是赌线程时序: 第一个 [KnownHostsManager.saveIfAbsent] 调用阻塞到
     * 第二个也进入; 第二个模拟「文件锁内复查发现记录已存在」返回 null,
     * 第一个返回写入的指纹。恰好一条 INFO 回填日志、无 WARNING
     * (重复写或重复记日志都会让这里变红)。
     *
     * 第二个等待者返回 null 后会只读重查: 此时文件里已是被第一个写入的**同指纹**记录,
     * 所以必须无日志 (若重查仍是 Absent, 新代码会按「回填未生效」记 WARNING)。
     */
    @Test
    fun `concurrent heal of an absent record writes once and logs once`() =
        runTest(timeout = 30.seconds) {
            val key = blob(1)
            val presented = fingerprint(key)
            val mocked: KnownHostsManager = mock()
            val savedByFirst = AtomicBoolean(false)
            whenever(mocked.getStoredFingerprintState("h.example", 2222)).thenAnswer {
                if (savedByFirst.get()) StoredFingerprint.Present(presented) else StoredFingerprint.Absent
            }
            val saveEntries = AtomicInteger(0)
            val secondEntered = CompletableDeferred<Unit>()
            whenever(mocked.saveIfAbsent(anyString(), anyInt(), isA<HostKey>())).thenAnswer {
                if (saveEntries.incrementAndGet() == 1) {
                    // 第一个调用者「持有文件锁」: 等第二个也进来才放行 (有界等待, 超时即失败)
                    runBlocking { withTimeout(10_000) { secondEntered.await() } }
                    presented
                } else {
                    // 文件锁内复查: 记录已由另一个等待者写入 → 不重复写。
                    // 先置位再放行第一个: 之后的重查必须看到同指纹记录 (不再有"仍是 Absent"的窗口)。
                    savedByFirst.set(true)
                    secondEntered.complete(Unit)
                    null
                }
            }
            val logs = CopyOnWriteArrayList<Pair<String, LogLevel>>()
            val repository =
                KnownHostsHostKeyRepository(
                    mocked,
                    "h.example",
                    2222,
                    presented,
                    hostKeyTrust = approvingTrust(),
                    appLog = { message, level -> logs += message to level },
                )

            val results =
                withContext(Dispatchers.Default) {
                    listOf(
                        async { repository.check("h.example", key) },
                        async { repository.check("h.example", key) },
                    ).awaitAll()
                }

            assertEquals(listOf(HostKeyRepository.OK, HostKeyRepository.OK), results)
            assertEquals("两个等待者都必须进入文件锁入口", 2, saveEntries.get())
            verify(mocked, times(2)).saveIfAbsent(anyString(), anyInt(), isA<HostKey>())
            assertEquals(
                listOf("已回填主机指纹到 known_hosts · h.example:2222" to LogLevel.INFO),
                logs.toList(),
            )
            assertTrue("并发回填不得产生 WARNING: $logs", logs.none { it.second == LogLevel.WARNING })
        }

    @Test
    fun `mismatched db fingerprint never enters saveIfAbsent`() {
        val mocked: KnownHostsManager = mock()
        whenever(mocked.getStoredFingerprintState("h.example", 2222)).thenReturn(StoredFingerprint.Absent)
        val logs = CopyOnWriteArrayList<Pair<String, LogLevel>>()

        val result =
            KnownHostsHostKeyRepository(
                mocked,
                "h.example",
                2222,
                "SHA256:stale",
                hostKeyTrust = approvingTrust(),
                appLog = { message, level -> logs += message to level },
            ).check("h.example", blob(1))

        assertEquals(HostKeyRepository.CHANGED, result)
        verify(mocked, never()).saveIfAbsent(anyString(), anyInt(), isA<HostKey>())
        assertTrue("DB 指纹不匹配不得回填: $logs", logs.isEmpty())
    }
}
