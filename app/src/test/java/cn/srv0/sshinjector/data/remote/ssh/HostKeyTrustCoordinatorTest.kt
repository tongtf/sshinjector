package cn.srv0.sshinjector.data.remote.ssh

import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [HostKeyTrustCoordinator] 的并发语义: 同键合并 / 冲突全拒 / 一次提示 /
 * 无 UI 快速失败 / cancelAll 之后迟到答案不得复活。
 *
 * 全部用 `runTest` + [CompletableDeferred] 闸门驱动, 不用 sleep, 也不赌真实时间。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HostKeyTrustCoordinatorTest {
    private fun presentation(
        host: String = "h.example",
        port: Int = 2222,
        fingerprintSha256: String = "SHA256:aaaa",
        keyType: String = "ssh-ed25519",
    ) = HostKeyPresentation(host, port, keyType, fingerprintSha256)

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

    @Test
    fun `single request prompts once and returns the approved presentation`() =
        runTest(timeout = 30.seconds) {
            val ui = FakeUi { HostKeyTrustAnswer.APPROVED }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()

            val outcome = coordinator.request(p)

            assertEquals(HostKeyTrustOutcome.Approved(p), outcome)
            assertEquals(listOf(p), ui.prompts)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `rejected prompt is reported as user rejection`() =
        runTest(timeout = 30.seconds) {
            val ui = FakeUi { HostKeyTrustAnswer.REJECTED }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()

            val outcome = coordinator.request(p)

            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.USER), outcome)
            assertEquals(1, ui.prompts.size)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `no ui rejects immediately without prompting`() =
        runTest(timeout = 30.seconds) {
            val coordinator = HostKeyTrustCoordinator(null)
            val p = presentation()

            val outcome = coordinator.request(p)

            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), outcome)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `three concurrent requests for the same host port share one prompt`() =
        runTest(timeout = 30.seconds) {
            val gate = CompletableDeferred<HostKeyTrustAnswer>()
            val entered = CompletableDeferred<Unit>()
            val ui =
                FakeUi {
                    entered.complete(Unit)
                    gate.await()
                }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()

            val requests = List(3) { async { coordinator.request(p) } }
            entered.await()
            runCurrent() // 让 3 个请求都真正进入同一组 (而不只是提示者已启动)

            assertEquals("同 host:port 只允许一个提示", 1, ui.prompts.size)
            assertTrue("确认前所有请求都必须挂起", requests.none { it.isCompleted })

            gate.complete(HostKeyTrustAnswer.APPROVED)
            val outcomes = requests.awaitAll()
            assertTrue(outcomes.all { it is HostKeyTrustOutcome.Approved })
            // 合并组共享同一个呈现 (先到者), 不是各自入参
            assertEquals(setOf(p), outcomes.map { it.presentation }.toSet())
            assertEquals(1, ui.prompts.size)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `conflicting fingerprints fail the whole group without a second prompt`() =
        runTest(timeout = 30.seconds) {
            val gate = CompletableDeferred<HostKeyTrustAnswer>()
            val entered = CompletableDeferred<Unit>()
            val ui =
                FakeUi {
                    entered.complete(Unit)
                    gate.await()
                }
            val coordinator = HostKeyTrustCoordinator(ui)
            val first = presentation(fingerprintSha256 = "SHA256:first")
            val second = presentation(fingerprintSha256 = "SHA256:second")

            val leader = async { coordinator.request(first) }
            entered.await()
            val intruder = async { coordinator.request(second) }

            assertEquals(HostKeyTrustOutcome.Rejected(second, HostKeyRejectReason.CONFLICT), intruder.await())
            assertEquals(1, ui.prompts.size)
            assertEquals(0, coordinator.pendingCount())

            gate.complete(HostKeyTrustAnswer.APPROVED) // 迟到答案不得复活已判死的冲突组
            assertEquals(HostKeyTrustOutcome.Rejected(first, HostKeyRejectReason.CONFLICT), leader.await())
            assertTrue(ui.prompts.none { it.fingerprintSha256 == second.fingerprintSha256 })
        }

    @Test
    fun `conflict wakes the in-flight prompt instead of leaving it until the timeout`() =
        runTest(timeout = 30.seconds) {
            // 冲突组被摘除后 cancelAll 也够不到它: 不完成取消信号, 在途提示会一直挂着。
            val never = CompletableDeferred<HostKeyTrustAnswer>()
            val entered = CompletableDeferred<Unit>()
            val promptExited = CompletableDeferred<Unit>()
            val ui =
                FakeUi {
                    entered.complete(Unit)
                    try {
                        never.await()
                    } finally {
                        promptExited.complete(Unit)
                    }
                }
            val coordinator = HostKeyTrustCoordinator(ui)
            val first = presentation(fingerprintSha256 = "SHA256:first")
            val second = presentation(fingerprintSha256 = "SHA256:second")

            val leader = async { coordinator.request(first) }
            entered.await()
            val intruder = async { coordinator.request(second) }

            assertEquals(HostKeyTrustOutcome.Rejected(second, HostKeyRejectReason.CONFLICT), intruder.await())
            // 冲突后提示必须被叫醒, 而不是等用户作答或 120s 超时 (答案注定被丢弃)。
            assertEquals(HostKeyTrustOutcome.Rejected(first, HostKeyRejectReason.CONFLICT), leader.await())
            assertTrue("confirm 必须在冲突后结束", promptExited.isCompleted)
            assertEquals("不得推进虚拟时间 (即没有等提示超时)", 0L, testScheduler.currentTime)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `different host port pairs prompt independently`() =
        runTest(timeout = 30.seconds) {
            val gate = CompletableDeferred<HostKeyTrustAnswer>()
            val entered = Channel<HostKeyPresentation>(Channel.UNLIMITED)
            val ui =
                FakeUi { p ->
                    entered.send(p)
                    gate.await()
                }
            val coordinator = HostKeyTrustCoordinator(ui)
            val a = presentation(host = "a.example")
            val b = presentation(host = "b.example")

            val first = async { coordinator.request(a) }
            val second = async { coordinator.request(b) }

            assertEquals(setOf(a, b), setOf(entered.receive(), entered.receive()))
            assertEquals(2, ui.prompts.size)

            gate.complete(HostKeyTrustAnswer.APPROVED)
            assertEquals(HostKeyTrustOutcome.Approved(a), first.await())
            assertEquals(HostKeyTrustOutcome.Approved(b), second.await())
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `cancelAll wins over a late approval from the in-flight prompt`() =
        runTest(timeout = 30.seconds) {
            val gate = CompletableDeferred<HostKeyTrustAnswer>()
            val entered = CompletableDeferred<Unit>()
            val ui =
                FakeUi {
                    entered.complete(Unit)
                    gate.await()
                }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()

            val leader = async { coordinator.request(p) }
            entered.await()
            val waiter = async { coordinator.request(p) }
            runCurrent() // 让 waiter 先真正加入同一组, 否则 cancelAll 之后它会开新组重新提示
            assertFalse("取消前请求必须仍在等待 UI", leader.isCompleted)

            coordinator.cancelAll()
            runCurrent()

            assertEquals(HostKeyTrustOutcome.Cancelled(p), waiter.await())
            assertEquals(0, coordinator.pendingCount())
            // 在途提示被放弃: 组结果先完成, 取消信号把 confirm 叫回来, 不等 UI 也不等超时。
            assertTrue("在途提示必须在取消后结束", leader.isCompleted)
            assertEquals("不得推进虚拟时间 (即没有等提示超时)", 0L, testScheduler.currentTime)
            assertEquals(HostKeyTrustOutcome.Cancelled(p), leader.await())

            gate.complete(HostKeyTrustAnswer.APPROVED) // 用户在看到"已取消"之后才点了"信任"
            assertEquals("迟到答案不得复活已取消的组", HostKeyTrustOutcome.Cancelled(p), leader.await())
            assertEquals(1, ui.prompts.size)
        }

    @Test
    fun `cancelAll abandons a ui prompt parked forever and a later request prompts again`() =
        runTest(timeout = 30.seconds) {
            val never = CompletableDeferred<HostKeyTrustAnswer>()
            val entered = CompletableDeferred<Unit>()
            val promptExited = CompletableDeferred<Unit>()
            var attempts = 0
            val ui =
                FakeUi {
                    attempts++
                    if (attempts == 1) {
                        entered.complete(Unit)
                        try {
                            never.await()
                        } finally {
                            promptExited.complete(Unit)
                        }
                    } else {
                        HostKeyTrustAnswer.APPROVED
                    }
                }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()

            val leader = async { coordinator.request(p) }
            entered.await()

            coordinator.cancelAll()
            runCurrent()

            assertTrue("在途提示必须在取消后结束, 而不是等满 120s 超时", leader.isCompleted)
            assertEquals("不得推进虚拟时间 (即没有等提示超时)", 0L, testScheduler.currentTime)
            assertEquals(HostKeyTrustOutcome.Cancelled(p), leader.await())
            assertEquals(0, coordinator.pendingCount())
            assertTrue("confirm 必须被取消而不是继续挂在协程里", promptExited.isCompleted)

            // 新请求是全新的一组 (新的取消信号): 重新提示并拿到答案。
            assertEquals(HostKeyTrustOutcome.Approved(p), coordinator.request(p))
            assertEquals(2, ui.prompts.size)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `cancel during the answer race keeps the first completion`() =
        runTest(timeout = 30.seconds) {
            // 交错 1: 答案已就绪但提示者尚未被调度, cancelAll 先完成组结果 → Cancelled。
            run {
                val gate = CompletableDeferred<HostKeyTrustAnswer>()
                val entered = CompletableDeferred<Unit>()
                val ui =
                    FakeUi {
                        entered.complete(Unit)
                        gate.await()
                    }
                val coordinator = HostKeyTrustCoordinator(ui)
                val p = presentation()
                val leader = async { coordinator.request(p) }
                entered.await()

                gate.complete(HostKeyTrustAnswer.APPROVED)
                coordinator.cancelAll() // 先于提示者的恢复执行
                runCurrent()

                assertEquals(HostKeyTrustOutcome.Cancelled(p), leader.await())
                assertEquals(0, coordinator.pendingCount())
            }
            // 交错 2: 提示者先把答案送达 → Approved, 之后的 cancelAll 只能是空操作。
            run {
                val gate = CompletableDeferred<HostKeyTrustAnswer>()
                val entered = CompletableDeferred<Unit>()
                val ui =
                    FakeUi {
                        entered.complete(Unit)
                        gate.await()
                    }
                val coordinator = HostKeyTrustCoordinator(ui)
                val p = presentation()
                val leader = async { coordinator.request(p) }
                entered.await()

                gate.complete(HostKeyTrustAnswer.APPROVED)
                runCurrent() // 提示者恢复并完成组结果
                coordinator.cancelAll()

                assertEquals(HostKeyTrustOutcome.Approved(p), leader.await())
                assertEquals(0, coordinator.pendingCount())
            }
        }

    @Test
    fun `group result is completed outside the coordinator lock`() =
        runTest(timeout = 30.seconds) {
            // Unconfined 等待者: 完成 deferred 时会在完成线程上就地恢复。
            // 若结果在锁内完成 (旧实现), 等待者的后续代码就跑在协调器锁里。
            val gate = CompletableDeferred<HostKeyTrustAnswer>()
            val entered = CompletableDeferred<Unit>()
            val ui =
                FakeUi {
                    entered.complete(Unit)
                    gate.await()
                }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()
            var holdsLockOnResume: Boolean? = null

            val leader = async { coordinator.request(p) }
            entered.await()
            val waiter =
                async(Dispatchers.Unconfined) {
                    coordinator.request(p)
                    holdsLockOnResume = coordinator.holdsLockForTest()
                }
            assertFalse("等待者必须先挂起在组结果上", waiter.isCompleted)

            gate.complete(HostKeyTrustAnswer.APPROVED)
            assertEquals(HostKeyTrustOutcome.Approved(p), leader.await())
            waiter.await()

            assertEquals(
                "完成 result 时不得持锁 (否则内联恢复的等待者会把收尾带进锁里)",
                false,
                holdsLockOnResume,
            )
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `unanswered prompt times out instead of hanging forever`() =
        runTest(timeout = 30.seconds) {
            val never = CompletableDeferred<HostKeyTrustAnswer>()
            val ui = FakeUi { never.await() }
            val coordinator = HostKeyTrustCoordinator(ui, timeoutMillis = 1_000L)
            val p = presentation()

            val outcome = coordinator.request(p)

            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.TIMEOUT), outcome)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `a new request after completion prompts again`() =
        runTest(timeout = 30.seconds) {
            val ui = FakeUi { HostKeyTrustAnswer.APPROVED }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()

            assertEquals(HostKeyTrustOutcome.Approved(p), coordinator.request(p))
            assertEquals(HostKeyTrustOutcome.Approved(p), coordinator.request(p))

            assertEquals(2, ui.prompts.size)
        }

    @Test
    fun `ui unavailable answer is reported as ui unavailable not user rejection`() =
        runTest(timeout = 30.seconds) {
            val ui = FakeUi { HostKeyTrustAnswer.UI_UNAVAILABLE }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()

            val outcome = coordinator.request(p)

            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), outcome)
            assertEquals(1, ui.prompts.size)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `legacy boolean ui adapter maps true to approved and false to rejected`() =
        runTest(timeout = 30.seconds) {
            val p = presentation()

            assertEquals(
                HostKeyTrustOutcome.Approved(p),
                HostKeyTrustCoordinator(HostKeyTrustUi { true }).request(p),
            )
            assertEquals(
                HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.USER),
                HostKeyTrustCoordinator(HostKeyTrustUi { false }).request(p),
            )
        }

    @Test
    fun `throwing ui is reported as ui unavailable and the group completes once`() =
        runTest(timeout = 30.seconds) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var attempts = 0
            val ui =
                FakeUi {
                    attempts++
                    if (attempts == 1) {
                        entered.complete(Unit)
                        release.await()
                        error("compose blew up while rendering the dialog")
                    }
                    HostKeyTrustAnswer.APPROVED
                }
            val coordinator = HostKeyTrustCoordinator(ui)
            val p = presentation()

            val leader = async { coordinator.request(p) }
            entered.await()
            val waiter = async { coordinator.request(p) }
            runCurrent() // 等待者真正并入同一组

            release.complete(Unit)

            // UI 异常归 UI 不可用 (不是 USER); 组只完成一次: 等待者拿到同一拒绝而非 Cancelled。
            val expected = HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE)
            assertEquals(expected, leader.await())
            assertEquals(expected, waiter.await())
            assertEquals(1, ui.prompts.size)
            assertEquals(0, coordinator.pendingCount())

            // 旧组没有留下残骸: 新请求是全新的一组, 能重新提示并得到答案。
            assertEquals(HostKeyTrustOutcome.Approved(p), coordinator.request(p))
            assertEquals(2, ui.prompts.size)
            assertEquals(0, coordinator.pendingCount())
        }
}
