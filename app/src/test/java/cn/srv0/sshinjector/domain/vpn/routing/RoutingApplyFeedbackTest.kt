package cn.srv0.sshinjector.domain.vpn.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 P2-10: "文本没变"绝不能弹"已保存 (可撤销)" —— 撤销会是空操作。
 * 三个消费点 (统计页/日志页/规则页) 共用本决策。
 */
class RoutingApplyFeedbackTest {
    @Test
    fun `unchanged text gives neutral feedback without undo`() {
        val fb = RoutingApplyDecision.from(changed = false, enabled = true)
        assertEquals(RoutingApplyOutcome.UNCHANGED, fb.outcome)
        assertFalse(fb.canUndo)
    }

    @Test
    fun `unchanged text with multi-exit disabled is still unchanged and not undoable`() {
        // 多出口默认关闭 + 文本没变: 既没写盘, 也不能弹"已保存 (可撤销)"
        val fb = RoutingApplyDecision.from(changed = false, enabled = false)
        assertEquals(RoutingApplyOutcome.UNCHANGED, fb.outcome)
        assertFalse(fb.canUndo)
    }

    @Test
    fun `changed with multi-exit enabled is applied and undoable`() {
        val fb = RoutingApplyDecision.from(changed = true, enabled = true)
        assertEquals(RoutingApplyOutcome.APPLIED, fb.outcome)
        assertTrue(fb.canUndo)
    }

    @Test
    fun `changed while multi-exit disabled is saved but marked disabled`() {
        val fb = RoutingApplyDecision.from(changed = true, enabled = false)
        assertEquals(RoutingApplyOutcome.APPLIED_DISABLED, fb.outcome)
        assertTrue(fb.canUndo)
    }
}
