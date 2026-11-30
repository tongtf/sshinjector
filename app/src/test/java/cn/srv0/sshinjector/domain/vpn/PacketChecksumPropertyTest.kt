package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.data.remote.ssh.RemoteLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * 属性式回归 (2026-11-30): 固定种子 + 大量随机样本, 覆盖样例测试难以枚举的组合。
 *
 * 这些性质是**恒真**的 (校验和自洽 / 查询 ID 非零), 一旦实现漂移, 任意一个样本都会抓到;
 * 固定种子保证失败可复现, 不引入 flaky。
 */
class PacketChecksumPropertyTest {
    private val random = Random(20261130)

    @Test
    fun `random ipv4 headers always have a valid ones complement checksum`() {
        repeat(500) {
            val payload = ByteArray(random.nextInt(0, 64))
            val total = 20 + 20 + payload.size
            val buffer = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
            val src = ByteArray(4) { random.nextInt(256).toByte() }
            val dst = ByteArray(4) { random.nextInt(256).toByte() }

            PacketWriter.writeIpHeader(
                packet = buffer,
                srcIp = src,
                dstIp = dst,
                totalLen = total,
                l4Len = total - 20,
                protocol = 6,
                ipv4Flags = random.nextInt(0x10000),
            )
            PacketWriter.writeIpv4HeaderChecksum(buffer, 20)

            assertEquals(
                "IPv4 头校验和必须自洽 (任一随机头都不例外)",
                0xFFFF,
                onesComplementSum(buffer.array().copyOf(20)),
            )
        }
    }

    @Test
    fun `random ipv4 and ipv6 tcp segments verify to zero`() {
        repeat(400) { i ->
            val v6 = i % 2 == 1
            val ipLen = if (v6) 40 else 20
            val src = ByteArray(if (v6) 16 else 4) { random.nextInt(256).toByte() }
            val dst = ByteArray(if (v6) 16 else 4) { random.nextInt(256).toByte() }
            val payload = ByteArray(random.nextInt(0, 80))
            val tcpLen = 20 + payload.size
            val buffer = ByteBuffer.allocate(ipLen + tcpLen).order(ByteOrder.BIG_ENDIAN)

            PacketWriter.writeIpHeader(
                packet = buffer,
                srcIp = src,
                dstIp = dst,
                totalLen = ipLen + tcpLen,
                l4Len = tcpLen,
                protocol = 6,
                ipv4Flags = 0,
            )
            PacketWriter.writeTcpHeader(
                packet = buffer,
                srcPort = random.nextInt(1, 65536),
                dstPort = random.nextInt(1, 65536),
                seqNum = random.nextInt().toLong() and 0xFFFF_FFFFL,
                ackNum = random.nextInt().toLong() and 0xFFFF_FFFFL,
                flagsWord = 0x5018,
                window = random.nextInt(0, 65536),
            )
            buffer.put(payload)
            PacketWriter.writeTcpChecksum(buffer, ipLen, tcpLen, src, dst)

            val recomputed = ChecksumCalculator.tcpChecksum(src, dst, buffer.array(), ipLen, tcpLen)
            assertEquals("TCP 校验和必须自洽 (v6=$v6, payload=${payload.size})", 0, recomputed.toInt())
        }
    }

    @Test
    fun `query id normalization never produces zero and stays in range`() {
        repeat(10_000) {
            val id = RemoteLookup.normalizeQueryId(random.nextInt())
            assertTrue("query id must be 1..65535, was $id", id in 1..65535)
        }
        assertEquals(1, RemoteLookup.normalizeQueryId(0))
        assertEquals(65535, RemoteLookup.normalizeQueryId(-1))
    }

    private fun onesComplementSum(header: ByteArray): Int {
        var sum = 0
        var i = 0
        while (i + 1 < header.size) {
            sum += ((header[i].toInt() and 0xFF) shl 8) or (header[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < header.size) sum += (header[i].toInt() and 0xFF) shl 8
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum
    }
}
