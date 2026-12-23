package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `DnsInterceptor.clampFakeIpCounter` 的属性测试 (B7 补强)。
 *
 * 语义 (见 `DnsFakeIp.kt`): `maxSeen` 先掩到无符号 32 位域, 结果 = max(cur 的无符号值,
 * maxSeen 的掩码值, 198.18.0.0 的无符号值), 最后转回 [Int]。198.18.0.0 的最高位是 1,
 * 作为 [Int] 是负数 —— 这正是 2026-10-18 审计里 "计数器被打回 0 → 下一次分配拿到
 * 0.0.0.1 → 判为池耗尽 → REMOTE 模式全部 A 记录失败且不自愈" 那个历史 bug 的根源。
 *
 * 每个用例共用真实的 [DnsInterceptor] 实例 (clamp 是实例扩展函数), 纯 JVM:
 * 不发 DNS 报文、不建 socket、无 sleep、无随机。
 */
class FakeIpCounterClampTest {
    private val dns = DnsInterceptor()

    /** 无符号 32 位掩码; 与生产常量独立书写, 避免 oracle 跟着实现一起错。 */
    private val mask = 0xFFFF_FFFFL

    /** 198.18.0.0 的无符号值 (Int 表示是负数)。 */
    private val base = DnsInterceptor.FAKE_IP_BASE.toLong() and mask

    /**
     * 游标边界: 符号位两侧 (0/1、基线、基线+1、Int.MAX_VALUE、全 1、Int.MIN_VALUE、
     * 只有最高位、高字节全 1)。
     */
    private val cursors =
        listOf(
            0,
            1,
            DnsInterceptor.FAKE_IP_BASE,
            DnsInterceptor.FAKE_IP_BASE + 1,
            Int.MAX_VALUE,
            -1,
            Int.MIN_VALUE,
            0x8000_0000.toInt(),
            0xFF00_0000.toInt(),
        )

    /** 剩余映射最大值: 空表 / 极小 / 基线 / 基线+1 / 最高位 / 32 位全 1。 */
    private val maxSeens = listOf(0L, 1L, base, base + 1, 0x8000_0000L, 0xFFFF_FFFFL)

    private fun clamp(
        cur: Int,
        maxSeen: Long,
    ): Int = dns.clampFakeIpCounter(cur, maxSeen)

    private fun unsigned(value: Int): Long = value.toLong() and mask

    @Test
    fun `the base is negative as a signed int (the trap this clamp exists for)`() {
        assertTrue(
            "198.18.0.0 最高位为 1 → 带符号 Int 为负, 这正是必须无符号比较的原因",
            DnsInterceptor.FAKE_IP_BASE < 0,
        )
        assertEquals(0xC612_0000L, base)
    }

    // ---- 属性 1: 结果永不低于分配基线 ----

    @Test
    fun `result is never below the allocation base`() {
        for (cur in cursors) {
            for (maxSeen in maxSeens) {
                val result = unsigned(clamp(cur, maxSeen))
                assertTrue("clamp($cur, $maxSeen)=$result 低于基线 $base", result >= base)
            }
        }
    }

    // ---- 属性 2: maxSeen 在基线之上时, 结果不低于 maxSeen ----

    @Test
    fun `result keeps every seen mapping at or above base`() {
        for (maxSeen in maxSeens.filter { it >= base }) {
            for (cur in cursors) {
                val result = unsigned(clamp(cur, maxSeen))
                assertTrue("clamp($cur, $maxSeen)=$result 丢了已用到的最大假 IP", result >= maxSeen)
            }
        }
    }

    // ---- 属性 3: 等于三者无符号最大值 (表格全组合) ----

    @Test
    fun `result equals the unsigned maximum of current seen and base`() {
        for (cur in cursors) {
            for (maxSeen in maxSeens) {
                val expected = maxOf(unsigned(cur), maxSeen, base).toInt()
                assertEquals("clamp($cur, $maxSeen)", expected, clamp(cur, maxSeen))
            }
        }
    }

    // ---- 属性 4: 幂等 ----

    @Test
    fun `clamp is idempotent`() {
        for (cur in cursors) {
            for (maxSeen in maxSeens) {
                val once = clamp(cur, maxSeen)
                assertEquals(
                    "clamp(clamp($cur, $maxSeen), $maxSeen) 必须等于 clamp($cur, $maxSeen)",
                    once,
                    clamp(once, maxSeen),
                )
            }
        }
    }

