package cn.srv0.sshinjector.ui.screen.keymanager

import android.content.Context
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.KeyKind
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.testing.MainDispatcherRule
import cn.srv0.sshinjector.ui.component.UiMessage
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.security.KeyStore
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * KeyManagerViewModel: 列表映射/容错、当前密钥生命周期、生成/导入/删除动作链
 * (测试计划 N2 P2-1, 2026-12-23)。
 *
 * 基座: mock 的 [SshKeyManager] + 可编程的 [KeyStore]。
 * `listKeyAliases`/`getKeyAlgorithm`/`getKeyCreationDate`/`isBiometricProtected`/`deleteAllKeys`
 * 都是 `SshKeyAuth.kt` 里的扩展函数, Mockito 拦不到扩展函数, 所以这里只 stub 它们真正读取的
 * 字段 ([SshKeyManager.keyStore]/[SshKeyManager.aliasPrefix]/[SshKeyManager.importedKeysDir]/
 * 两个缓存), 让真实的别名枚举/去重逻辑跑起来; 成员入口 (`getPublicKey`/`getKeyKind`/
 * `generateKeyPair`/`import*`/`deleteKey`) 照常 mock。
 *
 * 该 ViewModel 的 Keystore/文件操作统一 `withContext(Dispatchers.IO)`, 因此等待一律用
 * §3.2 允许的有界词汇: 真实调度器上的 `withTimeout` + flow/Deferred, 不 sleep、不无界等待;
 * 每个用例结束取消 `viewModelScope` 并 join 收尾。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeyManagerViewModelTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val mainRule = MainDispatcherRule()

    private lateinit var keyManager: SshKeyManager
    private lateinit var keyStoreMock: KeyStore
    private lateinit var keysDir: File
    private lateinit var settings: SettingsDataStore
    private lateinit var context: Context
    private lateinit var errors: Channel<UiMessage>
    private lateinit var successes: Channel<Unit>

    /** 真实扩展函数先查这两个缓存, 命中就不碰 Keystore (列表映射用例用它给算法/日期)。 */
    private val algoCache = ConcurrentHashMap<String, String>()
    private val dateCache = ConcurrentHashMap<String, String>()

    @Before
    fun setUp() {
        keysDir = tempFolder.newFolder("imported_keys")
        keyStoreMock = mock<KeyStore>()
        whenever(keyStoreMock.aliases()).thenReturn(Collections.enumeration(emptyList<String>()))
        algoCache.clear()
        dateCache.clear()
        keyManager =
            mock {
                on { aliasPrefix } doReturn ALIAS_PREFIX
                on { keyStore } doReturn keyStoreMock
                on { importedKeysDir } doReturn keysDir
                on { algorithmCache } doReturn algoCache
                on { creationDateCache } doReturn dateCache
            }
        settings = mock { on { biometricUnlock } doReturn flowOf(false) }
        context = mock<Context>()
        errors = Channel(Channel.UNLIMITED)
        successes = Channel(Channel.UNLIMITED)
    }

    // ===== 1. 列表加载: 别名 → 行映射, 顺序与容错 =====

    @Test
    fun `refresh maps aliases to rows in list order and activates the first key`() =
        runTest(mainRule.testDispatcher) {
            keystoreAliases("ssh_key_alpha", "unrelated", "ssh_key_gamma")
            File(keysDir, "ssh_key_beta.pub").writeText("ssh-ed25519 BBB")
            stubKey("alpha", publicKey = "ssh-ed25519 AAA", algorithm = "ECDSA P-384", createdAt = "2026-12-01")
            stubKey(
                "gamma",
                publicKey = "ssh-rsa GGG",
                algorithm = "RSA 4096",
                createdAt = "2026-11-30",
                kind = KeyKind.IMPORTED_PRIVATE,
            )
            stubKey(
                "beta",
                publicKey = "ssh-ed25519 BBB",
                algorithm = "Ed25519",
                createdAt = "2026-11-29",
                kind = KeyKind.IMPORTED_PUBLIC,
            )
            val vm = newViewModel()
            try {
                vm.refresh()

                val rows = vm.awaitKeys { it.size == 3 }

                assertEquals(
                    "顺序 = listKeyAliases 的返回顺序 (keystore 在前, 导入文件在后, 非前缀别名被滤掉)",
                    listOf("alpha", "gamma", "beta"),
                    rows.map { it.alias },
                )
                assertEquals(
                    KeyInfo("alpha", "ECDSA P-384", "2026-12-01", "ssh-ed25519 AAA", KeyKind.GENERATED, false),
                    rows[0],
                )
                assertEquals(KeyKind.IMPORTED_PRIVATE, rows[1].kind)
                vm.awaitActive { it?.alias == "alpha" }
                assertEquals("首次加载选中第一把密钥", "alpha", vm.activeKey.value?.alias)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `a single broken key is skipped without failing the whole list`() =
        runTest(mainRule.testDispatcher) {
            keystoreAliases("ssh_key_alpha", "ssh_key_bad", "ssh_key_gamma")
            stubKey("alpha")
            stubKey("gamma")
            whenever(keyManager.getPublicKey("bad")).thenThrow(RuntimeException("corrupt keystore entry"))
            val vm = newViewModel()
            try {
                vm.refresh()

                val rows = vm.awaitKeys { it.size == 2 }

                assertEquals("坏密钥只丢自己, 其余行照常加载", listOf("alpha", "gamma"), rows.map { it.alias })
                vm.awaitActive { it?.alias == "alpha" }
                assertEquals("当前密钥不得落到被跳过的条目", "alpha", vm.activeKey.value?.alias)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `a list failure reports an error and keeps the previous list`() =
        runTest(mainRule.testDispatcher) {
            keystoreAliases("ssh_key_alpha")
            stubKey("alpha")
            val vm = newViewModel()
            try {
                vm.refresh()
                vm.awaitKeys { it.size == 1 }

                whenever(keyStoreMock.aliases()).thenThrow(IllegalStateException("keystore unavailable"))
                vm.refresh()

                assertEquals(
                    UiMessage.Res(R.string.key_error_load, listOf("keystore unavailable")),
                    awaitError(),
                )
                assertEquals("失败不得清空旧列表", listOf("alpha"), vm.keys.value.map { it.alias })
            } finally {
                vm.cancelAndDrain()
            }
        }

    // ===== 2. 当前密钥生命周期 =====

    @Test
    fun `active key is kept while listed, falls back when deleted and clears when the list empties`() =
        runTest(mainRule.testDispatcher) {
            var aliases = listOf("ssh_key_alpha", "ssh_key_gamma")
            aliasesFrom { aliases }
            stubKey("alpha")
            stubKey("gamma")
            val vm = newViewModel()
            try {
                vm.refresh()
                vm.awaitKeys { it.size == 2 }

                vm.selectKey("gamma")
                assertEquals("手动选择生效", "gamma", vm.activeKey.value?.alias)

                aliases = listOf("ssh_key_alpha")
                vm.refresh()
                vm.awaitKeys { it.size == 1 }
                vm.awaitActive { it?.alias == "alpha" }
                assertEquals("选中项被删除后回落到第一把", "alpha", vm.activeKey.value?.alias)

                vm.selectKey("missing")
                assertEquals("未知别名 no-op", "alpha", vm.activeKey.value?.alias)

                aliases = emptyList()
                vm.refresh()
                vm.awaitKeys { it.isEmpty() }
                vm.awaitActive { it == null }
                assertTrue("空列表状态", vm.keys.value.isEmpty())
                assertNull("空列表没有当前密钥", vm.activeKey.value)
            } finally {
                vm.cancelAndDrain()
            }
        }

    // ===== 3. 生成密钥 =====

    @Test
    fun `generate success refreshes the list and signals, failure reports the error`() =
        runTest(mainRule.testDispatcher) {
            var aliases = emptyList<String>()
            aliasesFrom { aliases }
            whenever(settings.biometricUnlock).thenReturn(flowOf(true))
            whenever(keyManager.generateKeyPair("fresh", SshKeyManager.ALG_ECDSA_P384, true)).thenAnswer {
                aliases = listOf("ssh_key_fresh")
                "ssh-ed25519 FRESH"
            }
            stubKey("fresh", publicKey = "ssh-ed25519 FRESH")
            val vm = newViewModel()
            try {
                vm.generateKeyPair("fresh", SshKeyManager.ALG_ECDSA_P384, requireBiometric = false)
                awaitSuccess()

                // requireBiometric=false, 但全局生物识别开关是开的 → OR 后必须传 true
                verify(keyManager).generateKeyPair("fresh", SshKeyManager.ALG_ECDSA_P384, true)
                assertEquals("生成成功后列表刷新", listOf("fresh"), vm.keys.value.map { it.alias })

                whenever(keyManager.generateKeyPair(any(), any(), any())).thenThrow(RuntimeException("hsm busy"))
                vm.generateKeyPair("broken", SshKeyManager.ALG_RSA4096, requireBiometric = false)

                assertEquals(
                    UiMessage.Res(R.string.key_error_generate, listOf("hsm busy")),
                    awaitError(),
                )
                assertEquals("失败不得刷新列表", listOf("fresh"), vm.keys.value.map { it.alias })
            } finally {
                vm.cancelAndDrain()
            }
        }

    // ===== 4. 导入密钥 =====

    @Test
    fun `import success refreshes and signals, import failure reports the error`() =
        runTest(mainRule.testDispatcher) {
            var aliases = emptyList<String>()
            aliasesFrom { aliases }
            whenever(keyManager.importPrivateKey("private", PEM, "secret")).thenAnswer {
                aliases = listOf("ssh_key_private")
                "ssh-ed25519 PRIVATE"
            }
            stubKey("private", publicKey = "ssh-ed25519 PRIVATE", kind = KeyKind.IMPORTED_PRIVATE)
            val vm = newViewModel()
            try {
                vm.importPrivateKey("private", PEM, "secret")
                awaitSuccess()

                verify(keyManager).importPrivateKey("private", PEM, "secret")
                assertEquals(listOf("private"), vm.keys.value.map { it.alias })

                whenever(keyManager.importPublicKey("public", "ssh-rsa AAAA")).thenAnswer {
                    aliases = listOf("ssh_key_private", "ssh_key_public")
                    "ssh-rsa AAAA"
                }
                stubKey("public", publicKey = "ssh-rsa AAAA", kind = KeyKind.IMPORTED_PUBLIC)
                vm.importPublicKey("public", "ssh-rsa AAAA")
                awaitSuccess()

                verify(keyManager).importPublicKey("public", "ssh-rsa AAAA")
                assertEquals(listOf("private", "public"), vm.keys.value.map { it.alias })

                whenever(keyManager.importPrivateKey(any(), any(), anyOrNull()))
                    .thenThrow(IllegalArgumentException("无法解析私钥"))
                vm.importPrivateKey("bad", "not a pem")

                assertEquals(
                    UiMessage.Res(R.string.key_error_import, listOf("无法解析私钥")),
                    awaitError(),
                )
                assertEquals("导入失败不得刷新列表", listOf("private", "public"), vm.keys.value.map { it.alias })
            } finally {
                vm.cancelAndDrain()
            }
        }

    // ===== 5. 删除 =====

    @Test
    fun `delete one key returns true after refresh and false with an error on failure`() =
        runTest(mainRule.testDispatcher) {
            var aliases = listOf("ssh_key_alpha", "ssh_key_gamma")
            aliasesFrom { aliases }
            stubKey("alpha")
            stubKey("gamma")
            whenever(keyManager.deleteKey("alpha")).thenAnswer { aliases = listOf("ssh_key_gamma") }
            val vm = newViewModel()
            try {
                vm.refresh()
                vm.awaitKeys { it.size == 2 }

                assertTrue(awaitDeferred(vm.deleteKey("alpha")))
                verify(keyManager).deleteKey("alpha")
                assertEquals("删除成功后列表刷新", listOf("gamma"), vm.keys.value.map { it.alias })

                whenever(keyManager.deleteKey("gamma")).thenThrow(IllegalStateException("locked key"))

                assertFalse(awaitDeferred(vm.deleteKey("gamma")))
                assertEquals(UiMessage.Res(R.string.key_error_delete, listOf("locked key")), awaitError())
                assertEquals("失败不刷新, 列表保持原样", listOf("gamma"), vm.keys.value.map { it.alias })
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `delete all removes every listed alias and reports failure`() =
        runTest(mainRule.testDispatcher) {
            var aliases = listOf("ssh_key_alpha", "ssh_key_gamma")
            aliasesFrom { aliases }
            stubKey("alpha")
            stubKey("gamma")
            whenever(keyManager.deleteKey(any())).thenAnswer { invocation ->
                aliases = aliases - "ssh_key_${invocation.getArgument<String>(0)}"
            }
            val vm = newViewModel()
            try {
                vm.refresh()
                vm.awaitKeys { it.size == 2 }

                assertTrue(awaitDeferred(vm.deleteAllKeys()))
                verify(keyManager).deleteKey("alpha")
                verify(keyManager).deleteKey("gamma")
                vm.awaitKeys { it.isEmpty() }
                assertTrue("全部删除后列表为空", vm.keys.value.isEmpty())

                whenever(keyStoreMock.aliases()).thenThrow(IllegalStateException("keystore gone"))

                assertFalse(awaitDeferred(vm.deleteAllKeys()))
                assertEquals(UiMessage.Res(R.string.key_error_delete, listOf("keystore gone")), awaitError())
            } finally {
                vm.cancelAndDrain()
            }
        }

    // ===== 辅助 =====

    private fun keystoreAliases(vararg aliases: String) {
        whenever(keyStoreMock.aliases()).thenReturn(Collections.enumeration(aliases.toList()))
    }

    private fun aliasesFrom(source: () -> List<String>) {
        whenever(keyStoreMock.aliases()).thenAnswer { Collections.enumeration(source()) }
    }

    /** 一把密钥的成员入口返回值 + 两个缓存 (真实扩展函数从缓存读算法/创建日期)。 */
    private fun stubKey(
        alias: String,
        publicKey: String = "ssh-ed25519 AAAA $alias",
        algorithm: String = "ECDSA P-384",
        createdAt: String = "2026-12-01",
        kind: KeyKind = KeyKind.GENERATED,
    ) {
        whenever(keyManager.getPublicKey(alias)).thenReturn(publicKey)
        whenever(keyManager.getKeyKind(alias)).thenReturn(kind)
        algoCache["$ALIAS_PREFIX$alias"] = algorithm
        dateCache["$ALIAS_PREFIX$alias"] = createdAt
    }

    private fun TestScope.newViewModel(): KeyManagerViewModel {
        val vm = KeyManagerViewModel(keyManager, context, settings)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.error.collect { errors.send(it) }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.success.collect { successes.send(it) }
        }
        return vm
    }

    private suspend fun KeyManagerViewModel.awaitKeys(predicate: (List<KeyInfo>) -> Boolean): List<KeyInfo> =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { keys.first(predicate) }
        }

    /** keys 与 activeKey 是两次独立的 StateFlow 发射, 断言 activeKey 前必须单独等它落定。 */
    private suspend fun KeyManagerViewModel.awaitActive(predicate: (KeyInfo?) -> Boolean): KeyInfo? =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { activeKey.first(predicate) }
        }

    private suspend fun awaitError(): UiMessage =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { errors.receive() }
        }

    private suspend fun awaitSuccess() {
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { successes.receive() }
        }
    }

    private suspend fun <T> awaitDeferred(deferred: Deferred<T>): T =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { deferred.await() }
        }

    /** 取消 ViewModel 作用域并等收尾 (在途续体不能跑到下个用例的 resetMain 之后)。 */
    private suspend fun KeyManagerViewModel.cancelAndDrain() {
        viewModelScope.cancel()
        val job = viewModelScope.coroutineContext[Job] ?: return
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { job.join() }
        }
    }

    private companion object {
        const val ALIAS_PREFIX = "ssh_key_"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val PEM = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----"
    }
}
