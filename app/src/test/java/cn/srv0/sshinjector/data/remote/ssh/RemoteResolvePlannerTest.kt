package cn.srv0.sshinjector.data.remote.ssh

import cn.srv0.sshinjector.domain.vpn.RemoteResolveOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 远端解析的候选轮换 / 两层预算 / 三态归因。
 *
 * 生产侧的 `probe` 是真实 `direct-tcpip` 查询; 这里用脚本化返回值把"换候选"和"何时收工"
 * 变成确定性断言, 不依赖真 SSH / 真 DNS / 真等待。
 */
class RemoteResolvePlannerTest {
    private val servers = listOf("1.1.1.1", "8.8.8.8")
    private val total = 5_000L
    private val attempt = 1_500L

    private class Probe(
        private val results: List<RemoteResolveOutcome?>,
    ) {
        val calls = mutableListOf<String>()
        val attemptBudgets = mutableListOf<Long>()
        private var index = 0

        suspend fun invoke(
            candidateIndex: Int,
            server: String,
            attemptMs: Long,
        ): RemoteResolveOutcome? {
            calls += "$candidateIndex:$server"
            attemptBudgets += attemptMs
            return results[index++]
        }
    }

    private fun clock(vararg values: Long): () -> Long {
        var index = 0
        return { values[index++] }
    }

    @Test
    fun `first candidate success returns immediately`() =
        runBlocking {
            val ok = RemoteResolveOutcome.Ok(listOf("1.2.3.4"), 42, "S1", "1.1.1.1")
            val probe = Probe(listOf(ok))
            val result =
                RemoteResolvePlanner.resolve(
                    candidateCount = 2,
                    dnsServers = servers,
                    totalTimeoutMs = total,
                    attemptTimeoutMs = attempt,
                    nowMs = clock(0L, 0L),
                    probe = probe::invoke,
                )
            assertEquals(ok, result)
            assertEquals(listOf("0:1.1.1.1"), probe.calls)
        }

    @Test
    fun `unavailable rotates through servers then sessions`() =
        runBlocking {
            val ok = RemoteResolveOutcome.Ok(listOf("5.6.7.8"), 10, "S2", "8.8.8.8")
            val probe =
                Probe(
                    listOf(
                        RemoteResolveOutcome.Unavailable("server1 refused"),
                        RemoteResolveOutcome.Unavailable("server2 refused"),
                        RemoteResolveOutcome.Unavailable("session0 exhausted"),
                        ok,
                    ),
                )
            val result =
                RemoteResolvePlanner.resolve(
                    candidateCount = 2,
                    dnsServers = servers,
                    totalTimeoutMs = total,
                    attemptTimeoutMs = attempt,
                    nowMs = clock(0L, 0L, 0L, 0L, 0L),
                    probe = probe::invoke,
                )
            assertEquals(ok, result)
            assertEquals(
                listOf("0:1.1.1.1", "0:8.8.8.8", "1:1.1.1.1", "1:8.8.8.8"),
                probe.calls,
            )
        }

    @Test
    fun `all candidates unavailable returns the last detail`() =
        runBlocking {
            val probe =
                Probe(
                    listOf(
                        RemoteResolveOutcome.Unavailable("first"),
                        RemoteResolveOutcome.Unavailable("second"),
                        RemoteResolveOutcome.Unavailable("third"),
                        RemoteResolveOutcome.Unavailable("last"),
                    ),
                )
            val result =
                RemoteResolvePlanner.resolve(
                    candidateCount = 2,
                    dnsServers = servers,
                    totalTimeoutMs = total,
                    attemptTimeoutMs = attempt,
                    nowMs = clock(0L, 0L, 0L, 0L, 0L),
                    probe = probe::invoke,
                )
            assertEquals(RemoteResolveOutcome.Unavailable("last"), result)
            assertEquals(4, probe.calls.size)
        }

    @Test
    fun `black hole failure stops without trying other candidates`() =
        runBlocking {
            val probe = Probe(listOf(RemoteResolveOutcome.Failed("black hole")))
            val result =
                RemoteResolvePlanner.resolve(
                    candidateCount = 2,
                    dnsServers = servers,
                    totalTimeoutMs = total,
                    attemptTimeoutMs = attempt,
                    nowMs = clock(0L, 0L),
                    probe = probe::invoke,
                )
            assertEquals(RemoteResolveOutcome.Failed("black hole"), result)
            assertEquals("Failed 不得陪跑其它候选", listOf("0:1.1.1.1"), probe.calls)
        }

    @Test
    fun `missing response is failed with the server and attempt budget`() =
        runBlocking {
            val probe = Probe(listOf(null))
            val result =
                RemoteResolvePlanner.resolve(
                    candidateCount = 2,
                    dnsServers = servers,
                    totalTimeoutMs = total,
                    attemptTimeoutMs = attempt,
                    nowMs = clock(0L, 0L),
                    probe = probe::invoke,
                )
            assertEquals(RemoteResolveOutcome.Failed("查询无响应 (1.1.1.1 撑满 1500ms)"), result)
            assertEquals(1, probe.calls.size)
        }

    @Test
    fun `total budget exhaustion is failed and keeps the last detail`() =
        runBlocking {
            val probe = Probe(listOf(RemoteResolveOutcome.Unavailable("first detail")))
            val result =
                RemoteResolvePlanner.resolve(
                    candidateCount = 2,
                    dnsServers = servers,
                    totalTimeoutMs = 2_500L,
                    attemptTimeoutMs = attempt,
                    // deadline = 0 + 2500; 第一次 left=1500; 第二次 now=3000 → 预算已过
                    nowMs = clock(0L, 1_000L, 3_000L),
                    probe = probe::invoke,
                )
            assertEquals(RemoteResolveOutcome.Failed("总预算 2500ms 用尽 (first detail)"), result)
            assertEquals(1, probe.calls.size)
        }

    @Test
    fun `attempt timeout is capped by the remaining total budget`() =
        runBlocking {
            val ok = RemoteResolveOutcome.Ok(listOf("1.2.3.4"), 1, "S1", "1.1.1.1")
            val probe = Probe(listOf(ok))
            RemoteResolvePlanner.resolve(
                candidateCount = 1,
                dnsServers = servers,
                totalTimeoutMs = 2_500L,
                attemptTimeoutMs = attempt,
                // deadline = 2500; 第一次 now=2000 → 只剩 500ms
                nowMs = clock(0L, 2_000L),
                probe = probe::invoke,
            )
            assertEquals("单候选不得超过剩余总预算", listOf(500L), probe.attemptBudgets)
        }

    @Test
    fun `zero candidates is unavailable without probing`() =
        runBlocking {
            var probed = false
            val result =
                RemoteResolvePlanner.resolve(
                    candidateCount = 0,
                    dnsServers = servers,
                    totalTimeoutMs = total,
                    attemptTimeoutMs = attempt,
                    nowMs = clock(0L),
                    probe = { _, _, _ ->
                        probed = true
                        null
                    },
                )
            assertTrue(probed.not())
            assertEquals(RemoteResolveOutcome.Unavailable("无可用候选"), result)
        }
}
