package cn.srv0.sshinjector.domain.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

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
 * - `CancellationException` → 记录**第一个**, 剩余步骤照常执行, 最后原样上抛 (取消不是
 *   "清理失败", 不能被吞掉); 清理链整体跑在 [NonCancellable] 内, 否则中途取消会跳过
 *   停隧道/清预算/关流, 留下隧道与文件流泄漏;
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
        var firstCancellation: CancellationException? = null
        // 清理链必须跑完: 任一步的取消只记录下来, 后续步骤照常执行, 最后再原样上抛。
        // 这条链是断开/强制断开的兜底路径, 中途跳出会留下隧道与流泄漏。
        withContext(NonCancellable) {
            // 注意不能用 `first ?: step(...)`: Elvis 会短路, 第一个取消之后的步骤根本不会执行。
            suspend fun runStep(
                name: String,
                block: suspend () -> Unit,
            ) {
                val ce = step(name, block)
                if (firstCancellation == null && ce != null) firstCancellation = ce
            }
            // 快照要在 resetTcpState (清 TCP 计数) / stopTunnels / closeTunWriter **之前**取样,
            // 否则拿到的是空壳; 放在 resetDnsSession 之前还能保留 DNS 缓存/在途查询的占用。
            runStep(STEP_EMIT_SNAPSHOT) { emitSnapshot() }
            runStep(STEP_RESET_DNS) { resetDnsSession() }
            runStep(STEP_RESET_TCP) { resetTcpState() }
            // 先落一次盘: resetTcpState 已经把本会话连接逐条 recordClose 进内存,
            // 而 stopTunnels 可能挂住 (SSH 关闭要等通道), 不能把落盘押在它之后。
            runStep(STEP_FLUSH_BEFORE) { flushUsage() }
            runStep(STEP_STOP_TUNNELS) { stopTunnels() }
            runStep(STEP_CLEAR_BUDGET) { clearBudgetAndRouting() }
            runStep(STEP_CLOSE_STREAMS) { closeStreams() }
            // stopTunnels 期间仍可能有连接走 onClosed 记用量; 再刷一次, 保证 <30s 会话不丢。
            runStep(STEP_FLUSH_AFTER) { flushUsage() }
        }
        firstCancellation?.let { throw it }
    }

    /** @return 本步骤抛出的第一个 [CancellationException] (供 [run] 在清理结束后上抛)。 */
    private suspend fun step(
        name: String,
        block: suspend () -> Unit,
    ): CancellationException? =
        try {
            block()
            null
        } catch (e: CancellationException) {
            e
        } catch (e: Exception) {
            onStepError(name, e)
            null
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
