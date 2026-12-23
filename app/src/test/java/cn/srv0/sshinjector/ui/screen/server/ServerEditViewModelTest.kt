package cn.srv0.sshinjector.ui.screen.server

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.KnownHostsManager
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.ui.component.UiMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * ServerEditViewModel 现为薄委托层：save/load/delete 均转调 ServerRepository，入参为 domain 层
 * [ServerConfig]（UI 不再接触 Entity）。凭据加密与字段保留的行为契约见
 * [cn.srv0.sshinjector.domain.usecase.ServerRepositoryTest]。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerEditViewModelTest {
    private lateinit var serverRepository: ServerRepository
    private lateinit var serverDeleter: ServerDeleter
    private lateinit var knownHostsManager: KnownHostsManager
    private lateinit var viewModel: ServerEditViewModel

    @Before
    fun setUp() {
        // ViewModel init 会在构造时 launch (collect 全局设置流), 需先初始化 Main dispatcher
        Dispatchers.setMain(StandardTestDispatcher())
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

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun config(
        id: Long = 0,
        name: String = "vps",
        host: String = "example.com",
        password: String? = null,
    ) = ServerConfig(id = id, name = name, host = host, username = "root", keyAlias = "k", password = password)

    @Test
    fun `save delegates to repository and fires onDone`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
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
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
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
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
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
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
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
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))

            whenever(serverRepository.resetHostKeyFingerprint(7)).thenReturn(Unit)
            viewModel.resetHostKey(serverId = 7, host = " example.com ", port = 2222)
            testScheduler.advanceUntilIdle()

            // DB 指纹是 check() 的权威源, 必须清; known_hosts 也要删 (host 需 trim)。
            // 清理已移到 Dispatchers.IO, 用有界 timeout 等待真实 IO 完成。
            verify(serverRepository, timeout(2_000)).resetHostKeyFingerprint(7)
            verify(knownHostsManager, timeout(2_000)).removeHostKey(eq("example.com"), eq(2222))
        }
}
