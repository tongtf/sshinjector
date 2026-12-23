package cn.srv0.sshinjector.ui.screen.server

import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.KnownHostsManager
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.data.remote.ssh.StoredFingerprint
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.testing.MainDispatcherRule
import cn.srv0.sshinjector.ui.component.UiMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * ServerEditViewModel 现为薄委托层：save/load/delete 均转调 ServerRepository，入参为 domain 层
 * [ServerConfig]（UI 不再接触 Entity）。凭据加密与字段保留的行为契约见
 * [cn.srv0.sshinjector.domain.usecase.ServerRepositoryTest]。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerEditViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private lateinit var serverRepository: ServerRepository
    private lateinit var serverDeleter: ServerDeleter
    private lateinit var knownHostsManager: KnownHostsManager
    private lateinit var viewModel: ServerEditViewModel

    @Before
    fun setUp() {
        // ViewModel init 构造时 launch (collect 全局设置流); Main 由 MainDispatcherRule 提供
        serverRepository = mock()
        serverDeleter = mock()
        knownHostsManager = mock()
        val settings = mock<SettingsDataStore>()
        doReturn(emptyFlow<Int?>()).`when`(settings).mtu
        doReturn(emptyFlow<Int?>()).`when`(settings).keepAlive
        doReturn(emptyFlow<Boolean?>()).`when`(settings).enableIPv6
        viewModel =
            ServerEditViewModel(serverRepository, serverDeleter, mock<SshKeyManager>(), knownHostsManager, settings)
    }

    private fun config(
        id: Long = 0,
        name: String = "vps",
        host: String = "example.com",
        password: String? = null,
    ) = ServerConfig(id = id, name = name, host = host, username = "root", keyAlias = "k", password = password)

    @Test
    fun `save delegates to repository and fires onDone`() =
        runTest(mainRule.testDispatcher) {
            whenever(serverRepository.saveServerEdit(any(), any(), any())).thenReturn(1L)
            var done = false
            viewModel.save(-1L, config(password = "secret"), { done = true }, setAsDefault = true)
            testScheduler.advanceUntilIdle()

            val captor = argumentCaptor<ServerConfig>()
            verify(serverRepository).saveServerEdit(eq(-1L), captor.capture(), eq(true))
            assertEquals("secret", captor.firstValue.password)
            assertTrue(done)
        }

    @Test
    fun `save surfaces repository error message instead of a fixed crypto prefix`() =
        runTest(mainRule.testDispatcher) {
            // I-7/R9: 并发删除由 Repository 抛 IllegalStateException, UI 必须显示原因本身
            whenever(serverRepository.saveServerEdit(any(), any(), any()))
                .thenThrow(IllegalStateException("服务器已被删除"))

            val messages = mutableListOf<UiMessage>()
            val collector =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    viewModel.error.collect { messages += it }
                }
            var done = false
            viewModel.save(7, config(id = 7), { done = true })
            testScheduler.advanceUntilIdle()
            collector.cancel()

            assertEquals(listOf(UiMessage.Text("服务器已被删除")), messages)
            assertFalse(done)
        }

    @Test
    fun `load emits config from repository`() =
        runTest(mainRule.testDispatcher) {
            val cfg = ServerConfig(id = 7, name = "old", host = "a.com", username = "u", keyAlias = "k")
            whenever(serverRepository.getServerById(7)).thenReturn(cfg)

            var loaded: ServerConfig? = null
            viewModel.load(7) { loaded = it }
            testScheduler.advanceUntilIdle()

            verify(serverRepository).getServerById(7)
            assertTrue(loaded?.host == "a.com")
        }

    @Test
    fun `delete delegates to the shared server deleter`() =
        runTest(mainRule.testDispatcher) {
            // 提升默认/清 lastServerId 的规则由 ServerDeleter 统一负责 (ServerDeletionPlanTest 覆盖),
            // ViewModel 只做委托 —— 三个删除入口必须走同一条路径。
            var done = false
            viewModel.delete(7) { done = true }
            testScheduler.advanceUntilIdle()

            verify(serverDeleter).delete(7)
            assertTrue(done)
        }

    @Test
    fun `resetHostKey clears db fingerprint and known_hosts`() =
        runTest(mainRule.testDispatcher) {
            whenever(serverRepository.resetHostKeyFingerprint(7)).thenReturn(Unit)
            viewModel.resetHostKey(serverId = 7, host = " example.com ", port = 2222)
            testScheduler.advanceUntilIdle()

            // DB 指纹是 check() 的权威源, 必须清; known_hosts 也要删 (host 需 trim)。
            // 清理已移到 Dispatchers.IO, 用有界 timeout 等待真实 IO 完成。
            verify(serverRepository, timeout(2_000)).resetHostKeyFingerprint(7)
            verify(knownHostsManager, timeout(2_000)).removeHostKey(eq("example.com"), eq(2222))
        }

    @Test
    fun `refreshStoredFingerprint maps a present record and keeps the raw fingerprint`() =
        runTest(mainRule.testDispatcher) {
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Present("SHA256:abc123"))

            // 返回值只为单测确定性等待真实 Dispatchers.IO 读取完成 (UI 忽略它)。
            viewModel.refreshStoredFingerprint("example.com", 22).join()

            val state = viewModel.storedFingerprint.value
            assertEquals(FingerprintStatus.PRESENT, state.status)
            assertEquals("SHA256:abc123", state.fingerprint)
            assertNull(state.malformedReason)
            assertEquals(FingerprintLine.Plain("SHA256:abc123"), fingerprintLine(state))
        }

    @Test
    fun `refreshStoredFingerprint maps a malformed record to an error and keeps reset available`() =
        runTest(mainRule.testDispatcher) {
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Malformed("指纹载荷不是合法 base64"))

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            val state = viewModel.storedFingerprint.value
            assertEquals(FingerprintStatus.MALFORMED, state.status)
            assertNull(state.fingerprint)
            assertEquals("指纹载荷不是合法 base64", state.malformedReason)
            // UI 用既有 server_edit_error_load_fingerprint 把 reason 渲染成 supporting text;
            // 畸形记录不是读取异常, 不进 Snackbar。
            assertEquals(FingerprintLine.Error("指纹载荷不是合法 base64"), fingerprintLine(state))

            // 重置入口仍然可用: 清 known_hosts + DB 指纹后立即回到「尚未信任」。
            whenever(serverRepository.resetHostKeyFingerprint(7)).thenReturn(Unit)
            viewModel.resetHostKey(serverId = 7, host = " example.com ", port = 22)
            testScheduler.advanceUntilIdle()

            verify(knownHostsManager).removeHostKey(eq("example.com"), eq(22))
            verify(serverRepository).resetHostKeyFingerprint(7)
            assertEquals(StoredFingerprintUi(), viewModel.storedFingerprint.value)
        }

    @Test
    fun `refreshStoredFingerprint maps an absent record to none`() =
        runTest(mainRule.testDispatcher) {
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Absent)

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            val state = viewModel.storedFingerprint.value
            assertEquals(StoredFingerprintUi(), state)
            assertEquals(FingerprintStatus.NONE, state.status)
            assertNull(fingerprintLine(state))
        }

    @Test
    fun `refreshStoredFingerprint never mutates db or known_hosts`() =
        runTest(mainRule.testDispatcher) {
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Malformed("记录字段不足"))

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            // 只读展示: 畸形记录也绝不能顺手清 DB 指纹或 known_hosts 行 (那是重置按钮的职责)。
            verify(serverRepository, never()).resetHostKeyFingerprint(any())
            verify(knownHostsManager, never()).removeHostKey(any(), any())
        }

    @Test
    fun `refreshStoredFingerprint treats a blank host as untrusted without reading known_hosts`() =
        runTest(mainRule.testDispatcher) {
            viewModel.refreshStoredFingerprint("   ", 22).join()

            verify(knownHostsManager, never()).getStoredFingerprintState(any(), any())
            assertEquals(StoredFingerprintUi(), viewModel.storedFingerprint.value)
        }

    // -----------------------------------------------------------------------
    // DB 指纹 × known_hosts 组合状态 (TrustRecordStatus)
    // -----------------------------------------------------------------------

    @Test
    fun `trustRecordStatus covers the full db and file matrix`() {
        assertEquals(TrustRecordStatus.NONE, trustRecordStatus(null, StoredFingerprint.Absent))
        assertEquals(
            TrustRecordStatus.FILE_ONLY,
            trustRecordStatus(null, StoredFingerprint.Present("SHA256:abc")),
        )
        assertEquals(
            TrustRecordStatus.MALFORMED,
            trustRecordStatus(null, StoredFingerprint.Malformed("记录字段不足")),
        )
        assertEquals(TrustRecordStatus.DB_ONLY, trustRecordStatus("SHA256:abc", StoredFingerprint.Absent))
        assertEquals(
            TrustRecordStatus.BOTH_MATCH,
            trustRecordStatus("SHA256:abc", StoredFingerprint.Present("SHA256:abc")),
        )
        assertEquals(
            TrustRecordStatus.CONFLICT,
            trustRecordStatus("SHA256:abc", StoredFingerprint.Present("SHA256:def")),
        )
        assertEquals(
            TrustRecordStatus.CONFLICT,
            trustRecordStatus("SHA256:abc", StoredFingerprint.Malformed("记录字段不足")),
        )
    }

    @Test
    fun `trustRecordStatus treats blank as absent and normalizes legacy padding`() {
        // 空白 = 没有记录 (与 decideHostKeyTrust 的 trim 口径一致)
        assertEquals(TrustRecordStatus.NONE, trustRecordStatus("   ", StoredFingerprint.Absent))
        assertEquals(
            TrustRecordStatus.DB_ONLY,
            trustRecordStatus(" SHA256:abc ", StoredFingerprint.Absent),
        )
        // 旧版非标 token 带 '=' 填充, 标准 OpenSSH token 不带: 同一 digest 必须算相等
        assertEquals(
            TrustRecordStatus.BOTH_MATCH,
            trustRecordStatus(" SHA256:abc= ", StoredFingerprint.Present("SHA256:abc")),
        )
        // base64 载荷区分大小写
        assertEquals(
            TrustRecordStatus.CONFLICT,
            trustRecordStatus("SHA256:ABC", StoredFingerprint.Present("SHA256:abc")),
        )
        // 防御: Present 却带不出合法 token 等同于损坏行, 绝不当成已信任
        assertEquals(TrustRecordStatus.MALFORMED, trustRecordStatus(null, StoredFingerprint.Present("  ")))
        assertEquals(
            TrustRecordStatus.CONFLICT,
            trustRecordStatus("SHA256:abc", StoredFingerprint.Present("  ")),
        )
    }

    @Test
    fun `refresh reports db only when known_hosts has no row`() =
        runTest(mainRule.testDispatcher) {
            whenever(serverRepository.getServerById(7))
                .thenReturn(config(id = 7).copy(hostKeyFingerprint = "SHA256:dbonly"))
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Absent)
            viewModel.load(7) {}
            testScheduler.advanceUntilIdle()

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            val state = viewModel.storedFingerprint.value
            assertEquals(TrustRecordStatus.DB_ONLY, state.trustStatus)
            assertEquals("SHA256:dbonly", state.dbFingerprint)
            assertEquals(FingerprintStatus.NONE, state.status)
            assertNull(fingerprintLine(state))
        }

    @Test
    fun `refresh reports file only when db has no fingerprint`() =
        runTest(mainRule.testDispatcher) {
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Present("SHA256:fileonly"))

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            val state = viewModel.storedFingerprint.value
            assertEquals(TrustRecordStatus.FILE_ONLY, state.trustStatus)
            assertNull(state.dbFingerprint)
            assertEquals("SHA256:fileonly", state.fingerprint)
        }

    @Test
    fun `refresh reports both match across legacy padding without rewriting the file token`() =
        runTest(mainRule.testDispatcher) {
            whenever(serverRepository.getServerById(7))
                .thenReturn(config(id = 7).copy(hostKeyFingerprint = "SHA256:abc="))
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Present("SHA256:abc"))
            viewModel.load(7) {}
            testScheduler.advanceUntilIdle()

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            val state = viewModel.storedFingerprint.value
            assertEquals(TrustRecordStatus.BOTH_MATCH, state.trustStatus)
            // 展示保留两处原文 (比较才做填充归一化), 文件指纹不得被改写
            assertEquals("SHA256:abc=", state.dbFingerprint)
            assertEquals("SHA256:abc", state.fingerprint)
            assertEquals(FingerprintLine.Plain("SHA256:abc"), fingerprintLine(state))
        }

    @Test
    fun `refresh reports conflict when both records differ and keeps both values visible`() =
        runTest(mainRule.testDispatcher) {
            whenever(serverRepository.getServerById(7))
                .thenReturn(config(id = 7).copy(hostKeyFingerprint = "SHA256:dbvalue"))
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Present("SHA256:filevalue"))
            viewModel.load(7) {}
            testScheduler.advanceUntilIdle()

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            val state = viewModel.storedFingerprint.value
            assertEquals(TrustRecordStatus.CONFLICT, state.trustStatus)
            assertEquals("SHA256:dbvalue", state.dbFingerprint)
            assertEquals("SHA256:filevalue", state.fingerprint)
        }

    @Test
    fun `refresh keeps malformed reason but escalates to conflict when db has a fingerprint`() =
        runTest(mainRule.testDispatcher) {
            whenever(serverRepository.getServerById(7))
                .thenReturn(config(id = 7).copy(hostKeyFingerprint = "SHA256:dbvalue"))
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Malformed("记录字段不足"))
            viewModel.load(7) {}
            testScheduler.advanceUntilIdle()

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            val state = viewModel.storedFingerprint.value
            // 文件侧仍如实展示为畸形 (错误文案保留), 但组合状态必须是冲突而不是"已信任"
            assertEquals(FingerprintStatus.MALFORMED, state.status)
            assertEquals("记录字段不足", state.malformedReason)
            assertEquals("SHA256:dbvalue", state.dbFingerprint)
            assertEquals(TrustRecordStatus.CONFLICT, state.trustStatus)
            assertEquals(FingerprintLine.Error("记录字段不足"), fingerprintLine(state))
        }

    @Test
    fun `reset clears db and file snapshots and returns to none`() =
        runTest(mainRule.testDispatcher) {
            whenever(serverRepository.getServerById(7))
                .thenReturn(config(id = 7).copy(hostKeyFingerprint = "SHA256:dbvalue"))
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Present("SHA256:filevalue"))
            viewModel.load(7) {}
            testScheduler.advanceUntilIdle()
            viewModel.refreshStoredFingerprint("example.com", 22).join()
            assertEquals(TrustRecordStatus.CONFLICT, viewModel.storedFingerprint.value.trustStatus)

            whenever(serverRepository.resetHostKeyFingerprint(7)).thenReturn(Unit)
            viewModel.resetHostKey(serverId = 7, host = " example.com ", port = 22)
            testScheduler.advanceUntilIdle()

            verify(knownHostsManager).removeHostKey(eq("example.com"), eq(22))
            verify(serverRepository).resetHostKeyFingerprint(7)
            assertEquals(StoredFingerprintUi(), viewModel.storedFingerprint.value)

            // 重置后 known_hosts 已无行、DB 已清: 再刷新只能得到 NONE, 旧 DB 值不得复活
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Absent)
            viewModel.refreshStoredFingerprint("example.com", 22).join()
            assertEquals(StoredFingerprintUi(), viewModel.storedFingerprint.value)
        }

    @Test
    fun `refresh backfills the db snapshot once when the page skipped load after process restore`() =
        runTest(mainRule.testDispatcher) {
            // 进程死亡恢复: 表单由 rememberSaveable 还原, detailLoaded 守卫让 load 不再执行,
            // DB 快照只能由首次刷新补读 (否则冲突记录会被显示成 FILE_ONLY)。
            whenever(serverRepository.getServerById(7))
                .thenReturn(config(id = 7).copy(hostKeyFingerprint = "SHA256:dbvalue"))
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Present("SHA256:filevalue"))

            viewModel.refreshStoredFingerprint("example.com", 22, serverId = 7).join()

            val state = viewModel.storedFingerprint.value
            assertEquals(TrustRecordStatus.CONFLICT, state.trustStatus)
            assertEquals("SHA256:dbvalue", state.dbFingerprint)
            // 每页实例只补读一次: 第二次刷新直接用快照
            viewModel.refreshStoredFingerprint("example.com", 22, serverId = 7).join()
            verify(serverRepository, times(1)).getServerById(7)
        }

    @Test
    fun `refresh with a db record never mutates db or known_hosts`() =
        runTest(mainRule.testDispatcher) {
            whenever(serverRepository.getServerById(7))
                .thenReturn(config(id = 7).copy(hostKeyFingerprint = "SHA256:dbvalue"))
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Present("SHA256:dbvalue"))
            viewModel.load(7) {}
            testScheduler.advanceUntilIdle()

            viewModel.refreshStoredFingerprint("example.com", 22).join()

            // 只读展示: 刷新 (含 BOTH_MATCH) 绝不回写 DB 或 known_hosts
            verify(serverRepository, never()).resetHostKeyFingerprint(any())
            verify(serverRepository, never()).saveServerEdit(any(), any(), any())
            verify(knownHostsManager, never()).removeHostKey(any(), any())
            verify(knownHostsManager, never()).saveIfAbsent(any(), any(), any())
        }

    @Test
    fun `refreshStoredFingerprint read failure emits the error message and fails closed`() =
        runTest(mainRule.testDispatcher) {
            whenever(knownHostsManager.getStoredFingerprintState(any(), any()))
                .thenThrow(IllegalStateException("known_hosts 不可读"))
            val messages = mutableListOf<UiMessage>()
            val collector =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    viewModel.error.collect { messages += it }
                }

            // 读失败不能把异常抛给调用方 (join 正常返回 = 没有崩溃)。
            viewModel.refreshStoredFingerprint("example.com", 22).join()
            collector.cancel()

            assertEquals(
                listOf(
                    UiMessage.Res(
                        R.string.server_edit_error_load_fingerprint,
                        listOf("known_hosts 不可读"),
                    ),
                ),
                messages,
            )
            val state = viewModel.storedFingerprint.value
            // 文件侧未知按畸形处理 (fail closed), 但绝不是"尚未信任"的默认值。
            assertEquals(FingerprintStatus.MALFORMED, state.status)
            assertNull(state.fingerprint)
            assertNull(state.dbFingerprint)
            assertEquals(TrustRecordStatus.MALFORMED, state.trustStatus)
            assertEquals(FingerprintLine.Error("known_hosts 不可读"), fingerprintLine(state))
        }

    @Test
    fun `refresh read failure keeps the db pin and never shows the server as untrusted`() =
        runTest(mainRule.testDispatcher) {
            // 进程恢复场景: load 被页面守卫跳过, DB 快照只能由刷新补读。
            whenever(serverRepository.getServerById(7))
                .thenReturn(config(id = 7).copy(hostKeyFingerprint = "SHA256:dbvalue"))
            whenever(knownHostsManager.getStoredFingerprintState(any(), any()))
                .thenThrow(IllegalStateException("known_hosts 不可读"))

            viewModel.refreshStoredFingerprint("example.com", 22, serverId = 7).join()

            val state = viewModel.storedFingerprint.value
            // DB 是 check() 的权威源: 瞬时读失败只能让文件侧变成未知, 不能连 DB 钉一起抹掉。
            // 旧实现写默认值 → trustStatus=NONE → UI 显示"尚未信任", 对已固定的服务器是误导。
            assertEquals("SHA256:dbvalue", state.dbFingerprint)
            assertEquals(TrustRecordStatus.CONFLICT, state.trustStatus)
            assertEquals(FingerprintStatus.MALFORMED, state.status)
            assertEquals(FingerprintLine.Error("known_hosts 不可读"), fingerprintLine(state))
            // 补读一次 DB 后标记已加载, 后续刷新不再查
            verify(serverRepository, times(1)).getServerById(7)
        }

    @Test
    fun `reset during a suspended load is not overwritten by the stale db snapshot`() =
        runTest(mainRule.testDispatcher) {
            // load 在 Room 读取上挂起时用户点了重置: 旧配置读回后不得把刚清掉的 DB 钉复活。
            val dbRead = CompletableDeferred<ServerConfig?>()
            serverRepository.stub {
                onBlocking { getServerById(7) } doSuspendableAnswer { dbRead.await() }
                onBlocking { resetHostKeyFingerprint(7) } doSuspendableAnswer { Unit }
            }
            whenever(knownHostsManager.getStoredFingerprintState("example.com", 22))
                .thenReturn(StoredFingerprint.Absent)

            viewModel.load(7) {}
            runCurrent() // load 停在 DB 读取上
            viewModel.resetHostKey(serverId = 7, host = "example.com", port = 22)
            runCurrent() // 重置完成: DB 快照已清空
            dbRead.complete(config(id = 7).copy(hostKeyFingerprint = "SHA256:stale"))
            runCurrent() // 旧读取恢复

            // 旧快照不得复活: 下一次刷新仍是 NONE, 且不会因 load 的新结论再查一次 DB。
            viewModel.refreshStoredFingerprint("example.com", 22, serverId = 7).join()
            assertEquals(TrustRecordStatus.NONE, viewModel.storedFingerprint.value.trustStatus)
            assertNull(viewModel.storedFingerprint.value.dbFingerprint)
            verify(serverRepository, times(1)).getServerById(7)
        }

    @Test
    fun `fingerprintLine explains a present record without a usable token`() {
        // Present 却没有 token = 畸形行: 旧实现返回 null, 主行什么都没有。
        assertEquals(
            FingerprintLine.Error(""),
            fingerprintLine(StoredFingerprintUi(FingerprintStatus.PRESENT, fingerprint = null)),
        )
        assertEquals(
            FingerprintLine.Error(""),
            fingerprintLine(StoredFingerprintUi(FingerprintStatus.PRESENT, fingerprint = "   ")),
        )
        // 归一化: 两端空白被去掉, 不改变 digest 本身。
        assertEquals(
            FingerprintLine.Plain("SHA256:abc123"),
            fingerprintLine(StoredFingerprintUi(FingerprintStatus.PRESENT, fingerprint = " SHA256:abc123 ")),
        )
        // 有原因时透传 (与 MALFORMED 分支同口径)。
        assertEquals(
            FingerprintLine.Error("记录字段不足"),
            fingerprintLine(
                StoredFingerprintUi(
                    FingerprintStatus.PRESENT,
                    fingerprint = " ",
                    malformedReason = "记录字段不足",
                ),
            ),
        )
    }
}
