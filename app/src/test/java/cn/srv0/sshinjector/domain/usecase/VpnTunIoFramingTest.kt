package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.ResourceContext
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * N1-02: TUN 一次 read 里粘连多包的**定界与分派接线** (`VpnController.drainPackets` /
 * `VpnController.processPacket`; 接缝 S-A 之后两者从 `private` 放宽为 `internal`)。
 *
 * 回归背景 (AGENTS.md「多包定界只认 IP 头自带的 total length」):
 * - `parseIpv4Header` 的 `payloadLength = buffer.remaining()` 是**到缓冲区末尾**, 一次 read 里
 *   有多个包时会把后续包整段算进第 1 包的 payload (字节流被污染 + ACK 推过头), 而后续包又被丢弃;
 * - 每次分派前必须把 `limit` 夹到本包边界、分派后**还原**为外层值, 否则 drainPackets 的下一包
 *   按错位边界解析;
 * - 定界失败 (长度字段 0/越界/截断) 必须统一出口返回 0 并丢弃剩余, 既不能越读后续字节, 也不能抛异常。
 *
 * 装置: 照 `VpnControllerLifecycleTest.newController` 的最小 mock 构造 (`android.util.Log` 在单测
 * 返回默认值, `Context` 是 mock), `vpnInterface` 只塞一个裸 [FileDescriptor] (不建真 TUN),
 * `PacketProcessor` 是 mock 并在每次分派时记录收到的 buffer 切片 (position / limit / 字节副本)。
 * 全程同步调用, 无线程、无 sleep。
 */
class VpnTunIoFramingTest {
    private lateinit var packetProcessor: PacketProcessor
    private val dispatches = mutableListOf<Dispatch>()

    @Before
    fun setUp() {
        dispatches.clear()
        AppMetrics.resetSession()
        // 节流表与 replay 缓存是进程级的: 不隔离的话前一个用例写下的窗口会吞掉本用例的日志断言
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        packetProcessor =
            mock<PacketProcessor>().also { processor ->
                whenever(processor.processIpv4Packet(any())).thenAnswer { invocation ->
                    dispatches += snapshot(version = 4, buffer = invocation.getArgument<ByteBuffer>(0))
                    true
                }
                whenever(processor.processIpv6Packet(any())).thenAnswer { invocation ->
                    dispatches += snapshot(version = 6, buffer = invocation.getArgument<ByteBuffer>(0))
                    true
                }
            }
    }

    @After
    fun tearDown() {
        AppMetrics.resetSession()
        AppLogHub.resetForTest()
    }

    // ------------------------------------------------------------ 多包定界

    @Test
    fun `stitched IPv4 and IPv6 packets are dispatched with their own boundaries`() {
        val controller = newControllerWithTun()
        val v4 = ipv4Packet(payloadSize = 8)
        val v6 = ipv6Packet(payloadSize = 8)
        val buffer = frame(v4 + v6)

        assertEquals("粘连的两包都必须被处理", 2, controller.drainPackets(buffer))

        assertEquals(2, dispatches.size)
        val first = dispatches[0]
        assertEquals(4, first.version)
        assertEquals(0, first.position)
        assertEquals("第 1 包的 limit = 自身总长, 不含后面的 IPv6", 28, first.limit)
        assertArrayEquals("第 1 包只能拿到自己的字节", v4, first.bytes)

        val second = dispatches[1]
        assertEquals("第二个包必须是 IPv6", 6, second.version)
        assertEquals("IPv6 起点 = 第 1 包总长", 28, second.position)
        assertEquals("IPv6 limit = 起点 + 自身总长", 76, second.limit)
        assertArrayEquals("第 2 包只能拿到自己的字节", v6, second.bytes)

        assertEquals("全部包处理完 position 到末尾", 76, buffer.position())
        assertEquals("limit 保持外层值", 76, buffer.limit())
    }

    @Test
    fun `after every dispatch the limit is restored and the position advances by the framed length`() {
        val controller = newControllerWithTun()
        // 两个 IPv4 包 (28 + 40): 第 1 次分派时 limit 必须被夹到 28 (外层是 68), 之后还原
        val buffer = frame(ipv4Packet(payloadSize = 8) + ipv4Packet(payloadSize = 20))
        val outerLimit = buffer.limit()
        assertEquals(68, outerLimit)

        assertEquals(28, controller.processPacket(buffer))
        assertEquals("分派后 limit 必须还原为外层值", outerLimit, buffer.limit())
        assertEquals("position 前进第 1 包总长", 28, buffer.position())

        assertEquals(40, controller.processPacket(buffer))
        assertEquals(outerLimit, buffer.limit())
        assertEquals(68, buffer.position())

        assertEquals("分派时 limit 恰好夹在本包边界", listOf(28, 68), dispatches.map { it.limit })
        assertEquals(listOf(0, 28), dispatches.map { it.position })
    }

