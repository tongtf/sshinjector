package cn.srv0.sshinjector.domain.obs

import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * StrictMode 聚合 (2026-11-30 复核 P2): 不能逐条写日志 (会冲掉 replay=500 里的数据面快照),
 * 必须会话边界 drain 成一行, 且固定前缀便于归因/节流。
 */
class StrictModeReporterTest {
    @Before
    fun setUp() {
        StrictModeReporter.resetForTest()
    }

    @After
    fun tearDown() {
        StrictModeReporter.resetForTest()
    }

    @Test
    fun `no violations drains to null`() {
        assertNull(StrictModeReporter.drain())
    }

    @Test
    fun `drain aggregates counts and resets`() {
        StrictModeReporter.record(StrictModeReporter.Kind.DISK_READ)
        StrictModeReporter.record(StrictModeReporter.Kind.DISK_READ)
        StrictModeReporter.record(StrictModeReporter.Kind.NETWORK, arrayOf(StackTraceElement("A", "b", "C.kt", 1)))
        val text = StrictModeReporter.drain()
        assertTrue("必须包含磁盘读计数: $text", text!!.contains("磁盘读 2"))
        assertTrue("必须包含网络计数: $text", text.contains("网络 1"))
        assertTrue("必须带首个栈帧: $text", text.contains("A.b"))
        assertNull("drain 后计数必须清零", StrictModeReporter.drain())
    }

    @Test
    fun `only the first stack frame is kept`() {
        StrictModeReporter.record(
            StrictModeReporter.Kind.DISK_WRITE,
            arrayOf(StackTraceElement("First", "a", "X.kt", 1)),
        )
        StrictModeReporter.record(
            StrictModeReporter.Kind.DISK_WRITE,
            arrayOf(StackTraceElement("Second", "b", "Y.kt", 2)),
        )
        val text = StrictModeReporter.drain()!!
        assertTrue(text.contains("First.a"))
        assertTrue("只保留第一条, 避免日志被栈刷屏", !text.contains("Second.b"))
    }
}
