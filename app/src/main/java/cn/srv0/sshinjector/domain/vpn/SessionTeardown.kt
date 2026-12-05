package cn.srv0.sshinjector.domain.vpn

import kotlinx.coroutines.CancellationException

/**
 * 会话清理的**有序核心步骤** —— `VpnController.disconnect()` 与 `forceReset()` 共用同一份。
 *
 * 为什么必须共用: `forceReset()` 是"断开卡在 Disconnecting 超 3s"的兜底路径, 它绕过了
 * `disconnect()` 的整条链。历史上两条路径各自维护清理段, 已经漂移过一次
 * (`forceReset` 漏掉用量落盘/快照前的取样顺序), 表现为"强制断开后本会话用量丢失、
 * 导出日志里没有结论"。把顺序与"单步失败不跳过后续步骤"的语义收敛到这里后,
 * 新增/调整清理步骤只有一处要改, 且顺序本身可以被 JVM 单测钉住。
 *
 * 语义:
 * - 任一步抛 `Exception` → 记 [onStepError] 并**继续**执行后续步骤 (清理链不能中途放弃);
 * - `CancellationException` 原样上抛 (取消不是"清理失败", 不能被吞掉);
 * - 每个步骤之间无隐式依赖, 顺序只表达"取样 → 作废 → 落盘 → 拆隧道 → 关流 → 再落盘"。
 */
internal class SessionTeardown(
    private val emitSnapshot: () -> Unit,
    private val resetDnsSession: () -> Unit,
    private val resetTcpState: () -> Unit,
    private val flushUsage: suspend () -> Unit,
    private val stopTunnels: suspend () -> Unit,
    private val clearBudgetAndRouting: suspend () -> Unit,
    private val closeStreams: () -> Unit,
    private val onStepError: (step: String, error: Throwable) -> Unit,
) {
    suspend fun run() {
        // 快照要在 resetTcpState (清 TCP 计数) / stopTunnels / closeTunWriter **之前**取样,
        // 否则拿到的是空壳; 放在 resetDnsSession 之前还能保留 DNS 缓存/在途查询的占用。
        step(STEP_EMIT_SNAPSHOT) { emitSnapshot() }
        step(STEP_RESET_DNS) { resetDnsSession() }
        step(STEP_RESET_TCP) { resetTcpState() }
        // 先落一次盘: resetTcpState 已经把本会话连接逐条 recordClose 进内存,
        // 而 stopTunnels 可能挂住 (SSH 关闭要等通道), 不能把落盘押在它之后。
        step(STEP_FLUSH_BEFORE) { flushUsage() }
        step(STEP_STOP_TUNNELS) { stopTunnels() }
        step(STEP_CLEAR_BUDGET) { clearBudgetAndRouting() }
        step(STEP_CLOSE_STREAMS) { closeStreams() }
        // stopTunnels 期间仍可能有连接走 onClosed 记用量; 再刷一次, 保证 <30s 会话不丢。
        step(STEP_FLUSH_AFTER) { flushUsage() }
    }

    private suspend fun step(
        name: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onStepError(name, e)
        }
    }

    companion object {
        const val STEP_EMIT_SNAPSHOT = "emitSnapshot"
        const val STEP_RESET_DNS = "resetDnsSession"
        const val STEP_RESET_TCP = "resetTcpState"
        const val STEP_FLUSH_BEFORE = "flushUsageBefore"
        const val STEP_STOP_TUNNELS = "stopTunnels"
        const val STEP_CLEAR_BUDGET = "clearBudgetAndRouting"
        const val STEP_CLOSE_STREAMS = "closeStreams"
        const val STEP_FLUSH_AFTER = "flushUsageAfter"
    }
}