    @Test
    fun `a non zero start position is treated as the packet start`() {
        val controller = newControllerWithTun()
        // 调用方已经把 position 挪到包起点 (例如上一轮残留的数据从这里开始)
        val buffer = frame(ByteArray(7) + ipv4Packet(payloadSize = 8))
        buffer.position(7)

        assertEquals(1, controller.drainPackets(buffer))

        assertEquals(1, dispatches.size)
        assertEquals(7, dispatches[0].position)
        assertEquals(35, dispatches[0].limit)
        assertEquals(35, buffer.position())
    }

    // ------------------------------------------------------------ 前缀跳过

    @Test
    fun `a zero version byte skips the prefix to the real IPv4 start`() {
        val controller = newControllerWithTun()
        val v4 = ipv4Packet(payloadSize = 8)
        val prefix = ByteArray(5) // tun_pi / PacketInfo 之类的前缀: 版本字段为 0
        val buffer = frame(prefix + v4)

        assertEquals(1, controller.drainPackets(buffer))

        assertEquals(1, dispatches.size)
        assertEquals("分派起点必须跳过前缀", 5, dispatches[0].position)
        assertEquals(5 + v4.size, dispatches[0].limit)
        assertArrayEquals(v4, dispatches[0].bytes)
        assertEquals(33, buffer.position())
    }

    @Test
    fun `framing failure leaves the position untouched`() {
        val controller = newControllerWithTun()
        // 5 字节前缀后找到版本 4, 但长度字段声称 200 字节 > 实际剩余: 定界失败
        val buffer = frame(ByteArray(5) + ipv4Packet(payloadSize = 8, declaredTotal = 200))

        assertEquals(0, controller.processPacket(buffer))

        assertEquals(0, dispatches.size)
        // 扫描只算偏移、不动 position; 定界成功前 position 必须原地不动
        assertEquals("定界失败不得移动 position", 0, buffer.position())
        assertEquals("定界失败不得改动 limit", 33, buffer.limit())
    }

    @Test
    fun `an unrecognized prefix is rejected without dispatch`() {
        val controller = newControllerWithTun()
        // 前 9 字节全是 0: 最多探 8 字节仍找不到版本 4/6
        val buffer = frame(ByteArray(9) + ipv4Packet(payloadSize = 8))

        assertEquals(0, controller.processPacket(buffer))

        assertEquals(0, dispatches.size)
        assertEquals(0, buffer.position())
    }

    // ------------------------------------------------------------ 非法长度 / 残留

    @Test
    fun `malformed length fields are rejected without dispatch or exception`() {
        val controller = newControllerWithTun()

        // total length 越界 (声称 200, 实际只有 28)
        assertEquals(0, controller.processPacket(frame(ipv4Packet(payloadSize = 8, declaredTotal = 200))))
        // total length 小于 IP 头 (10 < IHL*4)
        assertEquals(0, controller.processPacket(frame(ipv4Packet(payloadSize = 8, declaredTotal = 10))))
        // 截断: 只剩 19 字节, 连 IPv4 头都不够
        assertEquals(0, controller.processPacket(frame(ipv4Packet(payloadSize = 8).copyOf(19))))
        // IPv6 声称 48 字节, 实际只给了 40
        assertEquals(0, controller.processPacket(frame(ipv6Packet(payloadSize = 8).copyOf(40))))

        verify(packetProcessor, never()).processIpv4Packet(any())
        verify(packetProcessor, never()).processIpv6Packet(any())
    }

    @Test
    fun `drainPackets stops at a malformed packet and keeps the rest as trailing`() {
        val controller = newControllerWithTun()
        val buffer = frame(ipv4Packet(payloadSize = 8) + ipv4Packet(payloadSize = 8, declaredTotal = 200))

        assertEquals("只有第一个包可定界", 1, controller.drainPackets(buffer))

        assertEquals(1, dispatches.size)
        assertEquals("第二个包不能被消费", 28, buffer.position())
        assertEquals("剩余字节计入残留而不是被越读", 28L, controller.trailingBytesDropped.get())
    }

    @Test
    fun `trailing bytes shorter than a minimal IP packet are counted as dropped`() {
        val controller = newControllerWithTun()
        val buffer = frame(ipv4Packet(payloadSize = 8) + byteArrayOf(0x45, 0x00, 0x00))

        assertEquals(1, controller.drainPackets(buffer))

        assertEquals(1, dispatches.size)
        assertEquals("3 字节残包必须计入丢弃", 3L, controller.trailingBytesDropped.get())
        assertEquals("残包不得被消费", 28, buffer.position())
    }

    @Test
    fun `trailing garbage long enough to look like a packet is not misparsed`() {
        val controller = newControllerWithTun()
        // 25 字节、首字节版本 10 (非法): 够 MIN_IP_PACKET_BYTES, 但定界必然失败, 不得到达处理器
        val garbage = ByteArray(25) { 0xAB.toByte() }
        val buffer = frame(ipv4Packet(payloadSize = 8) + garbage)

        assertEquals(1, controller.drainPackets(buffer))

        assertEquals(1, dispatches.size)
        assertEquals(25L, controller.trailingBytesDropped.get())
    }

