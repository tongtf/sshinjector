package cn.srv0.sshinjector.domain.vpn

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * 分阶段健康计数 (2026-11-30 覆盖补全; 此前无直接单测)。
 *
 * 这些计数是 `StageHealthEvaluator` 的唯一输入: TUN 写失败 / DNS 错误 / 转发未建立
 * 任何一项漏记或串记, 15s 窗口的降级归因就会指向错误阶段。
 */
class StageCountersTest {
    @Before
    fun setUp() {
        StageCounters.reset()
    }

    @After
    fun tearDown() {
        StageCounters.reset()
    }

    @Test
    fun `tun write success and failure are counted separately`() {
        StageCounters.onTunWrite(true)
        StageCounters.onTunWrite(true)
        StageCounters.onTunWrite(false)

        val s = StageCounters.snapshot(packetLoopActive = true, dnsQueries = 0)
        assertEquals(2L, s.tunWritesOk)
        assertEquals(1L, s.tunWritesFailed)
    }

    @Test
    fun `dns delivery errors and forward attempts are independent counters`() {
        StageCounters.onDnsDelivered()
        StageCounters.onDnsError()
        StageCounters.onDnsError()
        StageCounters.onForwardAttempt()
        StageCounters.onForwardAttempt()
        StageCounters.onForwardEstablished()

        val s = StageCounters.snapshot(packetLoopActive = true, dnsQueries = 3)
        assertEquals(1L, s.dnsDelivered)
        assertEquals(2L, s.dnsErrors)
        assertEquals(3L, s.dnsQueries)
        assertEquals(2L, s.forwardAttempts)
        assertEquals(1L, s.forwardEstablished)
    }

    @Test
    fun `reset zeroes every counter so a new session does not inherit the old one`() {
        StageCounters.onTunWrite(false)
        StageCounters.onDnsError()
        StageCounters.onForwardAttempt()
        StageCounters.onForwardEstablished()
        StageCounters.onDnsDelivered()

        StageCounters.reset()

        val s = StageCounters.snapshot(packetLoopActive = false, dnsQueries = 0)
        assertEquals(0L, s.tunWritesOk)
        assertEquals(0L, s.tunWritesFailed)
        assertEquals(0L, s.dnsDelivered)
        assertEquals(0L, s.dnsErrors)
        assertEquals(0L, s.forwardAttempts)
        assertEquals(0L, s.forwardEstablished)
    }
}
