package cn.srv0.sshinjector.data.remote.ssh

import com.jcraft.jsch.SocketFactory
import java.net.InetSocketAddress
import java.net.Socket

/**
 * SSH 底层 socket 的收发缓冲 (SO_SNDBUF/SO_RCVBUF)。
 *
 * 目标场景是 2.5G 局域网 (RTT 几 ms 以内, BDP < 1MB), 1MB 足够覆盖; 再大主要服务
 * 高 RTT 广域网, 而那种场景的瓶颈是 VPS 带宽。注意显式设置会**关闭内核 TCP 自动调优**,
 * 且值会被 `net.core.wmem_max`/`rmem_max` 裁剪 —— 所以不取 4MB+ (被裁到很小反而更差),
 * 1MB 是"够用且不易被削"的折中。服务端仍需放开 `net.ipv4.tcp_rmem/wmem`。
 */
internal const val SSH_SOCKET_BUFFER_SIZE = 1024 * 1024

/**
 * 自定义 socket 工厂: 只为在建连前放大 SO_SNDBUF/SO_RCVBUF。
 * TCP_NODELAY 由 JSch 在拿到 socket 后自己设置 (Session.connect 两条分支都会调),
 * 这里不必重复。
 */
internal class TunedSocketFactory(
    private val connectTimeoutMs: Int,
) : SocketFactory {
    override fun createSocket(
        host: String,
        port: Int,
    ): Socket {
        val socket = Socket()
        try {
            socket.sendBufferSize = SSH_SOCKET_BUFFER_SIZE
            socket.receiveBufferSize = SSH_SOCKET_BUFFER_SIZE
            val address = InetSocketAddress(host, port)
            if (connectTimeoutMs > 0) {
                socket.connect(address, connectTimeoutMs)
            } else {
                socket.connect(address)
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
        return socket
    }

    override fun getInputStream(socket: Socket) = socket.getInputStream()

    override fun getOutputStream(socket: Socket) = socket.getOutputStream()
}
