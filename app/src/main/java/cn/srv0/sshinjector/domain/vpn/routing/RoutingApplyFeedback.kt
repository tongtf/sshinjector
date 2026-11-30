package cn.srv0.sshinjector.domain.vpn.routing

/** 一次"应用出口规则"的结果分类 (UI 文案与撤销按钮的唯一判据)。 */
enum class RoutingApplyOutcome {
    /** 文本已变化且多出口已启用 → "已保存, 可撤销"。 */
    APPLIED,

    /** 文本已变化但多出口未启用 → "已保存, 连接后生效"。 */
    APPLIED_DISABLED,

    /** 文本没有任何变化 (已指向同一出口 / 非法目标被原样返回) → 中性提示, **不置撤销**。 */
    UNCHANGED,
}

data class RoutingApplyFeedback(
    val outcome: RoutingApplyOutcome,
    val canUndo: Boolean,
)

/**
 * 应用结果的**纯决策** (2026-11-30 审计 P2-10)。
 *
 * 旧实现三个消费点各自 `if (!result.changed)` 判断, 漏一处就会对"没写"弹"已保存 (可撤销)",
 * 撤销按钮点下去是空操作。收敛成一处后由 `RoutingApplyFeedbackTest` 锁死。
 */
object RoutingApplyDecision {
    fun from(
        changed: Boolean,
        enabled: Boolean,
    ): RoutingApplyFeedback =
        when {
            !changed -> RoutingApplyFeedback(RoutingApplyOutcome.UNCHANGED, canUndo = false)
            enabled -> RoutingApplyFeedback(RoutingApplyOutcome.APPLIED, canUndo = true)
            else -> RoutingApplyFeedback(RoutingApplyOutcome.APPLIED_DISABLED, canUndo = true)
        }
}
