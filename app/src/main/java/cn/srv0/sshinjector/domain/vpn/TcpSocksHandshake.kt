package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import kotlinx.coroutines.delay
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel

/*
 * 本地 SOCKS5 客户端握手的底层原语: 非阻塞 read/write 轮询 (deadline 兜底)、
 * 方法协商 + 用户名/密码认证 (RFC 1928/1929)、loopback connect 轮询、CONNECT 请求组包。
 *
 * 全部是 TcpStateMachine 的同包扩展, 由 TcpHandshake.forwardThroughLocalSocks 编排。
 * 轮询点必须 `delay` 而不是 `Thread.sleep` (挂起点不占线程, T-22)。
 */

/** SOCKS5 握手/认证诊断日志开关 (独立 tag, 便于一次性开两端排查). */
private val IS_DEBUG_SOCKS = Log.isLoggable("Socks5Proxy", Log.DEBUG)

/**
 * 非阻塞握手轮询间隔 (T-22)。用 `delay` 而不是 `Thread.sleep`: 本路径跑在协程里,
 * 轮询期间应当**释放线程** (SSH IO 池上限 128, 被自旋钉住 = 新连接全拒)。
 * 2ms 与改造前一致 (loopback 上一般首轮就成功, 循环极少进入第二次)。
 */
private const val SOCKS_POLL_MS = 2L

private const val TAG = TcpStateMachine.TAG

/**
 * 读满 `dst`;返回 false = EOF/错误/超时。
 *
 * ed713d3 回归修复: 原实现单次 `sock.read()` 后连续 `.get()`, 服务端把 `05 02`/
 * `01 00`/CONNECT 响应这类小报文按 TCP 分段送达时首读只拿到部分字节, 后续 `.get()`
 * 触发 BufferUnderflow → 连接被静默关闭 → VPN 建了但无法联网。
 *
 * 握手期 socket 为**非阻塞**: read()==0 时按 [deadline] 轮询。原先这里是纯阻塞读且
 * 完全没有超时 —— SSH 通道迟迟不回就永久占住一个 SshIoDispatcher 线程 (池上限 128,
 * 耗尽后新连接全被拒), 同时客户端在 SYN_SENT 干等到自己超时。日志里见过 6577ms 的
 * 建连耗时 (已超过 TUN_CONNECT_TIMEOUT_MS=5000), 说明走的正是这条无保护路径。
 */
internal suspend fun TcpStateMachine.readSocksFully(
    sock: SocketChannel,
    dst: ByteBuffer,
    deadline: Long,
): Boolean {
    while (dst.hasRemaining()) {
        val n = sock.read(dst)
        if (n < 0) return false
        if (n == 0) {
            if (System.currentTimeMillis() > deadline) return false
            // T-22: 真挂起而非占线程自旋 (见 forwardThroughBypass 的同一说明)
            delay(SOCKS_POLL_MS)
        }
    }
    return true
}

/**
 * 非阻塞 socket 的完整写: write()==0 时短暂让出, 超过 [deadline] 判失败。
 * 握手请求虽只有几字节, 但非阻塞模式下单次 write 不保证写完 (loopback 一般够,
 * 仍不能假设) —— 部分写会让 SOCKS5 解析器读到半截报文。
 */
internal suspend fun TcpStateMachine.writeSocksFully(
    sock: SocketChannel,
    src: ByteArray,
    deadline: Long,
): Boolean {
    val buf = ByteBuffer.wrap(src)
    while (buf.hasRemaining()) {
        val n = sock.write(buf)
        if (n < 0) return false
        if (n == 0) {
            if (System.currentTimeMillis() > deadline) return false
            delay(SOCKS_POLL_MS)
        }
    }
    return true
}

/**
 * SOCKS5 方法协商 (RFC 1928 0x02) + 用户名/密码认证 (RFC 1929)。
 * 任一步失败/超时都只记日志并返回 false, 由调用方统一关连接。
 */
