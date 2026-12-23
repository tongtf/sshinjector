package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * [CidrRoute.matchesRaw] 边界补强 (B7): [CidrRouteTest] 的等价性矩阵之外, 逐个前缀长度钉住
 * "网络地址 / 网段最后一个地址 / 第一个网段外地址 / 前缀内翻一位" 四种边界, 并覆盖
 * 非零偏移、跨族、截断缓冲区与 limit/position 语义。
 *
 * 全部用手工构造的 [ByteBuffer], 无 Android 依赖、无 sleep。
 */
class CidrRouteRawTest {
    private fun route(
        bytes: ByteArray,
        prefix: Int,
    ): CidrRoute = CidrRoute(InetAddress.getByAddress(bytes), prefix)

    /** [bytes] 在 [prefix] 位下的网络地址: 前缀位保留, 其余位清零。 */
    private fun masked(
        bytes: ByteArray,
        prefix: Int,
    ): ByteArray {
        val out = bytes.copyOf()
        val fullBytes = prefix / 8
        val remainingBits = prefix % 8
        if (remainingBits > 0) {
            val mask = (0xFF shl (8 - remainingBits)) and 0xFF
            out[fullBytes] = (out[fullBytes].toInt() and mask).toByte()
        }
        val zeroFrom = if (remainingBits > 0) fullBytes + 1 else fullBytes
        for (i in zeroFrom until out.size) out[i] = 0
        return out
    }

    /** 网段内最后一个地址: 主机位全 1。 */
    private fun lastInBlock(
        network: ByteArray,
        prefix: Int,
    ): ByteArray {
        val out = network.copyOf()
        val fullBytes = prefix / 8
        val remainingBits = prefix % 8
        if (remainingBits > 0) {
            out[fullBytes] = (out[fullBytes].toInt() or ((1 shl (8 - remainingBits)) - 1)).toByte()
        }
        val fillFrom = if (remainingBits > 0) fullBytes + 1 else fullBytes
        for (i in fillFrom until out.size) out[i] = 0xFF.toByte()
        return out
    }

    /** 大端地址 +1 (全 1 回绕成全 0): 网段最后一个地址的下一个地址。 */
    private fun increment(bytes: ByteArray): ByteArray {
        val out = bytes.copyOf()
        for (i in out.indices.reversed()) {
            out[i] = (out[i] + 1).toByte()
            if (out[i] != 0.toByte()) return out
        }
        return out
    }

    /** 翻转最高位: prefix >= 1 时该位必在前缀内, 因此结果必然不匹配。 */
    private fun flipTopBit(bytes: ByteArray): ByteArray {
        val out = bytes.copyOf()
        out[0] = (out[0].toInt() xor 0x80).toByte()
        return out
    }

    /**
     * 同一期望同时钉住两个入口: [CidrRoute.matches] (InetAddress) 与
     * [CidrRoute.matchesRaw] (ByteBuffer 绝对下标)。
     */
    private fun assertBoth(
        bytes: ByteArray,
        route: CidrRoute,
        expected: Boolean,
        label: String,
    ) {
        val address = InetAddress.getByAddress(bytes)
        assertEquals("$label · matches($address, $route)", expected, CidrRoute.matches(address, route))
        val buffer = ByteBuffer.wrap(bytes.copyOf())
        assertEquals(
            "$label · matchesRaw($address, $route)",
            expected,
            CidrRoute.matchesRaw(buffer, 0, bytes.size, route),
        )
        assertEquals("$label · matchesRaw 不得移动 position", 0, buffer.position())
    }

    // ===== IPv4 前缀边界 =====

    @Test
    fun `ipv4 prefix boundaries accept the network and reject the first address outside`() {
        val base = byteArrayOf(203.toByte(), 0, 113, 7)
        for (prefix in intArrayOf(0, 1, 8, 16, 24, 31, 32)) {
            val network = masked(base, prefix)
            val r = route(network, prefix)
            assertBoth(network, r, true, "ipv4 /$prefix network")
            if (prefix > 0) {
                assertBoth(flipTopBit(network), r, false, "ipv4 /$prefix bit flipped inside prefix")
            }
            if (prefix < 32) {
                val last = lastInBlock(network, prefix)
                assertBoth(last, r, true, "ipv4 /$prefix last address in block")
                if (prefix > 0) {
                    assertBoth(increment(last), r, false, "ipv4 /$prefix first address outside")
                }
            } else {
                assertBoth(increment(network), r, false, "ipv4 /32 host + 1")
            }
        }
    }

