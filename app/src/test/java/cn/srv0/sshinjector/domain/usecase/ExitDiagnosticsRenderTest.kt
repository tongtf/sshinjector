package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.tunnel.SessionTraffic
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多出口诊断段的合并/渲染 (纯函数: 不建 TunnelManager、不碰插件、无 Android 依赖):
 * 失败原因单行化 + 代理对安全截断 + 过渡期同 id 去重 (活动优先) + 失败条目上限。
 */
class ExitDiagnosticsRenderTest {
    private fun failed(
        id: String,
        lastError: String,
        failTotal: Long = 1,
        serverHost: String = "$id.example.com",
    ): TunnelManager.ExitSnapshot =
        TunnelManager.ExitSnapshot(
            id = id,
            label = id,
            serverHost = serverHost,
            health = ExitHealth.Failed,
            activeConnections = 0,
            connTotal = 0,
            failTotal = failTotal,
            degradeTotal = 0,
            lastError = lastError,
            startedAt = 0,
        )

    /** 渲染片段里 ` · ` 之后最后一段 = 原因本身。 */
    private fun reasonOf(text: String): String = text.substringAfterLast(" · ")

    /** 测试助手: 参数与生产 `ExitSnapshot` 一一对应, 便于逐字段构造 (detekt 阈值只针对生产代码)。 */
    @Suppress("LongParameterList")
    private fun active(
        id: String,
        activeConnections: Int = 0,
        sessionTraffic: SessionTraffic? = null,
        health: ExitHealth = ExitHealth.Ready,
        failTotal: Long = 0,
        degradeTotal: Long = 0,
        serverHost: String = "$id.example.com",
    ): TunnelManager.ExitSnapshot =
        TunnelManager.ExitSnapshot(
            id = id,
            label = id,
            serverHost = serverHost,
            health = health,
            activeConnections = activeConnections,
            connTotal = 0,
            failTotal = failTotal,
            degradeTotal = degradeTotal,
            lastError = "",
            startedAt = 0,
            sessionTraffic = sessionTraffic,
        )

    // ------------------------------------------------------------------ 单行化 + 截断

    @Test
    fun `multi line failure reason is folded into one line`() {
        val text = failed("hk", "boom\n  at a.b(C.kt:1)\r\ncaused by: x\r").renderFailedExit()

        assertEquals(
            "出口 hk(hk.example.com): 0 连 · Failed · 失败 1 · boom at a.b(C.kt:1) caused by: x",
            text,
        )
        assertFalse("不得残留换行", text.contains('\n') || text.contains('\r'))
    }

    @Test
    fun `normal single line reason keeps the historical format`() {
        assertEquals(
            "出口 hk(hk.example.com): 0 连 · Failed · 失败 3 · boom",
            failed("hk", "boom", failTotal = 3).renderFailedExit(),
        )
        assertEquals(
            "主出口(hk.example.com): 0 连 · Failed · 失败 1 · 启动失败",
            failed(ExitId.DEFAULT, "  ", serverHost = "hk.example.com").renderFailedExit(),
        )
    }

    @Test
    fun `overlong reason keeps the bounded prefix plus ellipsis`() {
        val reason = reasonOf(failed("hk", "x".repeat(400)).renderFailedExit())

        assertEquals("x".repeat(160) + "…", reason)
    }

    @Test
    fun `truncation never splits a surrogate pair`() {
        // 第 160 个 UTF-16 单元正好是 emoji 的高代理: 直接 take(160) 会切出孤立代理。
        val reason = reasonOf(failed("hk", "x".repeat(159) + "\uD83D\uDE00" + "y".repeat(10)).renderFailedExit())

        assertEquals("x".repeat(159) + "…", reason)
        assertFalse("不得留下孤立代理", reason.dropLast(1).last().isHighSurrogate())
    }

    // ------------------------------------------------------------------ 活动出口渲染

    @Test
    fun `active exit renders connections traffic health and counters`() {
        val text =
            active(
                "jp",
                activeConnections = 2,
                sessionTraffic = SessionTraffic(upBytes = 1_500, downBytes = 2_048, connections = 5),
                failTotal = 3,
                degradeTotal = 1,
            ).renderActiveExit()

        assertEquals("出口 jp(jp.example.com): 2 连 · ↑1.5KB ↓2.0KB · Ready · 失败 3 · 降级 1", text)
    }

    @Test
    fun `active exit without traffic keeps the historical format`() {
        assertEquals("出口 jp(jp.example.com): 0 连 · Ready", active("jp").renderActiveExit())
        assertEquals(
            "主出口(hk.example.com): 0 连 · Ready",
            active(ExitId.DEFAULT, serverHost = "hk.example.com").renderActiveExit(),
        )
    }

    // ------------------------------------------------------------------ 合并 / 去重 / 上限

    @Test
    fun `merged entries are ordered by id`() {
        val text =
            buildExitDiagnostics(
                active = listOf(ExitDiagnosticEntry("jp", "jp active")),
                failed = listOf(ExitDiagnosticEntry("hk", "hk failed")),
            )

        assertEquals("hk failed · jp active", text)
    }

    @Test
    fun `duplicate id renders once and the active entry wins`() {
        val text =
            buildExitDiagnostics(
                active = listOf(ExitDiagnosticEntry("hk", "出口 hk(hk.example.com): 2 连 · Ready")),
                failed =
                    listOf(
                        ExitDiagnosticEntry("hk", "出口 hk(hk.example.com): 0 连 · Failed"),
                        ExitDiagnosticEntry("jp", "出口 jp(jp.example.com): 0 连 · Failed"),
                    ),
            )

        assertEquals(
            "出口 hk(hk.example.com): 2 连 · Ready · 出口 jp(jp.example.com): 0 连 · Failed",
            text,
        )
        assertEquals("同 id 只能出现一次", 1, Regex("出口 hk").findAll(text).count())
    }

    @Test
    fun `failed entries are capped and the remainder is only counted`() {
        val failed = (0 until 12).map { ExitDiagnosticEntry("e" + it.toString().padStart(2, '0'), "e$it failed") }

        val text = buildExitDiagnostics(active = emptyList(), failed = failed)

        assertEquals("最多 8 条: $text", 8, Regex("""e\d+ failed""").findAll(text).count())
        assertTrue("被截掉的必须报数量: $text", text.endsWith("另 4 个失败出口"))
        assertFalse("第 9 条起不得再列出: $text", text.contains("e8 failed"))
    }

    @Test
    fun `a failed entry shadowed by an active one does not consume a display slot`() {
        val active = listOf(ExitDiagnosticEntry("e00", "e00 active"))
        val failed = (0 until 12).map { ExitDiagnosticEntry("e" + it.toString().padStart(2, '0'), "e$it failed") }

        val text = buildExitDiagnostics(active = active, failed = failed)

        assertTrue(text.startsWith("e00 active"))
        assertFalse("被活动条目代表后不再渲染失败版本: $text", text.contains("e00 failed"))
        assertTrue("去重后 11 条: 8 条展示 + 3 条只报数量: $text", text.endsWith("另 3 个失败出口"))
    }

    @Test
    fun `no exits keeps the historical fallback text`() {
        assertEquals("无运行中的出口", buildExitDiagnostics(active = emptyList(), failed = emptyList()))
    }
}
