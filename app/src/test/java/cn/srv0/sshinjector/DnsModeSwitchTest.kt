package cn.srv0.sshinjector

import cn.srv0.sshinjector.ui.viewmodel.nextDnsMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 连接模式切换循环逻辑的单元测试
 */
class DnsModeSwitchTest {
    @Test
    fun `nextDnsMode cycles through all four modes`() {
        assertEquals(1, nextDnsMode(0)) // REMOTE -> SYSTEM
        assertEquals(2, nextDnsMode(1)) // SYSTEM -> WHITELIST
        assertEquals(3, nextDnsMode(2)) // WHITELIST -> DOMAIN_SPLIT
        assertEquals(0, nextDnsMode(3)) // DOMAIN_SPLIT -> REMOTE (wrap)
    }
}
