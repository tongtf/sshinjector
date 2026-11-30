package cn.srv0.sshinjector.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** 建连早期失败必须发布终态, 否则 UI 永远停在 Connecting。 */
class ConnectFailureStateTest {
    @Test
    fun `failure clears stage and records the failed step`() {
        val base =
            VpnState(
                status = VpnState.VpnStatus.Connecting,
                connectStage = ConnectStage.TUN,
            )
        val next = connectFailureState(base, HealthStep.TUN)
        assertEquals(VpnState.VpnStatus.Failed, next.status)
        assertEquals(HealthStep.TUN, next.failedStep)
        assertNull(next.connectStage)
        // 上一会话的 verified=true 不得漏进新的失败帧 (否则 UI 会显示"已连接/已验证")
        assertFalse(next.verified)
    }

    @Test
    fun `failure without a step still terminates`() {
        val base = VpnState(status = VpnState.VpnStatus.Connecting, verified = true)
        val next = connectFailureState(base, null)
        assertEquals(VpnState.VpnStatus.Failed, next.status)
        assertNull(next.failedStep)
        assertNull(next.connectStage)
        assertFalse("verified 必须显式清零, 不能继承上一次会话", next.verified)
    }
}