    // ===== IPv6 前缀边界 =====

    @Test
    fun `ipv6 prefix boundaries accept the network and reject the first address outside`() {
        val base = InetAddress.getByName("2001:db8:1234:5678:9abc:def0:1122:3344").address
        for (prefix in intArrayOf(0, 1, 64, 127, 128)) {
            val network = masked(base, prefix)
            val r = route(network, prefix)
            assertBoth(network, r, true, "ipv6 /$prefix network")
            if (prefix > 0) {
                assertBoth(flipTopBit(network), r, false, "ipv6 /$prefix bit flipped inside prefix")
            }
            if (prefix < 128) {
                val last = lastInBlock(network, prefix)
                assertBoth(last, r, true, "ipv6 /$prefix last address in block")
                if (prefix > 0) {
                    assertBoth(increment(last), r, false, "ipv6 /$prefix first address outside")
                }
            } else {
                assertBoth(increment(network), r, false, "ipv6 /128 host + 1")
            }
        }
    }

    /** 全 1 地址的 +1 回绕: /32 与 /128 只匹配自身, 回绕后的全 0 必须不匹配。 */
    @Test
    fun `maximum address at prefix 32 and 128 only matches itself`() {
        val v4max = byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte())
        val v4route = route(v4max, 32)
        assertBoth(v4max, v4route, true, "ipv4 /32 max")
        assertBoth(byteArrayOf(0, 0, 0, 0), v4route, false, "ipv4 /32 max wrapped + 1")

