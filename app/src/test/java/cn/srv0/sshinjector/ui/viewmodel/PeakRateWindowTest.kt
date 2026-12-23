package cn.srv0.sshinjector.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1s 峰值窗口归约 (S1) 的纯 JVM 用例。
 *
 * 时钟与计数器全部由用例显式传入 (elapsedRealtime 的单调毫秒 + 累计字节), 不依赖 Android
 * 框架、不 sleep。断言同时锚定 `MainViewModel.PEAK_RATE_WINDOW_MS` (1000) 与
 * `PEAK_RATE_MIN_SPAN_MS` (500) 的语义: 改动窗口/最短跨度/整数除法都会在这里变红。
 */
class PeakRateWindowTest {
    private val samples = ArrayDeque<LongArray>()

    /** 走生产同一个归约函数; [samples] 就是生产字段的同型窗口。 */
    private fun reduce(
        nowMs: Long,
        up: Long,
        down: Long,
        previous: PeakRateResult = PeakRateResult.ZERO,
    ): PeakRateResult = reducePeakRate(samples, nowMs, up, down, previous)

    @Test
    fun `empty window starts a baseline sample without a rate`() {
        val result = reduce(nowMs = 1_000L, up = 0L, down = 0L)
        assertEquals(PeakRateResult.ZERO, result)
        assertEquals(1, samples.size)
        assertEquals(1_000L, samples.first()[0])
    }

    @Test
    fun `single sample cannot produce a rate`() {
        val result = reduce(nowMs = 5_000L, up = 10_000L, down = 20_000L)
        // 只有一个样本时 span = 0, 任何字节数都不能除出速率
        assertEquals(PeakRateResult.ZERO, result)
        assertEquals(1, samples.size)
    }

    @Test
    fun `samples older than the one second window are pruned`() {
        reduce(nowMs = 0L, up = 0L, down = 0L)
        reduce(nowMs = 400L, up = 400L, down = 800L)
        reduce(nowMs = 800L, up = 800L, down = 1_600L)
        reduce(nowMs = 1_000L, up = 1_000L, down = 2_000L)
        // 恰好 1s 不算"更旧": now - first == 1000 时不裁剪
        assertEquals(4, samples.size)
        assertEquals(0L, samples.first()[0])

        reduce(nowMs = 1_001L, up = 1_001L, down = 2_001L)
        // 1001 - 0 > 1000 → 只裁掉 t=0; 1001 - 400 = 601 仍在窗口内
        assertEquals(4, samples.size)
        assertEquals(400L, samples.first()[0])
    }

    @Test
    fun `span below the minimum is suppressed`() {
        reduce(nowMs = 0L, up = 0L, down = 0L)
        val early = reduce(nowMs = 499L, up = 4_990L, down = 9_980L)
        // span 499ms < 500ms: 单帧突发放大不出峰值
        assertEquals(PeakRateResult.ZERO, early)

        val atMin = reduce(nowMs = 500L, up = 5_000L, down = 10_000L)
        // span = 500 → 5000 * 1000 / 500 = 10000 B/s; 下行 10000 * 1000 / 500 = 20000 B/s
        assertEquals(10_000L, atMin.peakUpBps)
        assertEquals(20_000L, atMin.peakDownBps)
    }

    @Test
    fun `rate averages over the whole window not the last frame`() {
        reduce(nowMs = 0L, up = 0L, down = 0L)
        reduce(nowMs = 900L, up = 900L, down = 1_800L)
        val result = reduce(nowMs = 1_000L, up = 1_000L, down = 2_000L)
        // 基线是最早样本 (t=0): 1000 * 1000 / 1000 = 1000 B/s。
        // 若误用上一帧 (t=900) 会得到 100 * 1000 / 100 = 10000 B/s。
        assertEquals(1_000L, result.peakUpBps)
        assertEquals(2_000L, result.peakDownBps)
    }

    @Test
    fun `integer division truncates like the original arithmetic`() {
        reduce(nowMs = 0L, up = 0L, down = 0L)
        val result = reduce(nowMs = 600L, up = 1_000L, down = 1_000L)
        // 1000 * 1000 / 600 = 1666 (截断, 不是四舍五入的 1667)
        assertEquals(1_666L, result.peakUpBps)
        assertEquals(1_666L, result.peakDownBps)
    }

    @Test
    fun `peak survives after its sample slides out of the window`() {
        reduce(nowMs = 0L, up = 0L, down = 0L)
        val burst = reduce(nowMs = 1_000L, up = 1_000L, down = 2_000L)
        assertEquals(1_000L, burst.peakUpBps)
        assertEquals(2_000L, burst.peakDownBps)

        // t=0 与 t=1000 都已滑出窗口: 窗口内速率归 0, 但会话峰值只增不减
        val idle = reduce(nowMs = 2_500L, up = 1_000L, down = 2_000L, previous = burst)
        assertEquals(1, samples.size)
        assertEquals(1_000L, idle.peakUpBps)
        assertEquals(2_000L, idle.peakDownBps)

        // 后续更小的窗口速率也不能把峰值压回去
        val small = reduce(nowMs = 3_000L, up = 1_100L, down = 2_100L, previous = idle)
        assertEquals(1_000L, small.peakUpBps)
        assertEquals(2_000L, small.peakDownBps)
    }

    @Test
    fun `counter rollback clears the window but keeps session peaks`() {
        val first = reduce(nowMs = 0L, up = 0L, down = 0L)
        val burst = reduce(nowMs = 600L, up = 600L, down = 1_200L, previous = first)
        assertEquals(1_000L, burst.peakUpBps)
        assertEquals(2_000L, burst.peakDownBps)
        assertEquals(2, samples.size)

        val rolledBack = reduce(nowMs = 700L, up = 100L, down = 200L, previous = burst)
        // 计数器回退 = 累计值被重置: 旧基线作废, 只剩本帧 (span = 0 → 不出新峰值)
        assertEquals(1, samples.size)
        assertEquals(700L, samples.first()[0])
        assertEquals(burst, rolledBack)
    }

    @Test
    fun `downlink rollback alone also clears the window`() {
        reduce(nowMs = 0L, up = 0L, down = 0L)
        val burst = reduce(nowMs = 600L, up = 600L, down = 1_200L)
        // 上行仍在增长, 但下行回退同样必须清窗 (两个计数器任一倒退都意味着旧基线不可信)
        val rolledBack = reduce(nowMs = 700L, up = 700L, down = 100L, previous = burst)
        assertEquals(1, samples.size)
        assertEquals(burst, rolledBack)
    }

    @Test
    fun `reset clears samples and peaks`() {
        reduce(nowMs = 0L, up = 0L, down = 0L)
        val burst = reduce(nowMs = 600L, up = 600L, down = 1_200L)
        assertTrue(burst.peakUpBps > 0L)
        assertTrue(samples.isNotEmpty())

        val cleared = resetPeakRateWindow(samples)
        assertTrue(samples.isEmpty())
        assertEquals(PeakRateResult.ZERO, cleared)

        // reset 之后即使过了很久、计数器很大, 也从新基线开始 (不会拿旧样本算速率)
        val fresh = reduce(nowMs = 60_000L, up = 1_000_000L, down = 2_000_000L, previous = cleared)
        assertEquals(PeakRateResult.ZERO, fresh)
        assertEquals(1, samples.size)
    }
}
