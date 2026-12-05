package cn.srv0.sshinjector.domain.obs

import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** 建连早期失败路径没有 disconnect(), 汇总必须能单独输出且只输出一次。 */
class AppMetricsSummaryOnceTest {
    @After
    fun tearDown() = AppMetrics.resetSession()

    @Test
    fun `summary once returns text only on the first call`() {
        AppMetrics.resetSession()
        AppMetrics.record(LogLevel.ERROR, "连接失败")
        // 断言**内容**而不是"非空": 汇总的类数/次数/静态键都是排障判据
        assertEquals("故障归因 · 本会话 1 类 1 次 — 连接失败 ×1", AppMetrics.summaryOnce())
        assertEquals("", AppMetrics.summaryOnce())
    }

    @Test
    fun `an early empty summary does not consume the once per session token`() {
        AppMetrics.resetSession()
        assertEquals("", AppMetrics.summaryOnce())
        AppMetrics.record(LogLevel.ERROR, "连接失败")
        assertEquals("故障归因 · 本会话 1 类 1 次 — 连接失败 ×1", AppMetrics.summaryOnce())
        assertEquals("", AppMetrics.summaryOnce())
    }

    @Test
    fun `resetSession allows a new session to emit again`() {
        AppMetrics.resetSession()
        AppMetrics.record(LogLevel.WARNING, "上行背压丢段 ·a.example — 1448B")
        // normalize 必须把 ` — <细节>` 切掉, 否则每个域名各成一键, 汇总退化成"每类各 1 次"
        assertEquals("故障归因 · 本会话 1 类 1 次 — 上行背压丢段 ×1", AppMetrics.summaryOnce())

        AppMetrics.resetSession()
        AppMetrics.record(LogLevel.WARNING, "上行背压丢段")
        assertEquals(
            "resetSession 后必须能重新输出 (本会话口径)",
            "故障归因 · 本会话 1 类 1 次 — 上行背压丢段 ×1",
            AppMetrics.summaryOnce(),
        )
    }
}
