package cn.srv0.sshinjector.domain.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `disconnect()` 与 `forceReset()` 共用的清理顺序。
 *
 * 这些用例锁的是**编排语义**而不是具体实现: 任一步失败不得跳过后续步骤 (否则清理链卡在中途,
 * 从"断开慢"变成"断不开"); `CancellationException` 必须原样上抛 (取消不是清理失败);
 * 用量落盘必须在拆隧道之前和之后各一次 (前一次保证 <30s 会话不因 stopAll 挂住而丢, 后一次
 * 收 stopAll 期间 onClosed 记下的用量)。
 */
class SessionTeardownTest {
    private fun teardown(
        events: MutableList<String>,
        onStepError: (String, Throwable) -> Unit = { step, _ -> events += "error:$step" },
        onStopTunnels: suspend () -> Unit = {},
    ) = SessionTeardown(
        emitSnapshot = { events += SessionTeardown.STEP_EMIT_SNAPSHOT },
        resetDnsSession = { events += SessionTeardown.STEP_RESET_DNS },
        resetTcpState = { events += SessionTeardown.STEP_RESET_TCP },
        flushUsage = { events += "flush" },
        stopTunnels = {
            events += SessionTeardown.STEP_STOP_TUNNELS
            onStopTunnels()
        },
        clearBudgetAndRouting = { events += SessionTeardown.STEP_CLEAR_BUDGET },
        closeStreams = { events += SessionTeardown.STEP_CLOSE_STREAMS },
        onStepError = onStepError,
    )

    @Test
    fun `runs every step in the documented order`() =
        runBlocking {
            val events = mutableListOf<String>()
            teardown(events).run()
            assertEquals(
                listOf(
                    SessionTeardown.STEP_EMIT_SNAPSHOT,
                    SessionTeardown.STEP_RESET_DNS,
                    SessionTeardown.STEP_RESET_TCP,
                    "flush",
                    SessionTeardown.STEP_STOP_TUNNELS,
                    SessionTeardown.STEP_CLEAR_BUDGET,
                    SessionTeardown.STEP_CLOSE_STREAMS,
                    "flush",
                ),
                events,
            )
        }

    @Test
    fun `a throwing step does not skip later steps`() =
        runBlocking {
            val events = mutableListOf<String>()
            teardown(events, onStopTunnels = { throw IllegalStateException("sshd unreachable") }).run()
            // 后续步骤 (清预算/关流/再落盘) 必须全部执行
            assertEquals(
                listOf(
                    SessionTeardown.STEP_EMIT_SNAPSHOT,
                    SessionTeardown.STEP_RESET_DNS,
                    SessionTeardown.STEP_RESET_TCP,
                    "flush",
                    SessionTeardown.STEP_STOP_TUNNELS,
                    "error:${SessionTeardown.STEP_STOP_TUNNELS}",
                    SessionTeardown.STEP_CLEAR_BUDGET,
                    SessionTeardown.STEP_CLOSE_STREAMS,
                    "flush",
                ),
                events,
            )
        }

    @Test
    fun `errors in different steps are attributed and all reported`() =
        runBlocking {
            val reported = mutableListOf<String>()
            SessionTeardown(
                emitSnapshot = { throw IllegalStateException("snapshot") },
                resetDnsSession = { throw IllegalStateException("dns") },
                resetTcpState = {},
                flushUsage = { throw IllegalStateException("flush") },
                stopTunnels = {},
                clearBudgetAndRouting = {},
                closeStreams = {},
                onStepError = { step, _ -> reported += step },
            ).run()
            assertEquals(
                listOf(
                    SessionTeardown.STEP_EMIT_SNAPSHOT,
                    SessionTeardown.STEP_RESET_DNS,
                    SessionTeardown.STEP_FLUSH_BEFORE,
                    SessionTeardown.STEP_FLUSH_AFTER,
                ),
                reported,
            )
        }

    @Test
    fun `CancellationException is rethrown only after every cleanup step ran`() {
        val events = mutableListOf<String>()
        var cancelled = false
        try {
            runBlocking {
                teardown(events, onStopTunnels = { throw CancellationException("cancelled") }).run()
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("取消必须原样上抛, 不能被当成清理失败吞掉", cancelled)
        // 取消点之后的清理步骤也必须执行 (NonCancellable): 否则停隧道/清预算/关流全部被跳过,
        // 从"断开慢"变成"隧道与文件流泄漏"。取消在最后才重新抛出。
        assertEquals(
            listOf(
                SessionTeardown.STEP_EMIT_SNAPSHOT,
                SessionTeardown.STEP_RESET_DNS,
                SessionTeardown.STEP_RESET_TCP,
                "flush",
                SessionTeardown.STEP_STOP_TUNNELS,
                SessionTeardown.STEP_CLEAR_BUDGET,
                SessionTeardown.STEP_CLOSE_STREAMS,
                "flush",
            ),
            events,
        )
    }

    @Test
    fun `usage is flushed both before and after tunnels stop`() =
        runBlocking {
            // resetTcpState 记下的用量必须在 stopAll 之前落盘 (stopAll 可能挂住);
            // stopAll 期间 onClosed 记下的用量必须在之后补一次 (否则 <30s 会话丢数据)。
            val events = mutableListOf<String>()
            teardown(events).run()
            val flushes = events.withIndex().filter { it.value == "flush" }.map { it.index }
            assertEquals(2, flushes.size)
            val stopIndex = events.indexOf(SessionTeardown.STEP_STOP_TUNNELS)
            assertTrue("第一次落盘必须在停隧道之前", flushes[0] < stopIndex)
            assertTrue("第二次落盘必须在停隧道之后", flushes[1] > stopIndex)
        }
}
