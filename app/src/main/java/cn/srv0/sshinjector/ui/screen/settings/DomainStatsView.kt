package cn.srv0.sshinjector.ui.screen.settings

import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot

/**
 * 域名统计列表的筛选/排序 (纯函数, 2026-11-30 从 ViewModel 抽出以便单测)。
 *
 * 页面每次刷新最多处理 20000 行, 这两个函数是"用户看到什么"的唯一判据:
 * 搜索大小写不敏感、覆盖两槽真实 IP; 失败筛选只认 `failedConnCount > 0`。
 */
internal fun matchesFilter(
    row: DomainStatSnapshot,
    query: String,
    filter: DomainStatsFilter,
): Boolean {
    val passFilter =
        when (filter) {
            DomainStatsFilter.ALL -> true
            DomainStatsFilter.WITH_REAL_IP -> row.realIp != null
            DomainStatsFilter.UNKNOWN_IP -> row.realIp == null
            DomainStatsFilter.FAILED -> row.failedConnCount > 0
        }
    if (!passFilter) return false
    val q = query.trim()
    if (q.isEmpty()) return true
    return row.domain.contains(q, ignoreCase = true) ||
        row.realIp?.contains(q, ignoreCase = true) == true ||
        row.realIp2?.contains(q, ignoreCase = true) == true
}

internal fun sortRows(
    rows: List<DomainStatSnapshot>,
    sort: DomainStatsSort,
): List<DomainStatSnapshot> =
    when (sort) {
        DomainStatsSort.CONNECTIONS -> rows.sortedByDescending { it.connCount }
        DomainStatsSort.TRAFFIC -> rows.sortedByDescending { it.upBytes + it.downBytes }
        DomainStatsSort.RECENT -> rows.sortedByDescending { it.lastSeenAt }
        DomainStatsSort.DOMAIN -> rows.sortedBy { it.domain }
    }
