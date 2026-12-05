package cn.srv0.sshinjector

import android.content.Context
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.DomainListState
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files

/** 刷新失败/取消时基础名单必须继续可用 —— 否则 DOMAIN_SPLIT 会把全部域名静默直连。 */
class DomainListManagerTest {
    private fun newManager(url: String): DomainListManager {
        val dir = Files.createTempDirectory("domain-list").toFile()
        val context: Context = mock { on { filesDir } doReturn dir }
        val settings: SettingsDataStore = mock()
        whenever(settings.domainListUrl).thenReturn(flowOf(url))
        whenever(settings.domainListAddedFromStats).thenReturn(flowOf(emptySet()))
        whenever(settings.domainListRemovedFromStats).thenReturn(flowOf(emptySet()))
        return DomainListManager(context, settings)
    }

    @Test
    fun `failed refresh keeps the builtin matcher instead of silently allowing everything`() =
        runBlocking {
            // 非 http/https URL 由 fetchListText 显式抛 IOException (file: 不再是 ClassCastException)
            // → update() 走 Error 分支, 基础名单必须继续可用
            val manager = newManager("file:///no-such-list")

            val state = manager.update()

            assertTrue("刷新失败必须上报 Error: $state", state is DomainListState.Error)
            assertTrue("基础规则在 Error 后必须继续匹配", manager.matches("google.com"))
            assertTrue("内置列表的其它域名也必须继续匹配", manager.matches("github.com"))
        }
}
