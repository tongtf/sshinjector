package cn.srv0.sshinjector.domain.usecase

import android.content.Context
import cn.srv0.sshinjector.domain.model.ProfileLimits
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.ResourceContext
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.StageCounters
import cn.srv0.sshinjector.domain.vpn.StageSignals
import cn.srv0.sshinjector.domain.vpn.TunWriter
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.offerDnsResponseForTest
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * N1-03: TUN 写出口与会话计数的**接线** (`VpnController.startTunWriter` / `writePacketToTun` /
 * `dnsResponseDeliveryLoop` / `closeTunWriter`, 见 `VpnTunIo.kt`)。
 *
 * 回归背景 (AGENTS.md「TUN 写入要认返回值 + 单写者出口」):
 * - 计数必须落在 [TunWriter] 的**写线程回调**里: 只有真写进流才累计
 *   `bytesDownCounter` / `packetsSentCounter` / `StageCounters.onTunWrite(true)`, 写失败只计失败
 *   —— 早先计数在 try-catch 之外, "没写进去"也会被算成下行流量;
 * - 队列满时**控制包可丢** (计 droppedTunControl*), 但这不是一次 TUN 写失败 (它是背压, 不是错误);
 * - DNS 应答投递 `onDnsDelivered` 只在 `writePacketToTun` 返回 true 时计 (写入失败不得虚增);
 * - `close()` 必须排空已入队的包, 并释放卡在写线程后面的回程数据写入者。
 *
 * 装置: 最小 16 参 [VpnController] 构造 (照 `VpnControllerLifecycleTest` / `VpnTunIoFramingTest`),
 * 真 [TunWriter] 挂在临时文件 [FileOutputStream] 上 (需要"卡住写线程"的用例用覆写了
 * `write(ByteArray)` 的 FileOutputStream 子类做闸门)。所有等待都是**有界**闩锁或
 * `runTest` 虚拟时间, 不用 `Thread.sleep`。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VpnTunWriterWiringTest {
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        StageCounters.reset()
        // 节流表与 replay 缓存是进程级的: 隔离掉上一个用例写下的窗口
        AppLogHub.resetForTest()
    }

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        AppLogHub.resetForTest()
        StageCounters.reset()
    }

    // ------------------------------------------------------ ① 只有真写出才计数

    @Test
    fun `writePacketToTun counts a packet only after the writer thread wrote it`() {
        val file = tempFile()
        val stream = FileOutputStream(file)
        val controller = controllerWith(stream, mock())
        try {
            val payload = byteArrayOf(1, 2, 3, 4, 5)
            assertTrue(controller.writePacketToTun(payload))
            // close = 排空 + join 写线程: 回调 (计数) 在 join 返回前必然已执行完, 可精确断言
            controller.closeTunWriter()

            assertEquals("文件里必须真有这些字节", payload.size.toLong(), file.length())
            assertEquals("只有真写出去才计下行字节", payload.size.toLong(), controller.bytesDownCounter.get())
            assertEquals(1L, controller.packetsSentCounter.get())
            assertEquals(1L, stageSignals().tunWritesOk)
            assertEquals(0L, stageSignals().tunWritesFailed)
        } finally {
            controller.closeTunWriter()
            stream.close()
        }
    }

    // ------------------------------------------------------ ② 写失败只计失败

    @Test
    fun `a failed stream counts a TUN failure and no downstream bytes`() {
        val file = tempFile()
        val stream = FileOutputStream(file)
        // 模拟 TUN 已死: 之后每次 write 都抛 IOException
        stream.close()
        val controller = controllerWith(stream, mock())
        try {
            assertFalse(controller.writePacketToTun(byteArrayOf(1, 2, 3)))
            controller.closeTunWriter()

            assertEquals("写失败不得虚增下行字节", 0L, controller.bytesDownCounter.get())
            assertEquals(0L, controller.packetsSentCounter.get())
            assertEquals(0L, stageSignals().tunWritesOk)
            assertEquals("失败必须计入分阶段健康的 TUN 段", 1L, stageSignals().tunWritesFailed)
            assertEquals(0L, file.length())
        } finally {
            controller.closeTunWriter()
            stream.close()
        }
    }

    // -------------------------------------------- ② 控制包丢弃不是 TUN 写失败

    @Test
    fun `a control packet dropped on a full queue is dropped counted, not a TUN failure`() {
        val file = tempFile()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val stream = GatedFileStream(file, entered, gate)
        // 队列容量 1: 写线程被闸门卡住时, 第二个包占满队列, 第三个必然被丢
        val controller = controllerWith(stream, mock(), limits = limitsWithTunQueue(1))
        val writer = controller.tunWriter!!
        try {
            assertTrue(writer.write(byteArrayOf(1)))
            assertTrue("写线程必须卡在流上", entered.await(5, TimeUnit.SECONDS))

            assertTrue(writer.write(byteArrayOf(2)))
            assertFalse("队列满 (容量 1) 时控制包必须被丢弃", writer.write(byteArrayOf(3)))

            assertEquals(1L, controller.droppedTunControlPackets.get())
            assertEquals(1L, controller.droppedTunControlBytes.get())
            assertEquals("丢弃控制包是背压, 不是 TUN 写失败", 0L, stageSignals().tunWritesFailed)
            assertEquals("丢弃的控制包不得计入成功", 0L, stageSignals().tunWritesOk)

            gate.countDown()
            controller.closeTunWriter()

            assertArrayEquals("已入队的控制包必须被排空", byteArrayOf(1, 2), file.readBytes())
            assertEquals(2L, stageSignals().tunWritesOk)
            assertEquals(0L, stageSignals().tunWritesFailed)
        } finally {
            gate.countDown()
            controller.closeTunWriter()
            stream.close()
        }
    }

    // ------------------------------------------- ④ close 排空 + 摘出口

    @Test
    fun `closeTunWriter drains queued packets, detaches the sink and rejects further writes`() {
        val file = tempFile()
        val stream = FileOutputStream(file)
        val processor = mock<PacketProcessor>()
        val controller = controllerWith(stream, processor)
        try {
            val writer = controller.tunWriter!!
            assertTrue(writer.write("x".toByteArray()))
            assertTrue(writer.write("y".toByteArray()))
            assertTrue(writer.write("z".toByteArray()))
            // startTunWriter 内部也调过 setTunSink(null), 先清掉才能断言 close 那一次
            clearInvocations(processor)

            controller.closeTunWriter()

            assertEquals("close 必须排空已入队的控制包", "xyz", file.readText())
            assertNull(controller.tunWriter)
            verify(processor).setTunSink(null)
            assertFalse("出口已摘除后写入必须失败", controller.writePacketToTun(byteArrayOf(9)))
            assertEquals(3L, stageSignals().tunWritesOk)
            assertEquals("无出口的写入计一次 TUN 失败", 1L, stageSignals().tunWritesFailed)
        } finally {
            controller.closeTunWriter()
            stream.close()
        }
    }

    // ------------------------------------------- ④ close 释放被卡住的数据写入

    @Test
    fun `closeTunWriter releases a data write blocked behind a stuck writer`() {
        val file = tempFile()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val stream = GatedFileStream(file, entered, gate)
        val controller = controllerWith(stream, mock())
        val writer: TunWriter = controller.tunWriter!!
        val dataDone = CountDownLatch(1)
        var dataResult = true
        val dataThread =
            Thread {
                dataResult = controller.writePacketToTun(byteArrayOf(9, 9))
                dataDone.countDown()
            }.apply { isDaemon = true }
        try {
            assertTrue(writer.write(byteArrayOf(1)))
            assertTrue("写线程必须卡在流上", entered.await(5, TimeUnit.SECONDS))

            dataThread.start()
            // 写线程卡住时队列必然腾不出空间被消费, 深度 >= 1 即证明回程数据已入队 (有界自旋)
            awaitCondition("回程写入已入队") { writer.depth() >= 1 }
            assertFalse(
                "写线程卡死时数据写入必须保持等待",
                dataDone.await(200, TimeUnit.MILLISECONDS),
            )

            // 写线程卡在闸门上 → join 超时 → failRemaining 必须释放等待者
            controller.closeTunWriter()

            assertTrue("close 必须释放仍在等待的回程写入", dataDone.await(5, TimeUnit.SECONDS))
            assertFalse("未写出的回程数据按失败结算", dataResult)
            assertEquals(1L, stageSignals().tunWritesFailed)
            assertEquals("未写出的数据不得计下行字节", 0L, controller.bytesDownCounter.get())
        } finally {
            gate.countDown()
            // 正常路径已关过 (幂等): 失败路径下这里负责释放仍卡在 awaitSettled 的数据写入
            controller.closeTunWriter()
            dataThread.join(5000)
            awaitCondition("写线程退出") { !writer.isWriterThreadAliveForTest() }
            stream.close()
        }
    }

    // ------------------------------------------- ③ DNS 投递恰好一次

    @Test
    fun `the DNS delivery loop counts exactly one delivery per successfully written response`() =
        runTest {
            val file = tempFile()
            val stream = FileOutputStream(file)
            val dns = DnsInterceptor()
            val controller =
                controllerWith(
                    stream,
                    PacketProcessor(mock<TunnelManager>(), mock<SshIoDispatcher>()),
                    dns,
                )
            controller.markRunningForTest()
            // 必须用前台 launch (不能用 backgroundScope): advanceUntilIdle 不执行后台任务
            // (实测 kotlinx-coroutines-test 1.10.1), 循环就永远不会被驱动。
            // 循环在 finally 里被 isRunning=false + 关队列确定性收尾, runTest 不会等挂。
            val job = launch { controller.dnsResponseDeliveryLoop() }
            try {
                val payload = byteArrayOf(0x12, 0x34, 0x56)
                assertTrue(dns.offerDnsResponseForTest(dnsResponse(dstPort = 5353, payload = payload)))
                advanceUntilIdle()
                // 关出口 = join 写线程: 计数回调完成后才能精确断言"恰好一次"
                controller.closeTunWriter()

                assertUdpResponse(file.readBytes(), expectedPort = 5353, expectedPayload = payload)
                assertEquals("成功写出的 DNS 应答恰好计一次投递", 1L, stageSignals().dnsDelivered)
                assertEquals(1L, stageSignals().tunWritesOk)
                assertEquals(0L, stageSignals().tunWritesFailed)

                // 失败路径: 先关流 → 写失败, 不得计投递
                stream.close()
                controller.startTunWriter()
                assertTrue(
                    dns.offerDnsResponseForTest(
                        dnsResponse(dstPort = 5354, payload = byteArrayOf(0x0A)),
                    ),
                )
                advanceUntilIdle()
                controller.closeTunWriter()

                assertEquals("写失败的 DNS 应答不得计投递", 1L, stageSignals().dnsDelivered)
                assertEquals(1L, stageSignals().tunWritesFailed)
            } finally {
                controller.isRunning = false
                // 关闭应答队列让挂起的 pollResponse 立即返回: 循环才能看到 isRunning=false 退出
                dns.pendingResponses.close()
                advanceUntilIdle()
                controller.closeTunWriter()
                stream.close()
            }
            assertTrue("isRunning=false 后投递循环必须退出", job.isCompleted)
        }

    // ---------------------------------------------------------------- 装置

    /**
     * 最小 [VpnController] 构造 (照 `VpnControllerLifecycleTest.newController`):
     * 只把边界换成 mock, 数据面/隧道都不会被真正触碰。
     */
    private fun newController(
        processor: PacketProcessor,
        dns: DnsInterceptor = DnsInterceptor(),
        limits: ResourceLimits = ResourceLimits(),
    ): VpnController {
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
            packetProcessor = processor,
            dnsInterceptor = dns,
            adBlocker = mock(),
            settingsDataStore = mock(),
            domainListManager = mock(),
            adBlockManager = mock(),
            connectionBudgetHolder = mock(),
            serverRepository = mock(),
            routingTableStore = mock<RoutingTableStore>(),
            proxyExitRepository = proxyExitRepository,
            domainStats = mock(),
            sshIoDispatcher = mock(),
            appIdentity = mock(),
            context = mock<Context>(),
            resource = ResourceContext(limits = limits, arbiter = mock(), usage = mock(), classifier = mock()),
        )
    }

    /** 构造控制器、挂上输出流并建立 TUN 写出口。 */
    private fun controllerWith(
        stream: FileOutputStream,
        processor: PacketProcessor,
        dns: DnsInterceptor = DnsInterceptor(),
        limits: ResourceLimits = ResourceLimits(),
    ): VpnController =
        newController(processor, dns, limits).also {
            it.outputStream = stream
            it.startTunWriter()
        }

    /** 只改 TunWriter 队列容量, 其余保持默认档位。 */
    private fun limitsWithTunQueue(capacity: Int): ResourceLimits =
        ResourceLimits().also {
            it.apply(
                ResourceTier.CUSTOM,
                ProfileLimits.DAY_LIMITS.copy(tunQueueMax = capacity),
                ResourceTier.CUSTOM.defaultQuotas(),
            )
        }

    /**
     * 覆写 `write(ByteArray)` 的临时文件流: 进入写时置位 [entered], 然后等 [gate] 放开。
     * 用来确定性地把 [TunWriter] 的写线程卡在"正在写 TUN"上 (不 sleep 赌时序)。
     */
    private class GatedFileStream(
        file: File,
        private val entered: CountDownLatch,
        private val gate: CountDownLatch,
    ) : FileOutputStream(file) {
        override fun write(b: ByteArray) {
            entered.countDown()
            // 上限给足: 测试结束时 finally 必定 countDown, 这里的超时只是防"永不放开"的兜底
            gate.await(30, TimeUnit.SECONDS)
            super.write(b)
        }
    }

    private fun tempFile(): File = File.createTempFile("tun-writer-wiring", ".bin").also { tempFiles += it }

    private fun stageSignals(): StageSignals = StageCounters.snapshot(packetLoopActive = false, dnsQueries = 0)

    private fun dnsResponse(
        dstPort: Int,
        payload: ByteArray,
    ): DnsInterceptor.DnsResponse =
        DnsInterceptor.DnsResponse(
            srcIp = InetAddress.getByName("10.0.0.1"),
            dstIp = InetAddress.getByName("10.0.0.2"),
            dstPort = dstPort,
            data = payload,
        )

    /** 解包 `buildUdpResponsePacket` 生成的 IPv4 UDP 报文, 校验端口/长度/载荷。 */
    private fun assertUdpResponse(
        packet: ByteArray,
        expectedPort: Int,
        expectedPayload: ByteArray,
    ) {
        assertEquals("IPv4 头 + UDP 头 + 载荷", 20 + 8 + expectedPayload.size, packet.size)
        val view = ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN)
        view.position(20)
        assertEquals("源端口 = DNS 服务 53", 53, view.short.toInt() and 0xFFFF)
        assertEquals("目的端口 = 查询客户端端口", expectedPort, view.short.toInt() and 0xFFFF)
        assertEquals(8 + expectedPayload.size, view.short.toInt() and 0xFFFF)
        assertEquals("IPv4 的 UDP 校验和保持可选值 0", 0, view.short.toInt() and 0xFFFF)
        val echoed = ByteArray(expectedPayload.size)
        view.get(echoed)
        assertArrayEquals(expectedPayload, echoed)
    }

    /** 有界自旋 (不 sleep): 条件满足立即返回, 超时由断言报错。 */
    private fun awaitCondition(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 5000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.yield()
        assertTrue("超时等待: $what", condition())
    }
}
