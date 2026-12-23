package cn.srv0.sshinjector.data.remote.ssh

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * 远端 DNS over TCP 的读帧逻辑 (`readFramed`: 2 字节大端长度前缀 + 报文)。
 *
 * `readFramed` 是 `RemoteCommandRunner.kt` 里的 private suspend 顶层函数, 单测经同文件的
 * `@VisibleForTesting internal readFramedForTest` 直接调用 (不再反射文件门面类)。
 * 同文件的 `probeCandidates` / `runDnsLookup` 需要真实 [com.jcraft.jsch.Session] 与通道, 不在此覆盖。
 *
 * 全部用例只用内存流 ([ByteArrayInputStream] / 假流): 不建 SSH 会话、不发真包、不 sleep。
 * - 数据要么立即可读、要么立刻 EOF, `readFramed` 内部的 20ms 轮询一次都不会触发;
 * - 预算 0 的用例走 deadline 分支 (读之前收工), 同样零等待。
 */
class RemoteCommandRunnerTest {
    @Test
    fun `one complete frame is returned verbatim`() =
        runBlocking {
            val payload = "hello dns".toByteArray()
            val stream = ByteArrayInputStream(frame(payload))
            assertArrayEquals(payload, readFramedForTest(stream, READ_BUDGET_MS))
            assertEquals("读完一帧后流必须到末尾", 0, stream.available())
        }

    @Test
    fun `multiple frames keep their order`() =
        runBlocking {
            val first = "alpha".toByteArray()
            val second = "bravo".toByteArray()
            // 每次只给 1 字节: 首读不可能把两帧一起吞进来 (解析出长度后按剩余字节收口)
            val stream = ChunkedInputStream(oneByteChunks(frame(first) + frame(second)))
            assertArrayEquals(first, readFramedForTest(stream, READ_BUDGET_MS))
            assertArrayEquals(second, readFramedForTest(stream, READ_BUDGET_MS))
            assertNull("两帧之后是 EOF", readFramedForTest(stream, READ_BUDGET_MS))
        }

    @Test
    fun `zero length frame is rejected`() =
        runBlocking {
            // 长度 0 不是合法 DNS 报文: unframe 判掉, 结果是 null 而不是空数组
            assertNull(readFramedForTest(ByteArrayInputStream(byteArrayOf(0, 0)), READ_BUDGET_MS))
        }

    @Test
    fun `truncated header returns null`() =
        runBlocking {
            // 长度前缀只有 1 字节就到 EOF: 既不是帧也不是异常
            assertNull(readFramedForTest(ChunkedInputStream(oneByteChunks(byteArrayOf(0x12))), READ_BUDGET_MS))
        }

    @Test
    fun `truncated body returns null`() =
        runBlocking {
            val declared = frame(ByteArray(10))
            // 声明 10 字节正文, 只给 3 字节就到 EOF
            assertNull(
                readFramedForTest(ChunkedInputStream(oneByteChunks(declared.copyOf(2 + 3))), READ_BUDGET_MS),
            )
            // 声明 u16 最大长度却一个正文字节都没有: 立刻 EOF, 不等待
            assertNull(
                readFramedForTest(
                    ChunkedInputStream(oneByteChunks(byteArrayOf(0xFF.toByte(), 0xFF.toByte()))),
                    READ_BUDGET_MS,
                ),
            )
        }

    @Test
    fun `eof before any byte returns null`() =
        runBlocking {
            assertNull(readFramedForTest(ChunkedInputStream(emptyList()), READ_BUDGET_MS))
        }

    @Test
    fun `oversized declared length is rejected at the 8k boundary`() =
        runBlocking {
            // 上限 8192 (RemoteLookup.MAX_FRAME_BYTES 是 private, 只能按行为断言): 恰好可以
            val atLimit = ByteArray(FRAME_LIMIT) { (it and 0xFF).toByte() }
            assertArrayEquals(atLimit, readFramedForTest(ByteArrayInputStream(frame(atLimit)), READ_BUDGET_MS))
            // 多 1 字节就判掉 (不是截断成 8192)
            assertNull(
                readFramedForTest(ByteArrayInputStream(frame(ByteArray(FRAME_LIMIT + 1))), READ_BUDGET_MS),
            )
            // u16 最大声明长度: 读得完但 unframe 拒绝; 不得 OOM / 抛异常
            assertNull(readFramedForTest(ByteArrayInputStream(frame(ByteArray(MAX_U16))), READ_BUDGET_MS))
        }

