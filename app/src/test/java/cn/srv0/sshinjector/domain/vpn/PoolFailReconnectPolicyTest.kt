package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SSH 池失败重连的退避判定 (纯逻辑)。锁住四条边界: 首次失败立刻重连、窗口内补跑剩余时长、
 * 恰好到点即重连、时钟回拨不得导致风暴或无限等待。
 */
class PoolFailReconnectPolicyTest {
    private val backoff = 10_000L

    @Test
    fun `healthy pool is not applicable`() {
        assertEquals(
            PoolFailReconnectDecision.NotApplicable,
            decidePoolFailReconnect(
                poolFailed = false,
                canReconnect = true,
                nowMs = 1_000_000L,
                lastReconnectAtMs = 0L,
                backoffMs = backoff,
            ),
        )
    }

    @Test
    fun `gate closed is not applicable even when pool failed`() {
        assertEquals(
            PoolFailReconnectDecision.NotApplicable,
            decidePoolFailReconnect(
                poolFailed = true,
                canReconnect = false,
                nowMs = 1_000_000L,
                lastReconnectAtMs = 0L,
                backoffMs = backoff,
            ),
        )
    }

    @Test
    fun `first failure reconnects immediately`() {
        // lastReconnectAtMs == 0 = 本次会话还没重连过
        assertEquals(
            PoolFailReconnectDecision.ReconnectNow,
            decidePoolFailReconnect(
                poolFailed = true,
                canReconnect = true,
                nowMs = 1_700_000_000_000L,
                lastReconnectAtMs = 0L,
                backoffMs = backoff,
            ),
        )
    }

    @Test
    fun `inside the window retries for the remaining time`() {
        assertEquals(
            PoolFailReconnectDecision.RetryIn(4_000L),
            decidePoolFailReconnect(
                poolFailed = true,
                canReconnect = true,
                nowMs = 106_000L,
                lastReconnectAtMs = 100_000L,
                backoffMs = backoff,
            ),
        )
    }

    @Test
    fun `one millisecond before the window still retries`() {
        assertEquals(
            PoolFailReconnectDecision.RetryIn(1L),
            decidePoolFailReconnect(
                poolFailed = true,
                canReconnect = true,
                nowMs = 109_999L,
                lastReconnectAtMs = 100_000L,
                backoffMs = backoff,
            ),
        )
    }

    @Test
    fun `exactly at the window reconnects now`() {
        assertEquals(
            PoolFailReconnectDecision.ReconnectNow,
            decidePoolFailReconnect(
                poolFailed = true,
                canReconnect = true,
                nowMs = 110_000L,
                lastReconnectAtMs = 100_000L,
                backoffMs = backoff,
            ),
        )
    }

    @Test
    fun `clock moved backwards waits a full window instead of storming`() {
        // NTP/手动改时间: now < lastReconnectAt。elapsed 按 0 处理 → 再等一个完整窗口,
        // 既不会立刻重连造成风暴, 也不会把窗口推到很久以后。
        assertEquals(
            PoolFailReconnectDecision.RetryIn(backoff),
            decidePoolFailReconnect(
                poolFailed = true,
                canReconnect = true,
                nowMs = 90_000L,
                lastReconnectAtMs = 100_000L,
                backoffMs = backoff,
            ),
        )
    }

    @Test
    fun `non positive backoff never produces a zero delay`() {
        // 防御性: backoff <= 0 视为不设窗口, 直接重连 (RetryIn(0) 会让补跑协程立刻空转)
        for (zeroOrNegative in listOf(0L, -1L)) {
            assertEquals(
                PoolFailReconnectDecision.ReconnectNow,
                decidePoolFailReconnect(
                    poolFailed = true,
                    canReconnect = true,
                    nowMs = 100_000L,
                    lastReconnectAtMs = 100_000L,
                    backoffMs = zeroOrNegative,
                ),
            )
        }
    }

    @Test
    fun `retry delay is always positive and never exceeds the window`() {
        var last = 100_000L
        for (elapsed in 0L until backoff) {
            val decision =
                decidePoolFailReconnect(
                    poolFailed = true,
                    canReconnect = true,
                    nowMs = last + elapsed,
                    lastReconnectAtMs = last,
                    backoffMs = backoff,
                )
            assertTrue("$elapsed 的决策必须仍是 RetryIn", decision is PoolFailReconnectDecision.RetryIn)
            val delay = (decision as PoolFailReconnectDecision.RetryIn).delayMs
            assertTrue("delay 必须 > 0, 实际 $delay", delay > 0L)
            assertTrue("delay 不得超过窗口, 实际 $delay", delay <= backoff)
        }
    }
}
