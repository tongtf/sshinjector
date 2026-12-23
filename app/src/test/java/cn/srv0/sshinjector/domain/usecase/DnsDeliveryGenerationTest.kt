package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.StageCounters
import cn.srv0.sshinjector.domain.vpn.TunWriter
import cn.srv0.sshinjector.domain.vpn.acceptForDelivery
import cn.srv0.sshinjector.domain.vpn.dnsSessionGeneration
import cn.srv0.sshinjector.domain.vpn.resetSessionState
import cn.srv0.sshinjector.testing.VpnControllerFixture
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * DNS 投递代际的**出口身份**接线 (Option B,
 * `docs/specs/next-phase/2026-12-23-dns-delivery-generation-design.md`)。
 *
 * `acceptForDelivery` 复核与真正入队之间没有挂起点, 取消兜不住; 这中间若插进一次
 * `resetSessionState` + `startTunWriter`, 旧应答会被写进新会话的 TUN。这里钉死:
 * - `startTunWriter` 创建出口时取样**当时**的 DNS 会话代际, 且出口身份不可变;
 * - 复核通过之后才发生会话切换 → 旧应答被**新出口**拒绝, 新流零字节;
 * - 出口没被换掉时, 旧应答仍投旧流 (旧包只能投旧 TUN, 不是"一律丢");
 * - 没有出口时与今天的写入口径一致 (计一次 TUN 失败);
 * - 结构守卫: `writeDnsResponse` 只走带标签的写入, 不重读 `tunWriter` 字段;
 * - DNS 旁路回程 (F14 残余 ③) 经同一条带标签路径: 标签在进入旁路时捕获, 换会话后旧包被新出口
 *   拒绝, 而既有的全局代际复核仍作为第一道闸先行。
 *
 * 全部有界等待, 不用 sleep 赌时序。
 */
