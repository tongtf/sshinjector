package cn.srv0.sshinjector.ui.screen.server

import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.domain.model.LoginCredential
import cn.srv0.sshinjector.domain.model.ServerProvisionerContract
import cn.srv0.sshinjector.domain.model.ServerProvisioning
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import cn.srv0.sshinjector.testing.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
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
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * ServerWizardViewModel 向导状态机与保存逻辑单元测试。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerWizardViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private lateinit var serverRepository: ServerRepository
    private lateinit var keyManager: SshKeyManager
    private lateinit var provisioner: ServerProvisionerContract
    private lateinit var settingsDataStore: cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
    private lateinit var viewModel: ServerWizardViewModel

    @Before
    fun setUp() {
        serverRepository = mock()
        keyManager = mock()
        provisioner = mock()
        settingsDataStore = mock()
        whenever(settingsDataStore.biometricUnlock).thenReturn(flowOf(false))
        viewModel = ServerWizardViewModel(serverRepository, keyManager, provisioner, settingsDataStore)
    }

    @Test
    fun `server info step validates and advances to login`() =
        runTest(mainRule.testDispatcher) {
            viewModel.setServerName("my vps")
            viewModel.setHost("example.com")
            viewModel.setPort("22")

            val invalidMessages = mutableListOf<Int>()
            val ok = viewModel.submitServerInfo { invalidMessages += it }

            assertTrue(ok)
            assertTrue(invalidMessages.isEmpty())
            assertEquals(WizardStep.LOGIN_CREDENTIALS, viewModel.currentStep.value)
        }

    @Test
    fun `server info step rejects blank fields`() =
        runTest(mainRule.testDispatcher) {
            viewModel.setHost("example.com")
            viewModel.setPort("22")

            val invalidMessages = mutableListOf<Int>()
            val ok = viewModel.submitServerInfo { invalidMessages += it }

            assertFalse(ok)
            assertTrue(invalidMessages.isNotEmpty())
            assertEquals(WizardStep.SERVER_INFO, viewModel.currentStep.value)
        }

    @Test
    fun `server info step rejects invalid port`() =
        runTest(mainRule.testDispatcher) {
            viewModel.setServerName("vps")
            viewModel.setHost("example.com")
            viewModel.setPort("99999")

            val invalidMessages = mutableListOf<Int>()
            val ok = viewModel.submitServerInfo { invalidMessages += it }

            assertFalse(ok)
            assertTrue(invalidMessages.isNotEmpty())
        }

    @Test
    fun `full success path saves server with tunnel account`() =
        runTest(mainRule.testDispatcher) {
            whenever(keyManager.generateKeyPair(any(), any(), any())).thenReturn("pubkey")
            whenever(keyManager.getPublicKey(any())).thenReturn("ssh-ed25519 AAAA pubkey")
            whenever(
                provisioner.provision(any<LoginCredential>(), any()),
            ).thenReturn(
                flowOf(
                    ServerProvisioning.ProvisionEvent.StepStarted(ServerProvisioning.Step.DETECT_PRIVILEGE),
                    ServerProvisioning.ProvisionEvent.Finished(
                        ServerProvisioning.Outcome.FullSuccess("sshproxy"),
                    ),
                ),
            )
            whenever(serverRepository.saveServerEdit(any(), any(), any())).thenReturn(1L)

            viewModel.setServerName("my vps")
            viewModel.setHost("example.com")
            viewModel.setPort("22")
            viewModel.submitServerInfo {}
            viewModel.setLoginUsername("root")
            viewModel.setLoginPassword("secret")
            viewModel.submitCredentials {}
            testScheduler.advanceUntilIdle()

            assertEquals(WizardStep.RESULT, viewModel.currentStep.value)
            val result = viewModel.result.value
            assertTrue(result is WizardResult.Success)
            assertEquals("sshproxy", (result as WizardResult.Success).account)

            viewModel.save {}
            testScheduler.advanceUntilIdle()
            val captor = argumentCaptor<cn.srv0.sshinjector.domain.model.ServerConfig>()
            verify(serverRepository).saveServerEdit(eq(-1L), captor.capture(), eq(false))
            val config = captor.firstValue
            assertEquals("sshproxy", config.username)
            assertEquals("example.com", config.host)
            assertEquals(22, config.port)
            assertTrue(viewModel.saved.value)
        }

    @Test
    fun `local only outcome still saves with tunnel account and generated key`() =
        runTest(mainRule.testDispatcher) {
            whenever(keyManager.generateKeyPair(any(), any(), any())).thenReturn("pubkey")
            whenever(keyManager.getPublicKey(any())).thenReturn("ssh-ed25519 AAAA pubkey")
            whenever(
                provisioner.provision(any<LoginCredential>(), any()),
            ).thenReturn(
                flowOf(
                    ServerProvisioning.ProvisionEvent.Finished(
                        ServerProvisioning.Outcome.LocalOnly("no root"),
                    ),
                ),
            )
            whenever(serverRepository.saveServerEdit(any(), any(), any())).thenReturn(1L)

            viewModel.setServerName("vps")
            viewModel.setHost("example.com")
            viewModel.setPort("22")
            viewModel.submitServerInfo {}
            viewModel.setLoginUsername("user")
            viewModel.submitCredentials {}
            testScheduler.advanceUntilIdle()

            assertEquals(WizardStep.RESULT, viewModel.currentStep.value)
            assertTrue(viewModel.result.value is WizardResult.LocalOnly)

            viewModel.save {}
            testScheduler.advanceUntilIdle()
            val captor = argumentCaptor<cn.srv0.sshinjector.domain.model.ServerConfig>()
            verify(serverRepository).saveServerEdit(eq(-1L), captor.capture(), eq(false))
            assertEquals("sshproxy", captor.firstValue.username)

            // 保存的 keyAlias 必须就是 generateKeyPair 实际创建的别名 —— 硬编码成别的值
            // 会让服务器指向一个不存在的密钥, 连接时才炸 (且错误信息完全无关)
            val aliasCaptor = argumentCaptor<String>()
            verify(keyManager).generateKeyPair(aliasCaptor.capture(), eq(SshKeyManager.DEFAULT_ALGORITHM), eq(false))
            assertEquals(
                "saved keyAlias must match the generated key",
                aliasCaptor.firstValue,
                captor.firstValue.keyAlias,
            )
            assertTrue(captor.firstValue.keyAlias.isNotBlank())
        }

    @Test
    fun `tamper detected leads to tampered result and no save`() =
        runTest(mainRule.testDispatcher) {
            whenever(keyManager.generateKeyPair(any(), any(), any())).thenReturn("pubkey")
            whenever(keyManager.getPublicKey(any())).thenReturn("ssh-ed25519 AAAA pubkey")
            whenever(
                provisioner.provision(any<LoginCredential>(), any()),
            ).thenReturn(
                flowOf(
                    ServerProvisioning.ProvisionEvent.Finished(
                        ServerProvisioning.Outcome.TamperDetected("expected", "actual"),
                    ),
                ),
            )

            viewModel.setServerName("vps")
            viewModel.setHost("example.com")
            viewModel.setPort("22")
            viewModel.submitServerInfo {}
            viewModel.setLoginUsername("user")
            viewModel.submitCredentials {}
            testScheduler.advanceUntilIdle()

            assertEquals(WizardStep.RESULT, viewModel.currentStep.value)
            assertTrue(viewModel.result.value is WizardResult.Tampered)

            // 篡改 = 脚本完整性校验失败: 绝不能落库, 且向导生成的密钥必须被删掉
            verify(serverRepository, never()).saveServerEdit(any(), any(), any())
            verify(keyManager).deleteKey(any())
        }

    @Test
    fun `failed outcome shows failed result`() =
        runTest(mainRule.testDispatcher) {
            whenever(keyManager.generateKeyPair(any(), any(), any())).thenReturn("pubkey")
            whenever(keyManager.getPublicKey(any())).thenReturn("ssh-ed25519 AAAA pubkey")
            whenever(
                provisioner.provision(any<LoginCredential>(), any()),
            ).thenReturn(
                flowOf(
                    ServerProvisioning.ProvisionEvent.Finished(
                        ServerProvisioning.Outcome.Failed(ServerProvisioning.Step.EXECUTE_SCRIPT, "boom"),
                    ),
                ),
            )

            viewModel.setServerName("vps")
            viewModel.setHost("example.com")
            viewModel.setPort("22")
            viewModel.submitServerInfo {}
            viewModel.setLoginUsername("user")
            viewModel.submitCredentials {}
            testScheduler.advanceUntilIdle()

            assertEquals(WizardStep.RESULT, viewModel.currentStep.value)
            assertTrue(viewModel.result.value is WizardResult.Failed)
        }

    // ---- 主机指纹: 结果传递 + 保存时端点复核 ----

    private fun pin(
        host: String = "example.com",
        port: Int = 22,
    ) = HostKeyPresentation(host, port, "ssh-ed25519", "SHA256:pin")

    /** 走到 RESULT 步并注入给定 outcome (后续可直接 save())。 */
    private suspend fun TestScope.driveToResult(outcome: ServerProvisioning.Outcome) {
        whenever(keyManager.generateKeyPair(any(), any(), any())).thenReturn("pubkey")
        whenever(keyManager.getPublicKey(any())).thenReturn("ssh-ed25519 AAAA pubkey")
        whenever(
            provisioner.provision(any<LoginCredential>(), any()),
        ).thenReturn(flowOf(ServerProvisioning.ProvisionEvent.Finished(outcome)))
        whenever(serverRepository.saveServerEdit(any(), any(), any())).thenReturn(1L)

        viewModel.setServerName("vps")
        viewModel.setHost("example.com")
        viewModel.setPort("22")
        viewModel.submitServerInfo {}
        viewModel.setLoginUsername("root")
        viewModel.submitCredentials {}
        testScheduler.advanceUntilIdle()
        assertEquals(WizardStep.RESULT, viewModel.currentStep.value)
    }

    private suspend fun savedFingerprint(): String? {
        val captor = argumentCaptor<cn.srv0.sshinjector.domain.model.ServerConfig>()
        verify(serverRepository).saveServerEdit(eq(-1L), captor.capture(), eq(false))
        return captor.firstValue.hostKeyFingerprint
    }

    @Test
    fun `success result pins the captured host key on the saved server`() =
        runTest(mainRule.testDispatcher) {
            driveToResult(ServerProvisioning.Outcome.FullSuccess("sshproxy", pin()))

            viewModel.save {}
            testScheduler.advanceUntilIdle()

            assertEquals("SHA256:pin", savedFingerprint())
            assertTrue(viewModel.saved.value)
        }

    @Test
    fun `local only result also pins the captured host key`() =
        runTest(mainRule.testDispatcher) {
            driveToResult(ServerProvisioning.Outcome.LocalOnly("no root", pin()))

            viewModel.save {}
            testScheduler.advanceUntilIdle()

            assertEquals("SHA256:pin", savedFingerprint())
            assertTrue(viewModel.saved.value)
        }

    @Test
    fun `host key captured for another host is not written`() =
        runTest(mainRule.testDispatcher) {
            driveToResult(ServerProvisioning.Outcome.FullSuccess("sshproxy", pin(host = "other.example")))

            viewModel.save {}
            testScheduler.advanceUntilIdle()

            assertNull(savedFingerprint())
            assertTrue("指纹不可用不能阻塞保存", viewModel.saved.value)
        }

    @Test
    fun `host key captured for another port is not written`() =
        runTest(mainRule.testDispatcher) {
            driveToResult(ServerProvisioning.Outcome.FullSuccess("sshproxy", pin(port = 2222)))

            viewModel.save {}
            testScheduler.advanceUntilIdle()

            assertNull(savedFingerprint())
            assertTrue(viewModel.saved.value)
        }

    @Test
    fun `missing host key still saves the server`() =
        runTest(mainRule.testDispatcher) {
            driveToResult(ServerProvisioning.Outcome.FullSuccess("sshproxy"))

            viewModel.save {}
            testScheduler.advanceUntilIdle()

            assertNull(savedFingerprint())
            assertTrue(viewModel.saved.value)
        }
}
