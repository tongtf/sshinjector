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
 * B2 适配器 [SettingsVpnSettingsStore] 的委托契约。
 *
 * 适配器是纯委托: DataStore 键名与"无键"默认值都在 [SettingsDataStore] 的同名成员里。
 * 这里逐成员锁两件事: Flow 必须**原样透传** (同一实例, 不包 map) 且接到**同名** getter;
 * 写入参数一个不改。每个用例末尾的 verifyNoMoreInteractions 防"顺手多读一个键"。
 */
class SettingsVpnSettingsStoreTest {
    @Test
    fun `resourceTierOrNull exposes the exact settings flow including null tier`() {
        val flow = flowOf<String?>(null)
        val settings = mock<SettingsDataStore> { on { resourceTierOrNull } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.resourceTierOrNull)

        verify(settings).resourceTierOrNull
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `customMaxConnections exposes the exact settings flow`() {
        val flow = flowOf<Int?>(96)
        val settings = mock<SettingsDataStore> { on { customMaxConnections } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.customMaxConnections)

        verify(settings).customMaxConnections
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `categoryPercents exposes the exact settings flow including empty string`() {
        val flow = flowOf("")
        val settings = mock<SettingsDataStore> { on { categoryPercents } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.categoryPercents)

        verify(settings).categoryPercents
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `autoOptimize exposes the exact settings flow`() {
        val flow = flowOf(true)
        val settings = mock<SettingsDataStore> { on { autoOptimize } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.autoOptimize)

        verify(settings).autoOptimize
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `categoryPercentsManual exposes the exact settings flow`() {
        val flow = flowOf(false)
        val settings = mock<SettingsDataStore> { on { categoryPercentsManual } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.categoryPercentsManual)

        verify(settings).categoryPercentsManual
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `dnsMode exposes the exact settings flow`() {
        val flow = flowOf(2)
        val settings = mock<SettingsDataStore> { on { dnsMode } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.dnsMode)

        verify(settings).dnsMode
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `probeUrl exposes the exact settings flow`() {
        val flow = flowOf<String?>(null)
        val settings = mock<SettingsDataStore> { on { probeUrl } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.probeUrl)

        verify(settings).probeUrl
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `adBlockEnabled exposes the exact settings flow`() {
        val flow = flowOf(false)
        val settings = mock<SettingsDataStore> { on { adBlockEnabled } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.adBlockEnabled)

        verify(settings).adBlockEnabled
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `adBlockRules exposes the exact settings flow`() {
        val flow = flowOf("||ads.example^")
        val settings = mock<SettingsDataStore> { on { adBlockRules } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.adBlockRules)

        verify(settings).adBlockRules
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `adBlockRulesFromStats exposes the exact settings flow`() {
        val flow = flowOf("")
        val settings = mock<SettingsDataStore> { on { adBlockRulesFromStats } doReturn flow }
        val store = SettingsVpnSettingsStore(settings)

        assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, store.adBlockRulesFromStats)

        verify(settings).adBlockRulesFromStats
        verifyNoMoreInteractions(settings)
    }

    @Test
    fun `setCategoryPercents forwards the non empty csv unchanged`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsVpnSettingsStore(settings)

            store.setCategoryPercents("40,20,15,10,10,5")

            verifyBlocking(settings) { setCategoryPercents("40,20,15,10,10,5") }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `setCategoryPercents forwards the empty string unchanged`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsVpnSettingsStore(settings)

            store.setCategoryPercents("")

            verifyBlocking(settings) { setCategoryPercents("") }
            verifyNoMoreInteractions(settings)
        }
}