class DnsDeliveryGenerationTest {
    private val fixture = VpnControllerFixture()
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        StageCounters.reset()
        AppLogHub.resetForTest()
    }

    @After
    fun tearDown() {
        fixture.close()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        AppLogHub.resetForTest()
        StageCounters.reset()
    }

    @Test
    fun `startTunWriter tags the outlet with the current DNS session generation`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val stream = FileOutputStream(tempFile())
        val controller = fixture.newController(dnsInterceptor = dns).also { it.outputStream = stream }
        try {
            controller.startTunWriter()

            assertEquals(
                "出口标签必须等于创建时的 DNS 会话代际",
                dnsSessionGeneration.get(),
                controller.tunWriter!!.sessionTagForTest(),
            )
        } finally {
            controller.closeTunWriter()
            stream.close()
        }
    }

    /**
     * T8: `acceptForDelivery` 通过 → reset → 换出口。旧应答的标签属于旧出口,
     * 新出口必须拒绝它 (旧包绝不允许进新流)。
     */
    @Test
    fun `a response accepted before a reset cannot reach the new session stream`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val oldStream = FileOutputStream(tempFile())
        val newFile = tempFile()
        val newStream = FileOutputStream(newFile)
        val controller = fixture.newController(dnsInterceptor = dns).also { it.outputStream = oldStream }
        try {
            controller.startTunWriter()
            val oldTag = controller.tunWriter!!.sessionTagForTest()
            val response = dnsResponse(generation = dnsSessionGeneration.get())
            assertTrue("前置: 应答先通过投递复核", dns.acceptForDelivery(response))

            // 复核之后、写 TUN 之前: 会话切换并换出口
            dns.resetSessionState()
            controller.outputStream = newStream
            controller.startTunWriter()
            val newWriter = controller.tunWriter!!
            assertNotEquals("换会话必须换标签", oldTag, newWriter.sessionTagForTest())

            assertFalse(
                "旧会话的应答不得写进新会话的出口",
                controller.writePacketToTunTagged(ByteArray(4), response.generation),
            )
            controller.closeTunWriter()

            assertEquals("新会话的流必须零字节", 0L, newFile.length())
            assertEquals("拒绝必须计数 (生产上恒为 0 的自检面)", 1L, newWriter.tagRejectedForTest())
        } finally {
            controller.closeTunWriter()
            oldStream.close()
            newStream.close()
        }
    }

    /**
     * T9: 同一时序但旧出口没被关闭。旧应答只能投旧流, 新流仍为零字节
     * (即"旧包投旧 TUN", 而不是被新出口吞掉)。
     */
    @Test
    fun `an old outlet still delivers its own session's response to the old stream`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val generation = dnsSessionGeneration.get()
        val oldFile = tempFile()
        val newFile = tempFile()
        val oldStream = FileOutputStream(oldFile)
        val newStream = FileOutputStream(newFile)
        val oldWriter = TunWriter(sessionTag = generation).also { it.attach(oldStream) }
        try {
            dns.resetSessionState() // 新会话开始, 但旧出口尚未被关
            val newWriter = TunWriter(sessionTag = dnsSessionGeneration.get()).also { it.attach(newStream) }
            try {
                val payload = "dns".toByteArray()
                assertTrue(
                    "旧出口仍应投递旧会话的应答 (旧包投旧流)",
                    oldWriter.writeBlockingTagged(payload, generation),
                )
            } finally {
                newWriter.close()
            }
        } finally {
            oldWriter.close()
            oldStream.close()
            newStream.close()
        }

        assertArrayEquals("dns".toByteArray(), oldFile.readBytes())
        assertEquals("新会话的流必须零字节", 0L, newFile.length())
    }

    /**
     * T10: 没有出口时带标签写与今天的 [VpnController.writePacketToTun] 同口径 ——
     * 不写任何流, 计一次 TUN 失败 (分阶段健康要能看到), 不抛。
     */
    @Test
    fun `a tagged write without an outlet counts a TUN failure`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val controller = fixture.newController(dnsInterceptor = dns)
        StageCounters.reset()

        assertFalse(controller.writePacketToTunTagged(ByteArray(4), dnsSessionGeneration.get()))

        val signals = StageCounters.snapshot(packetLoopActive = false, dnsQueries = 0)
        assertEquals("无出口的写入必须计一次 TUN 失败", 1L, signals.tunWritesFailed)
        assertEquals(0L, signals.tunWritesOk)
    }

    /**
     * T12 结构守卫: `writeDnsResponse` 必须恰好一次走带标签的写入, 且不得自己重读 `tunWriter`
     * 字段 (重读 = 标签被绕过, 正是本设计要关的窗口)。注释先剥掉再断言, 否则文档里提到的
     * 旧写法会造成假命中。
     */
    @Test
    fun `writeDnsResponse writes through the tagged outlet with the response generation`() {
        val text = codeOnly(readVpnTunIo())
        val start = text.indexOf(WRITE_DNS_SIGNATURE)
        assertTrue("缺少 $WRITE_DNS_SIGNATURE", start >= 0)
        val end = text.indexOf("\n}", start)
        assertTrue("writeDnsResponse 花括号不配对", end > start)
        val body = text.substring(start, end)

        val tagged =
            Regex("""writeBlockingTagged\s*\(\s*packet\s*,\s*response\.generation\s*\)""")
                .findAll(body)
                .count()
        // 经 helper 转发也可以, 但标签实参必须原样来自 response.generation, 且恰好一处
        val forwarded =
            Regex("""writePacketToTunTagged\s*\(\s*packet\s*,\s*response\.generation\s*\)""")
                .findAll(body)
                .count()
        assertEquals(
            "writeDnsResponse 必须恰好一次带着 response.generation 写入: $body",
            1,
            tagged + forwarded,
        )
        assertFalse(
            "writeDnsResponse 不得自己读 tunWriter 字段 (会绕过不可变出口身份): $body",
            Regex("""(?<![\w.])tunWriter(?![\w])""").containsMatchIn(body),
        )
        assertFalse(
            "writeDnsResponse 不得走无标签的 writePacketToTun (标签会被丢掉): $body",
            Regex("""(?<![\w.])writePacketToTun\s*\(""").containsMatchIn(body),
        )
    }

    // ------------------------------------------- DNS bypass (F14 residual ③)

    /**
     * 旁路回程也必须经带标签的写出口: 同一会话内标签相等 → 真正写进流
     * (与 DNS 应答共用 `writePacketToTunTagged` → `writeBlockingTagged` 的同一条路径)。
     */
    @Test
    fun `a bypass response with the matching generation reaches the stream`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val file = tempFile()
        val stream = FileOutputStream(file)
        val controller = fixture.newController(dnsInterceptor = dns).also { it.outputStream = stream }
        try {
            controller.startTunWriter()
            val writer = controller.tunWriter!!
            val packet = "bypass-response".toByteArray()

            assertTrue(
                "标签匹配的旁路回程必须投递成功",
                controller.dnsBypassForwarder.deliverBypassResponse(
                    responsePkt = packet,
                    precheckGeneration = controller.tunGeneration,
                    deliveryTag = dnsSessionGeneration.get(),
                ) { data, tag -> controller.writeBypassDnsResponseTagged(data, tag) },
            )
            controller.closeTunWriter()

            assertArrayEquals("流里必须恰好是这条应答", packet, file.readBytes())
            assertEquals("同标签不拒绝", 0L, writer.tagRejectedForTest())
            val signals = StageCounters.snapshot(packetLoopActive = false, dnsQueries = 0)
            assertEquals("真写进 TUN 必须计一次成功", 1L, signals.tunWritesOk)
            assertEquals(0L, signals.tunWritesFailed)
        } finally {
            controller.closeTunWriter()
            stream.close()
        }
    }

    /**
     * F14 ③ 的窗口: 复核通过 → reset → 换出口。旧旁路包的标签属于旧出口, 新出口必须拒绝;
     * 新流零字节, 旧流也不得再收到任何东西 (`tunGeneration` 不变, 既有复核会放行)。
     */
    @Test
    fun `an old bypass response cannot reach the new session stream`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val oldFile = tempFile()
        val newFile = tempFile()
        val oldStream = FileOutputStream(oldFile)
        val newStream = FileOutputStream(newFile)
        val controller = fixture.newController(dnsInterceptor = dns).also { it.outputStream = oldStream }
        try {
            controller.startTunWriter()
            val oldTag = dnsSessionGeneration.get()
            // 进入旁路时取样: 复核用全局代际, 标签用 DNS 会话代际
            val precheckAtEntry = controller.tunGeneration

            // 复核之后、真正入队之前: 会话切换并换出口 (tunGeneration 不变 → 既有复核仍放行)
            dns.resetSessionState()
            controller.outputStream = newStream
            controller.startTunWriter()
            val newWriter = controller.tunWriter!!
            assertNotEquals("换会话必须换标签", oldTag, newWriter.sessionTagForTest())

            assertFalse(
                "旧会话的旁路回程不得写进新会话的出口",
                controller.dnsBypassForwarder.deliverBypassResponse(
                    responsePkt = ByteArray(8),
                    precheckGeneration = precheckAtEntry,
                    deliveryTag = oldTag,
                ) { data, tag -> controller.writeBypassDnsResponseTagged(data, tag) },
            )
            controller.closeTunWriter()

            assertEquals("新会话的流必须零字节", 0L, newFile.length())
            assertEquals("旧流也不得收到这条旧包 (出口已换)", 0L, oldFile.length())
            assertEquals("拒绝必须计数 (TunWriter 的 tagRejected)", 1L, newWriter.tagRejectedForTest())
            val signals = StageCounters.snapshot(packetLoopActive = false, dnsQueries = 0)
            assertEquals("标签拒绝不是数据面故障, 不得计 TUN 写失败", 0L, signals.tunWritesFailed)
        } finally {
            controller.closeTunWriter()
            oldStream.close()
            newStream.close()
        }
    }

    /**
     * 既有防线必须保留: 全局代际复核不通过时直接丢弃 (原文案 DEBUG 日志), 连标签写都不进入。
     */
    @Test
    fun `the bypass pre-check still rejects a stale session before the tagged write`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val controller = fixture.newController(dnsInterceptor = dns)
        AppLogHub.clearLogs()
        var taggedCalls = 0

        assertFalse(
            "复核不通过必须拒绝",
            controller.dnsBypassForwarder.deliverBypassResponse(
                responsePkt = ByteArray(4),
                precheckGeneration = controller.tunGeneration - 1,
                deliveryTag = dnsSessionGeneration.get(),
            ) { _, _ ->
                taggedCalls++
                true
            },
        )

        assertEquals("复核失败时不得进入带标签写", 0, taggedCalls)
        assertTrue(
            "既有的丢弃日志必须保留: ${AppLogHub.logFlow.replayCache}",
            AppLogHub.logFlow.replayCache.any { it.message.contains("DNS 绕过响应丢弃 · 会话已切换") },
        )
    }

    /**
     * 结构守卫: 标签必须在**进入 forward 时**捕获 (回程线程稍后才写), 且 `processPacket` 必须把
     * 带标签的写出口交给转发器 (默认退回无标签写 = 标签被静默丢掉)。
     */
    @Test
    fun `the bypass forward captures the tag at entry and is wired to the tagged outlet`() {
        val routing = codeOnly(readSource(VPN_PACKET_ROUTING))
        val capture = indexOfRequired(routing, "val deliveryTag = dnsSessionGeneration.get()")
        val submit = indexOfRequired(routing, "executor.submit")
        assertTrue(
            "标签必须在提交异步任务之前捕获: capture=$capture submit=$submit",
            capture < submit,
        )
        assertTrue(
            "最终投递必须经 deliverBypassResponse (复核 + 标签)",
            routing.contains("deliverBypassResponse("),
        )

        val tunIo = codeOnly(readSource(VPN_TUN_IO))
        val bypassCall = indexOfRequired(tunIo, "dnsBypassForwarder.forward(")
        indexOfRequired(
            tunIo,
            "writeBypassDnsResponseTagged(data, tag)",
            fromIndex = bypassCall,
        )
    }

    // ------------------------------------------- queued bypass task (OCR finding 7)

    /**
     * OCR 7: 有界池里排队的任务可能很晚才启动。排队期间会话切换后, 旧任务若照常执行,
     * 会开 socket、发查询、等满 5s, 最后只换来标签闸的拒绝和一条误导性的 WARNING。
     *
     * 确定性 (无 sleep): 两条闩锁任务占满 2 条线程 → forward 的任务进 FIFO 队列 →
     * `resetSessionState()` 推进代际并换出口 → 只放行**一条**线程, 它按 FIFO 先跑旧任务、
     * 再跑哨兵; 哨兵完成即证明旧任务已结束。若旧任务照常执行, 它会先在 protect 回调留下
     * 记录 (再等 5s), 断言据此失败。
     */
    @Test
    fun `a queued bypass task is skipped when the DNS generation changed`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val protectCalls = AtomicInteger()
        val controller = fixture.newController(dnsInterceptor = dns)
        val stream = FileOutputStream(tempFile())
        val routing = controller.dnsBypassForwarder
        val bothBlocked = CountDownLatch(2)
        val firstBlock = CountDownLatch(1)
        val secondBlock = CountDownLatch(1)
        try {
            controller.protectDatagramChannel = { _ ->
                protectCalls.incrementAndGet()
                true
            }
            routing.submitDnsBypassTask {
                bothBlocked.countDown()
                firstBlock.await(AWAIT_SECONDS, TimeUnit.SECONDS)
            }
            routing.submitDnsBypassTask {
                bothBlocked.countDown()
                secondBlock.await(AWAIT_SECONDS, TimeUnit.SECONDS)
            }
            assertTrue("两条池线程必须已被占住", bothBlocked.await(AWAIT_SECONDS, TimeUnit.SECONDS))

            // 旧代际下进入旁路: 任务排队, 期间会话切换 (带回程写出口, 与生产同形)
            routing.forward(dnsQueryPacket(), InetAddress.getByName("127.0.0.1"), 4) { data, tag ->
                controller.writeBypassDnsResponseTagged(data, tag)
            }
            dns.resetSessionState()
            controller.outputStream = stream
            controller.startTunWriter()
            val writer = controller.tunWriter!!

            val sentinel = CountDownLatch(1)
            routing.submitDnsBypassTask { sentinel.countDown() }
            firstBlock.countDown() // 只放一条线程: FIFO → 旧任务 → 哨兵
            try {
                assertTrue(
                    "旧任务必须先在哨兵之前结束 (否则它仍会开 socket/等 5s)",
                    sentinel.await(AWAIT_SECONDS, TimeUnit.SECONDS),
                )
            } finally {
                secondBlock.countDown()
            }

            assertEquals("代际已变: 不得再开 socket / 调用 protect", 0, protectCalls.get())
            assertEquals("代际已变: 不得进入标签闸", 0L, writer.tagRejectedForTest())
            assertFalse(
                "不得产生误导性的代际不符 WARNING: ${AppLogHub.logFlow.replayCache}",
                AppLogHub.logFlow.replayCache.any { it.message.contains("DNS 应答代际不符") },
            )
        } finally {
            firstBlock.countDown()
            secondBlock.countDown()
            controller.closeTunWriter()
            stream.close()
        }
    }

    /**
     * 对照: 代际没变时任务必须照常执行 (排队复查不能把正常查询也跳过)。
     *
     * 本机无法在 53 端口起假 DNS 服务 (特权端口), 所以用 protect 回调作为"已经开 socket"的
     * 观测点; 回调随后关掉 socket, 让发送/等待立即结束而不是空等 5s。哨兵保证任务 (含收尾
     * 日志) 在用例返回前结束, 不把异步尾巴留给下一个用例。
     */
    @Test
    fun `a bypass task whose generation still matches runs`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val controller = fixture.newController(dnsInterceptor = dns)
        val routing = controller.dnsBypassForwarder
        val protectEntered = CountDownLatch(1)
        val releaseProtect = CountDownLatch(1)
        val protectCalls = AtomicInteger()
        val holder = CountDownLatch(1)
        val holderStarted = CountDownLatch(1)
        try {
            routing.submitDnsBypassTask {
                holderStarted.countDown()
                holder.await(AWAIT_SECONDS, TimeUnit.SECONDS)
            }
            assertTrue("占位任务必须先跑起来", holderStarted.await(AWAIT_SECONDS, TimeUnit.SECONDS))
            controller.protectDatagramChannel = { socket ->
                protectCalls.incrementAndGet()
                protectEntered.countDown()
                releaseProtect.await(AWAIT_SECONDS, TimeUnit.SECONDS)
                socket.close() // 本机无法监听 53: 关 socket 让发送/等待立即结束
                true
            }
            routing.forward(dnsQueryPacket(), InetAddress.getByName("127.0.0.1"), 4)
            assertTrue(
                "代际未变: 任务必须真正执行 (走到开 socket/protect)",
                protectEntered.await(AWAIT_SECONDS, TimeUnit.SECONDS),
            )
            assertEquals("protect 只能被调用一次", 1, protectCalls.get())

            // 另一条线程被 holder 占住 → 哨兵必然排在 forward 任务之后 (FIFO)。
            val sentinel = CountDownLatch(1)
            routing.submitDnsBypassTask { sentinel.countDown() }
            releaseProtect.countDown()
            assertTrue("任务必须完整结束", sentinel.await(AWAIT_SECONDS, TimeUnit.SECONDS))
        } finally {
            releaseProtect.countDown()
            holder.countDown()
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun dnsResponse(generation: Long): DnsInterceptor.DnsResponse =
        DnsInterceptor.DnsResponse(
            srcIp = InetAddress.getByName("10.0.0.1"),
            dstIp = InetAddress.getByName("10.0.0.2"),
            dstPort = 40000,
            data = ByteArray(0),
            generation = generation,
        )

    /**
     * 最小 IPv4/UDP:53 DNS 查询包 (源 10.0.0.1:40000 → 127.0.0.1:53)。
     *
     * 内容不是断言目标: 新用例只关心任务有没有走到"开 socket", 载荷只要长度/偏移合法即可。
     */
    private fun dnsQueryPacket(): ByteBuffer {
        val payload = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        val packet = ByteArray(IPV4_HEADER_LEN + UDP_HEADER_LEN + payload.size)
        packet[0] = 0x45
        packet[2] = (packet.size shr 8).toByte()
        packet[3] = packet.size.toByte()
        packet[8] = 64
        packet[9] = 17
        packet[12] = 10
        packet[15] = 1
        packet[16] = 127
        packet[19] = 1
        packet[20] = (40000 shr 8).toByte()
        packet[21] = 40000.toByte()
        packet[23] = 53
        val udpLength = UDP_HEADER_LEN + payload.size
        packet[24] = (udpLength shr 8).toByte()
        packet[25] = udpLength.toByte()
        payload.copyInto(packet, IPV4_HEADER_LEN + UDP_HEADER_LEN)
        return ByteBuffer.wrap(packet)
    }

    private fun tempFile(): File = File.createTempFile("dns-delivery-generation", ".bin").also { tempFiles += it }

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根。 */
    private fun readSource(relative: String): String {
        val candidates = listOf(relative, "app/$relative").map(::File)
        val file = candidates.firstOrNull { it.isFile }
        if (file == null) {
            throw AssertionError(
                "缺少 $relative (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { it.absolutePath },
            )
        }
        return file.readText()
    }

    /** 读 `VpnTunIo.kt` (多数结构守卫的目标)。 */
    private fun readVpnTunIo(): String = readSource(VPN_TUN_IO)

    /** 找标记并返回下标; 找不到直接失败 (返回 -1 继续比较只会得到无意义的断言)。 */
    private fun indexOfRequired(
        text: String,
        marker: String,
        fromIndex: Int = 0,
    ): Int {
        val index = text.indexOf(marker, fromIndex)
        if (index < 0) throw AssertionError("源码里缺少标记 `$marker` (from=$fromIndex)")
        return index
    }

    /** 去掉注释、保留字符串原文 (断言要匹配 `response.generation` 这类代码, 不能被 KDoc 命中)。 */
    private fun codeOnly(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> {
                    val end = text.indexOf('\n', i)
                    i = if (end < 0) text.length else end
                }
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                }
                text[i] == '"' -> {
                    val start = i
                    i++
                    while (i < text.length && text[i] != '"') {
                        i += if (text[i] == '\\') 2 else 1
                    }
                    if (i < text.length) i++ // 跳过收尾引号
                    out.append(text, start, i)
                }
                else -> {
                    out.append(text[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    private companion object {
        const val VPN_TUN_IO = "src/main/java/cn/srv0/sshinjector/domain/usecase/VpnTunIo.kt"
        const val VPN_PACKET_ROUTING = "src/main/java/cn/srv0/sshinjector/domain/usecase/VpnPacketRouting.kt"
        const val WRITE_DNS_SIGNATURE = "private fun VpnController.writeDnsResponse("

        /** 有界等待: 失败时最多等这么久, 不会挂住测试。 */
        const val AWAIT_SECONDS = 10L
        const val IPV4_HEADER_LEN = 20
        const val UDP_HEADER_LEN = 8
    }
}
