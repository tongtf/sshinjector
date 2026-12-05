package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 往返探活失败归因的边界。
 *
 * 最贵的一条: **秒级 `channel is not opened.` 必须是 UNAVAILABLE, 不是黑洞** —— 加固服务器
 * 禁用 exec 是常态, 误判成 FAILED 会置 suspect, 再叠一次正常的目标层失败就触发整池重建。
 * 其余是 2.5s 阈值边界 (生产等不起, 只能靠显式 elapsedMs 钉住) 与 timeout 文案。
 */
class RoundTripProbeTest {
    private val slow = 2_500L

    @Test
    fun `elapsed exactly at the threshold is a black hole`() {
        assertTrue(RoundTripProbe.isBlackHole(slow, message = null, slowFailMs = slow))
    }

    @Test
    fun `just below the threshold without a timeout message is not a black hole`() {
        assertFalse(RoundTripProbe.isBlackHole(slow - 1, message = null, slowFailMs = slow))
    }

    @Test
    fun `fast channel-open failure is exec unavailable not a black hole`() {
        assertFalse(
            "秒级 exec 被拒是加固服务器的常态, 误判会引爆整池重建",
            RoundTripProbe.isBlackHole(
                elapsedMs = 124L,
                message = "channel is not opened.",
                slowFailMs = slow,
            ),
        )
    }

    @Test
    fun `timeout message is a black hole even when fast`() {
        for (message in listOf("timeout", "Timeout", "connection TIMEOUT while opening", "read timeout")) {
            assertTrue(
                "明确超时必须归黑洞: $message",
                RoundTripProbe.isBlackHole(elapsedMs = 10L, message = message, slowFailMs = slow),
            )
        }
    }

    @Test
    fun `slow failure with a non-timeout message is still a black hole`() {
        assertTrue(
            RoundTripProbe.isBlackHole(
                elapsedMs = slow + 1,
                message = "session is down",
                slowFailMs = slow,
            ),
        )
    }

    @Test
    fun `custom threshold is honored`() {
        assertTrue("阈值参数必须生效", RoundTripProbe.isBlackHole(100L, message = null, slowFailMs = 100L))
        assertFalse(RoundTripProbe.isBlackHole(99L, message = null, slowFailMs = 100L))
    }
}
