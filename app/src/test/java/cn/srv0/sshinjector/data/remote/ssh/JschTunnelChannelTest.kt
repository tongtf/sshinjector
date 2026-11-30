package cn.srv0.sshinjector.data.remote.ssh

import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * `JschTunnelChannel` (2026-11-30 覆盖补全; 此前无直接单测)。
 *
 * 关闭语义依赖 `transportAlive` 区分"远端正常 EOF"与"SSH 会话掉线" —— 判错一次就会
 * 把截断的下载当正常结束 (FIN) 或把本栈主动关闭伪装成会话丢失。
 */
class JschTunnelChannelTest {
    private val input = ByteArrayInputStream(byteArrayOf(1))
    private val output = ByteArrayOutputStream()

    @Test
    fun `connect returns immediately when channel is already connected`() {
        val channel = mock<ChannelDirectTCPIP>()
        whenever(channel.isConnected).thenReturn(true)
        val channelWrapper = JschTunnelChannel(channel, input, output)

        assertTrue(channelWrapper.connect(100))
        verify(channel, never()).connect(any())
    }

    @Test
    fun `connect delegates and reports the post connect state`() {
        val channel = mock<ChannelDirectTCPIP>()
        whenever(channel.isConnected).thenReturn(false, true)
        val channelWrapper = JschTunnelChannel(channel, input, output)

        assertTrue(channelWrapper.connect(250))
        verify(channel).connect(250)
    }

    @Test
    fun `connect failure is folded into false`() {
        val channel = mock<ChannelDirectTCPIP>()
        whenever(channel.isConnected).thenReturn(false)
        doThrow(JSchException("open failed")).whenever(channel).connect(any())
        val channelWrapper = JschTunnelChannel(channel, input, output)

        assertFalse(channelWrapper.connect(100))
    }

    @Test
    fun `transport alive follows the ssh session not the channel state`() {
        val channel = mock<ChannelDirectTCPIP>()
        val session = mock<Session>()
        whenever(channel.session).thenReturn(session)
        // 远端 EOF 后通道可能已断开, 但会话仍健康 → 必须算"存活"
        whenever(channel.isConnected).thenReturn(false)
        whenever(session.isConnected).thenReturn(true)

        val channelWrapper = JschTunnelChannel(channel, input, output)
        assertTrue("remote clean EOF must stay REMOTE_CLEAN", channelWrapper.transportAlive)

        whenever(session.isConnected).thenReturn(false)
        assertFalse("session lost must map to SESSION_LOST", channelWrapper.transportAlive)
    }

    @Test
    fun `transport alive defaults to true when the session is gone`() {
        val channel = mock<ChannelDirectTCPIP>()
        whenever(channel.session).thenReturn(null)
        val channelWrapper = JschTunnelChannel(channel, input, output)

        assertTrue("旧平台/假通道没有 Session 时不能误报会话丢失", channelWrapper.transportAlive)
    }

    @Test
    fun `disconnect always runs the close hook exactly once`() {
        val channel = mock<ChannelDirectTCPIP>()
        var closed = 0
        val channelWrapper = JschTunnelChannel(channel, input, output) { closed++ }

        channelWrapper.disconnect()
        assertEquals(1, closed)
        verify(channel, times(1)).disconnect()
    }

    @Test
    fun `disconnect swallows channel errors but still closes locally`() {
        val channel = mock<ChannelDirectTCPIP>()
        doThrow(RuntimeException("already closed")).whenever(channel).disconnect()
        var closed = 0
        val channelWrapper = JschTunnelChannel(channel, input, output) { closed++ }

        channelWrapper.disconnect()
        assertEquals("close 钩子不能因底层异常漏跑", 1, closed)
    }

    @Test
    fun `cached streams are returned as is`() {
        val channel = mock<ChannelDirectTCPIP>()
        val channelWrapper = JschTunnelChannel(channel, input, output)

        assertSame(input, channelWrapper.inputStream)
        assertSame(output, channelWrapper.outputStream)
    }
}
