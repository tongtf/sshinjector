package cn.srv0.sshinjector.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/** fetchListText 的真实 HTTP 路径: 成功读取 + 非 HTTP/畸形 URL 统一抛 IOException。 */
class RemoteListFetcherTest {
    @Test
    fun `fetches plain HTTP body`() {
        val body = "||ads.example.com^\n||tracker.example.org^"
        withLocalHttpServer(body, requests = 1) { port ->
            assertEquals(body, fetchListText("http://127.0.0.1:$port/list.txt"))
        }
    }

    /**
     * UI 校验器 (`DomainListSettingsViewModel.isValidDomainListUrl`) 对 scheme 大小写不敏感,
     * 下载侧必须同样接受: `URL` 会把 scheme 归一成小写, fetcher 自己也 lowercase 后才校验。
     */
    @Test
    fun `uppercase scheme is accepted and yields the same content as lowercase`() {
        val body = "||ads.example.com^\n||tracker.example.org^"
        withLocalHttpServer(body, requests = 2) { port ->
            val lowercase = fetchListText("http://127.0.0.1:$port/list.txt")
            val uppercase = fetchListText("HTTP://127.0.0.1:$port/list.txt")
            assertEquals(body, lowercase)
            assertEquals(lowercase, uppercase)
        }
    }

    @Test
    fun `mixed case schemes normalize to a lowercase effective protocol`() {
        assertEquals("http", URL("HTTP://127.0.0.1/list.txt").protocol)
        assertEquals("https", URL("Https://127.0.0.1/list.txt").protocol)
        assertTrue(URL("Https://127.0.0.1/list.txt").openConnection() is HttpsURLConnection)
    }

    @Test
    fun `rejects non HTTP and malformed urls as IOException`() {
        assertThrows(IOException::class.java) { fetchListText("ftp://example.test/list.txt") }
        assertThrows(IOException::class.java) { fetchListText("FTP://example.test/list.txt") }
        assertThrows(IOException::class.java) { fetchListText("http://[bad-ipv6/list.txt") }
    }

    /**
     * 本地回环 HTTP 服务器 (不触外网): 每个请求返回 [body], 共服务 [requests] 个连接。
     * 服务进度用有界 [CountDownLatch] 等待, 不用 sleep 赌时序。
     */
    private fun withLocalHttpServer(
        body: String,
        requests: Int,
        block: (port: Int) -> Unit,
    ) {
        val payload = body.toByteArray(Charsets.UTF_8)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val served = CountDownLatch(requests)
        val serverThread =
            thread(isDaemon = true, name = "remote-list-test-http") {
                try {
                    while (!server.isClosed && served.count > 0) {
                        server.accept().use { socket ->
                            val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                            var line = reader.readLine()
                            while (!line.isNullOrEmpty()) line = reader.readLine()
                            served.countDown()
                            val header =
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: ${payload.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                            socket.getOutputStream().use { out ->
                                out.write(header.toByteArray(Charsets.US_ASCII))
                                out.write(payload)
                                out.flush()
                            }
                        }
                    }
                } catch (_: Exception) {
                    // server.close() / 客户端提前断开
                }
            }
        try {
            block(server.localPort)
            assertTrue(served.await(2, TimeUnit.SECONDS))
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }
}
