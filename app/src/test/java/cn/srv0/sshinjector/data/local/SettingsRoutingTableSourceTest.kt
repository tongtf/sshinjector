package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import kotlin.time.Duration.Companion.seconds

/**
 * B2 适配器 [SettingsRoutingTableSource] 的委托契约。
 *
 * 三个键的键名与"无键"默认值 (false / true / 空串) 都在 [SettingsDataStore] 里。
 * 这里锁住: 每个属性接到同名 settings 成员、Flow 与默认值原样透传,
 * 且读三个成员恰好只发生三次 DataStore 访问。
 */
class SettingsRoutingTableSourceTest {
    @Test
    fun `multiExitEnabled is the exact settings flow with its false default`() =
        runTest(timeout = 30.seconds) {
            val flow = flowOf(false)
            val settings = mock<SettingsDataStore> { on { multiExitEnabled } doReturn flow }
            val source = SettingsRoutingTableSource(settings)

            val exposed = source.multiExitEnabled

            assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, exposed)
            assertFalse("无键默认 = false 由 settings 提供, 适配器不得翻转", exposed.first())

            verify(settings).multiExitEnabled
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `multiExitFailoverEnabled is the exact settings flow with its true default`() =
        runTest(timeout = 30.seconds) {
            val flow = flowOf(true)
            val settings = mock<SettingsDataStore> { on { multiExitFailoverEnabled } doReturn flow }
            val source = SettingsRoutingTableSource(settings)

            val exposed = source.multiExitFailoverEnabled

            assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, exposed)
            assertTrue("无键默认 = true 由 settings 提供, 适配器不得翻转", exposed.first())

            verify(settings).multiExitFailoverEnabled
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `multiExitRules is the exact settings flow with its empty default`() =
        runTest(timeout = 30.seconds) {
            val flow = flowOf("")
            val settings = mock<SettingsDataStore> { on { multiExitRules } doReturn flow }
            val source = SettingsRoutingTableSource(settings)

            val exposed = source.multiExitRules

            assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, exposed)
            assertEquals("无键默认 = 空串由 settings 提供, 适配器不得替换", "", exposed.first())

            verify(settings).multiExitRules
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `multiExitRules passes non empty text through unchanged`() =
        runTest(timeout = 30.seconds) {
            val text = "a.com -> hk\nb.com -> jp\n"
            val settings = mock<SettingsDataStore> { on { multiExitRules } doReturn flowOf(text) }
            val source = SettingsRoutingTableSource(settings)

            assertEquals(text, source.multiExitRules.first())

            verify(settings).multiExitRules
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `reading all three members touches exactly those three settings properties`() =
        runTest(timeout = 30.seconds) {
            val settings =
                mock<SettingsDataStore> {
                    on { multiExitEnabled } doReturn flowOf(true)
                    on { multiExitFailoverEnabled } doReturn flowOf(false)
                    on { multiExitRules } doReturn flowOf("a.com -> jp")
                }
            val source = SettingsRoutingTableSource(settings)

            assertTrue(source.multiExitEnabled.first())
            assertFalse(source.multiExitFailoverEnabled.first())
            assertEquals("a.com -> jp", source.multiExitRules.first())

            verify(settings).multiExitEnabled
            verify(settings).multiExitFailoverEnabled
            verify(settings).multiExitRules
            verifyNoMoreInteractions(settings)
        }
}
