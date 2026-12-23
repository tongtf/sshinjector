package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [DataPlaneSnapshot] 的文案与速率算术。
 *
 * 锁的是**方向语义** (AGENTS.md 记录过把"写 TUN"当上行打印, 把排障带偏):
 * `upBytes` = 读 TUN = 上行, `downBytes` = 写 TUN = 下行。
 * 同时锁住每个排障字段都还在 —— 这条日志是无 adb 现场唯一的观测面, 静默丢字段等于丢线索。
 */
class DataPlaneSnapshotTest {
    @Suppress("LongParameterList") // 快照构造器: 字段逐一显式
    private fun snapshot(
        up: Long = 1000,
        down: Long = 2000,
        failure: String = "",
        exitDiagnostics: String = "",
        logDropped: Long = 0,
        auditLines: Int = 0,
        auditDropped: Long = 0,
        dnsTagRejected: Long = 0,
        reconcilerJobs: Int = 0,
    ) = DataPlaneSnapshot(
        upBytes = up,
        downBytes = down,
        packetsReceived = 11,
        packetsSent = 22,
        rateText = "↑1 B/s ↓2 B/s",
        tunControlDropped = 3,
        tunControlDroppedBytes = 300,
        tunTrailingDropped = 7,
        tunNoInterfaceDropped = 5,
        logDropped = logDropped,
        auditLines = auditLines,
        auditDropped = auditDropped,
        dnsTagRejected = dnsTagRejected,
        reconcilerJobs = reconcilerJobs,
        resourceDiagnostics = "TUN 写队列 2 · 假 IP 映射 9/16384",
        tcpDiagnostics = "TCP 连接=1",
        udpDiagnostics = "UDP 丢弃 2 个",
        ipv6Diagnostics = "IPv6 NA=4",
        tunnelDiagnostics = "SA 通道数=2",
        failureSummary = failure,
        exitDiagnostics = exitDiagnostics,
    )

    @Test
    fun `up is the read side and down is the write side`() {
        val text = snapshot(up = 111, down = 999).render()
        assertTrue("上行必须来自读 TUN 计数: $text", text.contains("上行 111 B"))
        assertTrue("下行必须来自写 TUN 计数: $text", text.contains("下行 999 B"))
        // 反向拼接是最容易犯的错, 显式断言顺序
        assertTrue(text.contains("上行 111 B / 下行 999 B"))
    }

    @Test
    fun `every triage field survives rendering`() {
        val text = snapshot().render()
        assertTrue(text.startsWith("数据面快照 · "))
        assertTrue(text.contains("包 ↑11 ↓22"))
        assertTrue(text.contains("↑1 B/s ↓2 B/s"))
        assertTrue(text.contains("TUN 写丢弃 3 个(300B 控制包)"))
        assertTrue(text.contains("TUN 残留未解析 7B"))
        assertTrue(text.contains("TUN 接口空丢包 5"))
        assertTrue(text.contains("日志丢弃 0"))
        assertTrue(text.contains("审计日志 0(丢弃 0)"))
        assertTrue(text.contains("DNS 代际拒绝 0"))
        assertTrue(text.contains("TUN 写队列 2"))
        assertTrue(text.contains("假 IP 映射 9/16384"))
        assertTrue(text.contains("TCP 连接=1"))
        assertTrue(text.contains("UDP 丢弃 2 个"))
        assertTrue(text.contains("IPv6 NA=4"))
        assertTrue(text.contains("SA 通道数=2"))
    }

    @Test
    fun `log drop counter renders zero explicitly instead of being omitted`() {
        val text = snapshot(logDropped = 0).render()
        assertTrue("0 也必须显式渲染 (字段缺失与 0 是两回事): $text", text.contains("日志丢弃 0"))
        assertTrue(
            "紧邻其它丢弃计数与资源节, 顺序固定: $text",
            text.contains("TUN 接口空丢包 5 · 日志丢弃 0 · 审计日志 0(丢弃 0) · DNS 代际拒绝 0 · reconciler 子任务 0 · TUN 写队列 2"),
        )
    }

    @Test
    fun `non zero log drop counter changes only its own field`() {
        val zero = snapshot(logDropped = 0).render()
        val dropped = snapshot(logDropped = 37).render()
        assertTrue("非零值必须原样出现: $dropped", dropped.contains("日志丢弃 37"))
        // 逐字对账: 除该字段外所有字段与分隔符必须不变 (新增字段不得扰动周围字段)
        assertEquals("只允许日志丢弃字段变化", zero, dropped.replace("日志丢弃 37", "日志丢弃 0"))
    }

