package cn.srv0.sshinjector.data.remote.ssh

/**
 * UI 层对一次首次信任确认的答案 (替代裸 `Boolean`)。
 *
 * 三态区分的不是"是否放行" (后两者同样 fail closed), 而是**失败归因**:
 * - [APPROVED]: 用户明确点了「信任并连接」, 调用方可以落盘并继续 KEX;
 * - [REJECTED]: 用户明确点了「取消连接」。断开路径的收尾也用它: 协调器那组已被
 *   [HostKeyTrustCoordinator.cancelAll] 标记为 [HostKeyTrustOutcome.Cancelled], 首次完成者胜,
 *   该答案不会再被采用;
 * - [UI_UNAVAILABLE]: 根本没问到用户 —— UI 不可见 ([HostKeyTrustGate.setUiAvailable]`(false)`)、
 *   排队中的请求随代际作废、提示被清掉, 或协调器压根没有 UI 实现。
 *
 * 映射 (见 [HostKeyTrustCoordinator]): [APPROVED] → [HostKeyTrustOutcome.Approved];
 * [REJECTED] → `Rejected(USER)`; [UI_UNAVAILABLE] → `Rejected(UI_UNAVAILABLE)`; 超时 (null) →
 * `Rejected(TIMEOUT)`。
 */
enum class HostKeyTrustAnswer {
    APPROVED,
    REJECTED,
    UI_UNAVAILABLE,
}