    @Test
    fun `partial reads across calls still assemble one frame`() =
        runBlocking {
            val payload = "split-header-and-body".toByteArray()
            val stream = ByteArrayInputStream(frame(payload))
            // 每次只给 3 字节: 头跨读 (1+1) 且正文跨多轮
            val result = readFramedForTest(CappedInputStream(stream, maxPerRead = 3), READ_BUDGET_MS)
            assertArrayEquals(payload, result)
            assertEquals("整帧必须被读完", 0, stream.available())
        }

    @Test
    fun `payload larger than the read chunk is buffered across loops`() =
        runBlocking {
            // 读块是 1024 字节, 正文故意更大且每次只给 7 字节 → 强制多轮循环 + 部分读
            val payload = ByteArray(3 * 1024 + 17) { (it * 31 and 0xFF).toByte() }
            val stream = CappedInputStream(ByteArrayInputStream(frame(payload)), maxPerRead = 7)
            val result = readFramedForTest(stream, READ_BUDGET_MS)
            assertArrayEquals(payload, result)
        }

    @Test
    fun `exhausted budget returns null before reading`() =
        runBlocking {
            val wire = frame("never-read".toByteArray())
            val stream = ByteArrayInputStream(wire)
            assertNull(readFramedForTest(stream, budgetMs = 0L))
            assertEquals("预算已耗尽时不得消费流", wire.size, stream.available())
        }

    // ---- 组帧与假流 ----

    private fun frame(payload: ByteArray): ByteArray {
        val framed = ByteArray(RemoteLookup.FRAME_HEADER_BYTES + payload.size)
        framed[0] = ((payload.size shr 8) and 0xFF).toByte()
        framed[1] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, framed, RemoteLookup.FRAME_HEADER_BYTES, payload.size)
        return framed
    }

    private fun oneByteChunks(bytes: ByteArray): List<ByteArray> = bytes.map { byteArrayOf(it) }

    /**
     * 分段吐字节的假流: 数据耗尽后 [available] 仍报 1, 下一次 `read` 返回 -1 (EOF)。
     * 这样 EOF 分支立刻走到, 不用等 `readFramed` 的 20ms 轮询 (测试零等待)。
     */
    private class ChunkedInputStream(
        private val chunks: List<ByteArray>,
    ) : InputStream() {
        private var index = 0
        private var offset = 0

        override fun available(): Int = 1

        override fun read(): Int {
            advance()
            if (index >= chunks.size) return -1
            return chunks[index][offset++].toInt() and 0xFF
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            advance()
            if (index >= chunks.size) return -1
            val chunk = chunks[index]
            val n = minOf(len, chunk.size - offset)
            System.arraycopy(chunk, offset, b, off, n)
            offset += n
            return n
        }

        private fun advance() {
            while (index < chunks.size && offset >= chunks[index].size) {
                index++
                offset = 0
            }
        }
    }

    /** 每次 `read` 最多给 [maxPerRead] 字节, 其余 (available/EOF) 照抄底层流。 */
    private class CappedInputStream(
        private val delegate: ByteArrayInputStream,
        private val maxPerRead: Int,
    ) : InputStream() {
        override fun available(): Int = delegate.available()

        override fun read(): Int = delegate.read()

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int = delegate.read(b, off, minOf(len, maxPerRead))
    }

    private companion object {
        /** 与原先反射桥的默认预算一致: 各用例的等待语义不变。 */
        const val READ_BUDGET_MS = 1_000L

        /** 与 `RemoteLookup.MAX_FRAME_BYTES` (private) 对齐; 只能按行为断言。 */
        const val FRAME_LIMIT = 8 * 1024

        const val MAX_U16 = 0xFFFF
    }
}
