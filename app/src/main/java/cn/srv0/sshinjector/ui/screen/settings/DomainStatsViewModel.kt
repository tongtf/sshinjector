package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.usecase.DomainIpResolver
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.AppUidProbe
import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.StatsSuggestionStore
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleEditor
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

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
        internal val store: DomainStatsStore,
        internal val suggestionStore: StatsSuggestionStore,
        internal val domainListManager: DomainListManager,
        internal val vpnController: VpnController,
        internal val domainIpResolver: DomainIpResolver,
        internal val settingsDataStore: SettingsDataStore,
        internal val appUidProbe: AppUidProbe,
        internal val appUidLabels: AppUidLabels,
        internal val proxyExitRepository: ProxyExitRepository,
        internal val routingTableStore: RoutingTableStore,
        internal val routingRuleEditor: RoutingRuleEditor,
    ) : ViewModel() {
        internal val mutableState = MutableStateFlow(DomainStatsUiState())
        val state: StateFlow<DomainStatsUiState> = mutableState.asStateFlow()

        /** 最近一次抓取的全量快照 (未排序/未筛选); 只在 Default 线程写, 主线程也读 → @Volatile。 */
        @Volatile internal var allRows: List<DomainStatSnapshot> = emptyList()

        /** 最近一次「出口」写入前的规则文本 (撤销用; null = 无可撤销)。跨协程读写 → @Volatile。 */
        @Volatile internal var routingUndoText: String? = null

        /** 已解析出的名单成员关系 (不含待确认); 键 = 规范化域名。跨 Dispatchers 读写 → @Volatile。 */
        @Volatile internal var membership: Map<String, RowListMarks> = emptyMap()

        /** [membership] 的读-改-写闸 (chip 按需解析 vs 叠加层整块重算)。锁内**不得**挂起。 */
        internal val membershipLock = Any()

        /**
         * [allRows] 的写闸: 刷新/解析的"代际检查 + 赋值"与清空的重置必须在同一临界区 ——
         * 否则清空之后仍可能被在途刷新的旧快照写回, 后续排序/搜索就会把已清掉的列表重新发布出来。
         */
        internal val allRowsLock = Any()

        /**
         * [allRows] 的数据代际: 刷新/解析（写缓存）与清空（重置缓存）各占一代。只有最新一代的
         * 快照才能落进缓存并被发布 —— 否则"先取到旧快照的慢任务"会把数据写回/覆盖新结果。
         */
        internal val dataGeneration = AtomicLong()

        /**
         * 展示行发布的代际: 每次"重算并发布展示行"的请求开始时自增, 只有代际仍是**最新**的
         * 那次才允许写 state —— 否则慢的老任务会用旧 rows/total 覆盖新结果。
         */
        internal val publishGeneration = AtomicLong()

        /** 「UID 归属探针」在途标志 (`appUidProbe` 结果在探针结束时才置, 只靠它挡不住连点)。 */
        internal val probeInFlight = AtomicBoolean(false)

        /** 搜索 debounce 任务。 */
        internal var queryJob: Job? = null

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
                    mutableState.update { it.copy(useRemoteResolve = enabled) }
                }
            }
            // 出口增删/启停 → 更新下拉候选; 候选变化时重算建议 (canRoute 依赖"主出口之外还有出口")
            viewModelScope.launch {
                proxyExitRepository.allExitsFlow.collect { exits ->
                    val names =
                        listOf(ExitId.DEFAULT) +
                            exits.filter { it.enabled }.sortedBy { it.priority }.map { it.name }
                    if (mutableState.value.routingExits == names) return@collect
                    mutableState.update { it.copy(routingExits = names) }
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
                mutableState.update { it.copy(loading = true) }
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
                    mutableState.update { it.copy(message = MSG_REFRESH_FAILED) }
                } finally {
                    mutableState.update { it.copy(loading = false) }
                }
            }
        }

        companion object {
            /** 搜索 debounce 窗口 (设计 §9.4)。 */
            internal const val QUERY_DEBOUNCE_MS = 300L

            /** 名单成员判定的时间预算 (超预算的行 chip 显示"未知", 点开再问)。 */
            internal const val MEMBERSHIP_BUDGET_MS = 60L
            internal const val NANOS_PER_MS = 1_000_000L
            internal const val ARPA_SUFFIX = ".arpa"

            /** 每次刷新最多解析多少个 uid→应用名 (超出退化成 `uid N`; distinct uid 数量级本来就很小)。 */
            internal const val MAX_APP_LABELS = 64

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
