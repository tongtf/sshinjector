package cn.srv0.sshinjector.ui.screen.settings

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.VpnState.VpnStatus
import cn.srv0.sshinjector.domain.usecase.DomainIpResolver
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.ResolvePath
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.AppUidProbe
import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import cn.srv0.sshinjector.domain.vpn.DomainStatsCsv
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.DomainSuffixSet
import cn.srv0.sshinjector.domain.vpn.StatsSuggestionStore
import cn.srv0.sshinjector.domain.vpn.Suggestion
import cn.srv0.sshinjector.domain.vpn.SuggestionDirection
import cn.srv0.sshinjector.domain.vpn.SuggestionNote
import cn.srv0.sshinjector.domain.vpn.SuggestionTarget
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.routing.RoutingApplyDecision
import cn.srv0.sshinjector.domain.vpn.routing.RoutingApplyOutcome
import cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleEditor
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSuggestion
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSuggestions
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.routing.SimpleRoutingPolicyCodec
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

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

/**
 * 域名访问统计页面 (P0 只读展示 + P1 chip 进/出待确认建议)。
 *
 * 性能纪律 (设计 §9.4): **绝不**订阅数据面 —— 快照只在开屏 / 手动刷新时抓一次; 排序/筛选/搜索
 * 全在 [Dispatchers.Default]; 搜索 300ms debounce; 搜索/排序/筛选都不在 `@Composable` 里做。
 *
 * 名单成员判定同样不进热路径: 只在 `refresh()` 时算一次, 且带 [MEMBERSHIP_BUDGET_MS] 预算
 * (用户自配的远端广告清单可能含上千条 `*` 正则, 20000 行逐个匹配会秒级卡住) —— 超预算的行
 * `inAdBlock` 留 `null` (chip 显示未知), 用户点 chip 时再单独问一次。
 *
 * `message` 是一次性交互结果 (清空 / 导出 / 解析), 值为 **语言无关的哨兵常量**, 由页面映射成
 * `stringResource` 再 Toast —— ViewModel 拿不到 `Context`, 不能在这里解析资源 (i18n 硬要求)。
 */
