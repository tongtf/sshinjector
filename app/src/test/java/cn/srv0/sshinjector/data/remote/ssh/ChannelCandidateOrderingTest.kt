package cn.srv0.sshinjector.data.remote.ssh

import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.concurrent.atomic.AtomicInteger

/**
 * `createDirectChannel` 与 `resolveIps` 共用的候选过滤/排序。
 *
 * 锁死的语义 (任一条错都会在生产里表现为"坏会话反复烧预算"):
 * - 只留 connected + healthy;
 * - 最近 30s 内开通道超时的会话排最后 (哪怕它 activeChannels 更低);
 * - 其余按 activeChannels 升序;
 * - 同等条件保持调用方给的顺序 (createDirectChannel 的轮询公平性依赖稳定排序)。
 */
class ChannelCandidateOrderingTest {
    private val now = 1_000_000L

    private fun session(
        connected: Boolean = true,
        healthy: Boolean = true,
        activeChannels: Int = 0,
        stalledAtMs: Long = 0L,
    ): PooledSession {
        val sshSession: Session = mock()
        whenever(sshSession.isConnected).thenReturn(connected)
        return PooledSession(
            session = sshSession,
            scope = CoroutineScope(SupervisorJob()),
            healthy = healthy,
            activeChannels = AtomicInteger(activeChannels),
        ).also { it.lastOpenStallAtMs = stalledAtMs }
    }

    @Test
    fun `filters out disconnected and unhealthy sessions`() {
        val healthy = session()
        val disconnected = session(connected = false)
        val unhealthy = session(healthy = false)
        val result = ChannelCandidateOrdering.filterAndOrder(listOf(healthy, disconnected, unhealthy), now)
        assertEquals(listOf(healthy), result)
    }

    @Test
    fun `recently stalled session is demoted even with fewer active channels`() {
        // 超时后 activeChannels 因失败反而更低 —— 只看活跃数会"越坏越优先"
        val stalled = session(activeChannels = 0, stalledAtMs = now - 1_000L)
        val normal = session(activeChannels = 5)
        val result = ChannelCandidateOrdering.filterAndOrder(listOf(stalled, normal), now)
        assertEquals(listOf(normal, stalled), result)
    }

    @Test
    fun `stall exactly at the window boundary is no longer demoted`() {
        // isRecentlyStalled 是严格小于: 刚好 30s 前的那次超时不再后置
        val stalled = session(activeChannels = 0, stalledAtMs = now - ChannelOpenBudget.STALL_DEMOTE_MS)
        val normal = session(activeChannels = 5)
        val result = ChannelCandidateOrdering.filterAndOrder(listOf(normal, stalled), now)
        assertEquals(listOf(stalled, normal), result)
    }

    @Test
    fun `orders remaining sessions by active channel count ascending`() {
        val busy = session(activeChannels = 5)
        val idle = session(activeChannels = 1)
        val medium = session(activeChannels = 3)
        val result = ChannelCandidateOrdering.filterAndOrder(listOf(busy, idle, medium), now)
        assertEquals(listOf(idle, medium, busy), result)
    }

    @Test
    fun `stays stable for equal active channel counts`() {
        // createDirectChannel 先按轮询起点旋转, 再排序: 稳定排序才能保留这个公平性
        val first = session(activeChannels = 2)
        val second = session(activeChannels = 2)
        val third = session(activeChannels = 2)
        val result = ChannelCandidateOrdering.filterAndOrder(listOf(first, second, third), now)
        assertEquals(listOf(first, second, third), result)
    }

    @Test
    fun `stalled group is also ordered by active channel count`() {
        val normal = session(activeChannels = 9)
        val stalledBusy = session(activeChannels = 3, stalledAtMs = now - 1_000L)
        val stalledIdle = session(activeChannels = 1, stalledAtMs = now - 2_000L)
        val result = ChannelCandidateOrdering.filterAndOrder(listOf(stalledBusy, normal, stalledIdle), now)
        // 正常会话先 (stalled=false), 两个超时会话内部仍按活跃数升序
        assertEquals(listOf(normal, stalledIdle, stalledBusy), result)
    }

    @Test
    fun `never reorders the caller's list in place`() {
        val busy = session(activeChannels = 5)
        val idle = session(activeChannels = 1)
        val input = listOf(busy, idle)
        val result = ChannelCandidateOrdering.filterAndOrder(input, now)
        assertEquals(listOf(busy, idle), input)
        assertEquals(listOf(idle, busy), result)
    }
}
