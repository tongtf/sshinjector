package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `createDirectChannel` 候选循环的账本与归因。
 *
 * 这些用例锁死四类错误的生产事故:
 * - 预算被首个候选吃光 → 后续健康会话一次都没试 (只留总预算);
 * - 首个候选失败就放弃 (只留份额);
 * - RTT 级秒拒被当成会话死亡 → 整池雪崩重建;
 * - "所有候选秒拒" 误报成 ERROR (目标不存在不是本栈故障)。
 */
class ChannelOpenPlannerTest {
    private val total = 9_000L
    private val share = 3_000L
    private val max = 10_000L
    private val stall = 1_000L

    private fun planner(
        candidateCount: Int = 3,
        clock: () -> Long,
        shareMs: Long = share,
        maxAttemptMs: Long = max,
    ): ChannelOpenPlanner =
        ChannelOpenPlanner(
            candidateCount = candidateCount,
            totalBudgetMs = total,
            shareMs = shareMs,
            maxAttemptMs = maxAttemptMs,
            stallThresholdMs = stall,
            clock = clock,
        )

    private fun scriptedClock(vararg values: Long): () -> Long {
        var index = 0
        return { values[index++] }
    }

    @Test
    fun `default clock is monotonic and reads the nanoTime source`() {
        // 生产默认时钟 = System.nanoTime 的毫秒视图。两次读取必须不减; 且必须落在
        // 两次 nanoTime 读数的毫秒区间内 —— 若默认改回墙钟, 区间断言会红 (墙钟不在 uptime 区间)。
        val before = System.nanoTime() / 1_000_000
        val first = ChannelOpenPlanner.monotonicNowMs()
        val second = ChannelOpenPlanner.monotonicNowMs()
        val after = System.nanoTime() / 1_000_000
        assertTrue("默认时钟不得回退: $first -> $second", second >= first)
        assertTrue("默认时钟必须是 nanoTime 而不是墙钟: $first 不在 [$before, $after]", first in before..after)
    }

    @Test
    fun `default planner clock is monotonic and never reads the wall clock`() {
        // DEFAULT_PLANNER_CLOCK 是生产构造参数的默认值。墙钟 = epoch 毫秒 (1.7e12 级), 远大于
        // 设备 uptime; 读数落在两次 nanoTime 的毫秒区间内即证明它读的是 nanoTime 而不是墙钟。
        val before = System.nanoTime() / 1_000_000
        val first = ChannelOpenPlanner.DEFAULT_PLANNER_CLOCK()
        val second = ChannelOpenPlanner.DEFAULT_PLANNER_CLOCK()
        val after = System.nanoTime() / 1_000_000
        assertTrue("默认时钟不得回退: $first -> $second", second >= first)
        assertTrue("默认时钟必须是 nanoTime 而不是墙钟: $first 不在 [$before, $after]", first in before..after)
        assertTrue("第二次读数同样必须在区间内: $second 不在 [$before, $after]", second in before..after)
    }

    @Test
    fun `production constructor default is the observable planner clock`() {
        // 区间断言只能证明 DEFAULT_PLANNER_CLOCK 本身; 若构造参数改回内联 lambda (或墙钟),
        // 它就不再被覆盖。源码守卫钉住"默认值只能来自那个可观测常量, 且代码里没有墙钟"。
        val code = plannerSourceCode()
        assertTrue(
            "clock 的默认值必须是 DEFAULT_PLANNER_CLOCK",
            Regex("""clock:\s*\(\)\s*->\s*Long\s*=\s*DEFAULT_PLANNER_CLOCK""").containsMatchIn(code),
        )
        assertFalse("生产代码不得读墙钟 (currentTimeMillis 只允许出现在注释里)", code.contains("currentTimeMillis"))
    }

    private fun plannerSourceCode(): String {
        val relative = "src/main/java/cn/srv0/sshinjector/data/remote/ssh/ChannelOpenPlanner.kt"
        val candidates = listOf(File(relative), File("app/$relative"))
        val file =
            candidates.firstOrNull { it.isFile }
                ?: error("缺少 ChannelOpenPlanner.kt: 试过 ${candidates.joinToString { it.absolutePath }}")
        return file
            .readText()
            .lines()
            .filterNot { isCommentLine(it) }
            .joinToString("\n")
    }