    @Test
    fun `clamp is monotonic in both arguments`() {
        val orderedCursors = cursors.sortedBy { unsigned(it) }
        for (maxSeen in maxSeens) {
            val results = orderedCursors.map { unsigned(clamp(it, maxSeen)) }
            assertEquals(
                "固定 maxSeen=$maxSeen 时, 结果按 cur 无符号序必须非降",
                results.sorted(),
                results,
            )
        }
        for (cur in cursors) {
            val results = maxSeens.sorted().map { unsigned(clamp(cur, it)) }
            assertEquals("固定 cur=$cur 时, 结果按 maxSeen 必须非降", results.sorted(), results)
        }
    }

    // ---- 属性 5: 历史回归 (负 cur + maxSeen=0 不得塌成 0) ----

    @Test
    fun `a negative current counter with no seen mapping never collapses to zero`() {
        // 历史 bug: maxOf(cur.toLong(), 0L, FAKE_IP_BASE.toLong()) 三者都"是负的" → 0。
        val baseResult = clamp(DnsInterceptor.FAKE_IP_BASE, 0L)
        assertEquals(DnsInterceptor.FAKE_IP_BASE, baseResult)
        assertTrue("被打回 0 会让下一次分配拿到 0.0.0.1 并被判为池耗尽", unsigned(baseResult) != 0L)

        val advanced = DnsInterceptor.FAKE_IP_BASE + 0x1234
        assertEquals("已推进的计数器不得回拨", advanced, clamp(advanced, 0L))
        assertEquals("段外旧值 0 必须被拉回基线", DnsInterceptor.FAKE_IP_BASE, clamp(0, 0L))
        assertEquals("段外旧值 1 必须被拉回基线", DnsInterceptor.FAKE_IP_BASE, clamp(1, 0L))
        assertEquals("最小负数同样不得被打回 0", DnsInterceptor.FAKE_IP_BASE, clamp(Int.MIN_VALUE, 0L))
    }

    @Test
    fun `values above base are preserved bit for bit`() {
        val values = listOf(DnsInterceptor.FAKE_IP_BASE + 1, 0xD000_0000.toInt(), 0xFF00_0000.toInt(), -1)
        for (value in values) {
            assertEquals("无符号序在基线之上, clamp($value, 0) 必须原样返回", value, clamp(value, 0L))
        }
        assertEquals(
            "maxSeen 高于 cur 时取 maxSeen",
            0xD000_0000.toInt(),
            clamp(DnsInterceptor.FAKE_IP_BASE, 0xD000_0000L),
        )
    }

    /**
     * 回归 (原「documented gap」用例): `maxSeen` 超过 32 位时必须先掩码进入无符号域,
     * 结果不得低于基线, 且等于三者掩码后的无符号最大值。
     *
     * 旧实现让未掩码的 Long 直接参与 max, 最后 `.toInt()` 截断:
     * `clamp(FAKE_IP_BASE, 0x1_0000_0000L)` 曾返回 0 (= 0.0.0.1), 下一次分配会被判为池耗尽。
     * 生产侧 maxSeen 来自 IPv4 四段拼装 (≤ 0xFFFF_FFFF), 这是防御性正确性保证。
     */
    @Test
    fun `maxSeen above 32 bits is masked into the unsigned domain and never drops below base`() {
        // 旧实现的确切指纹: 基线 cur + 0x1_0000_0000 → 截断成 0, 而不是停在基线上。
        assertEquals(DnsInterceptor.FAKE_IP_BASE, clamp(DnsInterceptor.FAKE_IP_BASE, 0x1_0000_0000L))

        val oversizedMaxSeens = listOf(0x1_0000_0000L, 0x1_C612_3456L, 0x7_FFFF_FFFFL)
        for (maxSeen in oversizedMaxSeens) {
            val masked = maxSeen and mask
            for (cur in cursors) {
                val result = unsigned(clamp(cur, maxSeen))
                assertTrue(
                    "clamp($cur, $maxSeen)=$result 低于基线 $base",
                    result >= base,
                )
                assertEquals(
                    "clamp($cur, $maxSeen) 必须等于三者在无符号 32 位域内的最大值",
                    maxOf(unsigned(cur), masked, base),
                    result,
                )
            }
        }
    }
}
