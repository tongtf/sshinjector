package cn.srv0.sshinjector

import android.content.Context
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.AdBlockRemoteState
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files

/** 拉取失败必须落到 Error 而不是让状态停在 Loading/抛异常。 */
class AdBlockManagerTest {
    @Test
    fun `content error is surfaced as Error state`() =
        runBlocking {
            val dir = Files.createTempDirectory("adblock").toFile()
            val context: Context = mock { on { filesDir } doReturn dir }
            val settings: SettingsDataStore = mock()
            whenever(settings.adBlockRemoteUrl).thenReturn(flowOf("file:///no-such-list"))
            whenever(settings.adBlockRefreshInterval).thenReturn(flowOf(60))
            val manager = AdBlockManager(context, settings)

            val state = manager.update()

            assertTrue("无效 URL 必须上报 Error: $state", state is AdBlockRemoteState.Error)
        }
}
