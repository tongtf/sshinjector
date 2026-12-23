package cn.srv0.sshinjector.data.remote.ssh

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [HostKeyTrustGate] 的 UI 桥语义: 批准/拒绝/迟到答案/串行化/取消/UI 可见性。
 *
 * 全部用 `runTest` 虚拟时间 + [runCurrent] 驱动, 不 sleep, 也不赌真实线程时序;
 * 每个 `async` 请求都有界地被 await, 不留悬挂子协程。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HostKeyTrustGateTest {
    private fun presentation(
        host: String = "h.example",
        port: Int = 2222,
        fingerprintSha256: String = "SHA256:aaaa",
        keyType: String = "ssh-ed25519",
    ) = HostKeyPresentation(host, port, keyType, fingerprintSha256)

    /** coordinator 需要 gate 当 UI, gate 又需要 coordinator: 用惰性适配器打破构造环。 */
    private class GateUi(
        private val gate: () -> HostKeyTrustGate,
    ) : HostKeyTrustUi {
        @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
        override suspend fun confirm(presentation: HostKeyPresentation): HostKeyTrustAnswer =
            gate().confirm(presentation)
    }

    /**
     * 生产同构的 gate + coordinator。
     *
     * 闸门默认**不可见** (fail closed), 所以 [uiAvailable] 默认 true 模拟 MainActivity 已
     * onStart: 凡是要看到弹窗的用例都必须显式打开, 与生产接线一致。传 false 则保留默认,
     * 用于验证"Activity 未启动时不弹窗、不等超时"。
     */
    private fun fixture(
        timeoutMillis: Long = 120_000L,
        uiAvailable: Boolean = true,
    ): Pair<HostKeyTrustCoordinator, HostKeyTrustGate> {
        lateinit var gate: HostKeyTrustGate
        val coordinator = HostKeyTrustCoordinator(GateUi { gate }, timeoutMillis)
        gate = HostKeyTrustGate { coordinator }
        if (uiAvailable) gate.setUiAvailable(true)
        return coordinator to gate
    }

    @Before
    fun setUp() {
        // 日志出口与故障归因都是进程级单例: 上一个用例留下的节流窗口/审计环会吞掉本用例的断言。
        AppMetrics.resetSession()
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
    }

    @After
    fun tearDown() {
        AppMetrics.resetSession()
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
    }

    /** 审计环里的 WARNING 文案 (审计副本与普通流解耦: 缓冲满也丢不掉故障行)。 */
    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式: 两条规则互斥
    private fun warningMessages(): List<String> =
        AppLogHub.auditSnapshot().filter { it.level == LogLevel.WARNING }.map { it.message }

    @Test
    fun `pending starts null and answers without a prompt are ignored`() {
        val (_, gate) = fixture()

        assertNull(gate.pending.value)
        assertFalse(gate.approve(0L))
        assertFalse(gate.reject(0L))
        assertFalse(gate.approve(1L))
        assertNull(gate.pending.value)
    }

    @Test
    fun `approve publishes the presentation and releases the request`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()

            val shown = checkNotNull(gate.pending.value)
            assertEquals(p, shown.presentation)

            assertTrue(gate.approve(shown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(p), request.await())
            assertNull(gate.pending.value)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `reject completes the request as a user rejection`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()

            assertTrue(gate.reject(checkNotNull(gate.pending.value).requestId))
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.USER), request.await())
            assertNull(gate.pending.value)
        }

    @Test
    fun `a second answer for the same request is ignored`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()
            val id = checkNotNull(gate.pending.value).requestId

            assertTrue(gate.approve(id))
            assertFalse(gate.approve(id))
            assertFalse(gate.reject(id))
            runCurrent()

            assertNull(gate.pending.value)
            assertEquals(HostKeyTrustOutcome.Approved(p), request.await())
        }

    @Test
    fun `stale request id cannot answer a newer prompt`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val a = presentation(host = "a.example")
            val b = presentation(host = "b.example")
            val first = async { coordinator.request(a) }
            runCurrent()
            val firstId = checkNotNull(gate.pending.value).requestId
            assertTrue(gate.approve(firstId))
            runCurrent()

            val second = async { coordinator.request(b) }
            runCurrent()
            val secondShown = checkNotNull(gate.pending.value)
            assertNotEquals(firstId, secondShown.requestId)

            assertFalse(gate.approve(firstId))
            assertFalse(gate.reject(firstId))
            assertEquals("旧 id 不得动新提示", secondShown, gate.pending.value)

            assertTrue(gate.reject(secondShown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(a), first.await())
            assertEquals(HostKeyTrustOutcome.Rejected(b, HostKeyRejectReason.USER), second.await())
        }

    @Test
    fun `two hosts are shown one at a time`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val a = presentation(host = "a.example")
            val b = presentation(host = "b.example")
            val first = async { coordinator.request(a) }
            runCurrent()
            val firstShown = checkNotNull(gate.pending.value)

            val second = async { coordinator.request(b) }
            runCurrent()
            assertEquals("b 必须排队, 不能与 a 同时弹", firstShown.requestId, gate.pending.value?.requestId)

            assertTrue(gate.approve(firstShown.requestId))
            runCurrent()
            val secondShown = checkNotNull(gate.pending.value)
            assertEquals(b, secondShown.presentation)

            assertTrue(gate.approve(secondShown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(a), first.await())
            assertEquals(HostKeyTrustOutcome.Approved(b), second.await())
            assertNull(gate.pending.value)
        }

    @Test
    fun `same host requests merge into one pending prompt`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val requests = List(3) { async { coordinator.request(p) } }
            runCurrent()

            val shown = checkNotNull(gate.pending.value)
            assertTrue(gate.approve(shown.requestId))

            val outcomes = requests.awaitAll()
            assertTrue(outcomes.all { it is HostKeyTrustOutcome.Approved })
            assertNull(gate.pending.value)
        }

    @Test
    fun `cancelAll cancels the pending prompt and late answers cannot flip it`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()
            val id = checkNotNull(gate.pending.value).requestId

            gate.cancelAll()

            assertTrue("正常取消路径不得记 WARNING: ${warningMessages()}", warningMessages().isEmpty())
            assertNull(gate.pending.value)
            assertFalse("取消后的迟到批准必须被丢弃", gate.approve(id))
            assertFalse(gate.reject(id))
            val outcome = request.await()
            assertEquals(HostKeyTrustOutcome.Cancelled(p), outcome)
            assertFalse(
                "取消必须保持独立归因, 不得退化成 USER/UI_UNAVAILABLE: $outcome",
                outcome is HostKeyTrustOutcome.Rejected,
            )
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `cancelAll wins over an inline resumed prompt so the outcome is Cancelled`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            // Unconfined: 完成闸门答案会**当场**恢复提示者。旧顺序 (先完成答案, 再 cancelAll)
            // 下提示者会抢先把组收尾为 Rejected(USER), 本用例因此确定性失败。
            val request = async(UnconfinedTestDispatcher(testScheduler)) { coordinator.request(p) }
            runCurrent()
            val id = checkNotNull(gate.pending.value).requestId

            gate.cancelAll()

            assertNull(gate.pending.value)
            assertFalse("取消后的迟到批准必须被丢弃", gate.approve(id))
            assertFalse(gate.reject(id))
            assertEquals(HostKeyTrustOutcome.Cancelled(p), request.await())
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `cancelAll without a pending prompt is a no-op`() {
        val (coordinator, gate) = fixture()

        gate.cancelAll()

        assertNull(gate.pending.value)
        assertFalse(gate.approve(0L))
        assertFalse(gate.reject(0L))
        assertEquals(0, coordinator.pendingCount())
    }

    @Test
    fun `repeated cancelAll is idempotent and retires the pending answer`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()
            val id = checkNotNull(gate.pending.value).requestId

            gate.cancelAll()
            gate.cancelAll()
            gate.cancelAll()

            assertNull(gate.pending.value)
            assertFalse(gate.approve(id))
            assertFalse(gate.reject(id))
            assertEquals(HostKeyTrustOutcome.Cancelled(p), request.await())
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `cancelAll releases queued hosts without showing their dialog`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val a = presentation(host = "a.example")
            val b = presentation(host = "b.example")
            val first = async { coordinator.request(a) }
            runCurrent()
            val firstShown = checkNotNull(gate.pending.value)
            val second = async { coordinator.request(b) }
            runCurrent()
            assertEquals(firstShown.requestId, gate.pending.value?.requestId)

            gate.cancelAll()
            assertNull(gate.pending.value)
            runCurrent()
            assertNull("排队者不得为已取消的组再弹一次", gate.pending.value)

            assertEquals(HostKeyTrustOutcome.Cancelled(a), first.await())
            assertEquals(HostKeyTrustOutcome.Cancelled(b), second.await())
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `pending clears when the coordinator times out`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture(timeoutMillis = 1_000L)
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()
            checkNotNull(gate.pending.value)

            advanceTimeBy(1_000L)
            runCurrent()

            assertNull(gate.pending.value)
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.TIMEOUT), request.await())
        }

    @Test
    fun `a request after cancelAll prompts again`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val first = async { coordinator.request(p) }
            runCurrent()
            gate.cancelAll()
            assertEquals(HostKeyTrustOutcome.Cancelled(p), first.await())

            val second = async { coordinator.request(p) }
            runCurrent()
            val shown = checkNotNull(gate.pending.value)
            assertTrue(gate.approve(shown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(p), second.await())
            assertNull(gate.pending.value)
        }

    @Test
    fun `coordinator without ui rejects immediately`() =
        runTest(timeout = 30.seconds) {
            val coordinator = HostKeyTrustCoordinator(null)
            val p = presentation()

            val outcome = coordinator.request(p)

            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), outcome)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `default ui is unavailable so a background request fails fast without prompting`() =
        runTest(timeout = 30.seconds) {
            // Activity 未 onStart: 默认必须 fail closed —— 不弹窗, 更不许把 KEX 线程挂到 120s 超时。
            val (coordinator, gate) = fixture(uiAvailable = false)
            val p = presentation()

            val request = async { coordinator.request(p) }
            runCurrent()

            assertNull("默认不可见时不得发布 pending", gate.pending.value)
            assertEquals(
                HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE),
                request.await(),
            )
            assertEquals("不得留下等待组", 0, coordinator.pendingCount())
            assertEquals("不得推进虚拟时间 (即没有等提示超时)", 0L, testScheduler.currentTime)
        }

    @Test
    fun `enabling the ui after the fail closed default prompts the next request`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture(uiAvailable = false)
            val p = presentation()

            val blocked = async { coordinator.request(p) }
            runCurrent()
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), blocked.await())

            // MainActivity.onStart 的等价动作: 打开后同一域名能正常弹窗并作答。
            gate.setUiAvailable(true)
            val request = async { coordinator.request(p) }
            runCurrent()
            val shown = checkNotNull(gate.pending.value)
            assertEquals(p, shown.presentation)
            assertTrue(gate.approve(shown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(p), request.await())
            assertNull(gate.pending.value)
        }

    @Test
    fun `disabling again after enabling rejects pending and later requests`() =
        runTest(timeout = 30.seconds) {
            // MainActivity.onStop 的等价动作: 从打开状态再关闭, 在途与新请求都不得继续等待。
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()
            checkNotNull(gate.pending.value)

            gate.setUiAvailable(false)

            assertNull("禁用必须立刻清空 pending", gate.pending.value)
            assertEquals(
                HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE),
                request.await(),
            )

            val later = async { coordinator.request(p) }
            runCurrent()
            assertNull("禁用后新请求不得弹窗", gate.pending.value)
            assertEquals(
                HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE),
                later.await(),
            )
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `ui unavailable before request fails fast without prompting`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            gate.setUiAvailable(false)
            val p = presentation()

            val request = async { coordinator.request(p) }
            runCurrent()

            assertNull("无 UI 时不得发布 pending", gate.pending.value)
            // gate 返回 UI_UNAVAILABLE, coordinator 按 UI 不可用收尾 (同样 fail closed)。
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), request.await())
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `ui unavailable while pending rejects it and late answers are ignored`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()
            val id = checkNotNull(gate.pending.value).requestId

            gate.setUiAvailable(false)

            assertNull("禁用必须立刻清空 pending", gate.pending.value)
            assertFalse("禁用后的迟到批准必须被丢弃", gate.approve(id))
            assertFalse(gate.reject(id))
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), request.await())
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `ui unavailable releases queued waiters without showing their dialog`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val a = presentation(host = "a.example")
            val b = presentation(host = "b.example")
            val first = async { coordinator.request(a) }
            runCurrent()
            val firstShown = checkNotNull(gate.pending.value)
            val second = async { coordinator.request(b) }
            runCurrent()
            assertEquals(firstShown.requestId, gate.pending.value?.requestId)

            gate.setUiAvailable(false)
            runCurrent()

            assertNull("排队者不得在禁用后弹窗", gate.pending.value)
            assertEquals(HostKeyTrustOutcome.Rejected(a, HostKeyRejectReason.UI_UNAVAILABLE), first.await())
            assertEquals(HostKeyTrustOutcome.Rejected(b, HostKeyRejectReason.UI_UNAVAILABLE), second.await())
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `late approve after disable stays ignored even after re-enable`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()
            val id = checkNotNull(gate.pending.value).requestId

            gate.setUiAvailable(false)
            gate.setUiAvailable(true)

            assertFalse("恢复可见不得复活已拒绝的请求", gate.approve(id))
            assertFalse(gate.reject(id))
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), request.await())
        }

    @Test
    fun `re-enable restores prompting for new requests`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            gate.setUiAvailable(false)
            val blocked = async { coordinator.request(p) }
            runCurrent()
            assertNull(gate.pending.value)
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), blocked.await())

            gate.setUiAvailable(true)
            val request = async { coordinator.request(p) }
            runCurrent()
            val shown = checkNotNull(gate.pending.value)
            assertTrue(gate.approve(shown.requestId))

            assertEquals(HostKeyTrustOutcome.Approved(p), request.await())
            assertNull(gate.pending.value)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `disable rejects pending and queued requests and retires their ids`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val a = presentation(host = "a.example")
            val b = presentation(host = "b.example")
            val first = async { coordinator.request(a) }
            runCurrent()
            val firstShown = checkNotNull(gate.pending.value)
            val second = async { coordinator.request(b) }
            runCurrent()
            assertEquals("b 必须排队, 不能与 a 同时弹", firstShown.requestId, gate.pending.value?.requestId)

            gate.setUiAvailable(false)

            assertNull("禁用必须同步清空 pending", gate.pending.value)
            assertFalse("已清掉的请求不得再被批准", gate.approve(firstShown.requestId))
            assertFalse(gate.reject(firstShown.requestId))
            runCurrent()
            assertNull("排队者不得在禁用后补弹对话框", gate.pending.value)

            assertEquals(HostKeyTrustOutcome.Rejected(a, HostKeyRejectReason.UI_UNAVAILABLE), first.await())
            assertEquals(HostKeyTrustOutcome.Rejected(b, HostKeyRejectReason.UI_UNAVAILABLE), second.await())
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `two concurrent disable calls keep pending and generation consistent`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val request = async { coordinator.request(p) }
            runCurrent()
            val id = checkNotNull(gate.pending.value).requestId

            val firstDisable = async { gate.setUiAvailable(false) }
            val secondDisable = async { gate.setUiAvailable(false) }
            runCurrent()
            firstDisable.await()
            secondDisable.await()

            assertNull(gate.pending.value)
            assertFalse(gate.approve(id))
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), request.await())
            assertEquals(0, coordinator.pendingCount())

            // 状态未被破坏: 恢复可见后, 同域名的新请求仍能弹窗并被批准。
            gate.setUiAvailable(true)
            val next = async { coordinator.request(p) }
            runCurrent()
            val nextShown = checkNotNull(gate.pending.value)
            assertTrue(nextShown.requestId > id)
            assertTrue(gate.approve(nextShown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(p), next.await())
        }

    @Test
    fun `re-enable does not revive a disabled request but prompts and approves a new one`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val first = async { coordinator.request(p) }
            runCurrent()
            val firstId = checkNotNull(gate.pending.value).requestId

            gate.setUiAvailable(false)
            gate.setUiAvailable(true)

            assertFalse("恢复可见不得复活已拒绝的请求", gate.approve(firstId))
            assertFalse(gate.reject(firstId))
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), first.await())

            val second = async { coordinator.request(p) }
            runCurrent()
            val secondShown = checkNotNull(gate.pending.value)
            assertNotEquals(firstId, secondShown.requestId)
            assertTrue(gate.approve(secondShown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(p), second.await())
            assertNull(gate.pending.value)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `approve versus disable race yields exactly one outcome`() =
        runTest(timeout = 30.seconds) {
            // 交错 1: approve 先完成 -> Approved; 随后的禁用只能空过。
            run {
                val (coordinator, gate) = fixture()
                val p = presentation(host = "approve-first.example")
                val request = async { coordinator.request(p) }
                runCurrent()
                val id = checkNotNull(gate.pending.value).requestId

                val approveCall = async { gate.approve(id) }
                val disableCall = async { gate.setUiAvailable(false) }
                runCurrent()
                assertTrue(approveCall.await())
                disableCall.await()

                assertEquals(HostKeyTrustOutcome.Approved(p), request.await())
                assertNull(gate.pending.value)
                assertFalse("结果已定后迟到的拒绝必须被丢弃", gate.reject(id))
                assertEquals(0, coordinator.pendingCount())
            }
            // 交错 2: 禁用先完成 -> Rejected(UI_UNAVAILABLE); 随后的批准只能返回 false。
            run {
                val (coordinator, gate) = fixture()
                val p = presentation(host = "disable-first.example")
                val request = async { coordinator.request(p) }
                runCurrent()
                val id = checkNotNull(gate.pending.value).requestId

                val disableCall = async { gate.setUiAvailable(false) }
                val approveCall = async { gate.approve(id) }
                runCurrent()
                disableCall.await()
                assertFalse(approveCall.await())

                assertEquals(
                    HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE),
                    request.await(),
                )
                assertNull(gate.pending.value)
                assertEquals(0, coordinator.pendingCount())
            }
        }

    @Test
    fun `a request after the race gets a new request id and can be approved`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val raced = async { coordinator.request(p) }
            runCurrent()
            val racedId = checkNotNull(gate.pending.value).requestId

            gate.setUiAvailable(false)
            assertEquals(HostKeyTrustOutcome.Rejected(p, HostKeyRejectReason.UI_UNAVAILABLE), raced.await())
            gate.setUiAvailable(true)

            val next = async { coordinator.request(p) }
            runCurrent()
            val nextShown = checkNotNull(gate.pending.value)
            assertTrue("新请求必须拿到更大的 requestId", nextShown.requestId > racedId)
            assertTrue(gate.approve(nextShown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(p), next.await())
            assertNull(gate.pending.value)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `caller cancellation clears the pending prompt and closes the coordinator group`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val caller = async { coordinator.request(p) }
            runCurrent()
            val shown = checkNotNull(gate.pending.value)
            val waiter = async { coordinator.request(p) }
            runCurrent() // 等待者并入同一组

            caller.cancel()
            caller.join()

            assertTrue("调用方必须因取消而结束", caller.isCancelled)
            // clearIfCurrent: 没有用户答案就退出 → 答案按 UI_UNAVAILABLE 收尾, pending 复位。
            assertNull(gate.pending.value)
            assertFalse("取消后的迟到批准必须被丢弃", gate.approve(shown.requestId))
            assertFalse(gate.reject(shown.requestId))
            // 组的 finally 以 Cancelled 收尾: 同组等待者立刻返回, 不会挂到 120s 超时。
            assertEquals(HostKeyTrustOutcome.Cancelled(p), waiter.await())
            assertEquals(0, coordinator.pendingCount())

            // 旧提示已退役: 新请求重新弹窗, requestId 继续递增。
            val next = async { coordinator.request(p) }
            runCurrent()
            val nextShown = checkNotNull(gate.pending.value)
            assertTrue(nextShown.requestId > shown.requestId)
            assertTrue(gate.approve(nextShown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(p), next.await())
            assertNull(gate.pending.value)
        }

    @Test
    fun `disable followed by caller cancellation leaves pending null exactly once`() =
        runTest(timeout = 30.seconds) {
            val (coordinator, gate) = fixture()
            val p = presentation()
            val caller = async { coordinator.request(p) }
            runCurrent()
            val shown = checkNotNull(gate.pending.value)

            // 先禁用清掉提示 (代际递增), 再取消调用方: clearIfCurrent 的第二轮清理必须无害。
            gate.setUiAvailable(false)
            caller.cancel()
            caller.join()

            assertNull(gate.pending.value)
            assertFalse(gate.approve(shown.requestId))
            assertFalse(gate.reject(shown.requestId))
            assertEquals(0, coordinator.pendingCount())

            // 双重清理没有破坏状态: 恢复可见后新请求仍能弹窗并被批准。
            gate.setUiAvailable(true)
            val next = async { coordinator.request(p) }
            runCurrent()
            val nextShown = checkNotNull(gate.pending.value)
            assertTrue(nextShown.requestId > shown.requestId)
            assertTrue(gate.approve(nextShown.requestId))
            assertEquals(HostKeyTrustOutcome.Approved(p), next.await())
            assertNull(gate.pending.value)
            assertEquals(0, coordinator.pendingCount())
        }

    @Test
    fun `cancelAll completes the pending answer when the coordinator provider throws`() =
        runTest(timeout = 30.seconds) {
            // 提供者本身抛异常 (协调器不可用): cancelAll 必须吞掉并记 WARNING,
            // 且仍在 finally 里收尾答案, 不能让提示者挂到 120s 提示超时。
            val gate = HostKeyTrustGate { error("provider boom") }
            gate.setUiAvailable(true) // 闸门默认不可见: 本用例要验证 cancelAll 的降级, 不是入口快速失败
            val p = presentation()
            val request = async { gate.confirm(p) }
            runCurrent()
            val id = checkNotNull(gate.pending.value).requestId

            gate.cancelAll() // 不得抛出

            // 降级必须留证据: 恰好一条 WARNING, 含静态前缀 (故障归因按它计数) 与提供者的异常信息。
            val warnings = warningMessages()
            assertEquals("取消失败必须恰好记一条 WARNING: $warnings", 1, warnings.size)
            val message = warnings.single()
            assertTrue("缺少静态前缀: $message", message.contains("主机密钥确认取消失败"))
            assertTrue("缺少提供者的异常信息: $message", message.contains("provider boom"))

            assertNull(gate.pending.value)
            assertFalse("取消后的迟到批准必须被丢弃", gate.approve(id))
            assertFalse(gate.reject(id))
            assertEquals(HostKeyTrustAnswer.REJECTED, request.await())

            // 复位后无关操作不得复现该 WARNING (审计环是进程级单例, 不能只靠 @After 才清)。
            AppLogHub.resetForTest()
            AppLogHub.clearLogs()
            val (coordinator, healthyGate) = fixture()
            val unrelated = async { coordinator.request(p) }
            runCurrent()
            healthyGate.cancelAll()
            assertTrue("复位后无关取消不得复现 WARNING: ${warningMessages()}", warningMessages().isEmpty())
            assertEquals(HostKeyTrustOutcome.Cancelled(p), unrelated.await())
        }
}