    @Test
    fun `audit ring counters render zero explicitly next to log drops`() {
        val text = snapshot(auditLines = 0, auditDropped = 0).render()
        assertTrue(
            "0 也必须显式渲染 (空环与字段缺失是两回事): $text",
            text.contains("审计日志 0(丢弃 0)"),
        )
        assertTrue(
            "紧邻日志丢弃, 顺序固定: $text",
            text.contains("日志丢弃 0 · 审计日志 0(丢弃 0) · DNS 代际拒绝 0 · reconciler 子任务 0 · TUN 写队列 2"),
        )
    }

    @Test
    fun `non zero audit counters change only the audit field`() {
        val zero = snapshot(auditLines = 0, auditDropped = 0).render()
        val audit = snapshot(auditLines = 17, auditDropped = 4).render()
        assertTrue("非零值必须原样出现: $audit", audit.contains("审计日志 17(丢弃 4)"))
        // 逐字对账: 审计字段以外 (含紧跟其后的资源节) 必须逐字节不变
        assertEquals(
            "只允许审计日志字段变化",
            zero,
            audit.replace("审计日志 17(丢弃 4)", "审计日志 0(丢弃 0)"),
        )
    }

    @Test
    fun `audit counters are independent from the ordinary log drop counter`() {
        // 普通流丢行但审计环完整: 两个字段各说各的事实, 不得互相推导
        val text = snapshot(logDropped = 42, auditLines = 3, auditDropped = 0).render()
        assertTrue(text.contains("日志丢弃 42"))
        assertTrue(text.contains("审计日志 3(丢弃 0)"))
    }

    @Test
    fun `dns tag rejected counter renders zero explicitly next to the audit counters`() {
        val text = snapshot(dnsTagRejected = 0).render()
        assertTrue("0 也必须显式渲染 (字段缺失与 0 是两回事): $text", text.contains("DNS 代际拒绝 0"))
        assertTrue(
            "紧邻日志/审计计数, 顺序固定: $text",
            text.contains("日志丢弃 0 · 审计日志 0(丢弃 0) · DNS 代际拒绝 0 · reconciler 子任务 0 · TUN 写队列 2"),
        )
    }

    @Test
    fun `non zero dns tag rejected changes only its own field`() {
        val zero = snapshot(dnsTagRejected = 0).render()
        val rejected = snapshot(dnsTagRejected = 7).render()
        assertTrue("非零值必须原样出现: $rejected", rejected.contains("DNS 代际拒绝 7"))
        // 逐字对账: 除该字段外所有字段与分隔符必须不变 (新增字段不得扰动周围字段)
        assertEquals(
            "只允许 DNS 代际拒绝字段变化",
            zero,
            rejected.replace("DNS 代际拒绝 7", "DNS 代际拒绝 0"),
        )
    }

    @Test
    fun `dns tag rejected is independent from log drop and audit counters`() {
        // 三个字段各说各的事实: 普通流丢行 / 审计环行数与淘汰数 / 出口代际拒绝, 不得互相推导
        val mixed = snapshot(logDropped = 42, auditLines = 3, auditDropped = 1, dnsTagRejected = 9).render()
        assertTrue(mixed.contains("日志丢弃 42"))
        assertTrue(mixed.contains("审计日志 3(丢弃 1)"))
        assertTrue(mixed.contains("DNS 代际拒绝 9"))
        // 反向: 只改代际拒绝, 另两个字段 (及其余全部字段) 逐字不变
        val bumped = snapshot(logDropped = 42, auditLines = 3, auditDropped = 1, dnsTagRejected = 10).render()
        assertEquals(mixed, bumped.replace("DNS 代际拒绝 10", "DNS 代际拒绝 9"))
    }

    @Test
    fun `reconciler jobs render zero explicitly next to the dns generation counter`() {
        val text = snapshot(reconcilerJobs = 0).render()
        assertTrue("0 也必须显式渲染 (字段缺失与 0 是两回事): $text", text.contains("reconciler 子任务 0"))
        assertTrue(
            "紧邻日志/审计/代际计数, 顺序固定: $text",
            text.contains("日志丢弃 0 · 审计日志 0(丢弃 0) · DNS 代际拒绝 0 · reconciler 子任务 0 · TUN 写队列 2"),
        )
    }

