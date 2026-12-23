package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoMoreInteractions
import kotlin.time.Duration.Companion.seconds

/**
 * B2 适配器 [SettingsLastServerStore] 的委托契约。
 *
 * `last_server_id` 的键名与"清除 = 删键而不是写 0"的语义都在 [SettingsDataStore] 里。
 * 这里锁住: Flow 原样透传 (含 null = 无记录)、后续更新不被映射成 0、
 * 写入原样转发 (0 与 Long 边界值都不得被改写)、清除只调用 `clearLastServerId` 一次且绝不写 0。
 */
class SettingsLastServerStoreTest {
    @Test
    fun `lastServerId is the exact settings flow`() =
        runTest(timeout = 30.seconds) {
            val flow = flowOf(42L)
            val settings = mock<SettingsDataStore> { on { lastServerId } doReturn flow }
            val store = SettingsLastServerStore(settings)

            val exposed = store.lastServerId

            assertSame("Flow 必须原样透传 (不能再包一层 map)", flow, exposed)
            assertEquals(42L, exposed.first())

            verify(settings).lastServerId
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `lastServerId preserves the null of a missing key`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore> { on { lastServerId } doReturn flowOf(null) }
            val store = SettingsLastServerStore(settings)

            assertNull("从未连接必须仍是 null (不能变成 0)", store.lastServerId.first())

            verify(settings).lastServerId
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `lastServerId forwards later updates without mapping null to zero`() =
        runTest(timeout = 30.seconds) {
            val flow = MutableStateFlow<Long?>(7L)
            val settings = mock<SettingsDataStore> { on { lastServerId } doReturn flow }
            val store = SettingsLastServerStore(settings)

            val exposed = store.lastServerId
            flow.value = null

            assertNull("清除后必须还是 null (不映射成 0)", exposed.first())

            verify(settings).lastServerId
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `clearLastServerId delegates exactly once`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsLastServerStore(settings)

            store.clearLastServerId()

            verifyBlocking(settings) { clearLastServerId() }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `setLastServerId delegates exactly once with the same value`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsLastServerStore(settings)

            store.setLastServerId(42L)

            verifyBlocking(settings) { setLastServerId(42L) }
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `write then read then clear keeps the key semantics`() =
        runTest(timeout = 30.seconds) {
            // mock 不执行真实的 DataStore edit: 手动推进 Flow 的值来代表"写键 / 删键"。
            val stored = MutableStateFlow<Long?>(null)
            val settings = mock<SettingsDataStore> { on { lastServerId } doReturn stored }
            val store = SettingsLastServerStore(settings)
            val exposed = store.lastServerId

            store.setLastServerId(9L)
            stored.value = 9L
            assertEquals("写入后读端拿到同一个 id", 9L, exposed.first())

            store.clearLastServerId()
            stored.value = null
            assertNull("清除 = 删键, 读端是 null 而不是 0", exposed.first())

            verifyBlocking(settings) { setLastServerId(9L) }
            verifyBlocking(settings) { clearLastServerId() }
            verifyBlocking(settings, never()) { setLastServerId(0L) }
            verify(settings).lastServerId
            verifyNoMoreInteractions(settings)
        }

    @Test
    fun `setLastServerId forwards boundary values unchanged`() =
        runTest(timeout = 30.seconds) {
            val settings = mock<SettingsDataStore>()
            val store = SettingsLastServerStore(settings)

            store.setLastServerId(0L)
            store.setLastServerId(1L)
            store.setLastServerId(Long.MAX_VALUE)

            verifyBlocking(settings) { setLastServerId(0L) }
            verifyBlocking(settings) { setLastServerId(1L) }
            verifyBlocking(settings) { setLastServerId(Long.MAX_VALUE) }
            // 0 在这一层是真实 id, 不得被翻译成"清除"。
            verifyBlocking(settings, never()) { clearLastServerId() }
            verifyNoMoreInteractions(settings)
        }
}
