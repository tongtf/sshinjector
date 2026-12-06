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
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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
                val (server, url, served) = serve(payload)
                try {
                    whenever(settings.adBlockRemoteUrl).thenReturn(flowOf(url))
                    val manager = AdBlockManager(context, settings)

                    val state = manager.update()

                    // 请求必须真的到达服务端: 否则可能走的是 IOException 回退分支 (结果同样是 Ready),
                    // 这个用例就测不到"内容层错误"分支了。
                    assertTrue("HTTP 响应必须已被完整写出 (served=${served.get()})", served.get() > 0)
                    assertTrue("内容问题 (200) 且有已校验缓存时必须保持 Ready: $state", state is AdBlockRemoteState.Ready)
                    assertEquals("缓存原文必须继续供连接期使用", cached, manager.currentRules())
                } finally {
                    server.close()
                }
            }
        }

    /** 极简 HTTP 200 服务 (只用 JDK 的 ServerSocket: 单测 classpath 不保证有 com.sun.* 模块)。 */
    private fun serve(body: String): Triple<ServerSocket, String, AtomicInteger> {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val bytes = body.toByteArray(Charsets.UTF_8)
        // 成功写出响应的次数: 调用方据此确认请求真的到达了 fabric (而非连接失败走 IOException 回退)。
        val served = AtomicInteger(0)
        thread(isDaemon = true, name = "adblock-test-http") {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        // 读完请求头 (空行为止), 否则部分客户端会等响应时才写完请求
                        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        var line = reader.readLine()
                        while (!line.isNullOrEmpty()) line = reader.readLine()
                        // 先计数再写: 客户端可能在 write/flush 返回后立刻结束 update()，
                        // 旧顺序会让断言偶发看到 served=0（flaky）。
                        served.incrementAndGet()
                        val header =
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(header.toByteArray(Charsets.US_ASCII))
                            write(bytes)
                            flush()
                        }
                    }
                }
            } catch (_: Exception) {
                // 测试结束 close() 会让 accept 抛异常; 客户端提前断开同理
            }
        }
        return Triple(server, "http://127.0.0.1:${server.localPort}/list.txt", served)
    }
}
