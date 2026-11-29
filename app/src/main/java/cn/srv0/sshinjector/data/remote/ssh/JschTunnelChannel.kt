package cn.srv0.sshinjector.data.remote.ssh

import cn.srv0.sshinjector.domain.vpn.TunnelChannel
import com.jcraft.jsch.ChannelDirectTCPIP
import java.io.InputStream
import java.io.OutputStream

class JschTunnelChannel(
    private val channel: ChannelDirectTCPIP,
    private val cachedInput: InputStream,
    private val cachedOutput: OutputStream,
    override val sessionId: String = "",
    private val onClose: (() -> Unit)? = null,
) : TunnelChannel {
    override fun connect(timeoutMs: Int): Boolean {
        if (channel.isConnected) return true
        return try {
            channel.connect(timeoutMs)
            channel.isConnected
        } catch (e: Exception) {
            false
        }
    }

    override val inputStream: InputStream?
        get() = cachedInput

    override val outputStream: OutputStream?
        get() = cachedOutput

    override val isConnected: Boolean
        get() = channel.isConnected

    /**
     * 会话级存活: 通道 EOF 时用它区分「远端收尾」与「SSH 会话断开」。
     *
     * 不能用 `channel.isConnected`: 远端正常 EOF 后在通道关闭过程中它也会变 false,
     * 两者分不开。会话掉线 (socket 读失败 → JSch 拆会话 → 关通道) 时 `Session.isConnected`
     * 已是 false, 而远端 FIN 时会话仍然健康。
     */
    override val transportAlive: Boolean
        get() = channel.session?.isConnected ?: true

    override fun disconnect() {
        try {
            channel.disconnect()
        } catch (_: Exception) {
        }
        onClose?.invoke()
    }
}
