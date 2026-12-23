package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import cn.srv0.sshinjector.domain.vpn.DomainSuffixSet
import cn.srv0.sshinjector.domain.vpn.SuggestionTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 点 chip: 进 / 出「待确认建议」(**不直接改名单**)。
 *
 * 方向 = 与**当前生效状态**相反: 已在名单 → `REMOVE`, 不在 → `ADD`。当前状态未知时按需解析
 * 单个域名 (代理侧是纯内存查表; 广告侧需编译一次规则, 都在 Default 上做)。
 */
internal fun DomainStatsViewModel.toggleSuggestion(
    domain: String,
    target: SuggestionTarget,
) {
    val key = DomainSuffixSet.normalize(domain)
    if (key.isEmpty()) return
    viewModelScope.launch {
        val cur = membership[key] ?: RowListMarks()
        val known =
            when (target) {
                SuggestionTarget.AD_BLOCK -> cur.inAdBlock
                SuggestionTarget.DOMAIN_LIST -> cur.inDomainList
            }
        val inList = known ?: withContext(Dispatchers.Default) { resolveMembership(key, target) }
        // 解析在锁外 (内部会挂起), 回写必须与叠加层重算互斥 —— 否则两边各写各的 map, 后写者把前者的结果抹掉 (chip 退回 ?)
        synchronized(membershipLock) {
            val base = membership[key] ?: RowListMarks()
            membership =
                membership +
                (
                    key to
                        when (target) {
                            SuggestionTarget.AD_BLOCK -> base.copy(inAdBlock = inList)
                            SuggestionTarget.DOMAIN_LIST -> base.copy(inDomainList = inList)
                        }
                )
        }
        // 建议附带的用量快照要扫 allRows (最多 20000 行, 每行一次 normalize) —— 不能挂在主线程
        val note = withContext(Dispatchers.Default) { noteFor(key) }
        suggestionStore.toggle(key, target, currentlyInList = inList, note = note)
        publishMarks()
    }
}

internal suspend fun DomainStatsViewModel.resolveMembership(
    domain: String,
    target: SuggestionTarget,
): Boolean =
    when (target) {
        SuggestionTarget.DOMAIN_LIST -> domainListManager.matches(domain)
        SuggestionTarget.AD_BLOCK -> {
            val matcher = runCatching { vpnController.adBlockMatcherSnapshot() }.getOrNull()
            matcher?.matches(domain) == true
        }
    }

/**
 * 计算"域名是否已在名单" (只对可匹配的域名行)。
 *
 * 预算纪律: 超 [MEMBERSHIP_BUDGET_MS] 就停止算广告侧 (`inAdBlock` 留 null = 未知),
 * 代理名单侧是纯内存后缀查表, 一直算完。绝不能让 20000 行 × 上千条正则卡住 refresh。
 */
internal suspend fun DomainStatsViewModel.computeMembership(rows: List<DomainStatSnapshot>): Map<String, RowListMarks> {
    val adMatcher = runCatching { vpnController.adBlockMatcherSnapshot() }.getOrNull()
    val deadline = System.nanoTime() + DomainStatsViewModel.MEMBERSHIP_BUDGET_MS * DomainStatsViewModel.NANOS_PER_MS
    val out = HashMap<String, RowListMarks>()
    for (row in rows.filter { isMatchableDomain(it) }) {
        val key = DomainSuffixSet.normalize(row.domain)
        if (key.isEmpty()) continue
        val inDomainList = domainListManager.matches(key)
        val inAdBlock =
            if (adMatcher != null && System.nanoTime() < deadline) {
                adMatcher.matches(key)
            } else {
                null
            }
        out[key] = RowListMarks(inAdBlock = inAdBlock, inDomainList = inDomainList)
    }
    return out
}
