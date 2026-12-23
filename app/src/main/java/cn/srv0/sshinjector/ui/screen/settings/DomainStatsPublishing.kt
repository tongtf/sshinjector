package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import cn.srv0.sshinjector.domain.vpn.DomainSuffixSet
import cn.srv0.sshinjector.domain.vpn.Suggestion
import cn.srv0.sshinjector.domain.vpn.SuggestionNote
import cn.srv0.sshinjector.domain.vpn.SuggestionTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 搜索关键字 (300ms debounce 后才重算列表)。 */
internal fun DomainStatsViewModel.setQuery(q: String) {
    mutableState.update { it.copy(query = q) }
    queryJob?.cancel()
    queryJob =
        viewModelScope.launch {
            delay(DomainStatsViewModel.QUERY_DEBOUNCE_MS)
            // 发布代际在 debounce 到期时才自增: 这 300ms 内用户点的排序/筛选各自是一次请求, 按时间先后定胜负
            val generation = publishGeneration.incrementAndGet()
            withContext(Dispatchers.Default) { publishRows(generation) }
        }
}

internal fun DomainStatsViewModel.setSort(s: DomainStatsSort) {
    mutableState.update { it.copy(sort = s) }
    publishFromCurrentRows()
}

internal fun DomainStatsViewModel.setFilter(f: DomainStatsFilter) {
    mutableState.update { it.copy(filter = f) }
    publishFromCurrentRows()
}

/** 发起一次"按当前 query/filter/sort 重算展示行"的发布请求 (代际自增, 后发起者胜)。 */
internal fun DomainStatsViewModel.publishFromCurrentRows() {
    viewModelScope.launch {
        val generation = publishGeneration.incrementAndGet()
        withContext(Dispatchers.Default) { publishRows(generation) }
    }
}

/**
 * 在 [allRowsLock] 内完成"代际检查 + 替换 [allRows]"。返回 false = 本次数据请求已被更新的
 * 请求 (再刷新/清空) 超越, 调用方必须放弃发布 —— 旧的快照不能再落进缓存。
 */
internal fun DomainStatsViewModel.replaceAllRowsIfCurrent(
    generation: Long,
    rows: List<DomainStatSnapshot>,
): Boolean =
    synchronized(allRowsLock) {
        if (dataGeneration.get() != generation) {
            false
        } else {
            allRows = rows
            true
        }
    }

/**
 * 按当前 query/filter/sort 重建展示行; **只在 Default 线程调用**。
 *
 * [generation] 是发布请求的代际 ([publishGeneration]): 计算完成后如果已有更新的请求
 * (之后再刷新/排序/搜索/解析/清空), 本次结果直接丢弃 —— 否则慢的旧任务会用旧 rows/total
 * 覆盖新结果。state 在 `update` 内重新读取, 本次没有显式给出的字段沿用**当时的**最新值。
 */
internal fun DomainStatsViewModel.publishRows(
    generation: Long,
    total: Int? = null,
    trimmed: Long? = null,
    loading: Boolean? = null,
) {
    // 已被更新的请求超越: 连排序/筛选都不必做 (20000 行排序在 packetLoop 之外, 但也不该白做)
    if (publishGeneration.get() != generation) return
    val current = mutableState.value
    // query 只 trim 一次 (最多 20000 行): matchesFilterTrimmed 每行不再重复 trim
    val query = current.query.trim()
    val filtered = allRows.filter { matchesFilterTrimmed(it, query, current.filter) }
    val sorted = sortRows(filtered, current.sort)
    val labels = resolveAppLabels(sorted)
    mutableState.update { latest ->
        if (publishGeneration.get() != generation) {
            latest
        } else {
            latest.copy(
                rows = sorted,
                appLabels = labels,
                total = total ?: latest.total,
                cap = store.maxDomains,
                trimmed = trimmed ?: latest.trimmed,
                loading = loading ?: latest.loading,
            )
        }
    }
    // chip 状态只由最新一次发布刷新 —— 老任务不能把 marks 退回旧成员关系
    if (publishGeneration.get() == generation) publishMarks()
}

/**
 * 把展示行里出现的 uid 解析成应用名 (④ 按应用归属)。
 *
 * 预算纪律 (与 [computeMembership] 同精神): `PackageManager` 查询是 ~ms 级, 而 uid 的
 * **distinct 数量级 = 用户真用过的应用数** (几十) —— 仍加 [MAX_APP_LABELS] 上限兜底,
 * 绝不因为"20000 行里有很多 uid"让 refresh 变慢 (超上限的行退化成 `uid N`)。
 * [AppUidLabels] 自带缓存, 所以重复刷新基本是 map 命中。
 */
internal fun DomainStatsViewModel.resolveAppLabels(rows: List<DomainStatSnapshot>): Map<Int, String> {
    val labels = HashMap<Int, String>()
    for (row in rows) {
        collectAppLabel(labels, row.appUid1)
        collectAppLabel(labels, row.appUid2)
        collectAppLabel(labels, row.appUid3)
    }
    return labels
}

internal fun DomainStatsViewModel.collectAppLabel(
    labels: HashMap<Int, String>,
    uid: Int,
) {
    if (uid < 0 || labels.size >= DomainStatsViewModel.MAX_APP_LABELS || labels.containsKey(uid)) return
    labels[uid] = appUidLabels.label(uid)
}

/** 把「已解析的成员关系」与「待确认建议」合成 chip 状态。 */
internal fun DomainStatsViewModel.publishMarks() {
    val suggestions = suggestionStore.state.value
    val marks = if (suggestions.isEmpty()) membership else mergePending(membership, suggestions)
    mutableState.update { it.copy(marks = marks, pendingCount = suggestions.size) }
}

internal fun DomainStatsViewModel.mergePending(
    membership: Map<String, RowListMarks>,
    suggestions: List<Suggestion>,
): Map<String, RowListMarks> {
    val out = HashMap(membership)
    for (s in suggestions) {
        val cur = out[s.domain] ?: RowListMarks()
        out[s.domain] =
            when (s.target) {
                SuggestionTarget.AD_BLOCK -> cur.copy(adPending = s.direction)
                SuggestionTarget.DOMAIN_LIST -> cur.copy(listPending = s.direction)
            }
    }
    return out
}

/** IP 字面量与反向解析不参与名单判定 (与 `AdBlocker.isBlocked` 同口径)。 */
internal fun DomainStatsViewModel.isMatchableDomain(row: DomainStatSnapshot): Boolean =
    !row.isIpLiteral && !row.domain.endsWith(DomainStatsViewModel.ARPA_SUFFIX, ignoreCase = true)

internal fun DomainStatsViewModel.noteFor(domain: String): SuggestionNote {
    val row = allRows.firstOrNull { DomainSuffixSet.normalize(it.domain) == domain }
    return SuggestionNote(
        connCount = row?.connCount ?: 0,
        downBytes = row?.downBytes ?: 0L,
        failedConnCount = row?.failedConnCount ?: 0,
    )
}