@HiltViewModel
@Suppress("LongParameterList") // ViewModel 汇总页面所需的全部依赖, 拆分反而增加胶水层
class DomainStatsViewModel
    @Inject
    constructor(
        private val store: DomainStatsStore,
        private val suggestionStore: StatsSuggestionStore,
        private val domainListManager: DomainListManager,
        private val vpnController: VpnController,
        private val domainIpResolver: DomainIpResolver,
        private val settingsDataStore: SettingsDataStore,
        private val appUidProbe: AppUidProbe,
        private val appUidLabels: AppUidLabels,
        private val proxyExitRepository: ProxyExitRepository,
        private val routingTableStore: RoutingTableStore,
        private val routingRuleEditor: RoutingRuleEditor,
    ) : ViewModel() {
        private val _state = MutableStateFlow(DomainStatsUiState())
        val state: StateFlow<DomainStatsUiState> = _state.asStateFlow()

        /** 最近一次抓取的全量快照 (未排序/未筛选); 只在 Default 线程写, 主线程也读 → @Volatile。 */
        @Volatile private var allRows: List<DomainStatSnapshot> = emptyList()

        /** 最近一次「出口」写入前的规则文本 (撤销用; null = 无可撤销)。跨协程读写 → @Volatile。 */
        @Volatile private var routingUndoText: String? = null

        /** 已解析出的名单成员关系 (不含待确认); 键 = 规范化域名。跨 Dispatchers 读写 → @Volatile。 */
        @Volatile private var membership: Map<String, RowListMarks> = emptyMap()

        /** [membership] 的读-改-写闸 (chip 按需解析 vs 叠加层整块重算)。锁内**不得**挂起。 */
        private val membershipLock = Any()

        /**
         * [allRows] 的写闸: 刷新/解析的"代际检查 + 赋值"与清空的重置必须在同一临界区 ——
         * 否则清空之后仍可能被在途刷新的旧快照写回, 后续排序/搜索就会把已清掉的列表重新发布出来。
         */
        private val allRowsLock = Any()

        /**
         * [allRows] 的数据代际: 刷新/解析（写缓存）与清空（重置缓存）各占一代。只有最新一代的
         * 快照才能落进缓存并被发布 —— 否则"先取到旧快照的慢任务"会把数据写回/覆盖新结果。
         */
        private val dataGeneration = AtomicLong()

        /**
         * 展示行发布的代际: 每次"重算并发布展示行"的请求开始时自增, 只有代际仍是**最新**的
         * 那次才允许写 state —— 否则慢的老任务会用旧 rows/total 覆盖新结果。
         */
        private val publishGeneration = AtomicLong()

        /** 「UID 归属探针」在途标志 (`appUidProbe` 结果在探针结束时才置, 只靠它挡不住连点)。 */
        private val probeInFlight = AtomicBoolean(false)

        /** 搜索 debounce 任务。 */
        private var queryJob: Job? = null

        init {
            refresh()
            // 待确认集合变化 (本页 chip / 复核页应用与撤销) → 只重算 chip 的 pending 部分, 不重算成员关系
            viewModelScope.launch {
                suggestionStore.state.collect { publishMarks() }
            }
            // 叠加层被应用/撤销 → 代理名单成员关系失效, 整块重算 (低频: 只发生在用户点"应用")
            viewModelScope.launch {
                domainListManager.overlayVersion.collect {
                    if (allRows.isNotEmpty()) {
                        val computed = withContext(Dispatchers.Default) { computeMembership(allRows) }
                        synchronized(membershipLock) { membership = computed }
                        publishMarks()
                    }
                }
            }
            // 「使用远端解析」开关: 以 DataStore 为单一真相 (开关只写库, 状态由这里回流)
            viewModelScope.launch {
                settingsDataStore.useRemoteResolve.collect { enabled ->
                    _state.update { it.copy(useRemoteResolve = enabled) }
                }
            }
            // 出口增删/启停 → 更新下拉候选; 候选变化时重算建议 (canRoute 依赖"主出口之外还有出口")
            viewModelScope.launch {
                proxyExitRepository.allExitsFlow.collect { exits ->
                    val names =
                        listOf(ExitId.DEFAULT) +
                            exits.filter { it.enabled }.sortedBy { it.priority }.map { it.name }
                    if (_state.value.routingExits == names) return@collect
                    _state.update { it.copy(routingExits = names) }
                    if (allRows.isNotEmpty()) {
                        val snapshot = routingTableStore.current()
                        withContext(Dispatchers.Default) { applyRoutingState(allRows, snapshot) }
                    }
                }
            }
        }

        /** 抓一次快照并重建展示行。开屏与手动刷新调用; 数据面不触发它。 */
        fun refresh() {
            viewModelScope.launch {
                // 取数也是一次"数据请求": 期间又刷新/清空过, 本次的旧快照就不再写缓存
                val generation = dataGeneration.incrementAndGet()
                _state.update { it.copy(loading = true) }
                try {
                    // 规则/出口可能在别的页面刚改过: 先重建路由快照 (只读 DataStore + Room, 不解析文本做决策)
                    val routing =
                        withContext(Dispatchers.IO) {
                            runCatching { routingTableStore.refresh() }.getOrElse { routingTableStore.current() }
                        }
                    withContext(Dispatchers.Default) {
                        val rows = store.snapshot()
                        // 已被更新的数据请求超越: 不写 allRows, 旧快照会污染后续排序/搜索的取数基准
                        if (!replaceAllRowsIfCurrent(generation, rows)) return@withContext
                        val computed = computeMembership(rows)
                        applyRoutingState(rows, routing, generation)
                        synchronized(membershipLock) {
                            if (dataGeneration.get() == generation) membership = computed
                        }
                        // 发布代际在这里才自增: 本次拿到的是最新数据, 排序/筛选按 state 里的**当前**选择渲染
                        publishRows(
                            generation = publishGeneration.incrementAndGet(),
                            total = store.size(),
                            trimmed = store.trimmedTotal(),
                            loading = false,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 快照/路由/成员判定任一失败都不能把页面留在"加载中" (loading 只在成功分支里清)
                    _state.update { it.copy(message = MSG_REFRESH_FAILED) }
                } finally {
                    _state.update { it.copy(loading = false) }
                }
            }
        }

        /**
         * 行内 / 建议卡片选出口: 写规则文本 → 刷新 → 弹「已保存 (可撤销)」。
         *
         * `routingMessage` 只放**语言无关的哨兵** (ViewModel 没有 `Context`), 页面映射成 stringResource。
         * 保存失败不写 undo 文本 (撤销一个没成功的写入只会把规则改坏)。
         */
        fun setDomainExit(
            domain: String,
            exitId: String,
        ) = applyDomainExit(domain, exitId, MSG_ROUTING_FAILED)

        /** 路由建议卡片里的「应用」: 与行内保存同一条写入路径, 只是失败文案区分来源。 */
        fun applySuggestion(
            domain: String,
            exitId: String,
        ) = applyDomainExit(domain, exitId, MSG_ROUTING_FAILED_APPLY)

        /** Snackbar「撤销」: 原样回写保存前的规则文本 (不做反向操作 —— 反向操作会越撤越乱)。 */
        fun undoRouting() {
            val previous = routingUndoText ?: return
            viewModelScope.launch {
                try {
                    routingRuleEditor.undo(previous)
                    routingUndoText = null
                    _state.update { it.copy(routingCanUndo = false) }
                    refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _state.update { it.copy(routingMessage = MSG_ROUTING_FAILED) }
                }
            }
        }

        /** 消费一次性路由消息 (页面弹完 Snackbar 后调用)。 */
        fun consumeRoutingMessage() {
            _state.update { it.copy(routingMessage = null) }
        }

        private fun applyDomainExit(
            domain: String,
            exitId: String,
            failureMessage: String,
        ) {
            val key = domain.trim()
            if (key.isEmpty()) return
            // 统计行里可能有单标签主机名/IP: 写不成域名规则, 不能弹"已保存"
            if (SimpleRoutingPolicyCodec.normalizeDomain(key) == null) {
                _state.update { it.copy(routingMessage = failureMessage, routingCanUndo = false) }
                return
            }
            viewModelScope.launch {
                try {
                    val result = routingRuleEditor.upsertDomain(key, exitId)
                    val feedback = RoutingApplyDecision.from(result.changed, result.enabled)
                    if (feedback.canUndo) routingUndoText = result.previousText
                    val code =
                        when (feedback.outcome) {
                            RoutingApplyOutcome.APPLIED -> MSG_ROUTING_APPLIED
                            RoutingApplyOutcome.APPLIED_DISABLED -> MSG_ROUTING_APPLIED_DISABLED
                            RoutingApplyOutcome.UNCHANGED -> MSG_ROUTING_UNCHANGED
                        }
                    _state.update { it.copy(routingCanUndo = feedback.canUndo, routingMessage = code) }
                    if (feedback.canUndo) refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _state.update { it.copy(routingMessage = failureMessage, routingCanUndo = false) }
                }
            }
        }

        /**
         * 重算「域名 → 有效出口」与「路由建议」; **只在 Default 线程调用** (20000 行遍历)。
         *
         * `canRoute` 要求多出口已启用且主出口之外还有出口 —— 否则建议卡片的「应用」只会写出
         * 规则却永远不生效 (保存本身仍允许, 由 `routingMessage` 提示"多出口未启用")。
         *
         * [generation] 非空时必须仍是最新一次**数据请求**才会写入 —— 否则一次慢的旧刷新会用旧的
         * 建议/出口表覆盖新结果 (与 [replaceAllRowsIfCurrent] 同一个数据代际)。
         */
        private fun applyRoutingState(
            rows: List<DomainStatSnapshot>,
            snapshot: RoutingSnapshot,
            generation: Long? = null,
        ) {
            val table = snapshot.table
            val exitCount = _state.value.routingExits.size
            val domainExits = HashMap<String, String>(rows.size)
            for (row in rows) {
                if (row.isIpLiteral) continue
                domainExits[row.domain] = table.domainExitFor(row.domain) ?: ExitId.DEFAULT
            }
            val suggestions =
                RoutingSuggestions.pick(
                    rows = rows,
                    hasDomainRule = table::hasDomainRule,
                    canRoute = snapshot.enabled && exitCount > 1,
                )
            _state.update { latest ->
                if (generation != null && dataGeneration.get() != generation) {
                    latest
                } else {
                    latest.copy(
                        routingEnabled = snapshot.enabled,
                        domainExits = domainExits,
                        routingSuggestions = suggestions,
                    )
                }
            }
        }

        /** 搜索关键字 (300ms debounce 后才重算列表)。 */
        fun setQuery(q: String) {
            _state.update { it.copy(query = q) }
            queryJob?.cancel()
            queryJob =
                viewModelScope.launch {
                    delay(QUERY_DEBOUNCE_MS)
                    // 发布代际在 debounce 到期时才自增: 这 300ms 内用户点的排序/筛选各自是一次请求, 按时间先后定胜负
                    val generation = publishGeneration.incrementAndGet()
                    withContext(Dispatchers.Default) { publishRows(generation) }
                }
        }

        fun setSort(s: DomainStatsSort) {
            _state.update { it.copy(sort = s) }
            publishFromCurrentRows()
        }

        fun setFilter(f: DomainStatsFilter) {
            _state.update { it.copy(filter = f) }
            publishFromCurrentRows()
        }

        /** 发起一次"按当前 query/filter/sort 重算展示行"的发布请求 (代际自增, 后发起者胜)。 */
        private fun publishFromCurrentRows() {
            viewModelScope.launch {
                val generation = publishGeneration.incrementAndGet()
                withContext(Dispatchers.Default) { publishRows(generation) }
            }
        }

        /**
         * 点 chip: 进 / 出「待确认建议」(**不直接改名单**)。
         *
         * 方向 = 与**当前生效状态**相反: 已在名单 → `REMOVE`, 不在 → `ADD`。当前状态未知时按需解析
         * 单个域名 (代理侧是纯内存查表; 广告侧需编译一次规则, 都在 Default 上做)。
         */
        fun toggleSuggestion(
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

        /** 清空内存统计 (含淘汰计数)。 */
        fun clear() {
            viewModelScope.launch {
                withContext(Dispatchers.Default) {
                    synchronized(allRowsLock) {
                        store.clear()
                        allRows = emptyList()
                        // 清空既重置数据 (在途刷新/解析的旧快照不得写回), 也是一次发布 (在途渲染不得再写 state)
                        dataGeneration.incrementAndGet()
                        publishGeneration.incrementAndGet()
                    }
                }
                // 成员关系由已清空的行推导而来; 待确认建议本身不是统计行, 保留 (marks 只留它们的 pending 标记)
                synchronized(membershipLock) { membership = emptyMap() }
                val pendingMarks = mergePending(emptyMap(), suggestionStore.state.value)
                _state.update {
                    it.copy(
                        rows = emptyList(),
                        total = 0,
                        trimmed = 0,
                        appLabels = emptyMap(),
                        marks = pendingMarks,
                        domainExits = emptyMap(),
                        routingSuggestions = emptyList(),
                        message = MSG_CLEARED,
                    )
                }
            }
        }

        /**
         * 对单个域名解析真实 IP, 结果回写统计条目并刷新。
         *
         * 路径由页面开关决定 (设计 §7.2): 默认**本地视角** (受保护 socket 直查); 开关打开时先走远端
         * (池内会话 exec `getent ahosts`), 远端不可用则**静默回退本地**并在页面标注
         * `本地视角 (远端不可用)` —— 远端腿的裁决/日志全在 [DomainIpResolver] 里。
         *
         * 单飞: 已有解析在跑时直接忽略 (同时只允许一个解析)。两条腿都是阻塞调用, 由 resolver 保证
         * 离开调用线程。
         */
        fun resolveRealIp(domain: String) {
            if (_state.value.resolving != null) return
            _state.update { it.copy(resolving = domain) }
            viewModelScope.launch {
                try {
                    val result = domainIpResolver.resolve(domain, _state.value.useRemoteResolve)
                    val fellBack = result.path == ResolvePath.LOCAL_FALLBACK
                    if (result.ips.isEmpty()) {
                        _state.update {
                            it.copy(
                                resolving = null,
                                message = MSG_IP_UNAVAILABLE,
                                remoteUnavailable = fellBack,
                            )
                        }
                        return@launch
                    }
                    withContext(Dispatchers.Default) {
                        val generation = dataGeneration.incrementAndGet()
                        store.attachRealIp(domain, result.ips)
                        // 数据代际在取快照前已自增; 若期间被清空/再刷新超越 (replace 返回 false), 本次结果不再写缓存
                        if (replaceAllRowsIfCurrent(generation, store.snapshot())) {
                            publishRows(publishGeneration.incrementAndGet())
                        }
                    }
                    _state.update {
                        it.copy(
                            resolving = null,
                            message = if (fellBack) MSG_REMOTE_UNAVAILABLE else null,
                            remoteUnavailable = fellBack,
                        )
                    }
                } catch (_: Exception) {
                    _state.update { it.copy(resolving = null, message = MSG_RESOLVE_FAILED) }
                }
            }
        }

        /**
         * 「使用远端解析 (经 SSH)」开关 (默认关): 只写 DataStore, 页面状态由 init 的 collector 回流
         * (单一真相, 避免两处各写一份)。切开关时清掉上一次的"远端不可用"标注 (`remoteUnavailable`)。
         */
        fun setUseRemoteResolve(enabled: Boolean) {
            _state.update { it.copy(remoteUnavailable = false) }
            viewModelScope.launch { settingsDataStore.setUseRemoteResolve(enabled) }
        }

        /**
         * 「按应用 uid (P2) 可行性探针」: 只读诊断, 结论进 [AppUidProbe] 的应用内日志 + 页面弹窗
         * (弹窗可**复制**结果文本 —— 无 adb 时用户要能把它贴出来)。
         *
         * 动机是"先取证再设计": 连接→uid 的能力能不能用只有真机说了算, 所以在写任何 `appUid` 进
         * 数据模型之前, 把结果变成一条可回报的证据 (设计附录 A)。
         * 纯查询 (反射 + app-op 查询), 不做 IO 也不改状态, 但仍放 Default 线程 (反射首次解析可能
         * 触发类加载)。
         *
         * [VpnController.appUidDiagnostics] 一起带上是**关键**: 环回探针拿不到归属是预期结果, 真正
         * 说明 ④ 是否可用的是数据面命中率 (2026-10-19 真机: 探针 NO_OWNER 而数据面 `命中 7/105`)。
         */
        fun probeAppUid() {
            if (_state.value.appUidProbe != null) return
            // 结果在探针结束时才写进 state, 只靠上面那行挡不住"探针在途时再点一次" → 用独立在途标志
            if (!probeInFlight.compareAndSet(false, true)) return
            viewModelScope.launch {
                try {
                    // 该 API 只对**活动** VpnService 开放: 未连接时调用必然 SecurityException, 那不是结论
                    val vpnActive = vpnController.vpnState.value.status == VpnStatus.Connected
                    // 数据面计数是纯诊断: 取不到就退化成空串 (probe 会把该项标注成"没取到")
                    val dataPlane = runCatching { vpnController.appUidDiagnostics() }.getOrDefault("")
                    val result = withContext(Dispatchers.Default) { appUidProbe.probe(vpnActive, dataPlane) }
                    _state.update { it.copy(appUidProbe = result) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 探针本身失败: 没有结论可弹 (不留半成品), 用户可再点一次重试
                } finally {
                    probeInFlight.set(false)
                }
            }
        }

        /** 页面消费掉探针结果 (用户读完/复制后关掉弹窗, 避免每次重组重弹)。 */
        fun consumeAppUidProbe() {
            _state.update { it.copy(appUidProbe = null) }
        }

        /**
         * 导出全量快照为 CSV 到系统"下载"目录 (MediaStore, 无需权限), 成功返回文件名。
         * 结果同样写入 [DomainStatsUiState.message] 供页面 Toast。
         */
        suspend fun exportCsv(context: Context): Result<String> =
            withContext(Dispatchers.IO) {
                try {
                    // 应用列 (④): uid 是数据面的机器事实, 应用名由展示层按需解析 ——
                    // 与页面「应用」列同口径 (超出 [MAX_APP_LABELS] 或解析不到时退化成 `uid N`)。
                    val rows = store.snapshot()
                    val text = DomainStatsCsv.render(rows, resolveAppLabels(rows))
                    val fileName = DomainStatsCsv.fileName(System.currentTimeMillis())
                    val values =
                        ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                    val uri =
                        context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: return@withContext exportFailure()
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                    } ?: return@withContext exportFailure()
                    _state.update { it.copy(message = MSG_EXPORT_OK) }
                    Result.success(fileName)
                } catch (e: CancellationException) {
                    // 导航离开取消导出: 不是失败, 不上报 MSG_EXPORT_FAILED
                    throw e
                } catch (e: Exception) {
                    _state.update { it.copy(message = MSG_EXPORT_FAILED) }
                    Result.failure(e)
                }
            }

        /** 消费一次性消息 (页面 Toast 后调用)。 */
        fun consumeMessage() {
            _state.update { it.copy(message = null) }
        }

        /**
         * 在 [allRowsLock] 内完成"代际检查 + 替换 [allRows]"。返回 false = 本次数据请求已被更新的
         * 请求 (再刷新/清空) 超越, 调用方必须放弃发布 —— 旧的快照不能再落进缓存。
         */
        private fun replaceAllRowsIfCurrent(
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
        private fun publishRows(
            generation: Long,
            total: Int? = null,
            trimmed: Long? = null,
            loading: Boolean? = null,
        ) {
            // 已被更新的请求超越: 连排序/筛选都不必做 (20000 行排序在 packetLoop 之外, 但也不该白做)
            if (publishGeneration.get() != generation) return
            val current = _state.value
            // query 只 trim 一次 (最多 20000 行): matchesFilterTrimmed 每行不再重复 trim
            val query = current.query.trim()
            val filtered = allRows.filter { matchesFilterTrimmed(it, query, current.filter) }
            val sorted = sortRows(filtered, current.sort)
            val labels = resolveAppLabels(sorted)
            _state.update { latest ->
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
        private fun resolveAppLabels(rows: List<DomainStatSnapshot>): Map<Int, String> {
            val labels = HashMap<Int, String>()
            for (row in rows) {
                collectAppLabel(labels, row.appUid1)
                collectAppLabel(labels, row.appUid2)
                collectAppLabel(labels, row.appUid3)
            }
            return labels
        }

        private fun collectAppLabel(
            labels: HashMap<Int, String>,
            uid: Int,
        ) {
            if (uid < 0 || labels.size >= MAX_APP_LABELS || labels.containsKey(uid)) return
            labels[uid] = appUidLabels.label(uid)
        }

        /** 把「已解析的成员关系」与「待确认建议」合成 chip 状态。 */
        private fun publishMarks() {
            val suggestions = suggestionStore.state.value
            val marks = if (suggestions.isEmpty()) membership else mergePending(membership, suggestions)
            _state.update { it.copy(marks = marks, pendingCount = suggestions.size) }
        }

        private fun mergePending(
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

        private suspend fun resolveMembership(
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
        private suspend fun computeMembership(rows: List<DomainStatSnapshot>): Map<String, RowListMarks> {
            val adMatcher = runCatching { vpnController.adBlockMatcherSnapshot() }.getOrNull()
            val deadline = System.nanoTime() + MEMBERSHIP_BUDGET_MS * NANOS_PER_MS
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

        /** IP 字面量与反向解析不参与名单判定 (与 `AdBlocker.isBlocked` 同口径)。 */
        private fun isMatchableDomain(row: DomainStatSnapshot): Boolean =
            !row.isIpLiteral && !row.domain.endsWith(ARPA_SUFFIX, ignoreCase = true)

        private fun noteFor(domain: String): SuggestionNote {
            val row = allRows.firstOrNull { DomainSuffixSet.normalize(it.domain) == domain }
            return SuggestionNote(
                connCount = row?.connCount ?: 0,
                downBytes = row?.downBytes ?: 0L,
                failedConnCount = row?.failedConnCount ?: 0,
            )
        }

        private fun exportFailure(): Result<String> {
            _state.update { it.copy(message = MSG_EXPORT_FAILED) }
            return Result.failure(IllegalStateException("export failed"))
        }

        companion object {
            /** 搜索 debounce 窗口 (设计 §9.4)。 */
            private const val QUERY_DEBOUNCE_MS = 300L

            /** 名单成员判定的时间预算 (超预算的行 chip 显示"未知", 点开再问)。 */
            private const val MEMBERSHIP_BUDGET_MS = 60L
            private const val NANOS_PER_MS = 1_000_000L
            private const val ARPA_SUFFIX = ".arpa"

            /** 每次刷新最多解析多少个 uid→应用名 (超出退化成 `uid N`; distinct uid 数量级本来就很小)。 */
            private const val MAX_APP_LABELS = 64

            /** 一次性消息哨兵: 页面按它映射成 i18n 文案 (ViewModel 不能解析资源)。 */
            const val MSG_CLEARED = "cleared"
            const val MSG_EXPORT_OK = "export_ok"
            const val MSG_EXPORT_FAILED = "export_failed"
            const val MSG_RESOLVE_FAILED = "resolve_failed"
            const val MSG_IP_UNAVAILABLE = "ip_unavailable"

            /** 抓取快照/路由/名单成员失败 (loading 已复位, 列表保持上一次结果)。 */
            const val MSG_REFRESH_FAILED = "refresh_failed"

            /** 远端解析不可用 → 已回退本地视角 (设计 §7.2 的 `本地视角 (远端不可用)`)。 */
            const val MSG_REMOTE_UNAVAILABLE = "remote_unavailable"

            /** 路由 (一键出口) 结果哨兵: 页面按它映射 Snackbar 文案 (含「撤销」是否出现)。 */
            const val MSG_ROUTING_UNCHANGED = "routing_unchanged"
            const val MSG_ROUTING_APPLIED = "routing_applied"
            const val MSG_ROUTING_APPLIED_DISABLED = "routing_applied_disabled"
            const val MSG_ROUTING_FAILED = "routing_failed"
            const val MSG_ROUTING_FAILED_APPLY = "routing_failed_apply"
        }
    }
