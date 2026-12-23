package cn.srv0.sshinjector.ui

import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * [StatusDisplay.build] 的状态 → 文案映射。
 *
 * 纯 JVM: 文案由 [RecordingResolver] 用**互不相同的 token** 代替真实资源 (真实文案的多语言
 * 完整性由 MainViewModelFormatTest 的 DOM 校验负责), 这里锁的是"哪个状态取哪个资源 id"
 * 以及 failedStep / connectStage 的优先级。
 */
class StatusDisplayTest {
    @Test
    fun `disconnected and failed use their base labels`() {
        val disconnected = RecordingResolver()
        assertEquals("disconnected", StatusDisplay.build(VpnState(), disconnected))
        assertEquals(listOf(R.string.status_disconnected), disconnected.calls)

        val failed = RecordingResolver()
        assertEquals("failed", StatusDisplay.build(VpnState(status = VpnState.VpnStatus.Failed), failed))
        assertEquals(listOf(R.string.status_failed), failed.calls)
    }

    @Test
    fun `connecting without a stage falls back to the plain connecting label`() {
        val resolver = RecordingResolver()
        assertEquals(
            "connecting",
            StatusDisplay.build(VpnState(status = VpnState.VpnStatus.Connecting), resolver),
        )
        assertEquals(listOf(R.string.status_connecting), resolver.calls)
    }

    @Test
    fun `connecting resolves every connect stage`() {
        ConnectStage.entries.forEach { stage ->
            assertNotEquals("ConnectStage.${stage.name} 必须有 labelRes", 0, stage.labelRes)
            val resolver = RecordingResolver()
            assertEquals(
                "stage:${stage.name}",
                StatusDisplay.build(
                    VpnState(status = VpnState.VpnStatus.Connecting, connectStage = stage),
                    resolver,
                ),
            )
            assertEquals(listOf(stage.labelRes), resolver.calls)
        }
    }

    @Test
    fun `failed step wins over connect stage while connecting`() {
        val resolver = RecordingResolver()
        val state =
            VpnState(
                status = VpnState.VpnStatus.Connecting,
                connectStage = ConnectStage.TUN,
                failedStep = HealthStep.TUN,
            )
        assertEquals("failedStep:health:TUN", StatusDisplay.build(state, resolver))
        assertEquals(listOf(HealthStep.TUN.labelRes, R.string.status_failed_step), resolver.calls)
        assertFalse(
            "failedStep 优先时不得再解析阶段文案",
            resolver.calls.contains(ConnectStage.TUN.labelRes),
        )
    }

    @Test
    fun `connected distinguishes healthy verifying and degraded`() {
        val healthy = RecordingResolver()
        assertEquals(
            "connected",
            StatusDisplay.build(VpnState(status = VpnState.VpnStatus.Connected, verified = true), healthy),
        )
        assertEquals(listOf(R.string.status_connected), healthy.calls)

        val verifying = RecordingResolver()
        assertEquals(
            "verifying",
            StatusDisplay.build(VpnState(status = VpnState.VpnStatus.Connected), verifying),
        )
        assertEquals(listOf(R.string.status_verifying), verifying.calls)

        val degraded = RecordingResolver()
        val degradedText =
            StatusDisplay.build(
                VpnState(status = VpnState.VpnStatus.Connected, failedStep = HealthStep.DNS),
                degraded,
            )
        assertEquals("degraded:health:DNS", degradedText)
        assertNotEquals("connected", degradedText)
        assertEquals(listOf(HealthStep.DNS.labelRes, R.string.status_degraded), degraded.calls)
    }

    @Test
    fun `disconnecting uses the disconnecting label`() {
        val resolver = RecordingResolver()
        assertEquals(
            "disconnecting",
            StatusDisplay.build(VpnState(status = VpnState.VpnStatus.Disconnecting), resolver),
        )
        assertEquals(listOf(R.string.status_disconnecting), resolver.calls)
    }

    @Test
    fun `resolver call count per state`() {
        // 只数"步骤文案"的解析次数: Disconnecting 丢弃步骤文案、Disconnected 无步骤, 都必须是 0 次;
        // 会展示步骤的分支恰好 1 次。
        fun stepCalls(state: VpnState): Int {
            val resolver = RecordingResolver()
            StatusDisplay.build(state, resolver)
            return state.failedStep?.let { step -> resolver.calls.count { it == step.labelRes } } ?: 0
        }

        assertEquals(
            "Disconnecting 不得解析步骤文案",
            0,
            stepCalls(VpnState(status = VpnState.VpnStatus.Disconnecting, failedStep = HealthStep.TUN)),
        )
        assertEquals(0, stepCalls(VpnState()))
        assertEquals(1, stepCalls(VpnState(status = VpnState.VpnStatus.Connected, failedStep = HealthStep.DNS)))
        assertEquals(1, stepCalls(VpnState(status = VpnState.VpnStatus.Connecting, failedStep = HealthStep.SSH)))
        assertEquals(1, stepCalls(VpnState(status = VpnState.VpnStatus.Failed, failedStep = HealthStep.REMOTE)))
        assertEquals(1, stepCalls(VpnState(status = VpnState.VpnStatus.Disconnected, failedStep = HealthStep.TUN)))
    }