    private fun isCommentLine(line: String): Boolean {
        val trimmed = line.trimStart()
        return trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")
    }

    @Test
    fun `first attempt is capped by the share not by the whole budget`() {
        val p = planner(clock = scriptedClock(0L, 0L))
        assertEquals(share, p.nextAttemptMs())
        assertEquals(1, p.attempted)
    }

    @Test
    fun `remaining budget wins over the share near the deadline`() {
        // deadline = 0 + 9000; 第二次尝试时只剩 1000ms
        val p = planner(clock = scriptedClock(0L, 0L, 8_000L))
        assertEquals(share, p.nextAttemptMs())
        assertEquals(1_000L, p.nextAttemptMs())
        assertEquals(2, p.attempted)
    }

    @Test
    fun `hard cap wins when it is smaller than the share`() {
        val p = planner(clock = scriptedClock(0L, 0L), maxAttemptMs = 500L)
        assertEquals(500L, p.nextAttemptMs())
    }

    @Test
    fun `budget exhaustion does not count an attempt`() {
        // deadline = 9000; 第一次 8000 → 1000ms; 第二次 9500 → -500
        val p = planner(clock = scriptedClock(0L, 8_000L, 9_500L))
        assertEquals(1_000L, p.nextAttemptMs())
        assertEquals(-500L, p.nextAttemptMs())
        assertEquals("预算耗尽的那次不得计入 attempted", 1, p.attempted)
    }

    @Test
    fun `exact deadline returns zero and does not count an attempt`() {
        // deadline = 0 + 9000; 恰好 9000 → min(...) = 0 → 调用方必须停止, 且 0 不是正数不得计账
        val p = planner(clock = scriptedClock(0L, 9_000L))
        assertEquals(0L, p.nextAttemptMs())
        assertEquals("0 不是正数, attempted 必须保持 0", 0, p.attempted)
    }

    @Test
    fun `first candidate consuming its full share still leaves the next one a positive budget`() {
        // deadline = 9000; 首个候选吃满份额 3000 后仍剩 6000 → 第二个健康会话必须还有机会
        val p = planner(clock = scriptedClock(0L, 3_000L, 3_000L))
        assertEquals(share, p.nextAttemptMs())
        assertEquals(share, p.nextAttemptMs())
        assertEquals(2, p.attempted)
    }

    @Test
    fun `failure records elapsed time and stall exactly at the threshold`() {
        val p = planner(clock = scriptedClock(0L, 0L, 0L))
        p.nextAttemptMs()
        assertFalse("999ms 未到迟滞阈值", p.onFailure(999L))
        assertEquals(999L, p.lastAttemptMs)
        assertTrue("恰好 1000ms 必须算迟滞", p.onFailure(1_000L))
        assertEquals(1_000L, p.lastAttemptMs)
        assertTrue(p.stalledAny)
    }

    @Test
    fun `stalledAny latches and lastAttemptMs always tracks the latest failure`() {
        val p = planner(clock = scriptedClock(0L, 0L, 0L))
        p.nextAttemptMs()
        assertTrue(p.onFailure(1_500L))
        assertFalse("之后的秒拒本身不是迟滞", p.onFailure(50L))
        assertTrue("stalledAny 一旦置位必须锁存", p.stalledAny)
        assertEquals("lastAttemptMs 是最新一次耗时, 不是最大值", 50L, p.lastAttemptMs)
    }

    @Test
    fun `all candidates fast-rejected classifies as fast reject`() {
        val p = planner(candidateCount = 3, clock = scriptedClock(0L, 0L, 0L, 0L))
        repeat(3) {
            p.nextAttemptMs()
            assertFalse("RTT 级秒拒不置 stalled", p.onFailure(120L))
        }
        assertTrue(p.isFastRejectOnAllCandidates())
    }