    @Test
    fun `non zero reconciler jobs change only their own field`() {
        val zero = snapshot(reconcilerJobs = 0).render()
        val grown = snapshot(reconcilerJobs = 3).render()
        assertTrue("非零值必须原样出现: $grown", grown.contains("reconciler 子任务 3"))
        // 逐字对账: 除该字段外所有字段与分隔符必须不变 (新增字段不得扰动周围字段)
        assertEquals(
            "只允许 reconciler 子任务字段变化",
            zero,
            grown.replace("reconciler 子任务 3", "reconciler 子任务 0"),
        )
    }

    @Test
    fun `reconciler jobs are independent from log audit and dns generation counters`() {
        // 四个字段各说各的事实: 普通流丢行 / 审计环 / 出口代际拒绝 / 对账 scope 子任务, 不得互相推导
        val mixed =
            snapshot(logDropped = 42, auditLines = 3, auditDropped = 1, dnsTagRejected = 9, reconcilerJobs = 2)
                .render()
        assertTrue(mixed.contains("日志丢弃 42"))
        assertTrue(mixed.contains("审计日志 3(丢弃 1)"))
        assertTrue(mixed.contains("DNS 代际拒绝 9"))
        assertTrue(mixed.contains("reconciler 子任务 2"))
        // 反向: 只改对账子任务数, 另三个字段 (及其余全部字段) 逐字不变
        val bumped =
            snapshot(logDropped = 42, auditLines = 3, auditDropped = 1, dnsTagRejected = 9, reconcilerJobs = 3)
                .render()
        assertEquals(mixed, bumped.replace("reconciler 子任务 3", "reconciler 子任务 2"))
    }

