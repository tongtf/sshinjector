package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.vpn.NetworkReconnectPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网络事件顺序语义 (审计 P1-6): **闸门在去重之前** —— 被闸掉的事件不消费
 * [NetworkSwitchDecider] 状态, 所以同一网络的下一个事件仍能触发重连 (Failed 恢复的唯一
 * 自动路径依赖这一点)。其余规则: 同一网络同类型事件去重; 丢失且仍有其它 VALIDATED 网络 →
 * 500ms, 其余 → 2s; 非法 id 不触发也不消费状态。
 */
class NetworkReconnectPolicyTest {
    private val policy = NetworkReconnectPolicy()

    @Test
    fun `gate rejection does not consume dedupe state`() {
        // 第一次事件到达时闸门拒绝 (例如重连在途 / Connecting)
        assertEquals(
            Decision.Suppressed,
            policy.onEvent(canReconnect = false, isLost = false, hasOtherValidated = false, id = 200L),
        )
        assertEquals("闸门拒绝不得推进去重键", -1L to false, policy.snapshot())

        // 闸门放开后, 同一网络同一事件类型必须仍被当成"新事件" → Schedule
        assertEquals(
            Decision.Schedule(NetworkReconnectPolicy.RECONNECT_DEBOUNCE_MS),
            policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = false, id = 200L),
        )
    }

    @Test
    fun `gate rejection on lost still allows the following available event to schedule`() {
        // 旧网络掉线时闸门拒绝 (典型: 正在重连) —— 不消费状态
        assertEquals(
            Decision.Suppressed,
            policy.onEvent(canReconnect = false, isLost = true, hasOtherValidated = false, id = 100L),
        )
        // 新网络可用 (Failed 状态经 allowFailed 闸门放行) 必须能重新排重连
        assertEquals(
            Decision.Schedule(NetworkReconnectPolicy.RECONNECT_DEBOUNCE_MS),
            policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = true, id = 300L),
        )
    }

    @Test
    fun `duplicate event is Duplicate and does not reschedule`() {
        assertEquals(
            Decision.Schedule(NetworkReconnectPolicy.RECONNECT_DEBOUNCE_MS),
            policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = false, id = 200L),
        )
        assertEquals(
            Decision.Duplicate,
            policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = false, id = 200L),
        )
        assertEquals("去重键仍是第一次的事件", 200L to false, policy.snapshot())
    }

    @Test
    fun `lost after available is a new event`() {
        policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = true, id = 200L)
        assertEquals(
            Decision.Schedule(NetworkReconnectPolicy.LOST_RECONNECT_DELAY_MS),
            policy.onEvent(canReconnect = true, isLost = true, hasOtherValidated = true, id = 200L),
        )
        // 同 (id, lost) 的重复 onLost 不再触发
        assertEquals(
            Decision.Duplicate,
            policy.onEvent(canReconnect = true, isLost = true, hasOtherValidated = true, id = 200L),
        )
    }

    @Test
    fun `lost with another validated network schedules fast reconnect`() {
        assertEquals(
            Decision.Schedule(500L),
            policy.onEvent(canReconnect = true, isLost = true, hasOtherValidated = true, id = 100L),
        )
    }

    @Test
    fun `lost without other validated network waits for the new default network`() {
        assertEquals(
            Decision.Schedule(2000L),
            policy.onEvent(canReconnect = true, isLost = true, hasOtherValidated = false, id = 100L),
        )
    }

    @Test
    fun `available event always uses the debounce delay`() {
        assertEquals(
            Decision.Schedule(2000L),
            policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = true, id = 300L),
        )
        assertEquals(
            Decision.Schedule(2000L),
            policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = false, id = 400L),
        )
    }

    @Test
    fun `invalid network id is suppressed and does not consume state`() {
        assertEquals(
            Decision.Suppressed,
            policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = false, id = -1L),
        )
        assertEquals(
            Decision.Suppressed,
            policy.onEvent(canReconnect = true, isLost = true, hasOtherValidated = false, id = 0L),
        )
        assertEquals(-1L to false, policy.snapshot())
        // 非法 id 之后, 合法网络照常触发
        assertTrue(
            policy.onEvent(canReconnect = true, isLost = false, hasOtherValidated = false, id = 500L) is
                Decision.Schedule,
        )
    }

    @Test
    fun `reset suppresses the registration echo`() {
        val injected = NetworkReconnectPolicy()
        injected.reset(200L)
        assertEquals(
            Decision.Duplicate,
            injected.onEvent(canReconnect = true, isLost = false, hasOtherValidated = false, id = 200L),
        )
    }

    @Test
    fun `reset accepts an injected decider so the policy owns dedupe state`() {
        val decider = NetworkSwitchDecider()
        val injected = NetworkReconnectPolicy(decider)
        decider.reset(100L)
        assertEquals(
            Decision.Schedule(NetworkReconnectPolicy.LOST_RECONNECT_DELAY_MS),
            injected.onEvent(canReconnect = true, isLost = true, hasOtherValidated = true, id = 200L),
        )
        assertEquals(200L to true, decider.snapshot())
    }
}