    @Test
    fun `one stalled attempt disqualifies fast reject`() {
        val p = planner(candidateCount = 3, clock = scriptedClock(0L, 0L, 0L, 0L))
        repeat(2) {
            p.nextAttemptMs()
            p.onFailure(100L)
        }
        p.nextAttemptMs()
        assertTrue(p.onFailure(2_000L))
        assertFalse("有候选拖到阈值 = 至少有一次是真超时", p.isFastRejectOnAllCandidates())
    }

    @Test
    fun `early budget break is not a fast reject`() {
        // 5 个候选, 但预算只够尝试 1 次
        val p = planner(candidateCount = 5, clock = scriptedClock(0L, 0L, 9_500L))
        p.nextAttemptMs()
        p.onFailure(100L)
        assertTrue(p.nextAttemptMs() <= 0)
        assertFalse("没试满全部候选不得归为秒拒", p.isFastRejectOnAllCandidates())
    }

    @Test
    fun `no candidates can never be a fast reject`() {
        // 池被清空: 0 个候选, 一次都没试过
        val p = planner(candidateCount = 0, clock = scriptedClock(0L))
        assertFalse(p.isFastRejectOnAllCandidates())
        assertEquals(0, p.attempted)
    }

    @Test
    fun `extra calls beyond candidate count keep the ledger capped and fast reject true`() {
        // 冻结时钟 + 预算充足: 多调仍算出正超时, 但账本不得越过候选数 (秒拒判据是等式)
        val p = planner(candidateCount = 2, clock = { 0L })
        repeat(2) {
            assertEquals(share, p.nextAttemptMs())
            assertFalse("RTT 级秒拒不置 stalled", p.onFailure(120L))
        }
        assertTrue(p.isFastRejectOnAllCandidates())
        assertEquals("多调的第一次仍按预算算术返回正超时", share, p.nextAttemptMs())
        assertEquals("多调的第二次同样", share, p.nextAttemptMs())
        assertEquals("attempted 不得越过候选数", 2, p.attempted)
        assertTrue("无迟滞时多调仍是秒拒", p.isFastRejectOnAllCandidates())
    }

    @Test
    fun `extra calls after the deadline return non positive without growing the ledger`() {
        var now = 0L
        val p = planner(candidateCount = 2, clock = { now })
        repeat(2) { p.nextAttemptMs() }
        assertEquals(2, p.attempted)
        now = total
        assertEquals("恰好到 deadline: 0 不是正数", 0L, p.nextAttemptMs())
        now = total + 1_000L
        assertTrue("过了 deadline 必须 <= 0", p.nextAttemptMs() <= 0)
        assertEquals("非正超时与封顶都不得再加账", 2, p.attempted)
    }

    @Test
    fun `wall clock jumping back cannot extend the total budget`() {
        // deadline = 0 + 9000; 8500 时只剩 500ms; 回跳 5s 到 3500 不得把剩余预算变回 5500
        val p = planner(clock = scriptedClock(0L, 0L, 8_500L, 3_500L))
        assertEquals(share, p.nextAttemptMs())
        assertEquals(500L, p.nextAttemptMs())
        assertEquals("回跳不得放宽预算 (仍按已见最大 now 算)", 500L, p.nextAttemptMs())
        assertEquals(3, p.attempted)
    }

    @Test
    fun `wall clock jumping back after the deadline cannot resurrect the budget`() {
        // 9500 已耗尽; 回跳到 1000 仍必须 <= 0, 否则循环会在 deadline 之后继续尝试
        val p = planner(clock = scriptedClock(0L, 0L, 9_500L, 1_000L))
        assertEquals(share, p.nextAttemptMs())
        assertTrue(p.nextAttemptMs() <= 0)
        assertTrue("回跳不得复活已耗尽的预算", p.nextAttemptMs() <= 0)
        assertEquals("耗尽的那两次都不计账", 1, p.attempted)
    }

    @Test
    fun `wall clock jumping forward exhausts the budget`() {
        // 前跳 = 真实流逝: 超过 deadline 立即耗尽, 不补发预算
        val p = planner(clock = scriptedClock(0L, 0L, 20_000L))
        assertEquals(share, p.nextAttemptMs())
        assertTrue("前跳超过 deadline 必须 <= 0", p.nextAttemptMs() <= 0)
        assertEquals(1, p.attempted)
        assertFalse("没试满候选, 不是秒拒", p.isFastRejectOnAllCandidates())
    }

