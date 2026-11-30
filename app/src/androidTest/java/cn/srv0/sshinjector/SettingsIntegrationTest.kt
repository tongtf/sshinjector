package cn.srv0.sshinjector

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SettingsDataStore 集成测试 (真机/模拟器)。
 *
 * **CI 只编译, 发版前手动跑**。DataStore 是持久化的: 上一个用例/上一次运行留下的显式值
 * 会让"读默认"失真, 所以这里只验证**读写往返**,
 * 并在 finally 里恢复原值 (不假设默认值)。
 */
@RunWith(AndroidJUnit4::class)
class SettingsIntegrationTest {
    private lateinit var context: Context
    private lateinit var settingsDataStore: SettingsDataStore

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        settingsDataStore = SettingsDataStore(context)
    }

    @Test
    fun `test auto connect setting`() =
        runBlocking {
            // 不断言"默认值": DataStore 持久化, 上一次运行的显式存储值会让"读默认"不成立。
            // 只验证读写往返, 并恢复原值避免污染后续运行。
            val original = settingsDataStore.autoConnect.first()
            try {
                settingsDataStore.setAutoConnect(false)
                assertFalse(settingsDataStore.autoConnect.first())

                settingsDataStore.setAutoConnect(true)
                assertTrue(settingsDataStore.autoConnect.first())
            } finally {
                settingsDataStore.setAutoConnect(original)
            }
        }

    @Test
    fun `test DNS mode setting`() =
        runBlocking {
            // 不能断言默认值 = 0: 持久化后第二次运行读到的是上次写的值。
            val original = settingsDataStore.dnsMode.first()
            try {
                settingsDataStore.setDnsMode(2)
                assertEquals(2, settingsDataStore.dnsMode.first())

                settingsDataStore.setDnsMode(0)
                assertEquals(0, settingsDataStore.dnsMode.first())
            } finally {
                settingsDataStore.setDnsMode(original)
            }
        }
}
