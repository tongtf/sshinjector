package cn.srv0.sshinjector.testing

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.vpn.IpPacketParser
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutorService

/**
 * [TcpStateMachineFixture] / [VpnControllerFixture] 的最小自测:
 * 默认装配能接收一个最小 IPv4/TCP SYN, 且 close() 真的释放 dispatcher 与两条协程 scope。
 */
class TcpStateMachineFixtureSelfTest {
    private val clientIp = InetAddress.getByName("10.0.0.2")
    private val serverIp = InetAddress.getByName("93.184.216.34")

    @Before
    fun setUp() {
        AppMetrics.resetSession()
        AppLogHub.resetForTest()
    }

    @After
    fun tearDown() {
        AppMetrics.resetSession()
        AppLogHub.resetForTest()
    }

    @Test
    fun `default fixture processes a minimal ipv4 tcp syn and closes`() {
        val fixture = TcpStateMachineFixture()
        val machine = fixture.newStateMachine()
        try {
            val buffer = ByteBuffer.wrap(ipv4TcpSyn()).order(ByteOrder.BIG_ENDIAN)
            assertTrue("合法 IPv4/TCP SYN 必须被接受", machine.processTcpPacket(buffer, parsedSyn()))
        } finally {
            fixture.close()
        }
        assertTrue("close() 必须清空连接表", machine.tcpConnections.isEmpty())
        val executor =
            (machine.sshIoDispatcher.dispatcher as ExecutorCoroutineDispatcher).executor as ExecutorService
        assertTrue("close() 必须关闭夹具自建的 SSH IO 池", executor.isShutdown)
    }

    @Test
    fun `controller fixture builds a controller and closes both scopes`() {
        val fixture = VpnControllerFixture()
        val controller = fixture.newController()
        val sessionJob = controller.coroutineContext[Job]
        val reconcilerJob = controller.reconcilerScope.coroutineContext[Job]
        assertNotNull("会话 scope 必须有 Job", sessionJob)
        assertNotNull("出口对账 scope 必须有 Job", reconcilerJob)

        fixture.close()

        assertTrue("close() 必须取消会话 scope", sessionJob?.isCancelled == true)
        assertTrue("close() 必须取消出口对账 scope", reconcilerJob?.isCancelled == true)
    }

    /** 最小 IPv4 (20B, 无选项) + TCP SYN (20B, 无选项): payloadStart = 20, payloadLength = 20。 */
    private fun ipv4TcpSyn(): ByteArray {
        val buffer = ByteBuffer.allocate(IP_HEADER + TCP_HEADER).order(ByteOrder.BIG_ENDIAN)
        buffer.put(0x45)
        buffer.put(0)
        buffer.putShort((IP_HEADER + TCP_HEADER).toShort())
        buffer.putShort(0)
        buffer.putShort(0)
        buffer.put(64)
        buffer.put(6)
        buffer.putShort(0)
        buffer.put(clientIp.address)
        buffer.put(serverIp.address)
        buffer.putShort(SRC_PORT.toShort())
        buffer.putShort(DST_PORT.toShort())
        buffer.putInt(12345)
        buffer.putInt(0)
        buffer.putShort(((5 shl 12) or 0x02).toShort())
        buffer.putShort(65535.toShort())
        buffer.putShort(0)
        buffer.putShort(0)
        return buffer.array()
    }

    private fun parsedSyn(): IpPacketParser.ParsedPacket =
        IpPacketParser.ParsedPacket(
            srcIp = clientIp,
            dstIp = serverIp,
            protocol = 6,
            payloadStart = IP_HEADER,
            payloadLength = TCP_HEADER,
        )

    private companion object {
        const val IP_HEADER = 20
        const val TCP_HEADER = 20
        const val SRC_PORT = 41000
        const val DST_PORT = 443
    }
}
