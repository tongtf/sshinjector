package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.DomainListState
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.testing.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

/**
 * 域名列表设置页 ViewModel (2026-12-23): URL 校验矩阵 + 落库契约。
 *
 * 校验由纯函数 [DomainListSettingsViewModel.isValidDomainListUrl] 承担, 矩阵按 `java.net.URI`
 * 的真实解析语义写; 落库用例跑在 [MainDispatcherRule] 的虚拟时间上, mock 掉
 * [DomainListManager]/[SettingsDataStore], 不建真实 DataStore、不 sleep。
 *
 * 关键语义: scheme **大小写不敏感** (`URI.scheme` 保留原始大小写, 下载侧
 * `RemoteListFetcher` 会 lowercase protocol), 其余判据不变 (带 host、无空白、http/https)。
 * 落库前只把 scheme 归一成小写 (`HTTP://List.Example/Hosts` → `http://List.Example/Hosts`),
 * host/path/query 的大小写原样保留。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DomainListSettingsViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private fun assertValid(url: String) {
        assertTrue("应接受: [$url]", DomainListSettingsViewModel.isValidDomainListUrl(url))
    }

    private fun assertInvalid(url: String) {
        assertFalse("应拒绝: [$url]", DomainListSettingsViewModel.isValidDomainListUrl(url))
    }

    // ===== 1. 校验矩阵 =====

    @Test
    fun `accepts lowercase http and https unchanged`() {
        assertValid("http://list.example/hosts")
        assertValid("https://list.example/hosts")
        assertValid("https://list.example:8443/path?q=1")
    }

    @Test
    fun `accepts uppercase and mixed case schemes`() {
        assertValid("HTTP://list.example/hosts")
        assertValid("Https://list.example/hosts")
        assertValid("hTtP://list.example:8080/hosts")
        assertValid("hTTpS://list.example:8443/path?q=1")
    }

    @Test
    fun `rejects other schemes regardless of case`() {
        assertInvalid("ftp://list.example/hosts")
        assertInvalid("FTP://list.example/hosts")
        assertInvalid("file:///data/local/tmp/hosts")
    }

    @Test
    fun `rejects blank scheme-less and host-less input`() {
        assertInvalid("")
        assertInvalid("   ")
        assertInvalid("list.example/hosts")
        assertInvalid("http://")
        assertInvalid("https://")
        assertInvalid("HTTP://")
        assertInvalid("Https://")
        assertInvalid("http://:8080/")
        assertInvalid("http://list.example:abc/")
    }

    @Test
    fun `rejects whitespace anywhere`() {
        // 调用方先 trim, 所以首尾空白不属于合法 URL; 内嵌空白/换行由 URI 语法拒绝。
        assertInvalid(" http://list.example/hosts")
        assertInvalid("http://list.example/hosts ")
        assertInvalid("http://list example.com/hosts")
        assertInvalid("http://list.example/ho sts")
        assertInvalid("http://list.example/hosts\nX-Injected: y")
    }

    // ===== 2. 落库契约 =====

    @Test
    fun `setDomainListUrl trims and persists an accepted url once`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                vm.setDomainListUrl("  HTTP://list.example/hosts  ")
                runCurrent()

                verify(store, times(1)).setDomainListUrl("http://list.example/hosts")
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `setDomainListUrl persists only the scheme lowercase`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                vm.setDomainListUrl("HTTP://List.Example/Hosts")
                vm.setDomainListUrl("hTtP://List.Example:8080/Path?Q=Value")
                vm.setDomainListUrl("HTTPS://List.Example/A/B?Q=Some")
                runCurrent()

                verify(store, times(1)).setDomainListUrl("http://List.Example/Hosts")
                verify(store, times(1)).setDomainListUrl("http://List.Example:8080/Path?Q=Value")
                verify(store, times(1)).setDomainListUrl("https://List.Example/A/B?Q=Some")
                verify(store, times(3)).setDomainListUrl(any())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `setDomainListUrl keeps an already lowercase url byte for byte`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                vm.setDomainListUrl("https://List.Example/Hosts?Query=Value")
                runCurrent()

                verify(store, times(1)).setDomainListUrl("https://List.Example/Hosts?Query=Value")
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `lowercaseScheme rewrites only the prefix before the separator`() {
        val normalize = DomainListSettingsViewModel::lowercaseScheme
        assertEquals("http://List.Example/Hosts", normalize("HTTP://List.Example/Hosts"))
        assertEquals("https://x/y?Z=1", normalize("Https://x/y?Z=1"))
        assertEquals("http://x/Y?Z=1", normalize("http://x/Y?Z=1"))
        assertEquals("no-separator", normalize("no-separator"))
    }

    @Test
    fun `setDomainListUrl never writes an invalid url`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                for (url in listOf("", "   ", "ftp://list.example/hosts", "http://", "http://list example.com")) {
                    vm.setDomainListUrl(url)
                }
                runCurrent()

                verify(store, never()).setDomainListUrl(any())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ---------------------------------------------------------------- harness

    private fun newVm(
        store: SettingsDataStore = settings(),
        manager: DomainListManager = fakeManager(),
    ): DomainListSettingsViewModel = DomainListSettingsViewModel(manager, store)

    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun fakeManager(): DomainListManager =
        mock { on { state } doReturn MutableStateFlow<DomainListState>(DomainListState.Idle) }

    private fun settings(url: String = SettingsDataStore.DEFAULT_DOMAIN_LIST_URL): SettingsDataStore =
        mock {
            on { domainListUrl } doReturn flowOf(url)
            onBlocking { setDomainListUrl(any()) } doReturn Unit
        }
}
