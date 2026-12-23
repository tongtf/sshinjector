package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.data.remote.ssh.HostKeyRejectReason
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustAnswer
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinator
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustOutcome
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustUi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [decideHostKeyTrust] (纯策略) 与 [HostKeyTrustCoordinator] (并发/等待) 的接线回归。
 *
 * 分工: 策略先判 "要不要问" (已有记录/畸形行/无 UI 都在提示之前返回), 只有
 * [HostKeyTrust.NEEDS_CONFIRMATION] 才交给协调器, 协调器的结果再按接线层映射
 * (见 [HostKeyTrustOutcome] KDoc: `Approved` → [HostKeyConfirmation.APPROVED], 其余 →
 * [HostKeyConfirmation.REJECTED]) 交回策略做最终判定。
 *
 * 全部用 `runTest` + [CompletableDeferred] 闸门驱动: 不用 sleep, 每次等待都由
 * `runTest` 的超时兜底, 不赌真实时间。
 */
class HostKeyTrustFlowTest {
    private val presented = "SHA256:presentedHostKeyFingerprint"
    private val other = "SHA256:anotherHostKeyFingerprint"

    private fun presentation(fingerprint: String = presented) =
        HostKeyPresentation(
            host = "h.example",
            port = 2222,
            keyType = "ssh-ed25519",
            fingerprintSha256 = fingerprint,
        )

    /** 记录每次提示; [answer] 决定答案 (可挂起在测试闸门上)。 */
    private class FakeUi(
        private val answer: suspend (HostKeyPresentation) -> HostKeyTrustAnswer,
    ) : HostKeyTrustUi {
        val prompts = mutableListOf<HostKeyPresentation>()

        override suspend fun confirm(presentation: HostKeyPresentation): HostKeyTrustAnswer {
            prompts += presentation
            return answer(presentation)
        }
    }

    /** 一次完整接线判定的结果; [outcome] 为 null = 协调器从未被调用。 */
    private data class FlowResult(
        val trust: HostKeyTrust,
        val outcome: HostKeyTrustOutcome?,
    )

    @Suppress("LongParameterList") // 集成判定: 六个输入都是独立维度
    private suspend fun decideWithCoordinator(
        coordinator: HostKeyTrustCoordinator,
        presentation: HostKeyPresentation,
        dbFingerprint: String? = null,
        knownHostsFingerprint: String? = null,
        knownHostsLineMalformed: Boolean = false,
        uiAvailable: Boolean = true,
    ): FlowResult {
        fun decide(confirmation: HostKeyConfirmation) =
            decideHostKeyTrust(
                presentation = presentation,
                dbFingerprint = dbFingerprint,
                knownHostsFingerprint = knownHostsFingerprint,
                knownHostsLineMalformed = knownHostsLineMalformed,
                confirmation = confirmation,
                uiAvailable = uiAvailable,
            )
        val beforePrompt = decide(HostKeyConfirmation.NONE)
        if (beforePrompt != HostKeyTrust.NEEDS_CONFIRMATION) return FlowResult(beforePrompt, null)
        val outcome = coordinator.request(presentation)
        val confirmation =
            when (outcome) {
                is HostKeyTrustOutcome.Approved -> HostKeyConfirmation.APPROVED
                else -> HostKeyConfirmation.REJECTED
            }
        return FlowResult(decide(confirmation), outcome)
    }

    @Test
    fun `approved prompt is trusted by the policy`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()
            val ui = FakeUi { HostKeyTrustAnswer.APPROVED }
            val coordinator = HostKeyTrustCoordinator(ui)

            val result = decideWithCoordinator(coordinator, p)

            assertEquals(HostKeyTrust.TRUSTED, result.trust)
            assertEquals(HostKeyTrustOutcome.Approved(p), result.outcome)
            assertEquals(listOf(p), ui.prompts)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `user rejection is rejected by the policy`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()
            val ui = FakeUi { HostKeyTrustAnswer.REJECTED }
            val coordinator = HostKeyTrustCoordinator(ui)

            val result = decideWithCoordinator(coordinator, p)

