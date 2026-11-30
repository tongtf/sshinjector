package cn.srv0.sshinjector.ui.screen.settings

import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 域名统计列表的筛选/排序 (2026-11-30 从 ViewModel 抽出后补测)。
 *
 * 这两个函数决定 20000 行里用户看到什么: 搜索必须大小写不敏感且覆盖两槽真实 IP,
 * 失败筛选只认 `failedConnCount`; 排序维度各自独立。
 */
class DomainStatsViewTest {
    private val rows =
        listOf(
            snapshot("b.com", conns = 10, up = 100, down = 200, lastSeen = 300, failed = 0, realIp = "1.1.1.1"),
            snapshot("a.com", conns = 30, up = 10, down = 20, lastSeen = 100, failed = 2, realIp = null),
            snapshot(
                "c.com",
                conns = 20,
                up = 5,
                down = 5,
                lastSeen = 200,
                failed = 0,
                realIp = "9.9.9.9",
                realIp2 = "8.8.8.8",
            ),
        )

    @Test
    fun `all filter keeps every row`() {
        assertEquals(3, rows.count { matchesFilter(it, "", DomainStatsFilter.ALL) })
    }

    @Test
    fun `real ip filters split rows by whether an ip was resolved`() {
        assertEquals(
            listOf("b.com", "c.com"),
            rows.filter { matchesFilter(it, "", DomainStatsFilter.WITH_REAL_IP) }.map { it.domain },
        )
        assertEquals(
            listOf("a.com"),
            rows.filter { matchesFilter(it, "", DomainStatsFilter.UNKNOWN_IP) }.map { it.domain },
        )
    }

    @Test
    fun `failed filter only counts failed connections`() {
        assertEquals(
            listOf("a.com"),
            rows.filter { matchesFilter(it, "", DomainStatsFilter.FAILED) }.map { it.domain },
        )
    }

    @Test
    fun `query is trimmed and case insensitive on domain`() {
        assertTrue(matchesFilter(rows[0], "  B.C  ", DomainStatsFilter.ALL))
        assertFalse(matchesFilter(rows[0], "a.com", DomainStatsFilter.ALL))
    }

    @Test
    fun `query also matches both real ip slots`() {
        assertTrue("first real ip", matchesFilter(rows[2], "9.9.9.9", DomainStatsFilter.ALL))
        assertTrue("second real ip", matchesFilter(rows[2], "8.8.8.8", DomainStatsFilter.ALL))
        assertFalse(matchesFilter(rows[2], "1.1.1.1", DomainStatsFilter.ALL))
    }

    @Test
    fun `filter and query are ANDed`() {
        assertTrue(matchesFilter(rows[2], "c.com", DomainStatsFilter.WITH_REAL_IP))
        assertFalse("query hits but filter rejects", matchesFilter(rows[0], "b.com", DomainStatsFilter.UNKNOWN_IP))
    }

    @Test
    fun `sort by connections is descending`() {
        assertEquals(listOf("a.com", "c.com", "b.com"), sortRows(rows, DomainStatsSort.CONNECTIONS).map { it.domain })
    }

    @Test
    fun `sort by traffic uses up plus down`() {
        assertEquals(listOf("b.com", "a.com", "c.com"), sortRows(rows, DomainStatsSort.TRAFFIC).map { it.domain })
    }

    @Test
    fun `sort by recent uses last seen`() {
        assertEquals(listOf("b.com", "c.com", "a.com"), sortRows(rows, DomainStatsSort.RECENT).map { it.domain })
    }

    @Test
    fun `sort by domain is ascending`() {
        assertEquals(listOf("a.com", "b.com", "c.com"), sortRows(rows, DomainStatsSort.DOMAIN).map { it.domain })
    }

    @Suppress("LongParameterList") // 测试构造器: 参数多但每个字段都在用例里可读
    private fun snapshot(
        domain: String,
        conns: Long,
        up: Long,
        down: Long,
        lastSeen: Long,
        failed: Long,
        realIp: String?,
        realIp2: String? = null,
    ) = DomainStatSnapshot(
        domain = domain,
        isIpLiteral = false,
        connCount = conns,
        failedConnCount = failed,
        upBytes = up,
        downBytes = down,
        firstSeenAt = 0,
        lastSeenAt = lastSeen,
        lastPort = 443,
        realIp = realIp,
        realIp2 = realIp2,
    )
}