@Suppress("ReturnCount") // 每步 fail-fast 早退并各自记日志, 合并出口会丢掉归因
internal suspend fun TcpStateMachine.socksNegotiate(
    sock: SocketChannel,
    creds: Pair<String, String>,
    conn: TcpConnection,
    deadline: Long,
): Boolean {
    val readFully: suspend (ByteBuffer) -> Boolean = { dst -> readSocksFully(sock, dst, deadline) }
    val writeFully: suspend (ByteArray) -> Boolean = { src -> writeSocksFully(sock, src, deadline) }

    if (IS_DEBUG_SOCKS) {
        Log.d("Socks5Proxy", "[socks] conn=${conn.id} writing handshake 05 01 02 to ${conn.dstIp}:${conn.dstPort}")
    }
    if (!writeFully(byteArrayOf(0x05, 0x01, 0x02))) {
        Log.e(TAG, "SOCKS5 handshake write failed for conn=${conn.id}")
        // 写失败与读失败同等致命, 同键同文案族 —— 只打 logcat 时现场零信号
        VpnController.appLogThrottled(
            "本地代理无响应 · SOCKS 握手写入失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
            level = LogLevel.WARNING,
            throttleKey = "本地代理无响应",
        )
        return false
    }
    val handshakeResp = ByteBuffer.allocate(2)
    if (!readFully(handshakeResp)) {
        Log.e(TAG, "SOCKS5 handshake read failed (partial/EOF)")
        VpnController.appLogThrottled(
            "本地代理无响应 · SOCKS 握手读取失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
            level = LogLevel.WARNING,
            throttleKey = "本地代理无响应",
        )
        return false
    }
    handshakeResp.flip()
    val respVer = handshakeResp.get().toInt() and 0xFF
    val respMethod = handshakeResp.get().toInt() and 0xFF
    if (IS_DEBUG_SOCKS) {
        Log.d("Socks5Proxy", "[socks] conn=${conn.id} handshake reply ver=$respVer method=$respMethod")
    }
    if (respVer != 0x05 || respMethod != 0x02) {
        Log.e(TAG, "SOCKS5 handshake failed: ver=$respVer method=$respMethod")
        VpnController.appLogThrottled(
            "本地代理握手被拒 · ver=$respVer method=$respMethod (${conn.dstIp.hostAddress}:${conn.dstPort})",
            level = LogLevel.WARNING,
            throttleKey = "本地代理握手被拒",
        )
        return false
    }

    // RFC 1929: VER(1)=0x01 ULEN(1) USER PLEN(1) PASS — 报文长 = 3 + userLen + passLen
    val userBytes = creds.first.toByteArray(Charsets.UTF_8)
    val passBytes = creds.second.toByteArray(Charsets.UTF_8)
    val authReq =
        ByteBuffer
            .allocate(3 + userBytes.size + passBytes.size)
            .apply {
                put(0x01)
                put(userBytes.size.toByte())
                put(userBytes)
                put(passBytes.size.toByte())
                put(passBytes)
            }.array()
    if (!writeFully(authReq)) {
        Log.e(TAG, "SOCKS5 auth write failed for conn=${conn.id}")
        VpnController.appLogThrottled(
            "本地代理无响应 · SOCKS 认证写入失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
            level = LogLevel.WARNING,
            throttleKey = "本地代理无响应",
        )
        return false
    }
    val authResp = ByteBuffer.allocate(2)
    if (!readFully(authResp)) {
        Log.e(TAG, "SOCKS5 auth read failed (partial/EOF)")
        VpnController.appLogThrottled(
            "本地代理无响应 · SOCKS 认证读取失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
            level = LogLevel.WARNING,
            throttleKey = "本地代理无响应",
        )
        return false
    }
    authResp.flip()
    val authVer = authResp.get().toInt() and 0xFF
    val authStatus = authResp.get().toInt() and 0xFF
    if (IS_DEBUG_SOCKS) Log.d("Socks5Proxy", "[socks] conn=${conn.id} auth reply ver=$authVer status=$authStatus")
    if (authVer != 0x01 || authStatus != 0x00) {
        Log.e(TAG, "SOCKS5 auth rejected: ver=$authVer status=$authStatus")
        VpnController.appLogThrottled(
            "本地代理认证被拒 · status=$authStatus (${conn.dstIp.hostAddress}:${conn.dstPort})",
            level = LogLevel.WARNING,
            throttleKey = "本地代理认证被拒",
        )
        return false
    }
    return true
}

/** 非阻塞 connect 到本地 SOCKS 端口并轮询 finishConnect; 超时返回 false (调用方负责清理)。 */
internal suspend fun TcpStateMachine.awaitLoopbackConnect(
    sock: SocketChannel,
    socksPort: Int,
    deadline: Long,
): Boolean {
    if (sock.connect(InetSocketAddress("127.0.0.1", socksPort))) return true
    while (!sock.finishConnect()) {
        if (System.currentTimeMillis() > deadline) return false
        delay(SOCKS_POLL_MS)
    }
    return true
}

/**
 * 构建 SOCKS5 CONNECT 请求
 */
internal fun TcpStateMachine.buildSocks5ConnectRequest(
    dstIp: java.net.InetAddress,
    dstPort: Int,
    domain: String?,
): ByteArray {
    val buf: ByteArray
    if (domain != null) {
        val domainBytes = domain.toByteArray(Charsets.US_ASCII)
        buf =
            ByteBuffer
                .allocate(4 + 1 + domainBytes.size + 2)
                .apply {
                    put(0x05) // VER
                    put(0x01) // CMD: CONNECT
                    put(0x00) // RSV
                    put(0x03) // ATYP: Domain
                    put(domainBytes.size.toByte())
                    put(domainBytes)
                    putShort(dstPort.toShort())
                }.array()
    } else {
        val ipBytes = dstIp.address
        val atyp = if (ipBytes.size == 4) 0x01 else 0x04
        buf =
            ByteBuffer
                .allocate(4 + ipBytes.size + 2)
                .apply {
                    put(0x05) // VER
                    put(0x01) // CMD: CONNECT
                    put(0x00) // RSV
                    put(atyp.toByte())
                    put(ipBytes)
                    putShort(dstPort.toShort())
                }.array()
    }
    return buf
}
