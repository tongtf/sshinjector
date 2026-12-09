package cn.srv0.sshinjector

import android.content.Context
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.AdBlockRemoteState
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** 拉取失败必须落到 Error 而不是让状态停在 Loading/抛异常。 */
class AdBlockManagerTest {
    @Test
    fun `content error is surfaced as Error state`() =
        runBlocking {
            val dir = Files.createTempDirectory("adblock").toFile()
            val context: Context = mock { on { filesDir } doReturn dir }
            val settings: SettingsDataStore = mock()
            whenever(settings.adBlockRemoteUrl).thenReturn(flowOf("http://invalid/list.txt"))
            whenever(settings.adBlockRefreshInterval).thenReturn(flowOf(60))
            val manager =
                AdBlockManager(context, settings) { throw IOException("invalid url") }

            val state = manager.update()

            assertTrue("无效 URL 必须上报 Error: $state", state is AdBlockRemoteState.Error)
        }

    @Test
    fun `content errors keep the verified cache Ready`() =
        runBlocking {
            // 200 但内容不可用 (HTML 错误页 / 空 / 无有效规则) 与网络失败不同: 不能丢掉
            // 已校验的本地缓存, 否则 currentRules() 变 null, 远程规则会静默失效到下次刷新。
            val dir = Files.createTempDirectory("adblock-cache").toFile()
            val cached = "||ads.example.com^"
            File(dir, "adblock_remote.txt").writeText(cached)
            val context: Context = mock { on { filesDir } doReturn dir }
            val settings: SettingsDataStore = mock()
            whenever(settings.adBlockRefreshInterval).thenReturn(flowOf(60))

            val badPayloads =
                listOf(
                    "<html><head><title>Gateway</title></head><body>blocked</body></html>",
                    "",
                    "! comment only\n[AutoProxy 0.2.9]",
                )
            badPayloads.forEach { payload ->
                val served = AtomicInteger(0)
                whenever(settings.adBlockRemoteUrl).thenReturn(flowOf("http://example.test/list.txt"))
                val manager =
                    AdBlockManager(context, settings) { url ->
                        assertEquals("http://example.test/list.txt", url)
                        served.incrementAndGet()
                        payload
                    }

                val state = manager.update()

                // 直接断言注入的 fetcher 被调用: 旧版用真实 ServerSocket + 调度等待,
                // CI 上偶发 served=0 (请求没到服务端就断言了), 属于测试自身 flaky。
                assertTrue("fetcher 必须被调用一次: ${served.get()}", served.get() >= 1)
                assertTrue("内容问题 (200) 且有已校验缓存时必须保持 Ready: $state", state is AdBlockRemoteState.Ready)
                assertEquals("缓存原文必须继续供连接期使用", cached, manager.currentRules())
            }
        }
}
