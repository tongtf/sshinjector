package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * `PacketProcessor.parseTarget` 的线程隔离契约。
 *
 * `IpPacketParserTest` 的并发用例只覆盖解析器自己的复用目标, 看不到 `PacketProcessor` 里的这个
 * 字段: 把它从 [ThreadLocal] 换成共享的 `ParsedPacket` 字段, 那边照样全绿, 而数据面会在两条线程
 * 之间串包 (复用目标是**可变**对象)。这里经 `@VisibleForTesting` 访问器取字段, 钉死三件事:
 * ① 字段声明类型必须是 [ThreadLocal] —— 共享字段连访问器都编译不过, 运行期类型断言再兜一层;
 * ② 同一线程两次读取是同一实例, 不同线程 (含主线程) 各不相同;
 * ③ 真正跑一次 `processIpv4Packet` 之后, 本线程的目标实例不被替换, 也不影响别的线程。
 *
 * 全部等待有界 (闩锁 + join 超时), 线程全是 daemon, 不 sleep; 结束时把没退出的线程按名字报出来。
 */
class PacketProcessorParseTargetTest {
    /**
     * 字段类型断言: 若回归成共享的普通字段 (如 `private val parseTarget = IpPacketParser.newParseTarget()`),
     * 访问器就编译不过 (它的返回类型声明为 [ThreadLocal]); 运行期再断言一次实际类型。
     */
    @Test
    fun `parse target field is a thread local`() {
        val processor = newProcessor()
        val local = processor.parseTargetThreadLocalForTest()

        assertTrue(
            "parseTarget 必须是 ThreadLocal (共享 ParsedPacket 字段 = 两线程互相覆盖解析结果), " +
                "实际类型 ${local.javaClass.name}",
            ThreadLocal::class.java.isAssignableFrom(local.javaClass),
        )

        val first = local.get()
        val second = local.get()
        assertSame("同一线程两次读取必须复用同一个解析目标 (每线程一个, 不是每包一个)", first, second)
    }

    /**
     * 两条 daemon 线程并发从同一个 `ThreadLocal` 取值: 实例互不相同, 且各自解析一个包之后
     * 仍是原来那个实例; 主线程自己的目标与两者都不同。线程/解析的失败统统在 join 之后断言。
     */
    @Test
    fun `worker threads keep distinct parse targets across packet processing`() {
        val processor = newProcessor()
        val local = processor.parseTargetThreadLocalForTest()

        val threadCount = 2
        val targets = arrayOfNulls<IpPacketParser.ParsedPacket>(threadCount)
        val sameOnSecondRead = BooleanArray(threadCount)
        val sameAfterParse = BooleanArray(threadCount)
        val protocolAfterParse = IntArray(threadCount) { -1 }
        val errors = arrayOfNulls<Throwable>(threadCount)
        val start = CountDownLatch(1)
        val ready = CountDownLatch(threadCount)
        val finished = CountDownLatch(threadCount)

        val workers =
            (0 until threadCount).map { index ->
                Thread({
                    try {
                        val first = local.get()
                        val second = local.get()
                        targets[index] = first
                        sameOnSecondRead[index] = first === second
                        ready.countDown()
                        start.await()
                        // 真正走一遍处理器: 解析写的就是本线程的复用目标 (GRE 既不建连也不出网)。
                        processor.processIpv4Packet(ByteBuffer.wrap(greIpv4Packet()).order(ByteOrder.BIG_ENDIAN))
                        val after = requireNotNull(local.get())
                        sameAfterParse[index] = after === first
                        protocolAfterParse[index] = after.protocol
                    } catch (t: Throwable) {
                        errors[index] = t
                    } finally {
                        finished.countDown()
                    }
                }, "parse-target-$index").apply { isDaemon = true }
            }

        workers.forEach { it.start() }
        val allReady = ready.await(5, TimeUnit.SECONDS)
        // 两条线程都持有目标、卡在 start 上时读主线程的值: 三方同时存在, 判"互不相同"才没有时序歧义。
        val mainTarget = local.get()
        // 无论 ready 是否超时都放行, 否则线程会永远卡在 start.await 上, 下面的 join 也收不回来。
        start.countDown()
        val allFinished = finished.await(10, TimeUnit.SECONDS)
        workers.forEach { it.join(1000) }
        val stuck = workers.filter { it.isAlive }.map { it.name }

        assertTrue("worker 线程未在 5s 内就绪", allReady)
        assertTrue("线程未在时限内结束 (存活: $stuck)", allFinished && stuck.isEmpty())

        val thrown = errors.filterNotNull()
        assertTrue("worker 抛出异常: ${thrown.firstOrNull()}", thrown.isEmpty())

        for (index in 0 until threadCount) {
            val target = targets[index] ?: throw AssertionError("线程 $index 没有记录到解析目标")
            assertTrue("线程 $index 两次读取拿到不同实例", sameOnSecondRead[index])
            assertTrue("线程 $index 处理一个包后目标实例被替换", sameAfterParse[index])
            assertEquals("线程 $index 的解析没有写进自己的目标", GRE_PROTOCOL, protocolAfterParse[index])
            assertNotSame("主线程与线程 $index 共用了同一个解析目标", mainTarget, target)
            for (other in index + 1 until threadCount) {
                assertNotSame("线程 $index 与 $other 共用了同一个解析目标", target, targets[other])
            }
        }
    }

    private fun newProcessor(): PacketProcessor = PacketProcessor(mock<TunnelManager>(), SshIoDispatcher())

    /**
     * 最小 IPv4 报文, 协议 [GRE_PROTOCOL]: 解析成功并写满目标字段, 但分派只落 `dropUnhandled`
     * (不建 TCP 连接、不碰 UDP/DNS、不需要 TUN), 适合在纯 JVM 里反复跑。
     */
    private fun greIpv4Packet(): ByteArray =
        ByteBuffer
            .allocate(IPV4_HEADER_LEN)
            .order(ByteOrder.BIG_ENDIAN)
            .apply {
                put(0x45.toByte())
                put(0x00) // DSCP/ECN
                putShort(IPV4_HEADER_LEN.toShort()) // total length
                putShort(0x0001) // identification
                putShort(0x4000) // DF
                put(64.toByte()) // TTL
                put(GRE_PROTOCOL.toByte())
                putShort(0) // checksum (接收路径不校验)
                put(InetAddress.getByName("10.0.0.2").address)
                put(InetAddress.getByName("10.0.0.3").address)
            }.array()

    private companion object {
        const val IPV4_HEADER_LEN = 20
        const val GRE_PROTOCOL = 47
    }
}
