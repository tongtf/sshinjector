package cn.srv0.sshinjector.testing

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.vpn.FakeSocksPlugin
import cn.srv0.sshinjector.domain.vpn.FakeSocksServer
import cn.srv0.sshinjector.domain.vpn.IpPacketParser
import cn.srv0.sshinjector.domain.vpn.TcpStateMachine
import cn.srv0.sshinjector.domain.vpn.TunSink
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelConfig
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.wheneverBlocking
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
    fun `tun writer provider switches sinks at runtime while the default stays fixed`() {
        val server = FakeSocksServer()
        val plugin = FakeSocksPlugin(server.port)
        val sinkA = FakeTunSink()
        val sinkB = FakeTunSink()
        var current: TunSink? = sinkA
        val fixture = TcpStateMachineFixture()
        try {
            val machine = fixture.newStateMachine(plugin = plugin, tunWriterProvider = { current })

            sendSyn(machine)
            awaitUntil(description = "首个 SYN-ACK 必须经 provider 落到 A") {
                sinkA.packets().any(::isSynAck)
            }
            assertTrue("切换前 B 不得收到任何包", sinkB.packets().isEmpty())

            current = sinkB
            // 同五元组 + 同 seq 的 SYN 重传: 重传分支在调用线程里同步补发 SYN-ACK,
            // 所以"写到 B"不需要再等。
            sendSyn(machine)
            assertTrue("切换 provider 后同一状态机的 SYN-ACK 必须落到 B", sinkB.packets().any(::isSynAck))
            assertEquals("切换后 A 不得再收到 SYN-ACK", 1, sinkA.packets().count(::isSynAck))

            val fixedSink = FakeTunSink()
            val fixed = fixture.newStateMachine(tunSink = fixedSink)
            current = sinkA
            assertSame("默认路径固定为构造时的 sink", fixedSink, fixed.tunWriterProvider())
            assertSame("默认路径重复解析仍是同一 sink", fixedSink, fixed.tunWriterProvider())
            assertTrue("默认路径的写必须成功", fixed.tunWriterProvider()?.write(byteArrayOf(7)) == true)
            assertEquals("默认路径的写只能进 fixedSink", 1, fixedSink.packetCount)
        } finally {
            server.close()
            fixture.close()
        }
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

    @Test
    fun `stubExit exposes one exit through exit and exitsSnapshot`() {
        val fixture = TcpStateMachineFixture()
        try {
            val plugin = FakeSocksPlugin(0)
            val hk = activeExit("hk", plugin)
            fixture.stubExit("hk", hk)

            assertSame("exit(id) 必须返回 stub 的条目", hk, fixture.tunnelManager.exit("hk"))
            assertSame("条目必须携带调用方给的插件", plugin, fixture.tunnelManager.exit("hk")?.plugin)
            assertEquals(
                "exitsSnapshot() 必须包含已 stub 的出口",
                listOf(hk),
                fixture.tunnelManager.exitsSnapshot(),
            )
            assertNull("stubExit 不碰 getActiveOrFallback", fixture.tunnelManager.getActiveOrFallback())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubExits exposes every exit in insertion order`() {
        val fixture = TcpStateMachineFixture()
        try {
            val hk = activeExit("hk", FakeSocksPlugin(0))
            val jp = activeExit("jp", FakeSocksPlugin(0), health = ExitHealth.Degraded)
            fixture.stubExits("hk" to hk, "jp" to jp)

            assertSame("第一个出口必须按 id 解析", hk, fixture.tunnelManager.exit("hk"))
            assertSame("第二个出口必须按 id 解析", jp, fixture.tunnelManager.exit("jp"))
            assertEquals(
                "快照按 stub 顺序给出全部出口",
                listOf(hk, jp),
                fixture.tunnelManager.exitsSnapshot(),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `unknown exit id keeps the mock default and a later stub replaces the earlier one`() {
        val fixture = TcpStateMachineFixture()
        try {
            assertNull("未 stub 的 id 仍是 mock 默认 null", fixture.tunnelManager.exit("hk"))
            assertTrue("未 stub 时快照仍是 mock 默认空列表", fixture.tunnelManager.exitsSnapshot().isEmpty())

            val first = activeExit("hk", FakeSocksPlugin(0))
            fixture.stubExit("hk", first)
            val second = activeExit("hk", FakeSocksPlugin(0), health = ExitHealth.Failed)
            fixture.stubExit("hk", second)

            assertSame("同 id 后一次 stub 覆盖前一次", second, fixture.tunnelManager.exit("hk"))
            assertEquals("快照只保留最新一条", listOf(second), fixture.tunnelManager.exitsSnapshot())
            assertNull("其它 id 不受影响", fixture.tunnelManager.exit("jp"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `exitsState keeps the mock default until explicitly stubbed`() {
        val fixture = TcpStateMachineFixture()
        try {
            // Mockito 对接口返回值的默认答案是 null (RETURNS_DEFAULTS): 夹具刻意不预置
            // exitsState, 需要它的用例必须显式 stubExitsState。
            assertNull("未 stub 前 exitsState 必须保持 mock 默认", fixture.tunnelManager.exitsState)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubExitsState exposes the given snapshot through exitsState`() {
        val fixture = TcpStateMachineFixture()
        try {
            val hk = exitSnapshot("hk")
            val jp = exitSnapshot("jp", health = ExitHealth.Degraded)
            val flow = fixture.stubExitsState(listOf(hk, jp))

            assertEquals("exitsState 必须给出 stub 的快照", listOf(hk, jp), fixture.tunnelManager.exitsState.value)
            assertEquals("返回的 flow 就是被 stub 的那个", listOf(hk, jp), flow.value)
            assertSame("exitsState 必须读到同一个 flow 实例", flow, fixture.tunnelManager.exitsState)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `updating the returned flow is visible through exitsState`() {
        val fixture = TcpStateMachineFixture()
        try {
            val flow = fixture.stubExitsState()
            assertTrue(
                "无参数 stub 起步是空列表",
                fixture.tunnelManager.exitsState.value
                    .isEmpty(),
            )

            val hk = exitSnapshot("hk")
            flow.value = listOf(hk)
            assertEquals("推送到返回 flow 的新帧必须从 exitsState 可见", listOf(hk), fixture.tunnelManager.exitsState.value)

            flow.value = emptyList()
            assertTrue(
                "再次推送空帧同样可见",
                fixture.tunnelManager.exitsState.value
                    .isEmpty(),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubExit keeps working independently of the exitsState stub`() {
        val fixture = TcpStateMachineFixture()
        try {
            val hk = activeExit("hk", FakeSocksPlugin(0))
            fixture.stubExit("hk", hk)
            val flow = fixture.stubExitsState()

            assertSame("stubExit 仍按 id 解析", hk, fixture.tunnelManager.exit("hk"))
            assertEquals("stubExit 仍维护 exitsSnapshot", listOf(hk), fixture.tunnelManager.exitsSnapshot())
            assertTrue(
                "stubExitsState 不覆盖 exitsState 之外的东西",
                fixture.tunnelManager.exitsState.value
                    .isEmpty(),
            )

            flow.value = listOf(exitSnapshot("jp"))
            assertEquals("更新 exitsState 不得改动 exitsSnapshot", listOf(hk), fixture.tunnelManager.exitsSnapshot())
            assertSame("更新 exitsState 不得改动 exit(id)", hk, fixture.tunnelManager.exit("hk"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubActiveOrFallback returns values in order and repeats the last`() {
        val fixture = TcpStateMachineFixture()
        try {
            val a = FakeSocksPlugin(0)
            val b = FakeSocksPlugin(0)
            fixture.stubActiveOrFallback(a, b)

            assertSame("第一次必须取序列首值 A", a, fixture.tunnelManager.getActiveOrFallback())
            assertSame("第二次必须取 B", b, fixture.tunnelManager.getActiveOrFallback())
            assertSame("序列用完后最后一个值重复", b, fixture.tunnelManager.getActiveOrFallback())
            assertSame("之后一直重复最后一个值", b, fixture.tunnelManager.getActiveOrFallback())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubActiveOrFallback with a single value repeats it`() {
        val fixture = TcpStateMachineFixture()
        try {
            val only = FakeSocksPlugin(0)
            fixture.stubActiveOrFallback(only)

            assertSame(only, fixture.tunnelManager.getActiveOrFallback())
            assertSame(only, fixture.tunnelManager.getActiveOrFallback())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubActiveOrFallback with no values stubs null and resets an earlier sequence`() {
        val fixture = TcpStateMachineFixture()
        try {
            fixture.stubActiveOrFallback(FakeSocksPlugin(0))
            assertNotNull("先有一条序列", fixture.tunnelManager.getActiveOrFallback())

            fixture.stubActiveOrFallback()
            assertNull("无参数 = 恒返回 null", fixture.tunnelManager.getActiveOrFallback())
            assertNull("并且持续为 null", fixture.tunnelManager.getActiveOrFallback())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubActiveOrFallback replaces the plugin parameter stub`() {
        val fixture = TcpStateMachineFixture()
        try {
            val fromParam = FakeSocksPlugin(0)
            fixture.newStateMachine(plugin = fromParam)
            assertSame(fromParam, fixture.tunnelManager.getActiveOrFallback())

            val later = FakeSocksPlugin(0)
            fixture.stubActiveOrFallback(later)
            assertSame("后 stub 覆盖 plugin 参数", later, fixture.tunnelManager.getActiveOrFallback())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubActiveOrFallback leaves exit and exitsState stubs untouched`() {
        val fixture = TcpStateMachineFixture()
        try {
            val hk = activeExit("hk", FakeSocksPlugin(0))
            fixture.stubExit("hk", hk)
            val flow = fixture.stubExitsState(listOf(exitSnapshot("hk")))

            fixture.stubActiveOrFallback(FakeSocksPlugin(0))

            assertSame("exit(id) 不受影响", hk, fixture.tunnelManager.exit("hk"))
            assertEquals("exitsSnapshot 不受影响", listOf(hk), fixture.tunnelManager.exitsSnapshot())
            assertSame("exitsState 仍是 stubExitsState 的 flow", flow, fixture.tunnelManager.exitsState)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyActiveOrFallbackReads passes for stub then read once`() {
        val fixture = TcpStateMachineFixture()
        try {
            fixture.stubActiveOrFallback(FakeSocksPlugin(0))
            fixture.tunnelManager.getActiveOrFallback()

            // stub 时的调用不算交互: 只有那一次真实读取被计数
            fixture.verifyActiveOrFallbackReads(1)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyActiveOrFallbackReads reports both wanted and actual counts`() {
        val fixture = TcpStateMachineFixture()
        try {
            fixture.tunnelManager.getActiveOrFallback()
            val error =
                assertThrows(AssertionError::class.java) {
                    fixture.verifyActiveOrFallbackReads(2)
                }
            val message = error.message.orEmpty()
            assertTrue("必须报告期望次数 (实际: $message)", message.contains("Wanted 2 times"))
            assertTrue("必须报告实际次数 (实际: $message)", message.contains("But was 1 time"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyExitLookups passes for two ids in any lookup order`() {
        val fixture = TcpStateMachineFixture()
        try {
            fixture.tunnelManager.exit("jp")
            fixture.tunnelManager.exit("hk")

            fixture.verifyExitLookups("hk", "jp")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyExitLookups names the id that was never looked up`() {
        val fixture = TcpStateMachineFixture()
        try {
            fixture.tunnelManager.exit("hk")
            val error =
                assertThrows(AssertionError::class.java) {
                    fixture.verifyExitLookups("hk", "jp")
                }
            val message = error.message.orEmpty()
            assertTrue("失败信息必须点名缺失的 id (实际: $message)", message.contains("jp"))
            assertTrue("并带出实际发生的查询 (实际: $message)", message.contains("hk"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyExitLookups counts each id independently`() {
        val fixture = TcpStateMachineFixture()
        try {
            fixture.tunnelManager.exit("hk")
            fixture.tunnelManager.exit("hk")
            val error =
                assertThrows(AssertionError::class.java) {
                    fixture.verifyExitLookups("hk")
                }
            assertTrue(
                "同一 id 查两次必须判失败 (实际: ${error.message})",
                error.message.orEmpty().contains("But was 2 times"),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyNoExitLookups passes before any lookup and names the actual id after one`() {
        val fixture = TcpStateMachineFixture()
        try {
            // stubExit 内部会调用 exit(id) 做配置, 但 stub 调用不算交互
            fixture.stubExit("hk", activeExit("hk", FakeSocksPlugin(0)))
            fixture.verifyNoExitLookups()
            fixture.tunnelManager.exit("hk")
            val error =
                assertThrows(AssertionError::class.java) {
                    fixture.verifyNoExitLookups()
                }
            val message = error.message.orEmpty()
            assertTrue("必须是 never 语义 (实际: $message)", message.contains("Never wanted here"))
            assertTrue("必须带出实际被查的 id (实际: $message)", message.contains("hk"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyNoTunnelStart passes without a start and names startExit after one`() {
        val fixture = TcpStateMachineFixture()
        try {
            fixture.verifyNoTunnelStart()
            runBlocking {
                fixture.tunnelManager.startExit(
                    ExitId.DEFAULT,
                    "socks5",
                    "",
                    "hk.example.com",
                    TunnelConfig.Socks5(sshHost = "hk.example.com", sshUsername = "u", sshKeyAlias = "k"),
                )
            }
            val error =
                assertThrows(AssertionError::class.java) {
                    fixture.verifyNoTunnelStart()
                }
            val message = error.message.orEmpty()
            assertTrue("必须点名 startExit (实际: $message)", message.contains("startExit"))
            assertTrue("必须是 never 语义 (实际: $message)", message.contains("Never wanted here"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyExitStops passes after stopping the listed ids in any order`() {
        val fixture = TcpStateMachineFixture()
        try {
            runBlocking {
                fixture.tunnelManager.stopExit("jp")
                fixture.tunnelManager.stopExit("hk")
            }
            fixture.verifyExitStops("hk", "jp")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyExitStops names the id that was never stopped`() {
        val fixture = TcpStateMachineFixture()
        try {
            runBlocking { fixture.tunnelManager.stopExit("hk") }
            val error =
                assertThrows(AssertionError::class.java) {
                    fixture.verifyExitStops("hk", "jp")
                }
            val message = error.message.orEmpty()
            assertTrue("失败信息必须点名缺失的 id (实际: $message)", message.contains("jp"))
            assertTrue("并带出实际发生的停止 (实际: $message)", message.contains("hk"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyExitStops counts each id independently`() {
        val fixture = TcpStateMachineFixture()
        try {
            runBlocking {
                fixture.tunnelManager.stopExit("hk")
                fixture.tunnelManager.stopExit("hk")
            }
            val error =
                assertThrows(AssertionError::class.java) {
                    fixture.verifyExitStops("hk")
                }
            assertTrue(
                "同一 id 停两次必须判失败 (实际: ${error.message})",
                error.message.orEmpty().contains("But was 2 times"),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `verifyNoExitStops passes before any stop and names the actual id after one`() {
        val fixture = TcpStateMachineFixture()
        try {
            fixture.verifyNoExitStops()
            runBlocking { fixture.tunnelManager.stopExit("hk") }
            val error =
                assertThrows(AssertionError::class.java) {
                    fixture.verifyNoExitStops()
                }
            val message = error.message.orEmpty()
            assertTrue("必须是 never 语义 (实际: $message)", message.contains("Never wanted here"))
            assertTrue("必须带出实际被停的 id (实际: $message)", message.contains("hk"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `stubbing stopExit does not count as a stop`() {
        val fixture = TcpStateMachineFixture()
        try {
            wheneverBlocking { fixture.tunnelManager.stopExit("hk") }.thenReturn(Unit)
            fixture.verifyNoExitStops()
        } finally {
            fixture.close()
        }
    }

    /** 最小出口条目: 插件/健康可调, 其余字段用固定值 (不引入随时间变化的输入)。 */
    private fun activeExit(
        id: String,
        plugin: FakeSocksPlugin,
        health: ExitHealth = ExitHealth.Ready,
    ): TunnelManager.ActiveExit =
        TunnelManager.ActiveExit(
            id = id,
            label = id,
            serverHost = "$id.example.com",
            plugin = plugin,
            startedAt = 0L,
            health = health,
        )

    /** 最小运行态快照 (exitsState 的元素类型), 字段全固定, 只留 id/health 可调。 */
    private fun exitSnapshot(
        id: String,
        health: ExitHealth = ExitHealth.Ready,
    ): TunnelManager.ExitSnapshot =
        TunnelManager.ExitSnapshot(
            id = id,
            label = id,
            serverHost = "$id.example.com",
            health = health,
            activeConnections = 0,
            connTotal = 0,
            failTotal = 0,
            degradeTotal = 0,
            lastError = "",
            startedAt = 0L,
        )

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

    private fun sendSyn(machine: TcpStateMachine) {
        val packet = ipv4TcpSyn()
        machine.processTcpPacket(
            ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN),
            parsedSyn(),
        )
    }

    /** SYN-ACK 判定: IPv4 无选项时 TCP flags 在 IP 头 20B + TCP 头第 13 字节。 */
    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun isSynAck(packet: ByteArray): Boolean =
        packet.size >= IP_HEADER + 14 && (packet[IP_HEADER + 13].toInt() and 0xFF) == 0x12

    private companion object {
        const val IP_HEADER = 20
        const val TCP_HEADER = 20
        const val SRC_PORT = 41000
        const val DST_PORT = 443
    }
}
