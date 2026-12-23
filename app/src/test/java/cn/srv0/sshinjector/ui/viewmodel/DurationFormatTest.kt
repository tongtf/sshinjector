package cn.srv0.sshinjector.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `MainViewModel.formatDuration` 的纯 JVM 用例。
 *
 * 实现 (`MainViewModel.kt` companion): 负值恒 `"-"`; 否则按整秒截断, `<1 天` 输出
 * `%02d:%02d:%02d` (时:分:秒), `>=1 天` 输出 `%dd %02d:%02d:%02d` (天数不补零)。
 * 期望串全部按实现逐字推得, 不做"看起来合理"的模糊断言。
 */
class DurationFormatTest {
    @Test
    fun `negative durations render as a dash`() {
        assertEquals("-", MainViewModel.formatDuration(-1))
        // Long.MIN_VALUE 也必须走负值分支而不是在取绝对值/除法时溢出
        assertEquals("-", MainViewModel.formatDuration(Long.MIN_VALUE))
    }

    @Test
    fun `sub second durations truncate to zero`() {
        assertEquals("00:00:00", MainViewModel.formatDuration(0))
        assertEquals("00:00:00", MainViewModel.formatDuration(999))
    }

    @Test
    fun `second boundary truncates instead of rounding`() {
        assertEquals("00:00:01", MainViewModel.formatDuration(1_000))
        // 1999ms 仍只有 1 整秒: 是截断, 不是四舍五入到 2s
        assertEquals("00:00:01", MainViewModel.formatDuration(1_999))
    }

    @Test
    fun `minute and hour boundaries carry correctly`() {
        assertEquals("00:00:59", MainViewModel.formatDuration(59_999))
        assertEquals("00:01:00", MainViewModel.formatDuration(60_000))
        assertEquals("00:59:59", MainViewModel.formatDuration(3_599_999))
        assertEquals("01:00:00", MainViewModel.formatDuration(3_600_000))
    }

    @Test
    fun `day boundary switches to day format only at a full day`() {
        assertEquals("23:59:59", MainViewModel.formatDuration(86_399_999))
        assertEquals("1d 00:00:00", MainViewModel.formatDuration(86_400_000))
    }

    @Test
    fun `mixed day hour minute second values`() {
        // 1d 2h 3m 4s
        assertEquals("1d 02:03:04", MainViewModel.formatDuration(93_784_000))
        // 2d 23h 59m 59s: 小时字段按天取模, 且仍是两位补零
        assertEquals("2d 23:59:59", MainViewModel.formatDuration(259_199_000))
    }

    @Test
    fun `large value does not overflow`() {
        // Long.MAX_VALUE ms = 9223372036854775s → 106751991167d 07:12:55
        assertEquals("106751991167d 07:12:55", MainViewModel.formatDuration(Long.MAX_VALUE))
    }

    @Test
    fun `non negative output contains only digits and duration units`() {
        // Locale.ROOT 显式格式化: 任何 locale 的分组分隔符 (逗号/点/空格) 都不得出现
        val pattern = Regex("^(?:\\d+d )?\\d{2}:\\d{2}:\\d{2}$")
        val samples =
            listOf(
                0L,
                999L,
                1_000L,
                59_999L,
                60_000L,
                3_599_999L,
                3_600_000L,
                86_399_999L,
                86_400_000L,
                93_784_000L,
                Long.MAX_VALUE,
            )
        samples.forEach { ms ->
            val text = MainViewModel.formatDuration(ms)
            assertTrue("duration text for $ms must be digits/units only, was '$text'", pattern.matches(text))
        }
    }
}