        val v6max = ByteArray(16) { 0xFF.toByte() }
        val v6route = route(v6max, 128)
        assertBoth(v6max, v6route, true, "ipv6 /128 max")
        assertBoth(ByteArray(16), v6route, false, "ipv6 /128 max wrapped + 1")
    }

    // ===== 非零偏移 =====

    /** 地址位于大缓冲区中部: 只按 [ipOffset] 绝对下标读, position 只是"包起点"的记账。 */
    @Test
    fun `matchesRaw reads at a non-zero offset and keeps position`() {
        val v4route = route(byteArrayOf(192.toByte(), 168.toByte(), 1, 0), 24)
        val v4buffer = ByteBuffer.allocate(64)
        v4buffer.position(17)
        v4buffer.put(byteArrayOf(192.toByte(), 168.toByte(), 1, 77))
        v4buffer.position(5)

        assertTrue(CidrRoute.matchesRaw(v4buffer, 17, 4, v4route))
        assertFalse(CidrRoute.matchesRaw(v4buffer, 18, 4, v4route))
        assertEquals(5, v4buffer.position())

        val v6route = route(InetAddress.getByName("2400:cb00::").address, 32)
        val v6buffer = ByteBuffer.allocate(48)
        v6buffer.position(9)
        v6buffer.put(InetAddress.getByName("2400:cb00::2048").address)
        v6buffer.position(2)

        assertTrue(CidrRoute.matchesRaw(v6buffer, 9, 16, v6route))
        assertFalse(CidrRoute.matchesRaw(v6buffer, 10, 16, v6route))
        assertEquals(2, v6buffer.position())
    }

    /** 偏移处的越界判据是 limit (不是 capacity): 恰好顶到 limit 允许, 多一字节拒绝。 */
    @Test
    fun `matchesRaw at an offset is bounded by limit not capacity`() {
        val any = CidrRoute.parse("0.0.0.0/0")!!
        val buffer = ByteBuffer.allocate(32)
        buffer.limit(20)
        buffer.position(4)
        assertTrue(CidrRoute.matchesRaw(buffer, 16, 4, any))
        assertFalse(CidrRoute.matchesRaw(buffer, 17, 4, any))
    }

    /**
     * 边界判据只认 limit, 不认 remaining: [CidrRoute.matchesRaw] 按绝对下标读地址,
     * position 不参与越界判断 (KDoc: 只读绝对下标, 不动 position/limit)。
     */
    @Test
    fun `matchesRaw bounds are limit based and ignore position`() {
        val any = CidrRoute.parse("0.0.0.0/0")!!
        val buffer = ByteBuffer.wrap(byteArrayOf(10, 20, 30, 40))
        buffer.position(3)
        assertTrue(CidrRoute.matchesRaw(buffer, 0, 4, any))
        assertEquals(3, buffer.position())
    }

    // ===== 跨族 =====

    @Test
    fun `cross family never matches in either direction at prefix 0 and non-zero`() {
        val v4any = CidrRoute.parse("0.0.0.0/0")!!
        val v6any = CidrRoute.parse("::/0")!!
        val v4net = CidrRoute.parse("10.0.0.0/8")!!
        val v6net = CidrRoute.parse("2400:cb00::/32")!!
        val v4packet = byteArrayOf(10, 0, 0, 1)
        val v6packet = InetAddress.getByName("2400:cb00::2048").address
        val v4address = InetAddress.getByAddress(v4packet)
        val v6address = InetAddress.getByAddress(v6packet)

        assertFalse(CidrRoute.matches(v6address, v4any))
        assertFalse(CidrRoute.matchesRaw(ByteBuffer.wrap(v6packet), 0, 16, v4any))
        assertFalse(CidrRoute.matches(v4address, v6any))
        assertFalse(CidrRoute.matchesRaw(ByteBuffer.wrap(v4packet), 0, 4, v6any))

        assertFalse(CidrRoute.matches(v6address, v4net))
        assertFalse(CidrRoute.matchesRaw(ByteBuffer.wrap(v6packet), 0, 16, v4net))
        assertFalse(CidrRoute.matches(v4address, v6net))
        assertFalse(CidrRoute.matchesRaw(ByteBuffer.wrap(v4packet), 0, 4, v6net))
    }

    /** ipSize 是调用方声明的地址长度: 与路由族不符时直接拒绝, 不读缓冲区 (短包也不越界)。 */
    @Test
    fun `declared ip size must match the route family`() {
        val v4any = CidrRoute.parse("0.0.0.0/0")!!
        val v6any = CidrRoute.parse("::/0")!!

        assertFalse(CidrRoute.matchesRaw(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)), 0, 16, v4any))
        assertFalse(CidrRoute.matchesRaw(ByteBuffer.wrap(ByteArray(16)), 0, 4, v6any))
        assertFalse(CidrRoute.matchesRaw(ByteBuffer.wrap(ByteArray(16)), 0, 6, v6any))
        assertTrue(CidrRoute.matchesRaw(ByteBuffer.wrap(ByteArray(16)), 0, 16, v6any))
    }

    // ===== 截断缓冲区 =====

    @Test
    fun `matchesRaw rejects truncated buffers without throwing`() {
        val v4any = CidrRoute.parse("0.0.0.0/0")!!
        val v6any = CidrRoute.parse("::/0")!!

        val shortLimit = ByteBuffer.allocate(16)
        shortLimit.limit(3)
        assertFalse(CidrRoute.matchesRaw(shortLimit, 0, 4, v4any))

        val buffer = ByteBuffer.allocate(16)
        buffer.limit(10)
        assertTrue(CidrRoute.matchesRaw(buffer, 6, 4, v4any))
        assertFalse(CidrRoute.matchesRaw(buffer, 7, 4, v4any))
        assertFalse(CidrRoute.matchesRaw(buffer, 10, 4, v4any))
        assertFalse(CidrRoute.matchesRaw(buffer, -1, 4, v4any))

        val v6buffer = ByteBuffer.allocate(32)
        v6buffer.limit(15)
        assertFalse(CidrRoute.matchesRaw(v6buffer, 0, 16, v6any))
        v6buffer.limit(16)
        assertTrue(CidrRoute.matchesRaw(v6buffer, 0, 16, v6any))
        v6buffer.limit(20)
        assertFalse(CidrRoute.matchesRaw(v6buffer, 5, 16, v6any))
    }

    // ===== 等价性矩阵 (偏移 7 处读地址) =====

    @Test
    fun `matchesRaw agrees with matches for every packet and route pair`() {
        val routes =
            listOf(
                "0.0.0.0/0",
                "10.0.0.0/8",
                "203.0.113.6/31",
                "203.0.113.7/32",
                "172.16.0.0/12",
                "::/0",
                "2400:cb00::/32",
                "2001:db8::/64",
                "2001:db8::1/127",
                "2001:db8::1/128",
                "fd00::/8",
            ).map { CidrRoute.parse(it)!! }
        val packets =
            listOf(
                "0.0.0.0",
                "10.0.0.0",
                "10.255.255.255",
                "203.0.113.6",
                "203.0.113.7",
                "203.0.113.8",
                "172.15.255.255",
                "172.16.0.0",
                "::",
                "2400:cb00::2048",
                "2001:db8::",
                "2001:db8::1",
                "2001:db8::2",
                "fd00::abcd",
            ).map { InetAddress.getByName(it).address }

        for (packet in packets) {
            val padded = ByteBuffer.allocate(packet.size + 11)
            padded.position(7)
            padded.put(packet)
            val address = InetAddress.getByAddress(packet)
            for (r in routes) {
                assertEquals(
                    "route=$r packet=$address (offset 7)",
                    CidrRoute.matches(address, r),
                    CidrRoute.matchesRaw(padded, 7, packet.size, r),
                )
            }
        }
    }

    // ===== 构造校验 (绕过 parse 的手工构造) =====

    /**
     * [CidrRoute] 的构造器自身必须校验前缀长度: 数据面/规则解析都可能手工构造,
     * 越界值会让 [CidrRoute.matches] / [CidrRoute.matchesRaw] 直接越界索引地址字节。
     */
    @Test
    fun `constructor rejects prefix lengths outside the address family range`() {
        val v4 = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 0))
        val v6 = InetAddress.getByAddress(ByteArray(16))

        for (prefix in intArrayOf(-1, 33)) {
            assertThrows("IPv4 /$prefix", IllegalArgumentException::class.java) {
                CidrRoute(v4, prefix)
            }
        }
        for (prefix in intArrayOf(-1, 129)) {
            assertThrows("IPv6 /$prefix", IllegalArgumentException::class.java) {
                CidrRoute(v6, prefix)
            }
        }
    }

    /** 合法边界 (0 与全前缀) 不得被校验误伤。 */
    @Test
    fun `constructor accepts the boundary prefix lengths`() {
        val v4 = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 0))
        val v6 = InetAddress.getByAddress(ByteArray(16))
        assertEquals(0, CidrRoute(v4, 0).prefixLength)
        assertEquals(32, CidrRoute(v4, 32).prefixLength)
        assertEquals(0, CidrRoute(v6, 0).prefixLength)
        assertEquals(128, CidrRoute(v6, 128).prefixLength)
    }

    // ===== 偏移/长度的整型边界 =====

    /**
     * 旧判据 `ipOffset + ipSize > limit` 在 [Int.MAX_VALUE] 附近溢出成负数而被放行:
     * `/0` 路由会错判为命中, 非零前缀则在 `buffer.get(ipOffset)` 抛异常。
     * 新判据改为减法形式, 非法偏移/长度一律 false。
     */
    @Test
    fun `matchesRaw rejects negative and overflowing offsets without throwing`() {
        val v4any = CidrRoute.parse("0.0.0.0/0")!!
        val v4net = CidrRoute.parse("10.0.0.0/8")!!
        val buffer = ByteBuffer.wrap(ByteArray(8))

        assertFalse("负偏移", CidrRoute.matchesRaw(buffer, -1, 4, v4any))
        assertFalse("最小负偏移", CidrRoute.matchesRaw(buffer, Int.MIN_VALUE, 4, v4any))
        assertFalse("负长度", CidrRoute.matchesRaw(buffer, 0, -4, v4any))
        assertFalse("Int.MAX_VALUE 偏移 (/0 旧判据会错判命中)", CidrRoute.matchesRaw(buffer, Int.MAX_VALUE, 4, v4any))
        assertFalse("Int.MAX_VALUE 偏移 (非零前缀旧判据会越界抛异常)", CidrRoute.matchesRaw(buffer, Int.MAX_VALUE, 4, v4net))
        assertFalse("Int.MAX_VALUE - 3 偏移 (加 4 溢出)", CidrRoute.matchesRaw(buffer, Int.MAX_VALUE - 3, 4, v4net))
        // 合法边界不受影响: 恰好顶到 limit 仍允许
        assertTrue("恰好顶到 limit", CidrRoute.matchesRaw(buffer, 4, 4, v4any))
    }
}
