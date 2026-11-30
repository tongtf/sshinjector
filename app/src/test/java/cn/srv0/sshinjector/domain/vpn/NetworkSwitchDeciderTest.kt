package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 物理网络切换判定 (2026-11-30 回归): "打开 Wi-Fi、蜂窝仍在" 只有新增事件, 必须触发重连。
 *
 * 旧实现用 `activeNetwork.networkHandle` 过滤, 而 VPN 起来后 activeNetwork 就是 TUN ——
 * 于是这类事件永远被丢掉 (切 Wi-Fi 不重连)。这里锁死"只看 (id, 事件类型) 去重"的语义。
 */
class NetworkSwitchDeciderTest {
    @Test
    fun `wifi appearing while cellular stays triggers`() {
        val decider = NetworkSwitchDecider()
        decider.reset(id = 100L) // 注册时预置当前蜂窝
        assertTrue("新增 Wi-Fi 是切换, 必须触发", decider.shouldTrigger(id = 200L, isLost = false))
    }

    @Test
    fun `duplicate event is suppressed`() {
        val decider = NetworkSwitchDecider()
        decider.reset(100L)
        assertTrue(decider.shouldTrigger(200L, false))
        assertFalse("同一网络的重复 onAvailable/onCapabilitiesChanged 不重复触发", decider.shouldTrigger(200L, false))
    }

    @Test
    fun `lost after available triggers`() {
        val decider = NetworkSwitchDecider()
        decider.reset(100L)
        assertTrue(decider.shouldTrigger(200L, false))
        assertTrue("同一网络从可用变断开会触发 (改变的是事件类型)", decider.shouldTrigger(200L, true))
        assertFalse(decider.shouldTrigger(200L, true))
    }

    @Test
    fun `reset suppresses the registration echo`() {
        val decider = NetworkSwitchDecider()
        decider.reset(200L)
        assertFalse("注册回调时对已存在网络的 onAvailable 应被预置抑制", decider.shouldTrigger(200L, false))
    }

    @Test
    fun `invalid network id never triggers`() {
        val decider = NetworkSwitchDecider()
        assertFalse(decider.shouldTrigger(-1L, false))
        assertFalse(decider.shouldTrigger(0L, true))
    }

    @Test
    fun `snapshot reflects last event`() {
        val decider = NetworkSwitchDecider()
        decider.shouldTrigger(300L, true)
        assertEquals(300L to true, decider.snapshot())
    }
}