    // ------------------------------------------------------------ 分派异常 / 无 TUN

    @Test
    fun `an exception from the processor is caught, the limit restored and the failure logged`() {
        val controller = newControllerWithTun()
        whenever(packetProcessor.processIpv4Packet(any())).thenThrow(IllegalStateException("boom"))
        val buffer = frame(ipv4Packet(payloadSize = 8) + ipv6Packet(payloadSize = 8))

        assertEquals("异常必须被吞成未定界, 不能冒泡到 packetLoop", 0, controller.processPacket(buffer))

        assertEquals("异常路径同样必须还原 limit", 76, buffer.limit())
        val logged = AppLogHub.logFlow.replayCache
        assertTrue(
            "异常必须进应用内日志 (无 adb 现场的唯一诊断面): $logged",
            logged.any { it.message.contains("数据包处理异常") && it.level == LogLevel.WARNING },
        )
    }

    @Test
    fun `a missing tun interface drops the packet and counts it`() {
        val controller = newController() // vpnInterface 保持 null

        assertEquals(0, controller.processPacket(frame(ipv4Packet(payloadSize = 8))))

        assertEquals(1L, controller.droppedNoTun.get())
        verify(packetProcessor, never()).processIpv4Packet(any())
    }

    // ------------------------------------------------------------ 装置

    /**
     * 最小 [VpnController] 构造 (照 `VpnControllerLifecycleTest.newController`):
     * 只把边界换成 mock, 数据面/隧道都不会被真正触碰。
     */
    private fun newController(): VpnController {
        val resource =
            ResourceContext(
                limits = ResourceLimits(),
                arbiter = mock(),
                usage = mock(),
                classifier = mock(),
            )
        val tunnelManager =
            mock<TunnelManager>().also {
                whenever(it.exitsSnapshot()).thenReturn(emptyList())
            }
        val proxyExitRepository =
            mock<ProxyExitRepository>().also {
                // init 里的出口对账 collector 会订阅它 (独立 scope, 不随会话取消)
                whenever(it.allExitsFlow).thenReturn(MutableStateFlow<List<ProxyExit>>(emptyList()))
            }
        return VpnController(
            tunnelManager = tunnelManager,
            packetProcessor = packetProcessor,
            dnsInterceptor = DnsInterceptor(),
            adBlocker = mock(),
            settingsDataStore = mock(),
            domainListManager = mock(),
            adBlockManager = mock(),
            connectionBudgetHolder = mock(),
            serverRepository = mock(),
            routingTableStore = mock(),
            proxyExitRepository = proxyExitRepository,
            domainStats = mock(),
            sshIoDispatcher = mock(),
            appIdentity = mock(),
            context = mock(),
            resource = resource,
        )
    }

    /** 定界/分派只要求 `vpnInterface != null`; 裸 [FileDescriptor] 足够, 不建真 TUN。 */
    private fun newControllerWithTun(): VpnController = newController().also { it.vpnInterface = FileDescriptor() }

    /** 分派瞬间 buffer 的切片 (position/limit 以及剩余字节的副本)。 */
    private fun snapshot(
        version: Int,
        buffer: ByteBuffer,
    ): Dispatch {
        val copy = buffer.duplicate()
        val bytes = ByteArray(copy.remaining()).also { copy.get(it) }
        return Dispatch(version, buffer.position(), buffer.limit(), bytes)
    }

    private class Dispatch(
        val version: Int,
        val position: Int,
        val limit: Int,
        val bytes: ByteArray,
    )

    private fun frame(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes)

    /** IPv4 报文: 20 字节头 (IHL=5) + 载荷; [declaredTotal] 可伪造长度字段。 */
    private fun ipv4Packet(
        payloadSize: Int,
        declaredTotal: Int = 20 + payloadSize,
    ): ByteArray {
        val head = ByteArray(20)
        head[0] = 0x45 // version=4, IHL=5
        head[2] = (declaredTotal shr 8).toByte()
        head[3] = declaredTotal.toByte()
        head[9] = 6 // TCP
        return head + ByteArray(payloadSize) { 0xA4.toByte() }
    }

    /** IPv6 报文: 40 字节固定头 + 载荷 (payload length = 载荷大小)。 */
    private fun ipv6Packet(payloadSize: Int): ByteArray {
        val head = ByteArray(40)
        head[0] = 0x60 // version=6
        head[4] = (payloadSize shr 8).toByte()
        head[5] = payloadSize.toByte()
        head[6] = 6 // next header = TCP
        head[7] = 64 // hop limit
        return head + ByteArray(payloadSize) { 0x66.toByte() }
    }
}
