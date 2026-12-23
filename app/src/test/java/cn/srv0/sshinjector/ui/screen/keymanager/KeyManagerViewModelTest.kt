package cn.srv0.sshinjector.ui.screen.keymanager

import android.content.Context
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.KeyKind
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.testing.MainDispatcherRule
import cn.srv0.sshinjector.testing.awaitChannelValue
import cn.srv0.sshinjector.testing.awaitDeferred
import cn.srv0.sshinjector.testing.awaitState
import cn.srv0.sshinjector.testing.cancelAndDrain
import cn.srv0.sshinjector.ui.component.UiMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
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

                val rows = awaitState(vm.keys, timeoutMs = AWAIT_TIMEOUT_MS, description = "密钥列表 3 行") { it.size == 3 }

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
                awaitState(
                    vm.activeKey,
                    timeoutMs = AWAIT_TIMEOUT_MS,
                    description = "首次加载选中 alpha",
                ) { it?.alias == "alpha" }
                assertEquals("首次加载选中第一把密钥", "alpha", vm.activeKey.value?.alias)
            } finally {
                vm.cancelAndDrain(AWAIT_TIMEOUT_MS)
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

                val rows =
                    awaitState(
                        vm.keys,
                        timeoutMs = AWAIT_TIMEOUT_MS,
                        description = "坏密钥跳过后 2 行",
                    ) { it.size == 2 }

                assertEquals("坏密钥只丢自己, 其余行照常加载", listOf("alpha", "gamma"), rows.map { it.alias })
                awaitState(
                    vm.activeKey,
                    timeoutMs = AWAIT_TIMEOUT_MS,
                    description = "当前密钥不落在被跳过的条目",
                ) { it?.alias == "alpha" }
                assertEquals("当前密钥不得落到被跳过的条目", "alpha", vm.activeKey.value?.alias)
            } finally {
                vm.cancelAndDrain(AWAIT_TIMEOUT_MS)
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
                awaitState(vm.keys, timeoutMs = AWAIT_TIMEOUT_MS, description = "初载 1 行") { it.size == 1 }

                whenever(keyStoreMock.aliases()).thenThrow(IllegalStateException("keystore unavailable"))
                vm.refresh()

                assertEquals(
                    UiMessage.Res(R.string.key_error_load, listOf("keystore unavailable")),
                    awaitChannelValue(errors, timeoutMs = AWAIT_TIMEOUT_MS, description = "列表加载失败的错误消息"),
                )
                assertEquals("失败不得清空旧列表", listOf("alpha"), vm.keys.value.map { it.alias })
            } finally {
                vm.cancelAndDrain(AWAIT_TIMEOUT_MS)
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
                awaitState(vm.keys, timeoutMs = AWAIT_TIMEOUT_MS, description = "初载 2 行") { it.size == 2 }

                vm.selectKey("gamma")
                assertEquals("手动选择生效", "gamma", vm.activeKey.value?.alias)

                aliases = listOf("ssh_key_alpha")
                vm.refresh()
                awaitState(vm.keys, timeoutMs = AWAIT_TIMEOUT_MS, description = "选中项删除后 1 行") { it.size == 1 }
                awaitState(
                    vm.activeKey,
                    timeoutMs = AWAIT_TIMEOUT_MS,
                    description = "当前密钥回落到 alpha",
                ) { it?.alias == "alpha" }
                assertEquals("选中项被删除后回落到第一把", "alpha", vm.activeKey.value?.alias)

                vm.selectKey("missing")
                assertEquals("未知别名 no-op", "alpha", vm.activeKey.value?.alias)

                aliases = emptyList()
                vm.refresh()
                awaitState(vm.keys, timeoutMs = AWAIT_TIMEOUT_MS, description = "列表清空") { it.isEmpty() }
                awaitState(
                    vm.activeKey,
                    timeoutMs = AWAIT_TIMEOUT_MS,
                    description = "列表为空时当前密钥为空",
                ) { it == null }
                assertTrue("空列表状态", vm.keys.value.isEmpty())
                assertNull("空列表没有当前密钥", vm.activeKey.value)
            } finally {
                vm.cancelAndDrain(AWAIT_TIMEOUT_MS)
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
                awaitChannelValue(successes, timeoutMs = AWAIT_TIMEOUT_MS, description = "生成成功的信号")

                // requireBiometric=false, 但全局生物识别开关是开的 → OR 后必须传 true
                verify(keyManager).generateKeyPair("fresh", SshKeyManager.ALG_ECDSA_P384, true)
                assertEquals("生成成功后列表刷新", listOf("fresh"), vm.keys.value.map { it.alias })

                whenever(keyManager.generateKeyPair(any(), any(), any())).thenThrow(RuntimeException("hsm busy"))
                vm.generateKeyPair("broken", SshKeyManager.ALG_RSA4096, requireBiometric = false)

                assertEquals(
                    UiMessage.Res(R.string.key_error_generate, listOf("hsm busy")),
                    awaitChannelValue(errors, timeoutMs = AWAIT_TIMEOUT_MS, description = "生成失败的错误消息"),
                )
                assertEquals("失败不得刷新列表", listOf("fresh"), vm.keys.value.map { it.alias })
            } finally {
                vm.cancelAndDrain(AWAIT_TIMEOUT_MS)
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
                awaitChannelValue(successes, timeoutMs = AWAIT_TIMEOUT_MS, description = "导入私钥成功的信号")

                verify(keyManager).importPrivateKey("private", PEM, "secret")
                assertEquals(listOf("private"), vm.keys.value.map { it.alias })

                whenever(keyManager.importPublicKey("public", "ssh-rsa AAAA")).thenAnswer {
                    aliases = listOf("ssh_key_private", "ssh_key_public")
                    "ssh-rsa AAAA"
                }
                stubKey("public", publicKey = "ssh-rsa AAAA", kind = KeyKind.IMPORTED_PUBLIC)
                vm.importPublicKey("public", "ssh-rsa AAAA")
                awaitChannelValue(successes, timeoutMs = AWAIT_TIMEOUT_MS, description = "导入公钥成功的信号")

                verify(keyManager).importPublicKey("public", "ssh-rsa AAAA")
                assertEquals(listOf("private", "public"), vm.keys.value.map { it.alias })

                whenever(keyManager.importPrivateKey(any(), any(), anyOrNull()))
                    .thenThrow(IllegalArgumentException("无法解析私钥"))
                vm.importPrivateKey("bad", "not a pem")

                assertEquals(
                    UiMessage.Res(R.string.key_error_import, listOf("无法解析私钥")),
                    awaitChannelValue(errors, timeoutMs = AWAIT_TIMEOUT_MS, description = "导入失败的错误消息"),
                )
                assertEquals("导入失败不得刷新列表", listOf("private", "public"), vm.keys.value.map { it.alias })
            } finally {
                vm.cancelAndDrain(AWAIT_TIMEOUT_MS)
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
                awaitState(vm.keys, timeoutMs = AWAIT_TIMEOUT_MS, description = "初载 2 行") { it.size == 2 }

                assertTrue(
                    awaitDeferred(vm.deleteKey("alpha"), timeoutMs = AWAIT_TIMEOUT_MS, description = "删除 alpha 的结果"),
                )
                verify(keyManager).deleteKey("alpha")
                assertEquals("删除成功后列表刷新", listOf("gamma"), vm.keys.value.map { it.alias })

                whenever(keyManager.deleteKey("gamma")).thenThrow(IllegalStateException("locked key"))

                assertFalse(
                    awaitDeferred(vm.deleteKey("gamma"), timeoutMs = AWAIT_TIMEOUT_MS, description = "删除 gamma 的结果"),
                )
                assertEquals(
                    UiMessage.Res(R.string.key_error_delete, listOf("locked key")),
                    awaitChannelValue(errors, timeoutMs = AWAIT_TIMEOUT_MS, description = "删除失败的错误消息"),
                )
                assertEquals("失败不刷新, 列表保持原样", listOf("gamma"), vm.keys.value.map { it.alias })
            } finally {
                vm.cancelAndDrain(AWAIT_TIMEOUT_MS)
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
                awaitState(vm.keys, timeoutMs = AWAIT_TIMEOUT_MS, description = "初载 2 行") { it.size == 2 }

                assertTrue(
                    awaitDeferred(vm.deleteAllKeys(), timeoutMs = AWAIT_TIMEOUT_MS, description = "全部删除成功的结果"),
                )
                verify(keyManager).deleteKey("alpha")
                verify(keyManager).deleteKey("gamma")
                awaitState(vm.keys, timeoutMs = AWAIT_TIMEOUT_MS, description = "全部删除后清空") { it.isEmpty() }
                assertTrue("全部删除后列表为空", vm.keys.value.isEmpty())

                whenever(keyStoreMock.aliases()).thenThrow(IllegalStateException("keystore gone"))

                assertFalse(
                    awaitDeferred(vm.deleteAllKeys(), timeoutMs = AWAIT_TIMEOUT_MS, description = "全部删除失败的结果"),
                )
                assertEquals(
                    UiMessage.Res(R.string.key_error_delete, listOf("keystore gone")),
                    awaitChannelValue(errors, timeoutMs = AWAIT_TIMEOUT_MS, description = "全部删除失败的错误消息"),
                )
            } finally {
                vm.cancelAndDrain(AWAIT_TIMEOUT_MS)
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

    private companion object {
        const val ALIAS_PREFIX = "ssh_key_"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val PEM = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----"
    }
}
