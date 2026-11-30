package cn.srv0.sshinjector.domain.vpn.routing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 P1-8: 多出口"本次会话开始时"是否启用, 不能中途打开就立刻改变 DNS 提升。
 *
 * 中途打开时附加出口要下次连接才启动, 提前提升成假 IP 会把域名拉进 TUN 却找不到出口
 * (failover=off 时直接 RST)。
 */
class ExitPromotionSessionGateTest {
    private val enabledSnapshot =
        RoutingSnapshot(
            enabled = true,
            table = RoutingTable.fromText("example.com -> jz", setOf("jz")),
        )

    @Test
    fun `session started with multi-exit off never promotes even if store is enabled later`() {
        assertFalse(
            DomainExitPromotion.shouldPromoteInSession(
                sessionMultiExitEnabled = false,
                snapshot = enabledSnapshot,
                domain = "example.com",
            ),
        )
    }

    @Test
    fun `session started with multi-exit on promotes matching domains`() {
        assertTrue(
            DomainExitPromotion.shouldPromoteInSession(
                sessionMultiExitEnabled = true,
                snapshot = enabledSnapshot,
                domain = "example.com",
            ),
        )
    }

    @Test
    fun `session gate does not bypass the rule check`() {
        assertFalse(
            DomainExitPromotion.shouldPromoteInSession(
                sessionMultiExitEnabled = true,
                snapshot = enabledSnapshot,
                domain = "other.com",
            ),
        )
    }
}