    @Test
    fun `disconnecting with a failed step keeps the plain label`() {
        val resolver = RecordingResolver()
        assertEquals(
            "disconnecting",
            StatusDisplay.build(
                VpnState(status = VpnState.VpnStatus.Disconnecting, failedStep = HealthStep.PROXY),
                resolver,
            ),
        )
        assertEquals(listOf(R.string.status_disconnecting), resolver.calls)
    }

    @Test
    fun `disconnected with a failed step keeps the step attribution`() {
        val resolver = RecordingResolver()
        assertEquals(
            "failedStep:health:DNS",
            StatusDisplay.build(
                VpnState(status = VpnState.VpnStatus.Disconnected, failedStep = HealthStep.DNS),
                resolver,
            ),
        )
        assertEquals(listOf(HealthStep.DNS.labelRes, R.string.status_failed_step), resolver.calls)
    }

    @Test
    fun `a side effecting resolver proves the discarded step is never invoked`() {
        val resolved = mutableListOf<Int>()
        val resolver: (Int) -> String = { id ->
            resolved += id
            if (id == HealthStep.TUN.labelRes) {
                throw AssertionError("Disconnecting 不得解析步骤文案")
            }
            statusLabels[id] ?: throw AssertionError("未预期的 R.string id 0x${Integer.toHexString(id)}")
        }
        assertEquals(
            "disconnecting",
            StatusDisplay.build(
                VpnState(status = VpnState.VpnStatus.Disconnecting, failedStep = HealthStep.TUN),
                resolver,
            ),
        )
        assertEquals(listOf(R.string.status_disconnecting), resolved)
    }

    @Test
    fun `every health step resolves through its label resource`() {
        HealthStep.entries.forEach { step ->
            assertNotEquals("HealthStep.${step.name} 必须有 labelRes", 0, step.labelRes)
            val resolver = RecordingResolver()
            assertEquals(
                "failedStep:health:${step.name}",
                StatusDisplay.build(
                    VpnState(status = VpnState.VpnStatus.Failed, failedStep = step),
                    resolver,
                ),
            )
            assertEquals(listOf(step.labelRes, R.string.status_failed_step), resolver.calls)
        }
    }

    @Test
    fun `unknown resolver fallback never crashes`() {
        val states =
            listOf(
                VpnState(),
                VpnState(status = VpnState.VpnStatus.Connecting, connectStage = ConnectStage.ROUTES),
                VpnState(status = VpnState.VpnStatus.Connecting, failedStep = HealthStep.SSH),
                VpnState(status = VpnState.VpnStatus.Connected, failedStep = HealthStep.FORWARD),
                VpnState(status = VpnState.VpnStatus.Disconnecting),
                VpnState(status = VpnState.VpnStatus.Failed),
            )
        states.forEach { state ->
            // resolver 不认识任何 id → 全走兜底文案 (无 %s, format 必须容忍多余参数)
            assertEquals("?", StatusDisplay.build(state) { "?" })
        }
    }

    /** 记录每次解析的 id; 未登记 id 显式失败 (防止 StatusDisplay 换错资源还静默通过)。 */
    private class RecordingResolver : (Int) -> String {
        val calls = mutableListOf<Int>()

        override fun invoke(resId: Int): String {
            calls += resId
            return statusLabels[resId]
                ?: throw AssertionError("未预期的 R.string id 0x${Integer.toHexString(resId)}")
        }
    }
}

/**
 * 假资源表: token 互不相同即可区分状态; 两条带 `%s` 的模板对应生产里
 * `status_degraded` / `status_failed_step` 的 `.format(stepText)`。
 */
private val statusLabels: Map<Int, String> =
    mutableMapOf(
        R.string.status_connected to "connected",
        R.string.status_verifying to "verifying",
        R.string.status_connecting to "connecting",
        R.string.status_disconnecting to "disconnecting",
        R.string.status_failed to "failed",
        R.string.status_disconnected to "disconnected",
        R.string.status_degraded to "degraded:%s",
        R.string.status_failed_step to "failedStep:%s",
    ).apply {
        HealthStep.entries.forEach { put(it.labelRes, "health:${it.name}") }
        ConnectStage.entries.forEach { put(it.labelRes, "stage:${it.name}") }
    }