            assertEquals(HostKeyTrust.REJECTED, result.trust)
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.USER), result.outcome)
            assertEquals(1, ui.prompts.size)
        }

    @Test
    fun `ui unavailable answer is rejected by the policy and never approved`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()
            val ui = FakeUi { HostKeyTrustAnswer.UI_UNAVAILABLE }
            val coordinator = HostKeyTrustCoordinator(ui)

            val result = decideWithCoordinator(coordinator, p)

            assertEquals(HostKeyTrust.REJECTED, result.trust)
            assertEquals(
                HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE),
                result.outcome,
            )
            assertEquals(1, ui.prompts.size)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `prompt timeout is rejected by the policy`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()
            val never = CompletableDeferred<HostKeyTrustAnswer>()
            val ui = FakeUi { never.await() }
            val coordinator = HostKeyTrustCoordinator(ui, timeoutMillis = 1_000L)

            val result = decideWithCoordinator(coordinator, p)

            assertEquals(HostKeyTrust.REJECTED, result.trust)
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.TIMEOUT), result.outcome)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `cancelled prompt is rejected and a late approval cannot revive it`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<HostKeyTrustAnswer>()
            val ui =
                FakeUi {
                    entered.complete(Unit)
                    gate.await()
                }
            val coordinator = HostKeyTrustCoordinator(ui)

            val decision = async { decideWithCoordinator(coordinator, p) }
            entered.await()
            coordinator.cancelAll()
            assertEquals(0, coordinator.pendingCount())

            gate.complete(HostKeyTrustAnswer.APPROVED) // 用户在看到"已取消"之后才点了「信任」
            val result = decision.await()

            assertEquals(HostKeyTrust.REJECTED, result.trust)
            assertEquals(HostKeyTrustOutcome.Cancelled(p), result.outcome)
            assertEquals(1, ui.prompts.size)
        }

    @Test
    fun `ui unavailable rejects without ever prompting`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()
            val ui = FakeUi { HostKeyTrustAnswer.APPROVED } // 若被调用会批准; 无 UI 时必须一次都不调用
            val coordinator = HostKeyTrustCoordinator(ui)

            val result = decideWithCoordinator(coordinator, p, uiAvailable = false)

            assertEquals(HostKeyTrust.REJECTED, result.trust)
            assertNull("无 UI 时协调器不得被调用", result.outcome)
            assertTrue("无 UI 时绝不提示", ui.prompts.isEmpty())

            // 协调器自己拿不到 UI 时同样折算成拒绝, 而不是挂起等待。
            val noUiResult = decideWithCoordinator(HostKeyTrustCoordinator(null), p)
            assertEquals(HostKeyTrust.REJECTED, noUiResult.trust)
            assertEquals(
                HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE),
                noUiResult.outcome,
            )
        }

    @Test
    fun `db record decides alone and never reaches the coordinator`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()
            val ui = FakeUi { HostKeyTrustAnswer.APPROVED }
            val coordinator = HostKeyTrustCoordinator(ui)

            val matched = decideWithCoordinator(coordinator, p, dbFingerprint = presented)
            val mismatched = decideWithCoordinator(coordinator, p, dbFingerprint = other)

            assertEquals(HostKeyTrust.TRUSTED, matched.trust)
            assertEquals(HostKeyTrust.CHANGED, mismatched.trust)
            assertNull(matched.outcome)
            assertNull(mismatched.outcome)
            assertTrue("已有 DB 记录永不提示", ui.prompts.isEmpty())
        }

    @Test
    fun `known hosts record decides alone and never reaches the coordinator`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()
            val ui = FakeUi { HostKeyTrustAnswer.APPROVED }
            val coordinator = HostKeyTrustCoordinator(ui)

            val matched = decideWithCoordinator(coordinator, p, knownHostsFingerprint = presented)
            val mismatched = decideWithCoordinator(coordinator, p, knownHostsFingerprint = other)

            assertEquals(HostKeyTrust.TRUSTED, matched.trust)
            assertEquals(HostKeyTrust.CHANGED, mismatched.trust)
            assertNull(matched.outcome)
            assertNull(mismatched.outcome)
            assertTrue("已有 known_hosts 记录永不提示", ui.prompts.isEmpty())
        }

    @Test
    fun `malformed known hosts record is changed without prompting`() =
        runTest(timeout = 30.seconds) {
            val ui = FakeUi { HostKeyTrustAnswer.APPROVED }
            val coordinator = HostKeyTrustCoordinator(ui)

            val result =
                decideWithCoordinator(coordinator, presentation(), knownHostsLineMalformed = true)

            assertEquals(HostKeyTrust.CHANGED, result.trust)
            assertNull("畸形行不得发起确认", result.outcome)
            assertTrue(ui.prompts.isEmpty())
        }

    @Test
    fun `concurrent conflicting presentations are both rejected and never trusted`() =
        runTest(timeout = 30.seconds) {
            val first = presentation("SHA256:first")
            val second = presentation("SHA256:second")
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<HostKeyTrustAnswer>()
            val ui =
                FakeUi {
                    entered.complete(Unit)
                    gate.await()
                }
            val coordinator = HostKeyTrustCoordinator(ui)

            val leader = async { decideWithCoordinator(coordinator, first) }
            entered.await()
            val intruder = async { decideWithCoordinator(coordinator, second) }

            val intruderResult = intruder.await()
            assertEquals(HostKeyTrust.REJECTED, intruderResult.trust)
            assertEquals(
                HostKeyTrustOutcome.Rejected(second, HostKeyRejectReason.CONFLICT),
                intruderResult.outcome,
            )
            assertEquals("同 host:port 只允许一个提示", 1, ui.prompts.size)

            gate.complete(HostKeyTrustAnswer.APPROVED) // 在途提示的迟到答案不得把冲突组翻成信任
            val leaderResult = leader.await()
            assertEquals(HostKeyTrust.REJECTED, leaderResult.trust)
            assertEquals(
                HostKeyTrustOutcome.Rejected(first, HostKeyRejectReason.CONFLICT),
                leaderResult.outcome,
            )
            assertTrue(
                "冲突组里任何一方都不得被判为信任",
                listOf(leaderResult, intruderResult).none { it.trust == HostKeyTrust.TRUSTED },
            )
            assertEquals(0, coordinator.pendingCount())
        }
}