    @Test
    fun `monotonic progression keeps the original budget arithmetic`() {
        // 单调时钟下 max-seen 恒等于 now: 与旧实现逐值一致 (3000 / 3000 / 1000)
        val p = planner(clock = scriptedClock(0L, 0L, 3_000L, 8_000L))
        assertEquals(share, p.nextAttemptMs())
        assertEquals(share, p.nextAttemptMs())
        assertEquals(1_000L, p.nextAttemptMs())
        assertEquals(3, p.attempted)
    }

    @Test
    fun `extra calls after a clock jump keep the ledger capped`() {
        // 回跳后再多调: 仍按预算算术返回正超时, 但账本不得越过候选数 (秒拒判据是等式)
        val p = planner(candidateCount = 2, clock = scriptedClock(0L, 0L, 1_000L, 500L, 500L, 500L))
        assertEquals(share, p.nextAttemptMs())
        assertEquals(share, p.nextAttemptMs())
        assertEquals(2, p.attempted)
        assertEquals(share, p.nextAttemptMs())
        assertEquals(share, p.nextAttemptMs())
        assertEquals("回跳与多调都不得把 attempted 推过候选数", 2, p.attempted)
        assertTrue(p.isFastRejectOnAllCandidates())
    }

    @Test
    fun `safe open failure on a healthy writable session is a target failure`() {
        assertEquals(
            ChannelOpenFailureKind.TARGET,
            planner(clock = scriptedClock(0L)).classifyFailure(
                sessionConnected = true,
                message = "channel is not opened.",
                suspect = false,
                sessionWritable = true,
            ),
        )
        assertEquals(
            ChannelOpenFailureKind.TARGET,
            planner(clock = scriptedClock(0L)).classifyFailure(
                sessionConnected = true,
                message = "connect failed: Connection refused",
                suspect = false,
                sessionWritable = true,
            ),
        )
    }

    @Test
    fun `any session-level evidence classifies as session dead`() {
        val p = planner(clock = scriptedClock(0L))
        val cases =
            listOf(
                "disconnected" to
                    p.classifyFailure(
                        sessionConnected = false,
                        message = "channel is not opened.",
                        suspect = false,
                        sessionWritable = true,
                    ),
                "session is down" to
                    p.classifyFailure(
                        sessionConnected = true,
                        message = "session is down",
                        suspect = false,
                        sessionWritable = true,
                    ),
                "suspect" to
                    p.classifyFailure(
                        sessionConnected = true,
                        message = "channel is not opened.",
                        suspect = true,
                        sessionWritable = true,
                    ),
                "not writable" to
                    p.classifyFailure(
                        sessionConnected = true,
                        message = "channel is not opened.",
                        suspect = false,
                        sessionWritable = false,
                    ),
            )
        for ((why, kind) in cases) {
            assertEquals("$why 必须归会话死亡, 否则下载会挂着等重连", ChannelOpenFailureKind.SESSION_DEAD, kind)
        }
    }

    @Test
    fun `null message on a healthy writable session is a target failure`() {
        assertEquals(
            ChannelOpenFailureKind.TARGET,
            planner(clock = scriptedClock(0L)).classifyFailure(
                sessionConnected = true,
                message = null,
                suspect = false,
                sessionWritable = true,
            ),
        )
    }

    @Test
    fun `session is down is matched as a substring of a wrapped message`() {
        assertEquals(
            ChannelOpenFailureKind.SESSION_DEAD,
            planner(clock = scriptedClock(0L)).classifyFailure(
                sessionConnected = true,
                message = "4: java.io.IOException: session is down",
                suspect = false,
                sessionWritable = true,
            ),
        )
    }

    @Test
    fun `null message does not mask a disconnected session`() {
        assertEquals(
            ChannelOpenFailureKind.SESSION_DEAD,
            planner(clock = scriptedClock(0L)).classifyFailure(
                sessionConnected = false,
                message = null,
                suspect = false,
                sessionWritable = true,
            ),
        )
    }
}
