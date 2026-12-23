package cn.srv0.sshinjector.ui.component

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/**
 * [formatTime] (`yyyy-MM-dd HH:mm`) 的 golden 表。
 *
 * 实现是 `SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())` 且不传时区, 所以输出
 * 同时取决于**默认时区**与**默认 Locale** —— 同一时间戳在不同机器上会渲染成不同字符串。
 * 这里在 [setUp] 固定成 UTC + `en-US`, 在 [tearDown] 原样还原 (JUnit4 每个用例都会重跑
 * setUp/tearDown, 单测默认单 fork 串行, 不会污染其它用例)。
 *
 * 期望值是在上述固定环境下用实现逐字跑出来的: 锁的是"渲染格式", 不是与新实现自洽。
 */
class FormatTimeTest {
    private lateinit var originalTimeZone: TimeZone
    private lateinit var originalLocale: Locale

    @Before
    fun setUp() {
        originalTimeZone = TimeZone.getDefault()
        originalLocale = Locale.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(originalTimeZone)
        Locale.setDefault(originalLocale)
    }

    @Test
    fun `epoch zero formats in UTC`() {
        assertEquals("1970-01-01 00:00", formatTime(0L))
    }

    @Test
    fun `rendered wall clock follows the default time zone`() {
        // SimpleDateFormat 不传时区 = 用调用时的默认时区
        // (formatTime 每次新建实例, 所以改默认时区即时生效)。
        TimeZone.setDefault(TimeZone.getTimeZone("GMT+05:30"))
        assertEquals("1970-01-01 05:30", formatTime(0L))
        TimeZone.setDefault(TimeZone.getTimeZone("GMT-08:00"))
        assertEquals("1969-12-31 16:00", formatTime(0L))
    }

    @Test
    fun `single digit fields are zero padded`() {
        // 2020-01-02T03:04:05Z (秒不参与格式)
        assertEquals("2020-01-02 03:04", formatTime(1_577_934_245_000L))
    }

    @Test
    fun `double digit fields are kept`() {
        // 2021-12-31T23:59:00Z
        assertEquals("2021-12-31 23:59", formatTime(1_640_995_140_000L))
    }

    @Test
    fun `negative timestamps format as pre-epoch dates`() {
        // 1969-12-31T23:59:59.999Z: Date 支持负数毫秒, 不抛异常
        assertEquals("1969-12-31 23:59", formatTime(-1L))
        // 1969-12-31T00:00:00Z
        assertEquals("1969-12-31 00:00", formatTime(-86_400_000L))
    }

    @Test
    fun `large timestamps do not overflow`() {
        // 2100-01-01T00:00:00Z
        assertEquals("2100-01-01 00:00", formatTime(4_102_444_800_000L))
        // Long.MAX_VALUE 落在 year 292278994: 年份字段没有 4 位上限, 不得回绕/抛异常。
        val max = formatTime(Long.MAX_VALUE)
        assertTrue(
            "必须仍是 yyyy-MM-dd HH:mm 形态: $max",
            max.matches(Regex("""\d{4,}-\d{2}-\d{2} \d{2}:\d{2}""")),
        )
        assertTrue("年份必须超过四位 (无溢出回绕): $max", max.substringBefore('-').length > 4)
    }
}