    @Test
    fun `dns tag rejected and reconciler jobs have no constructor defaults`() {
        // KDoc 承诺 "0 也显式打印 (字段缺失与 0 必须可分)": 一旦带默认值, 采样点漏传就会静默
        // 渲染成健康的 0, 承诺失效。去掉默认值后由编译器强制每个采样点显式取值
        // (生产采样点见 VpnStatsPublisher.emitDataPlaneSnapshot)。
        val decls =
            snapshotSource()
                .lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("val dnsTagRejected:") || it.startsWith("val reconcilerJobs:") }
                .toList()
        assertEquals("两个字段都必须仍是构造参数 (实际: $decls)", 2, decls.size)
        decls.forEach { decl ->
            assertTrue("不得再有默认值 (采样点必须显式传入): $decl", !decl.contains("="))
        }
    }

    private fun snapshotSource(): String {
        val candidates =
            listOf(
                File("src/main/java/cn/srv0/sshinjector/domain/vpn/DataPlaneSnapshot.kt"),
                File("app/src/main/java/cn/srv0/sshinjector/domain/vpn/DataPlaneSnapshot.kt"),
            )
        val file =
            candidates.firstOrNull { it.isFile }
                ?: throw AssertionError("找不到 DataPlaneSnapshot.kt: $candidates")
        return file.readText()
    }

    @Test
    fun `failure attribution section is omitted when the session had no failures`() {
        val text = snapshot(failure = "").render()
        assertTrue("无故障时不得出现空节或 0 次假数据: $text", !text.contains("故障归因"))
        assertTrue(!text.endsWith(" · "))
    }

    @Test
    fun `failure attribution section is appended when present`() {
        val text = snapshot(failure = "故障归因 · 本会话 1 类 12 次 — 上行背压丢段 ×12").render()
        assertTrue(text.endsWith(" · 故障归因 · 本会话 1 类 12 次 — 上行背压丢段 ×12"))
        // 归因必须在最后 (与它要解释的计数同屏, 且固定位置便于肉眼扫)
        assertTrue(text.indexOf("故障归因") > text.indexOf("TCP 连接=1"))
    }

    @Test
    fun `exit diagnostics are omitted entirely when multi exit is off`() {
        // 关闭多出口时不得留下 `· ` 之类残留 (设计 §10 I-20)
        assertTrue(!snapshot().render().contains("出口"))
    }

    @Test
    fun `exit diagnostics are rendered when multi exit is on`() {
        val text = snapshot(exitDiagnostics = "出口 hk(1.2.3.4): 2 连").render()
        assertTrue("启用多出口后诊断文本必须真的出现在快照里: $text", text.contains("出口 hk(1.2.3.4): 2 连"))
    }

    @Test
    fun `exit diagnostics are appended after the failure summary`() {
        val text =
            snapshot(failure = "故障归因 · 本会话 1 类 2 次 — 示例", exitDiagnostics = "出口 hk(1.2.3.4): 2 连")
                .render()
        assertTrue(text.contains("故障归因"))
        assertTrue("出口诊断必须追加在故障归因之后", text.indexOf("出口 hk") > text.indexOf("故障归因"))
    }

    @Test
    fun `bytes text is stable across locales and units`() {
        assertEquals("0B", DataPlaneSnapshot.bytesText(0))
        assertEquals("0B", DataPlaneSnapshot.bytesText(-1))
        assertEquals("999B", DataPlaneSnapshot.bytesText(999))
        assertEquals("1.0KB", DataPlaneSnapshot.bytesText(1024))
        assertEquals("1.5KB", DataPlaneSnapshot.bytesText(1536))
        assertEquals("1.0MB", DataPlaneSnapshot.bytesText(1024L * 1024))
        assertEquals("1.2MB", DataPlaneSnapshot.bytesText(1258291))
        assertEquals("1.0GB", DataPlaneSnapshot.bytesText(1024L * 1024 * 1024))
    }

    @Test
    fun `rate text is per second over the window`() {
        // 10s 窗口, 上行 +2000B / 下行 +5000B
        assertEquals("↑200 B/s ↓500 B/s", DataPlaneSnapshot.rateText(10, 3000, 6000, 1000, 1000))
    }

    @Test
    fun `rate text refuses to invent a rate without a baseline`() {
        // 首窗口 (windowSec <= 0) 不得拿累计值除以 0/1 编一个假速率
        assertEquals("速率待下一窗口", DataPlaneSnapshot.rateText(0, 3000, 6000, 0, 0))
        assertEquals("速率待下一窗口", DataPlaneSnapshot.rateText(-1, 3000, 6000, 0, 0))
    }

    @Test
    fun `rate text uses integer division so it never overstates throughput`() {
        // 3s 窗口 +1000B → 333 B/s (向下取整, 不能四舍五入放到 334)
        assertEquals("↑333 B/s ↓0 B/s", DataPlaneSnapshot.rateText(3, 1000, 0, 0, 0))
    }

    @Test
    fun `render is byte stable for the canonical snapshot`() {
        // 快照是无 adb 现场唯一的观测面: 改字段/分隔符必须显式更新这条 golden,
        // 否则诊断脚本与肉眼判读会在无人察觉的情况下漂移。
        assertEquals(
            "数据面快照 · 上行 1000 B / 下行 2000 B · 包 ↑11 ↓22 · ↑1 B/s ↓2 B/s · " +
                "TUN 写丢弃 3 个(300B 控制包) · TUN 残留未解析 7B · TUN 接口空丢包 5 · 日志丢弃 0 · " +
                "审计日志 0(丢弃 0) · DNS 代际拒绝 0 · reconciler 子任务 0 · " +
                "TUN 写队列 2 · 假 IP 映射 9/16384 · TCP 连接=1 · UDP 丢弃 2 个 · " +
                "IPv6 NA=4 · SA 通道数=2",
            snapshot().render(),
        )
    }

    @Test
    fun `render appends failure and exit sections in fixed order`() {
        assertEquals(
            "数据面快照 · 上行 1000 B / 下行 2000 B · 包 ↑11 ↓22 · ↑1 B/s ↓2 B/s · " +
                "TUN 写丢弃 3 个(300B 控制包) · TUN 残留未解析 7B · TUN 接口空丢包 5 · 日志丢弃 0 · " +
                "审计日志 0(丢弃 0) · DNS 代际拒绝 0 · reconciler 子任务 0 · " +
                "TUN 写队列 2 · 假 IP 映射 9/16384 · TCP 连接=1 · UDP 丢弃 2 个 · " +
                "IPv6 NA=4 · SA 通道数=2 · 故障归因 · 本会话 1 类 2 次 — 示例 · 出口 hk: 1 连",
            snapshot(failure = "故障归因 · 本会话 1 类 2 次 — 示例", exitDiagnostics = "出口 hk: 1 连").render(),
        )
    }
}
