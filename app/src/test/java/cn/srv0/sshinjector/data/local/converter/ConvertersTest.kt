package cn.srv0.sshinjector.data.local.converter

import cn.srv0.sshinjector.data.local.entity.DnsMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Date

/**
 * Room 类型转换器 (2026-11-30 覆盖补全; 此前无单测)。
 *
 * 只测纯转换: 数据库读回 null / 枚举名变化 / 时间戳 0 都必须可逆。
 */
class ConvertersTest {
    private val converters = Converters()

    @Test
    fun `date round trips through epoch millis`() {
        val date = Date(1_700_000_000_123L)
        val stored = converters.fromDate(date)
        assertEquals(1_700_000_000_123L, stored)
        assertEquals(date, converters.toDate(stored))
    }

    @Test
    fun `null date stays null in both directions`() {
        assertNull(converters.fromDate(null))
        assertNull(converters.toDate(null))
    }

    @Test
    fun `every dns mode round trips by name`() {
        for (mode in DnsMode.entries) {
            val stored = converters.fromDnsMode(mode)
            assertEquals(mode.name, stored)
            assertEquals(mode, converters.toDnsMode(stored))
        }
    }

    @Test
    fun `null dns mode stays null`() {
        assertNull(converters.fromDnsMode(null))
        assertNull(converters.toDnsMode(null))
    }

    @Test
    fun `unknown dns mode name fails fast instead of silently mapping`() {
        // 数据库出现未知枚举名 = schema/代码不一致, 静默回退会让 DNS 模式变成意外值。
        assertThrows(IllegalArgumentException::class.java) {
            converters.toDnsMode("NOT_A_MODE")
        }
    }
}
