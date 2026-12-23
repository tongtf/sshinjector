package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoMoreInteractions
import kotlin.time.Duration.Companion.seconds

/**
 * B2 适配器 [SettingsStatsListStore] 的委托契约。
 *
 * 三个键的键名、"空白 = 删除键 / 空集 = 删除键"的写入语义都在 [SettingsDataStore] 里,
 * 适配器只负责原样转发。这里逐成员验证: 读到的 null / 空集 / 非空值不变形,
 * 写入参数一个不改, 且没有多余读写。
 */
class SettingsStatsListStoreTest {
    @Test
    fun `adBlockRulesFromStats returns the stored text`() =
        runTest(timeout = 30.seconds) {
            val settings =
                mock<SettingsDataStore> {
                    onBlocking { getAdBlockRulesFromStats() } doReturn "||ads.example^"
                }
            val store = SettingsStatsListStore(settings)

            assertEquals("||ads.example^", store.adBlockRulesFromStats())

            verifyBlocking(settings) { getAdBlockRulesFromStats() }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `adBlockRulesFromStats preserves the null of an absent key`() =
        runTest(timeout = 30.seconds) {
            val settings =
                mock<SettingsDataStore> {
                    onBlocking { getAdBlockRulesFromStats() } doReturn null
                }
            val store = SettingsStatsListStore(settings)

            assertNull("无键必须仍是 null (不能折叠成空串)", store.adBlockRulesFromStats())

            verifyBlocking(settings) { getAdBlockRulesFromStats() }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `domainListAddedFromStats returns the stored set`() =
        runTest(timeout = 30.seconds) {
            val added = setOf("a.com", "b.com")
            val settings =
                mock<SettingsDataStore> {
                    onBlocking { getDomainListAddedFromStats() } doReturn added
                }
            val store = SettingsStatsListStore(settings)

            assertEquals(added, store.domainListAddedFromStats())

            verifyBlocking(settings) { getDomainListAddedFromStats() }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `domainListAddedFromStats keeps the empty set default`() =
        runTest(timeout = 30.seconds) {
            val settings =
                mock<SettingsDataStore> {
                    onBlocking { getDomainListAddedFromStats() } doReturn emptySet()
                }
            val store = SettingsStatsListStore(settings)

            val result = store.domainListAddedFromStats()

            assertEquals("无键 = 空集, 适配器不得换成 null 或过滤元素", emptySet<String>(), result)
            verifyBlocking(settings) { getDomainListAddedFromStats() }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `domainListRemovedFromStats returns the stored set`() =
        runTest(timeout = 30.seconds) {
            val removed = setOf("c.com")
            val settings =
                mock<SettingsDataStore> {
                    onBlocking { getDomainListRemovedFromStats() } doReturn removed
                }
            val store = SettingsStatsListStore(settings)

            assertEquals(removed, store.domainListRemovedFromStats())

            verifyBlocking(settings) { getDomainListRemovedFromStats() }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `domainListRemovedFromStats keeps the empty set default`() =
        runTest(timeout = 30.seconds) {
            val settings =
                mock<SettingsDataStore> {
                    onBlocking { getDomainListRemovedFromStats() } doReturn emptySet()
                }
            val store = SettingsStatsListStore(settings)

            val result = store.domainListRemovedFromStats()

            assertEquals("无键 = 空集, 适配器不得换成 null 或过滤元素", emptySet<String>(), result)
            verifyBlocking(settings) { getDomainListRemovedFromStats() }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `setStatsState forwards all three values unchanged`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsStatsListStore(settings)

            store.setStatsState(ad = "||a^\n@@||b^", added = setOf("a.com"), removed = setOf("b.com"))

            verifyBlocking(settings) {
                setStatsState(ad = "||a^\n@@||b^", added = setOf("a.com"), removed = setOf("b.com"))
            }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `setStatsState forwards blank text and empty sets unchanged`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsStatsListStore(settings)

            store.setStatsState(ad = "", added = emptySet(), removed = emptySet())

            verifyBlocking(settings) { setStatsState(ad = "", added = emptySet(), removed = emptySet()) }
            verifyNoMoreInteractions(settings)
        }
}
