package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoMoreInteractions
import kotlin.time.Duration.Companion.seconds

/**
 * B2 适配器 [SettingsRoutingTextStore] 的委托契约。
 *
 * 适配器是纯委托: 键名、默认值与"null/空串 = 删除键"的语义都在 [SettingsDataStore] 里。
 * 这里只锁三件事: 每个成员接到**同名** settings 成员、值原样透传 (不归一化)、
 * 且没有多余的读写。
 */
class SettingsRoutingTextStoreTest {
    @Test
    fun `multiExitEnabled exposes the exact settings flow`() {
        val flow = flowOf(true)
        val settings = mock<SettingsDataStore> { on { multiExitEnabled } doReturn flow }
        val store = SettingsRoutingTextStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.multiExitEnabled)

        verify(settings).multiExitEnabled
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `multiExitRules exposes the exact settings flow`() {
        val flow = flowOf("a.com -> hk\n")
        val settings = mock<SettingsDataStore> { on { multiExitRules } doReturn flow }
        val store = SettingsRoutingTextStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.multiExitRules)

        verify(settings).multiExitRules
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `setMultiExitRules forwards non blank text unchanged`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsRoutingTextStore(settings)

            store.setMultiExitRules("a.com -> hk\n")

            verifyBlocking(settings) { setMultiExitRules("a.com -> hk\n") }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `setMultiExitRules forwards null unchanged so settings can delete the key`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsRoutingTextStore(settings)

            store.setMultiExitRules(null)

            verifyBlocking(settings) { setMultiExitRules(null) }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `setMultiExitRules forwards empty string unchanged`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsRoutingTextStore(settings)

            store.setMultiExitRules("")

            verifyBlocking(settings) { setMultiExitRules("") }
            verifyNoMoreInteractions(settings)
        }
}
