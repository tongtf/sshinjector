package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import com.jcraft.jsch.HostKeyRepository
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * `check()` 与首次信任闸门的接线回归: 批准才落盘 (且只落一次), 拒绝/冲突/超时/取消零写入,
 * 已有记录 (DB 或文件) 与损坏行永不弹窗。
 *
 * 全部有界: 用真实 [HostKeyTrustGate]/[HostKeyTrustCoordinator] 驱动, 通过
 * `pending` StateFlow 等到提示出现再作答 ([AWAIT_MS]), 检查在独立线程上跑并以
 * [Future.get] 限时收尾, 不 sleep 赌时序。
 */
class HostKeyTrustWiringTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var manager: KnownHostsManager
    private lateinit var gate: HostKeyTrustGate
    private val executor = Executors.newCachedThreadPool()

    @Before
    fun setUp() {
        val context = Mockito.mock(Context::class.java)
        whenever(context.filesDir).thenReturn(tmp.root)
        manager = KnownHostsManager(context)
    }

    @After
    fun tearDown() {
        // 失败路径也要把等待组放掉, 否则提示协程留在线程池里
        if (::gate.isInitialized) gate.cancelAll()
        executor.shutdownNow()
    }

    /** 合法 host key blob: 4 字节长度前缀 + "ssh-ed25519" + 32 字节载荷。 */
    private fun blob(tag: Int): ByteArray {
        val type = "ssh-ed25519".toByteArray()
        val out = ByteArray(4 + type.size + 32)
        out[3] = type.size.toByte()
        type.copyInto(out, 4)
        out.fill(tag.toByte(), 4 + type.size)
        return out
    }

    /** 独立复现 OpenSSH 标准指纹公式: SHA256 over raw blob, base64 无填充。 */
    private fun fingerprint(key: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    private fun knownHostsFile(): File = File(tmp.root, "known_hosts")

    private fun savedLines(): List<String> = knownHostsFile().readLines().filter { it.startsWith("h.example,2222 ") }

    /** 建一对真实的 gate + coordinator (生产同构, 只是 timeout 可缩短)。 */
    private fun newGate(timeoutMillis: Long = 120_000L): HostKeyTrustCoordinator {
        lateinit var created: HostKeyTrustGate
        val coordinator =
            HostKeyTrustCoordinator(
                HostKeyTrustUi { presentation -> created.confirm(presentation) },
                timeoutMillis,
            )
        created = HostKeyTrustGate { coordinator }
        // 闸门默认不可见 (fail closed): 默认按 MainActivity 已 onStart 装配,
        // 需要验证"UI 不可见"的用例自己再 setUiAvailable(false)。
        created.setUiAvailable(true)
        gate = created
        return coordinator
    }

    private fun repository(
        expectedFingerprint: String? = null,
        coordinator: HostKeyTrustCoordinator? = null,
        onFirstTrust: (String) -> Unit = {},
    ): KnownHostsHostKeyRepository =
        KnownHostsHostKeyRepository(
            manager,
            "h.example",
            2222,
            expectedFingerprint,
            hostKeyTrust = coordinator,
            appLog = { _, _ -> },
            onFirstTrust = onFirstTrust,
        )

    private fun submitCheck(
        repository: KnownHostsHostKeyRepository,
        key: ByteArray = blob(1),
    ): Future<Int> = executor.submit<Int> { repository.check("h.example", key) }

    /** 等到对话框数据真的出现; 超时即失败, 不 sleep。 */
    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun awaitPending(): PendingHostKeyTrust =
        runBlocking { withTimeout(AWAIT_MS) { gate.pending.filterNotNull().first() } }

    /** 等到提示被清空 (冲突唤醒与答案送达两种交错都会走到); 有界, 不 sleep。 */
    private fun awaitNoPending() {
        runBlocking { withTimeout(AWAIT_MS) { gate.pending.first { it == null } } }
    }

    @Test
    fun `approved first trust saves once and later checks never prompt again`() {
        val coordinator = newGate()
        var saves = 0
        val check = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }))

        val pending = awaitPending()
        assertEquals("h.example", pending.presentation.host)
        assertEquals(2222, pending.presentation.port)
        assertEquals("ssh-ed25519", pending.presentation.keyType)
        assertEquals(fingerprint(blob(1)), pending.presentation.fingerprintSha256)
        assertTrue(gate.approve(pending.requestId))

        assertEquals(HostKeyRepository.OK, check.get(5, TimeUnit.SECONDS))
        assertEquals("批准后只回调一次", 1, saves)
        assertEquals("known_hosts 只写一行", 1, savedLines().size)
        assertNull(gate.pending.value)

        // 第二次连接: 文件已固定 → 直接 OK, 不再弹窗, 也不再回调
        val second = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }))
        assertEquals(HostKeyRepository.OK, second.get(5, TimeUnit.SECONDS))
        assertEquals(1, saves)
        assertNull(gate.pending.value)
    }

    @Test
    fun `rejected trust never saves`() {
        val coordinator = newGate()
        var saves = 0
        val check = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }))

        val pending = awaitPending()
        assertTrue(gate.reject(pending.requestId))

        assertEquals(HostKeyRepository.NOT_INCLUDED, check.get(5, TimeUnit.SECONDS))
        assertEquals(0, saves)
        assertTrue("拒绝必须零写入", savedLines().isEmpty())
        assertNull(gate.pending.value)
    }

    @Test
    fun `conflicting host key never saves`() {
        val coordinator = newGate()
        var saves = 0
        val first = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }), blob(1))
        val pending = awaitPending()
        val second = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }), blob(2))

        assertEquals(
            "异指纹冲突必须立即失败",
            HostKeyRepository.NOT_INCLUDED,
            second.get(5, TimeUnit.SECONDS),
        )
        // 冲突会主动叫醒在途提示 (HostKeyTrustCoordinator 的现行语义), 所以这次批准可能
        // 赶在提示作废之前送达 (返回 true, 但组结果已由冲突判定, 不得翻成信任), 也可能
        // 已经没有可作答的提示 (返回 false)。两种交错都必须零落盘, 提示最终被清空。
        gate.approve(pending.requestId)
        assertEquals(HostKeyRepository.NOT_INCLUDED, first.get(5, TimeUnit.SECONDS))
        assertEquals(0, saves)
        assertTrue(savedLines().isEmpty())
        awaitNoPending()
    }

    @Test
    fun `timed out trust never saves`() {
        val coordinator = newGate(timeoutMillis = 1_000L)
        var saves = 0
        val check = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }))

        awaitPending() // 提示已出现, 但没人作答
        assertEquals(HostKeyRepository.NOT_INCLUDED, check.get(5, TimeUnit.SECONDS))
        assertEquals(0, saves)
        assertTrue(savedLines().isEmpty())
        assertNull(gate.pending.value)
    }

    @Test
    fun `cancelled trust never saves`() {
        val coordinator = newGate()
        var saves = 0
        val check = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }))

        awaitPending()
        gate.cancelAll()

        assertEquals(HostKeyRepository.NOT_INCLUDED, check.get(5, TimeUnit.SECONDS))
        assertEquals(0, saves)
        assertTrue(savedLines().isEmpty())
        assertNull(gate.pending.value)
    }

    @Test
    fun `ui unavailable trust never prompts and never saves`() {
        val coordinator = newGate()
        gate.setUiAvailable(false)
        var saves = 0
        val check = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }))

        assertEquals(HostKeyRepository.NOT_INCLUDED, check.get(5, TimeUnit.SECONDS))
        assertEquals(0, saves)
        assertTrue("UI 不可见必须零写入", savedLines().isEmpty())
        assertNull("UI 不可见不得发布 pending", gate.pending.value)
    }

    @Test
    fun `db fingerprint match never prompts`() {
        val coordinator = newGate()
        var saves = 0
        val check =
            submitCheck(
                repository(
                    expectedFingerprint = fingerprint(blob(1)),
                    coordinator = coordinator,
                    onFirstTrust = { saves++ },
                ),
            )

        assertEquals(HostKeyRepository.OK, check.get(5, TimeUnit.SECONDS))
        assertEquals(0, saves)
        assertNull("已有 DB 记录永不弹窗", gate.pending.value)
    }

    @Test
    fun `malformed record never prompts`() {
        val malformed = "h.example,2222 ssh-ed25519 AAAA !!!not-base64"
        knownHostsFile().writeText(malformed)
        val coordinator = newGate()
        var saves = 0
        val check = submitCheck(repository(coordinator = coordinator, onFirstTrust = { saves++ }))

        assertEquals(HostKeyRepository.CHANGED, check.get(5, TimeUnit.SECONDS))
        assertEquals(0, saves)
        assertNull("损坏行永不弹窗", gate.pending.value)
        assertEquals("损坏行必须原样保留", malformed, knownHostsFile().readText())
    }

    @Test
    fun `unknown host without a gate fails closed`() {
        assertEquals(HostKeyRepository.NOT_INCLUDED, repository(coordinator = null).check("h.example", blob(1)))
        assertTrue(savedLines().isEmpty())
    }

    private companion object {
        /** 等提示/等检查的上限: 真实线程 + StateFlow, 用超时而不是 sleep。 */
        const val AWAIT_MS = 5_000L
    }
}
