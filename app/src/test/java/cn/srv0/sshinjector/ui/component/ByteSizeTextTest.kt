package cn.srv0.sshinjector.ui.component

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [formatBytes] / [formatMemorySize] 的 golden 表。
 *
 * 期望值是用**旧实现**在 JDK 17 上逐字跑出来的 (MainViewModel companion 与
 * ResourceProfileComponents 的 private 版), 所以这张表锁的是"零 UI 文案变化", 不是
 * "与新实现自洽"。改任何一个期望值都必须先解释为什么允许改 UI 文案。
 */
class ByteSizeTextTest {
    private val oneKb = 1024L
    private val oneMb = oneKb * 1024
    private val oneGb = oneMb * 1024

    /** 旧 MainViewModel.formatBytes / ResourceProfileComponents.formatBytes(kbDecimals=0) 的共同输入域。 */
    private val goldenInputs =
        listOf(
            -1L,
            0L,
            1L,
            1023L,
            oneKb,
            1536L,
            oneMb - 1,
            oneMb,
            oneMb + oneMb / 2,
            oneGb,
            oneGb + oneGb / 2,
            Long.MAX_VALUE,
        )

    @Test
    fun `formatBytes default precision golden table`() {
        val expected =
            listOf(
                "-",
                "0 B",
                "1 B",
                "1023 B",
                "1.0 KB",
                "1.5 KB",
                "1024.0 KB",
                "1.0 MB",
                "1.5 MB",
                "1.00 GB",
                "1.50 GB",
                "8589934592.00 GB",
            )
        assertEquals("golden 表必须覆盖全部输入", goldenInputs.size, expected.size)
        goldenInputs.forEachIndexed { index, bytes ->
            assertEquals("formatBytes($bytes)", expected[index], formatBytes(bytes))
        }
    }

    @Test
    fun `formatBytes zero kb decimals golden table preserves ResourceProfile strings`() {
        val expected =
            listOf(
                // ResourceProfileComponents 旧实现没有负数特判 (会打 "-1 B");
                // 统一为 "-" 是显式决定 (计划 §B 推荐), 仅影响防御性路径。
                "-",
                "0 B",
                "1 B",
                "1023 B",
                "1 KB",
                "2 KB",
                "1024 KB",
                "1.0 MB",
                "1.5 MB",
                "1.00 GB",
                "1.50 GB",
                "8589934592.00 GB",
            )
        assertEquals("golden 表必须覆盖全部输入", goldenInputs.size, expected.size)
        goldenInputs.forEachIndexed { index, bytes ->
            assertEquals(
                "formatBytes($bytes, kbDecimals = 0)",
                expected[index],
                formatBytes(bytes, kbDecimals = 0),
            )
        }
    }

    @Test
    fun `formatMemorySize golden table`() {
        val expected =
            listOf(
                "-",
                "0.0 MB",
                "0.0 MB",
                "0.0 MB",
                "0.0 MB",
                "0.0 MB",
                "1.0 MB",
                "1.0 MB",
                "1.5 MB",
                "1.0 GB",
                "1.5 GB",
                "8589934592.0 GB",
            )
        assertEquals("golden 表必须覆盖全部输入", goldenInputs.size, expected.size)
        goldenInputs.forEachIndexed { index, bytes ->
            assertEquals("formatMemorySize($bytes)", expected[index], formatMemorySize(bytes))
        }
    }

    @Test
    fun `unit boundaries pick the next unit exactly`() {
        // 边界两侧必须落在不同单位; 1MB-1 会四舍五入成 "1024.0 KB" 是旧行为 (不是修复点)。
        assertEquals("1023 B", formatBytes(oneKb - 1))
        assertEquals("1.0 KB", formatBytes(oneKb))
        assertEquals("1024.0 KB", formatBytes(oneMb - 1))
        assertEquals("1.0 MB", formatBytes(oneMb))
        assertEquals("1024.0 MB", formatBytes(oneGb - 1))
        assertEquals("1.00 GB", formatBytes(oneGb))
        assertEquals("1024.0 MB", formatMemorySize(oneGb - 1))
        assertEquals("1.0 GB", formatMemorySize(oneGb))
    }
}
