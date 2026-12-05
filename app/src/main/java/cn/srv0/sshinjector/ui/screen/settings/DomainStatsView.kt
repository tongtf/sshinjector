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
): Boolean = matchesFilterTrimmed(row, query.trim(), filter)

/**
 * [matchesFilter] 的"已 trim"版本: 列表刷新时 query 只 trim 一次再传给每一行。
 *
 * [trimmedQuery] 必须已经 `trim()` 过 (调用方保证); 语义与 [matchesFilter] 完全一致。
 */
internal fun matchesFilterTrimmed(
    row: DomainStatSnapshot,
    trimmedQuery: String,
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
    if (trimmedQuery.isEmpty()) return true
    return row.domain.contains(trimmedQuery, ignoreCase = true) ||
        row.realIp?.contains(trimmedQuery, ignoreCase = true) == true ||
        row.realIp2?.contains(trimmedQuery, ignoreCase = true) == true
}

/**
 * 排序。`rows` 来自 `ConcurrentHashMap.values` (无序), 所以主键相等的行必须再按
 * "域名 → 目标端口" 定序, 否则同一批数据每次刷新都会换位置 (行序抖动)。
 * DOMAIN 模式本身已是域名字典序, 仍补端口做同名的稳定兜底。
 */
internal fun sortRows(
    rows: List<DomainStatSnapshot>,
    sort: DomainStatsSort,
): List<DomainStatSnapshot> {
    val primary: Comparator<DomainStatSnapshot> =
        when (sort) {
            DomainStatsSort.CONNECTIONS -> compareByDescending { it.connCount }
            DomainStatsSort.TRAFFIC -> compareByDescending { it.upBytes + it.downBytes }
            DomainStatsSort.RECENT -> compareByDescending { it.lastSeenAt }
            DomainStatsSort.DOMAIN -> compareBy { it.domain }
        }
    // target = 该行的目标端口 (IP 字面量行的 domain 已含端口, 这里只是给同域名补稳定次序)。
    return rows.sortedWith(primary.thenBy { it.domain }.thenBy { it.lastPort })
}
