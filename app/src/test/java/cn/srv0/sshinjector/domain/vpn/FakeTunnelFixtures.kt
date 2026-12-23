package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelConfig
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 最小 SOCKS5 服务端: 用户名/密码认证 + CONNECT, 支持多连接。
 *
 * 观测/控制点全部**默认关闭**, 保持"朴实服务端"语义 ([accepted] 计数照旧):
 * - [awaitConnect]: CONNECT 请求解析完成的有界闩锁;
 * - [received]: CONNECT 之后实际收到的上行字节数;
 * - [stallConnectReply] + [releaseConnectReply]: 卡住 CONNECT 应答, 让被测连接停在
 *   握手未就绪态 (`synAckWritten=false`) 成为确定性状态而不是时序运气;
 * - [beforeConnectReply]: 应答写出前的钩子 (回程数据抢在应答前注入);
 * - [bannerThenClose]: 应答后回一段 banner 并主动关闭 (clean EOF 用例)。
 *
 * 构造参数都有默认值, 无参调用点 ([FakeSocksServer]()) 行为逐字节不变。
 */
internal class FakeSocksServer(
    /**
     * CONNECT 解析完成 ([awaitConnect] 已放行) 之后、应答写出**之前**执行一次。
     * 位置在 [stallConnectReply] 闸门之前 —— 即使应答被卡住, 钩子也只跑一次。
     * 钩子抛异常 = 本连接不应答直接关闭 (与原先各测试内本地脚本服务端的语义一致)。默认 null。
     */
    private val beforeConnectReply: (() -> Unit)? = null,
    /**
     * 应答写出后发送 [banner] 并关闭连接 (模拟远端正常收尾 → 被测 relay 读到 clean EOF)。
     * 默认 false = 继续消费上行直到对端关闭 (原语义)。
     */
    private val bannerThenClose: Boolean = false,
) : AutoCloseable {
    private val serverSocket = ServerSocket(0)
    val port: Int get() = serverSocket.localPort
    val accepted = AtomicInteger(0)

    private val connectLatch = CountDownLatch(1)

    /**
     * 吞掉 CONNECT 应答 (不回 success): 让被测连接永远停在握手未就绪态。
     * 必须在 CONNECT 到达**之前**设置 (处理线程在解析完 CONNECT 时读一次)。
     * 处理线程有界等待 10s, 且 [close] 也会放行, 不会把 JVM 挂死。
     */
    @Volatile var stallConnectReply: Boolean = false

    /** 让被 [stallConnectReply] 拦住的 CONNECT 应答继续 (幂等; close 也会放行以退出处理线程)。 */
    private val connectReplyGate = CountDownLatch(1)
    private val receivedBytes = AtomicLong(0)

    /** [bannerThenClose] 写出的字节 (SSH 服务端 greeting 形态)。 */
    private val banner = "SSH-2.0-testserver\r\n".toByteArray()

    fun releaseConnectReply() {
        connectReplyGate.countDown()
    }

    /** 服务端实际收到的上游字节数 (SOCKS 解封装之后; CONNECT 之前的握手字节不计)。 */
    fun received(): Long = receivedBytes.get()

    /** 等 CONNECT 请求到达; 有界, 返回值由调用方断言。 */
    fun awaitConnect(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = connectLatch.await(timeout, unit)

    init {
        Thread {
            try {
                while (true) {
                    val s = serverSocket.accept()
                    // 每连接一个线程: 单线程顺序 handle 会让第二条连接卡在 accept 队列里
                    // (第一条 handle 一直读到对端关闭), 多连接用例直接假阴性
                    Thread {
                        handle(s)
                    }.apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (_: Exception) {
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun handle(s: Socket) {
        try {
            s.soTimeout = 5000
            val inp = s.getInputStream()
            val out = s.getOutputStream()

            inp.read()
            val nm = inp.read()
            repeat(nm) { inp.read() }
            out.write(byteArrayOf(0x05, 0x02))
            out.flush()

            inp.read()
            val ul = inp.read()
            repeat(ul) { inp.read() }
            val pl = inp.read()
            repeat(pl) { inp.read() }
            out.write(byteArrayOf(0x01, 0x00))
            out.flush()

            inp.read()
            inp.read()
            inp.read()
            when (inp.read()) {
                0x01 -> repeat(6) { inp.read() }
                0x04 -> repeat(18) { inp.read() }
                0x03 -> {
                    val l = inp.read()
                    repeat(l + 2) { inp.read() }
                }
                else -> return
            }
            accepted.incrementAndGet()
            connectLatch.countDown()
            beforeConnectReply?.invoke()
            if (stallConnectReply) {
                // 保持连接但先不回应 (被测侧停在握手未就绪); 用例放行后照常走下面的
                // success 应答 + 上行消费逻辑。有界等待: 用例不 release 时处理线程
                // 最多占用 10s 后自行退出, 不会把 JVM 挂死。
                connectReplyGate.await(10, TimeUnit.SECONDS)
            }
            out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            out.flush()
            if (bannerThenClose) {
                // 正常收尾: 回一段数据后主动关闭 → relay 读到 clean EOF
                // (被测侧应回 FIN 而不是 RST)。finally 负责关 socket。
                out.write(banner)
                out.flush()
                return
            }
            // 消费浏览器→服务端数据并累计字节 (上行是否真正送达隧道的唯一证据)
            val chunk = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(chunk)
                if (n <= 0) break
                receivedBytes.addAndGet(n.toLong())
            }
        } catch (_: Exception) {
        } finally {
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
    }

    override fun close() {
        try {
            serverSocket.close()
        } catch (_: Exception) {
        }
        // 放行被 stall 的 CONNECT 应答 (处理线程随后写失败/自然退出, 不留 10s 残留线程)
        connectReplyGate.countDown()
    }
}

/**
 * [TunnelPlugin] 替身: 本地 SOCKS 端口 + 可选的观测/控制点。
 *
 * 控制点全部**默认关闭**, 无参调用点行为不变:
 * - [registerTunCallbackThrows]: 模拟 TUN 回调注册失败 (被测方应走 relay fallback);
 * - [tunCallback]/[targetEofCallback]: 捕获最近一次注册的回调;
 * - [removedPorts]: 记录被移除的端口。
 */
internal class FakeSocksPlugin(
    override val localSocksPort: Int,
    override val activeConnections: Int = 0,
    /**
     * 非 null 时 [registerTunCallback] 抛出它。抛出发生在记录之前, 所以失败时
     * [tunCallback] 保持原值 (不会被覆盖或清空)。默认 null = 照常记录回调。
     */
    private val registerTunCallbackThrows: Throwable? = null,
) : TunnelPlugin {
    @Volatile var tunCallback: ((ByteArray, Int, Int) -> Unit)? = null

    @Volatile var targetEofCallback: ((TargetEof) -> Unit)? = null
    val removedPorts = CopyOnWriteArrayList<Int>()

    override val id = "fake-socks"
    override val socksAuth: Pair<String, String> = "user" to "pass"

    override suspend fun connect(config: TunnelConfig): Result<Unit> = Result.success(Unit)

    override suspend fun disconnect() = Unit

    override fun registerTunCallback(
        clientPort: Int,
        callback: (ByteArray, Int, Int) -> Unit,
    ) {
        registerTunCallbackThrows?.let { throw it }
        tunCallback = callback
    }

    override fun removeTunCallback(clientPort: Int) {
        removedPorts += clientPort
        tunCallback = null
    }

    override fun registerTargetEofCallback(
        clientPort: Int,
        callback: (TargetEof) -> Unit,
    ) {
        targetEofCallback = callback
    }

    override fun removeTargetEofCallback(clientPort: Int) {
        targetEofCallback = null
    }
}
