package cn.srv0.sshinjector.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** fetchListText 的真实 HTTP 路径: 成功读取 + 非 HTTP/畸形 URL 统一抛 IOException。 */
class RemoteListFetcherTest {
    @Test
    fun `fetches plain HTTP body`() {
        val body = "||ads.example.com^\n||tracker.example.org^"
        val payload = body.toByteArray(Charsets.UTF_8)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val served = CountDownLatch(1)
        val thread =
            thread(isDaemon = true, name = "remote-list-test-http") {
                try {
                    while (!server.isClosed) {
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
            val url = "http://127.0.0.1:${server.localPort}/list.txt"
            assertEquals(body, fetchListText(url))
            assertTrue(served.await(2, TimeUnit.SECONDS))
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    @Test
    fun `rejects non HTTP and malformed urls as IOException`() {
        assertThrows(IOException::class.java) { fetchListText("ftp://example.test/list.txt") }
        assertThrows(IOException::class.java) { fetchListText("http://[bad-ipv6/list.txt") }
    }
}
