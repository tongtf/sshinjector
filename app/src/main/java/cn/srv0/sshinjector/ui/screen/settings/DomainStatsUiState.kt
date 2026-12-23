package cn.srv0.sshinjector.ui.screen.settings

import cn.srv0.sshinjector.domain.vpn.AppUidProbe
import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.SuggestionDirection
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSuggestion

/** 列表排序维度。 */
enum class DomainStatsSort {
    CONNECTIONS,
    TRAFFIC,
    RECENT,
    DOMAIN,
}

/** 列表筛选维度 (P0 只读, 不涉及任何名单写入)。 */
enum class DomainStatsFilter {
    ALL,
    WITH_REAL_IP,
    UNKNOWN_IP,
    FAILED,
}

/**
 * 单行的名单状态 (P1)。
 *
 * @param inAdBlock 是否已被广告规则命中; `null` = 未知 (超预算 / 该行从未问过)。
 * @param inDomainList 是否已在代理名单 (含叠加层); `null` = 未知。
 * @param adPending 广告侧的待确认方向; `null` = 无待确认。
 * @param listPending 代理名单侧的待确认方向。
 */
data class RowListMarks(
    val inAdBlock: Boolean? = null,
    val inDomainList: Boolean? = null,
    val adPending: SuggestionDirection? = null,
    val listPending: SuggestionDirection? = null,
)

/** 页面状态: `rows` 是已排序/筛选后的展示行, 其余是统计口径与一次性交互状态。 */
data class DomainStatsUiState(
    val rows: List<DomainStatSnapshot> = emptyList(),
    val total: Int = 0,
    val cap: Int = DomainStatsStore.MAX_DOMAINS,
    val trimmed: Long = 0,
    val query: String = "",
    val sort: DomainStatsSort = DomainStatsSort.CONNECTIONS,
    val filter: DomainStatsFilter = DomainStatsFilter.ALL,
    val loading: Boolean = false,
    val resolving: String? = null,
    val message: String? = null,
    /** 「使用远端解析 (经 SSH)」开关 (默认关, 记忆到 DataStore)。 */
    val useRemoteResolve: Boolean = false,
    /** 开关打开但远端不可用 → 页面标注 `本地视角 (远端不可用)` (设计 §7.2)。 */
    val remoteUnavailable: Boolean = false,
    /**
     * 一次性「按应用 uid (P2) 可行性探针」结果; 页面弹一次 Toast 后调
     * [DomainStatsViewModel.consumeAppUidProbe] 消费掉 (避免重组时反复弹)。
     */
    val appUidProbe: AppUidProbe.Result? = null,
    /** 域名 (已规范化) → 名单状态。只收录**非 IP 字面量**行。 */
    val marks: Map<String, RowListMarks> = emptyMap(),
    /** 待确认建议条数 (底部条 / 设置页徽标)。 */
    val pendingCount: Int = 0,
    /**
     * 展示行里出现的 uid → 应用名 (只在 `publishRows` 里重建; 见 [AppUidLabels])。
     * 未解析到 (超预算 / 已卸载) 的 uid 由页面退化成 `uid N`。
     */
    val appLabels: Map<Int, String> = emptyMap(),
    /** 可选的出口 (主出口 [ExitId.DEFAULT] 恒在首位, 其后是按 priority 升序的**启用**附加出口)。 */
    val routingExits: List<String> = listOf(ExitId.DEFAULT),
    /** 多出口总开关 (来自路由快照); 关闭时只能保存规则, 不生效 (`routingMessage` 会区分)。 */
    val routingEnabled: Boolean = false,
    /**
     * 域名 → 当前生效出口。**键是统计行的 `domain` 原值** (非 IP 行就是纯域名), 页面直接
     * `domainExits[row.domain]` 查表 —— 行内不做规范化/拼接, 20000 行也不会每行算字符串。
     */
    val domainExits: Map<String, String> = emptyMap(),
    /** 「路由建议」= 失败多 / 下行大的域名 (未命中现有域名规则); 由 `RoutingSuggestions.pick` 产出。 */
    val routingSuggestions: List<RoutingSuggestion> = emptyList(),
    /** 一次性路由结果 (**语言无关的哨兵常量**, 页面映射成 `stringResource` 后走 Snackbar)。 */
    val routingMessage: String? = null,
    /** 上一次保存的规则文本是否还在 (Snackbar「撤销」是否可用)。 */
    val routingCanUndo: Boolean = false,
)
