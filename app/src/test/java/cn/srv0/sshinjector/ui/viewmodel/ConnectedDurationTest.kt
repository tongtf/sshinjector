package cn.srv0.sshinjector.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 已连接时长锚点 (S2) 的纯 JVM 用例。
 *
 * wall clock 与 elapsedRealtime 全部由用例显式传入, 不依赖 Android 框架、不 sleep。锁死三条
 * 不变量: 首次观测按 wall 差值对齐一次 / 之后只吃 elapsed 增量 (系统时间回拨或前跳都不影响) /
 * 结果单调且夹到 >= 0。
 */
class ConnectedDurationTest {
    /** 真实量级的会话 wall 起点 (2023-11), 顺便暴露毫秒/秒或 32 位截断这类低级错误。 */
    private val sessionStart = 1_700_000_000_000L

    private fun observe(
        nowWallMs: Long,
        nowElapsedMs: Long,
        anchor: DurationAnchor,
        startWallMs: Long = sessionStart,
    ): ConnectedDurationResult = connectedDuration(startWallMs, nowWallMs, nowElapsedMs, anchor)

    @Test
    fun `first observation aligns the elapsed anchor to the wall delta`() {
        val result = observe(nowWallMs = sessionStart + 5_000L, nowElapsedMs = 90_000L, anchor = DurationAnchor())

        assertEquals(5_000L, result.durationMs)
        // 已连接 5s, 所以 elapsed 基线 = 当前 elapsed - 5s
        assertEquals(DurationAnchor(sessionStart, 85_000L), result.anchor)
    }

    @Test
    fun `subsequent observations use only the elapsed delta`() {
        val first = observe(nowWallMs = sessionStart + 5_000L, nowElapsedMs = 90_000L, anchor = DurationAnchor())

        // wall 原地不动, elapsed 前进 1s: 时长必须跟着 elapsed 走
        val second = observe(nowWallMs = sessionStart + 5_000L, nowElapsedMs = 91_000L, anchor = first.anchor)

        assertEquals(6_000L, second.durationMs)
        assertEquals(first.anchor, second.anchor)
    }

    @Test
    fun `wall clock rollback does not rewind the duration`() {
        val first = observe(nowWallMs = sessionStart + 10_000L, nowElapsedMs = 50_000L, anchor = DurationAnchor())
        assertEquals(10_000L, first.durationMs)

        // 系统时间被回拨一小时, elapsed 只前进 2s
        val rolledBack =
            observe(
                nowWallMs = sessionStart + 10_000L - 3_600_000L,
                nowElapsedMs = 52_000L,
                anchor = first.anchor,
            )

        assertEquals(12_000L, rolledBack.durationMs)
        assertEquals(first.anchor, rolledBack.anchor)
    }

    @Test
    fun `wall clock forward jump does not fast-forward the duration`() {
        val first = observe(nowWallMs = sessionStart + 10_000L, nowElapsedMs = 50_000L, anchor = DurationAnchor())

        // 系统时间前跳一天, elapsed 只前进 2s
        val jumped =
            observe(
                nowWallMs = sessionStart + 10_000L + 86_400_000L,
                nowElapsedMs = 52_000L,
                anchor = first.anchor,
            )

        assertEquals(12_000L, jumped.durationMs)
        assertEquals(first.anchor, jumped.anchor)
    }

    @Test
    fun `a new session start realigns from its own wall clock`() {
        val first = observe(nowWallMs = sessionStart + 10_000L, nowElapsedMs = 50_000L, anchor = DurationAnchor())

        val nextStart = sessionStart + 1_000_000L
        val switched =
            observe(
                nowWallMs = nextStart + 2_000L,
                nowElapsedMs = 60_000L,
                anchor = first.anchor,
                startWallMs = nextStart,
            )

        // 新会话按自己的 wall 差值对齐, 不复用上一会话的锚点
        assertEquals(2_000L, switched.durationMs)
        assertEquals(DurationAnchor(nextStart, 58_000L), switched.anchor)

        // 对齐之后同样只吃 elapsed
        val later =
            observe(
                nowWallMs = nextStart - 999_999L,
                nowElapsedMs = 61_500L,
                anchor = switched.anchor,
                startWallMs = nextStart,
            )
        assertEquals(3_500L, later.durationMs)
    }

    @Test
    fun `zero start keeps legacy semantics and does not poison the next session`() {
        // 0 既是"未对齐"哨兵也是合法 wall 值: 旧实现用 `!=` 比较, 所以 start=0 且锚点仍是
        // 初值时不会重对齐, 直接返回 elapsed 原始值。生产里 stats.startTime 恒为真实 Date,
        // 这里锁的是"抽取前后逐位相同", 不表示这是理想的 UI 语义。
        val zero =
            connectedDuration(
                sessionStartWallMs = 0L,
                nowWallMs = 1_700_000_000_000L,
                nowElapsedMs = 12_345L,
                anchor = DurationAnchor(),
            )
        assertEquals(DurationAnchor(), zero.anchor)
        assertEquals(12_345L, zero.durationMs)

        // 锚点没有被 0 号会话污染: 下一个真实会话照常按 wall 对齐
        val real = connectedDuration(sessionStart, sessionStart + 1_000L, 20_000L, zero.anchor)
        assertEquals(1_000L, real.durationMs)
        assertEquals(DurationAnchor(sessionStart, 19_000L), real.anchor)
    }

    @Test
    fun `session start in the future clamps the aligned duration to zero`() {
        // wall 比会话起点还早 (时钟错乱): 已过时长夹到 0, 不得为负
        val result = observe(nowWallMs = sessionStart - 30_000L, nowElapsedMs = 7_000L, anchor = DurationAnchor())

        assertEquals(0L, result.durationMs)
        assertEquals(DurationAnchor(sessionStart, 7_000L), result.anchor)
    }

    @Test
    fun `elapsed clock behind the anchor clamps to zero`() {
        // elapsedRealtime 正常不会回退; 真回退了也不能把负数发布给 UI
        val result =
            connectedDuration(
                sessionStartWallMs = sessionStart,
                nowWallMs = sessionStart + 5_000L,
                nowElapsedMs = 1_000L,
                anchor = DurationAnchor(sessionStart, 9_000L),
            )

        assertEquals(0L, result.durationMs)
        assertEquals(DurationAnchor(sessionStart, 9_000L), result.anchor)
    }

    @Test
    fun `duration stays monotonic across jittery wall clocks`() {
        var anchor = DurationAnchor()
        var elapsed = 1_000_000L
        var wall = sessionStart + 42_000L
        var previous = -1L

        repeat(1_000) { tick ->
            elapsed += 1_000L
            if (tick > 0) {
                // 确定性的时钟抖动: 每 3 个 tick 依次 -1h / +1h / 不动
                wall += (tick % 3 - 1) * 3_600_000L
            }
            val result = connectedDuration(sessionStart, wall, elapsed, anchor)
            anchor = result.anchor
            if (previous >= 0L) {
                // 每个 tick 的 elapsed 都恰好 +1s, wall 怎么跳都不允许影响步长
                assertEquals(previous + 1_000L, result.durationMs)
            }
            assertTrue("tick $tick: ${result.durationMs} < $previous", result.durationMs >= previous)
            previous = result.durationMs
        }

        // 首观测对齐 42s, 之后 999 个 tick 各 +1s
        assertEquals(42_000L + 999_000L, previous)
    }
}
