package cn.srv0.sshinjector.testing

import cn.srv0.sshinjector.domain.vpn.TunnelChannel
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [TunnelChannel] 的统一替身: 内存双向流 + 可配置 `sessionId`/`transportAlive` + 闸门。
 *
 * 与既有测试里的局部假通道互补 (它们各写各的, 保持零改动):
 * - `Socks5AuthTest` / `Socks5TrafficTotalsTest`: 只记录出向字节, 回程 read 用 sleep 轮询;
 * - `Socks5ConnectWindowTest.GatedTunnelChannel`: 只为"Connecting 窗口"服务。
 *
 * 本替身把这些形态参数化, 并补上后续用例真正需要的能力:
 * - **有界回程读**: [feed] 灌数据, 没数据时 read 最多等 [READ_TIMEOUT_MS] 就抛
 *   [AssertionError] (而不是永久阻塞或静默 EOF); [closeInput]/[disconnect] 之后恒返回 -1;
 * - **连接闸门**: [gateConnect] 让 [connect] 停在"正在建连", 由测试放开;
 * - **建连结果可配置**: [connectResult] 控制 [connect] 返回值, [connectThrows] 让它在记录调用后
 *   原样抛出指定异常 (拒绝矩阵用例需要"connect 抛错"这条出口);
 * - **会话归因**: [loseSession] 翻转 [transportAlive] 并结束回程, 供 `TargetEof.SESSION_LOST`
 *   三态用例使用 (真假通道默认 `transportAlive = true`)。
 *
 * 所有等待都有上界; 没有 `Thread.sleep`, 也不假设调度顺序。
 */
class FakeTunnelChannel(
    override val sessionId: String = "",
    transportAliveInitially: Boolean = true,
    /** [connect] 的返回值 (闸门放开后仍受 [isConnected] 影响)。 */
    private val connectResult: Boolean = true,
    /** false = [inputStream]/[outputStream] 返回 null, 模拟没有数据流面的通道。 */
    private val streamsAvailable: Boolean = true,
    /** 非 null = [connect] 记录本次调用后原样抛出它 (优先于 [connectResult], 且不进闸门)。 */
    private val connectThrows: Throwable? = null,
) : TunnelChannel {
    /** 所属传输层是否还活着; [loseSession] 置 false。 */
    @Volatile
    var sessionAlive: Boolean = transportAliveInitially

    override val transportAlive: Boolean get() = sessionAlive

    /** 通道本身是否打开; [disconnect] 置 false (与传输层状态正交)。 */
    @Volatile
    var connected: Boolean = true

    override val isConnected: Boolean get() = connected

    /** 出向写入是否抛 [IOException] (模拟远端/会话写失败)。 */
    @Volatile
    var failWrites: Boolean = false

    val connectCalls = AtomicInteger()
    val disconnectCalls = AtomicInteger()

    /** 每次 [connect] 收到的超时参数 (断言预算传递用)。 */
    val connectTimeouts = CopyOnWriteArrayList<Int>()

    /** [connect] 真正进入闸门时归零 (只在 [gateConnect] 后有意义)。 */
    val connectEntered = CountDownLatch(1)

    /** 闸门等待超时的次数 (测试忘了放开时可见, 不静默挂起)。 */
    val connectGateTimeouts = AtomicInteger()

    @Volatile
    private var connectGate: CountDownLatch? = null

    private val inputChunks = LinkedBlockingQueue<Any>()
    private val eofMarker = Any()
    private val inputLock = Any()
    private var pendingChunk: ByteArray = ByteArray(0)
    private var pendingOffset = 0

    private val writtenLock = Any()
    private val written = ByteArrayOutputStream()

    /** 堵住下一次 [connect]: 返回的 latch 由测试 `countDown()` 放开。 */
    fun gateConnect(): CountDownLatch = CountDownLatch(1).also { connectGate = it }

    /** 放开连接闸门 (没有闸门时无操作)。 */
    fun releaseConnect() {
        connectGate?.countDown()
    }

    /** 往回程灌数据 (复制一份, 调用方可以复用缓冲区)。 */
    fun feed(bytes: ByteArray) {
        inputChunks.put(bytes.copyOf())
    }

    fun feed(text: String) {
        feed(text.toByteArray())
    }

    /** 回程 EOF: 之后的 read 恒返回 -1 (粘性)。 */
    fun closeInput() {
        inputChunks.offer(eofMarker)
    }

    /** SSH 会话掉线: 传输层判死并结束回程 (区别于远端干净 EOF)。 */
    fun loseSession() {
        sessionAlive = false
        closeInput()
    }

    override fun connect(timeoutMs: Int): Boolean {
        connectCalls.incrementAndGet()
        connectTimeouts += timeoutMs
        connectThrows?.let { throw it }
        val gate = connectGate ?: return connectResult && connected
        connectEntered.countDown()
        val released =
            try {
                gate.await(CONNECT_GATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AssertionError("FakeTunnelChannel.connect 等待闸门时被中断", e)
            }
        if (!released) {
            connectGateTimeouts.incrementAndGet()
            return false
        }
        return connectResult && connected
    }

    override val inputStream: InputStream? =
        if (!streamsAvailable) {
            null
        } else {
            object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
                }

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (len == 0) return 0
                    synchronized(inputLock) {
                        if (pendingOffset >= pendingChunk.size) {
                            val chunk = nextChunk()
                            if (chunk === eofMarker) {
                                inputChunks.offer(eofMarker)
                                return -1
                            }
                            pendingChunk = chunk as ByteArray
                            pendingOffset = 0
                        }
                        val n = minOf(len, pendingChunk.size - pendingOffset)
                        System.arraycopy(pendingChunk, pendingOffset, b, off, n)
                        pendingOffset += n
                        return n
                    }
                }
            }
        }

    override val outputStream: OutputStream? =
        if (!streamsAvailable) {
            null
        } else {
            object : OutputStream() {
                override fun write(b: Int) {
                    write(byteArrayOf(b.toByte()), 0, 1)
                }

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    if (failWrites) throw IOException("FakeTunnelChannel 被配置为写失败")
                    synchronized(writtenLock) { written.write(b, off, len) }
                }
            }
        }

    /** 已写出的字节数 (跨线程观测安全)。 */
    val writtenSize: Int get() = synchronized(writtenLock) { written.size() }

    fun writtenBytes(): ByteArray = synchronized(writtenLock) { written.toByteArray() }

    fun writtenText(): String = String(writtenBytes(), Charsets.UTF_8)

    fun clearWritten() {
        synchronized(writtenLock) { written.reset() }
    }

    override fun disconnect() {
        disconnectCalls.incrementAndGet()
        connected = false
        // 别让阻塞在 connect 闸门里的线程永久等待: 关闭即放开, 由 connected 兜底返回 false
        connectGate?.countDown()
        closeInput()
    }

    private fun nextChunk(): Any {
        val chunk =
            try {
                inputChunks.poll(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AssertionError("FakeTunnelChannel 读线程被中断", e)
            }
        return chunk
            ?: throw AssertionError(
                "FakeTunnelChannel: ${READ_TIMEOUT_MS}ms 内既没有输入, 也没有 closeInput/disconnect",
            )
    }

    private companion object {
        /** 回程读等待上界: 没喂数据就 fail, 永不永久阻塞。 */
        const val READ_TIMEOUT_MS = 5_000L

        /** 连接闸门等待上界。 */
        const val CONNECT_GATE_TIMEOUT_MS = 5_000L
    }
}
