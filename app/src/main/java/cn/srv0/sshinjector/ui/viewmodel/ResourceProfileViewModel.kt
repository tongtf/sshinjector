package cn.srv0.sshinjector.ui.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ProfileLimits
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.vpn.AppUsageStore
import cn.srv0.sshinjector.domain.vpn.AppUsageSummary
import cn.srv0.sshinjector.domain.vpn.CategoryQuotaMath
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.TuningAdvisor
import cn.srv0.sshinjector.domain.vpn.TuningReport
import cn.srv0.sshinjector.domain.vpn.UsageRecommendation
import cn.srv0.sshinjector.ui.screen.settings.AppUidLabels
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 已设置单独限制的应用 (UI 行)。 */
data class AppLimitUi(
    val uid: Int,
    val label: String,
    val category: AppCategory?,
    val autoCategory: AppCategory,
    val maxConns: Int,
    /** MANUAL = 用户锁定; AUTO = 系统自动优化写入 (点开编辑即接管为 MANUAL)。 */
    val source: String = "MANUAL",
)

/** 应用选择器的一行。 */
data class InstalledAppUi(
    val uid: Int,
    val label: String,
    val packageName: String,
)

/** 资源与用量页的 UI 状态。 */
data class ResourceUiState(
    val tier: ResourceTier = ResourceTier.DAY,
    val limits: ProfileLimits = ResourceTier.DAY.preset(),
    val quotas: Map<AppCategory, CategoryQuota> = ResourceTier.DAY.defaultQuotas(),
    val customMaxConns: Int = ResourceTier.DAY.preset().maxConnections,
    val usage: List<AppUsageSummary> = emptyList(),
    val appCaps: Map<Int, Int> = emptyMap(),
    val recommendations: List<cn.srv0.sshinjector.domain.vpn.AppRecommendation> = emptyList(),
    val appLimits: List<AppLimitUi> = emptyList(),
    val installedApps: List<InstalledAppUi> = emptyList(),
    val autoOptimize: Boolean = true,
    val autoSummary: String = "",
    val categoryManual: Boolean = false,
    val uidLabels: Map<Int, String> = emptyMap(),
    val busy: Boolean = false,
    val analysis: TuningReport? = null,
    val analysisUndo: AnalysisUndo? = null,
)

/** 一键应用前的快照: 撤销必须原样恢复, 不做反向推算。 */
data class AnalysisUndo(
    val tier: String,
    val customMax: Int?,
    val quotaPercents: String?,
    val manualQuotas: Boolean,
    val autoOptimize: Boolean,
    val previousCaps: Map<Int, Int>,
    val affectedCaps: Set<Int>,
)

/**
 * 资源档位 / 分类配额 / 用量与推荐 (P0-P3) 的 ViewModel。
 *
 * 数据面只读 [ResourceLimits] 的 `@Volatile` 字段, 所以这里的修改**立即对快照可见**, 连接级参数
 * 下次连接生效 (UI 有说明)。所有写操作都串行在 viewModelScope 里, 不做并发读改写。
 */
@HiltViewModel
class ResourceProfileViewModel
    @Inject
    constructor(
        private val settings: SettingsDataStore,
        private val limits: ResourceLimits,
        private val usageStore: AppUsageStore,
        private val labels: AppUidLabels,
        private val classifier: cn.srv0.sshinjector.domain.vpn.AppCategoryClassifier,
        @ApplicationContext private val context: android.content.Context,
    ) : ViewModel() {
        private val _state = MutableStateFlow(ResourceUiState())

        val state: StateFlow<ResourceUiState> = _state.asStateFlow()

        init {
            viewModelScope.launch { refresh() }
        }

        fun labelOf(uid: Int): String = labels.label(uid)

        fun autoCategoryOf(uid: Int): AppCategory = classifier.classify(uid)

        fun selectTier(tier: ResourceTier) {
            viewModelScope.launch {
                val base = tier.preset()
                val customMax = settings.customMaxConnections.first() ?: base.maxConnections
                val applied =
                    if (tier == ResourceTier.CUSTOM) {
                        base.copy(maxConnections = customMax)
                    } else {
                        base
                    }
                val quotas = quotasFor(tier, applied)
                settings.setResourceTier(tier.name)
                limits.apply(tier, applied, quotas)
                _state.value =
                    _state.value.copy(
                        tier = tier,
                        limits = applied,
                        quotas = quotas,
                        customMaxConns = customMax,
                    )
                refresh()
            }
        }

        fun setCustomConnections(value: Int) {
            viewModelScope.launch {
                val v = value.coerceIn(CUSTOM_MIN, SshIoDispatcher.MAX_THREADS)
                settings.setCustomMaxConnections(v)
                val current = _state.value
                val applied = current.limits.copy(maxConnections = v)
                val quotas = quotasFor(current.tier, applied)
                limits.apply(current.tier, applied, quotas)
                _state.value = current.copy(limits = applied, quotas = quotas, customMaxConns = v)
            }
        }

        /**
         * 调整某一分类的份额: 其余分类**按比例**吸收差额并保证每类 ≥5, 最后把舍入误差补给最大分类,
         * 保证和恒为 100 (否则 [ProfileLimits.validateQuotas] 会判非法并回退默认)。
         */
        fun setCategoryPercent(
            category: AppCategory,
            percent: Int,
        ) {
            viewModelScope.launch {
                val current = _state.value
                val next =
                    CategoryQuotaMath.normalize(
                        current = current.quotas,
                        target = category,
                        requested = percent,
                        maxConnections = current.limits.maxConnections,
                    )
                val quotas =
                    current.quotas.mapValues { (cat, quota) ->
                        quota.copy(percent = next[cat] ?: quota.percent)
                    }
                // 任何滑块改动 = 用户手动固定分类配额, 自动优化从此不再调整 (审计 P1)
                settings.setCategoryPercents(
                    AppCategory.entries.joinToString(",") { quotas[it]?.percent?.toString() ?: "0" },
                )
                settings.setCategoryPercentsManual(true)
                limits.applyQuotas(quotas)
                _state.value = current.copy(quotas = quotas, categoryManual = true)
            }
        }

        /** 恢复自动: 清掉手动固定, 回到当前档位的默认分类配额 (下次自动优化可再调)。 */
        fun resetCategoryQuotas() {
            viewModelScope.launch {
                settings.clearCategoryPercents()
                val current = _state.value
                val quotas = current.tier.defaultQuotas()
                limits.applyQuotas(quotas)
                _state.value = current.copy(quotas = quotas, categoryManual = false)
            }
        }

        fun applyRecommendation(
            uid: Int,
            suggested: Int,
        ) {
            viewModelScope.launch {
                usageStore.setLimit(uid, suggested)
                refresh()
            }
        }

        fun clearLimit(uid: Int) {
            viewModelScope.launch {
                // 只清上限: 分类覆盖留给用户单独管理 (整行删除只在编辑框的「删除限制」)
                usageStore.clearAppCap(uid)
                refresh()
            }
        }

        /** 手动保存单应用限制; [category] = null 表示跟随自动分类, [maxConns] <= 0 表示跟随分类配额。 */
        fun setAppLimit(
            uid: Int,
            category: AppCategory?,
            maxConns: Int,
            clearCap: Boolean = false,
            clearCategory: Boolean = false,
        ) {
            viewModelScope.launch {
                usageStore.setAppLimit(
                    uid = uid,
                    category = category,
                    maxConns = maxConns,
                    clearCap = clearCap,
                    clearCategory = clearCategory,
                )
                refresh()
            }
        }

        fun deleteAppLimit(uid: Int) {
            viewModelScope.launch {
                usageStore.clearLimits(listOf(uid))
                refresh()
            }
        }

        /** 自动优化总开关 (默认开): 关闭后所有分类/上限只按用户设置。 */
        fun setAutoOptimize(enabled: Boolean) {
            viewModelScope.launch {
                settings.setAutoOptimize(enabled)
                _state.value = _state.value.copy(autoOptimize = enabled)
            }
        }

        /** 一键分析近 7 天用量: 不读实时日志, 只用可持久化/可复核的历史数据。 */
        fun analyze() {
            viewModelScope.launch {
                val am = context.getSystemService(android.app.ActivityManager::class.java)
                val report =
                    withContext(Dispatchers.Default) {
                        val tier =
                            settings.resourceTierOrNull.first()?.let(ResourceTier::fromName)
                                ?: recommendedTierForDevice()
                        val customMax = settings.customMaxConnections.first()
                        val base = tier.preset()
                        val limitsNow =
                            if (tier == ResourceTier.CUSTOM) {
                                base.copy(maxConnections = customMax ?: base.maxConnections)
                            } else {
                                base
                            }
                        val quotas = quotasFor(tier, limitsNow)
                        val usage = usageStore.summaries(USAGE_DAYS)
                        TuningAdvisor.advise(
                            usage = usage,
                            currentTier = tier,
                            currentLimits = limitsNow,
                            currentQuotas = quotas,
                            currentCaps = limits.appCaps,
                            manualAppUids = limits.manualAppUids,
                            manualQuotas = settings.categoryPercentsManual.first(),
                            autoOptimize = settings.autoOptimize.first(),
                            lowRamDevice = am?.isLowRamDevice ?: false,
                            // 与 recommendedTierForDevice() 同口径: 用 largeMemoryClass (app 有 largeHeap),
                            // 否则同一台设备"分析建议的档位"与"页面实际推荐档位"会分叉。
                            memoryClassMb = am?.largeMemoryClass ?: 512,
                            categoryOf = { uid -> classifier.classify(uid) },
                        )
                    }
                _state.update { it.copy(analysis = report) }
            }
        }

        /** 应用建议: 全部写入走既有设置入口, 并留快照供撤销。 */
        fun applyAnalysis() {
            val report = _state.value.analysis ?: return
            viewModelScope.launch {
                val current = _state.value
                val undo =
                    AnalysisUndo(
                        tier = current.tier.name,
                        customMax = settings.customMaxConnections.first(),
                        quotaPercents = settings.categoryPercents.first(),
                        manualQuotas = current.categoryManual,
                        autoOptimize = current.autoOptimize,
                        previousCaps = limits.appCaps,
                        // 用**即将应用**的 report 的键, 不用 state 里可能已被并发刷新换掉的旧 analysis
                        affectedCaps = report.capChanges.keys,
                    )
                settings.setResourceTier(report.suggestedTier.name)
                if (report.suggestedTier == ResourceTier.CUSTOM) {
                    settings.setCustomMaxConnections(report.suggestedMaxConns)
                }
                if (!current.categoryManual && report.suggestedQuotas != current.quotas) {
                    settings.setCategoryPercents(
                        AppCategory.entries.joinToString(",") {
                            report.suggestedQuotas[it]?.percent?.toString() ?: "0"
                        },
                    )
                }
                limits.apply(report.suggestedTier, report.suggestedLimits, report.suggestedQuotas)
                report.capChanges.forEach { (uid, cap) ->
                    if (cap > 0) usageStore.setLimit(uid, cap) else usageStore.clearAppCap(uid)
                }
                if (report.signals.any { it.messageRes == R.string.tuning_signal_auto_off }) {
                    settings.setAutoOptimize(true)
                }
                // 局部更新: current 是多段挂起写之前读的, 整份回写会覆盖并发的 analyze()/refresh()
                _state.update { it.copy(analysisUndo = undo) }
                refresh()
            }
        }

        /** 撤销: 原样回写应用前快照。 */
        fun undoAnalysis() {
            val undo = _state.value.analysisUndo ?: return
            viewModelScope.launch {
                settings.setResourceTier(undo.tier)
                settings.setCustomMaxConnections(undo.customMax)
                undo.quotaPercents?.let { settings.setCategoryPercents(it) }
                settings.setCategoryPercentsManual(undo.manualQuotas)
                settings.setAutoOptimize(undo.autoOptimize)
                val tier = ResourceTier.fromName(undo.tier)
                val base = tier.preset()
                val lim =
                    if (tier == ResourceTier.CUSTOM) {
                        base.copy(maxConnections = undo.customMax ?: base.maxConnections)
                    } else {
                        base
                    }
                limits.apply(tier, lim, quotasFor(tier, lim))
                (undo.affectedCaps + undo.previousCaps.keys).distinct().forEach { uid ->
                    val prev = undo.previousCaps[uid]
                    if (prev == null) usageStore.clearAppCap(uid) else usageStore.setLimit(uid, prev)
                }
                _state.update { it.copy(analysisUndo = null) }
                refresh()
            }
        }

        /** 懒加载已安装应用 (仅 LAUNCHER 可见的), 供"添加应用"选择。 */
        fun loadInstalledApps() {
            if (_state.value.installedApps.isNotEmpty()) return
            viewModelScope.launch(Dispatchers.IO) {
                val pm = context.packageManager
                val intent =
                    Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
                val apps =
                    runCatching { pm.queryIntentActivities(intent, 0) }
                        .getOrDefault(emptyList())
                        .mapNotNull { info ->
                            val appInfo = info.activityInfo?.applicationInfo ?: return@mapNotNull null
                            InstalledAppUi(
                                uid = appInfo.uid,
                                label =
                                    runCatching { appInfo.loadLabel(pm).toString() }
                                        .getOrDefault(appInfo.packageName),
                                packageName = appInfo.packageName,
                            )
                        }.distinctBy { it.uid }
                        .sortedBy { it.label.lowercase() }
                _state.value = _state.value.copy(installedApps = apps)
            }
        }

        private suspend fun refresh() {
            _state.value = _state.value.copy(busy = true)
            try {
                loadState()
            } finally {
                // 取消/失败也必须收起 busy: 否则页面永久停在"处理中", 所有按钮不可再点。
                // 成功路径已在 loadState() 里发布 busy=false, 这里是无副作用兜底。
                _state.update { if (it.busy) it.copy(busy = false) else it }
            }
        }

        /** [refresh] 的读取段; 失败/取消由 [refresh] 的 finally 负责收起 busy。 */
        private suspend fun loadState() {
            val tier =
                settings.resourceTierOrNull.first()?.let(ResourceTier::fromName)
                    ?: recommendedTierForDevice()
            val base = tier.preset()
            val customMax = settings.customMaxConnections.first()
            val limitsNow =
                if (tier == ResourceTier.CUSTOM) {
                    base.copy(maxConnections = customMax ?: base.maxConnections)
                } else {
                    base
                }
            val quotas = quotasFor(tier, limitsNow)
            usageStore.refreshLimits()
            val usage = withContext(Dispatchers.Default) { usageStore.summaries(USAGE_DAYS) }
            val caps = limits.appCaps
            val recs = UsageRecommendation.recommend(usage, caps)
            val limitRows = usageStore.loadLimits()
            // PackageManager 是 binder IPC: 统一在 Default 线程预解析, 组合期只查 map
            val uidLabels =
                withContext(Dispatchers.Default) {
                    (usage.map { it.uid } + limitRows.map { it.uid })
                        .distinct()
                        .associateWith { labels.label(it) }
                }
            val appLimits =
                limitRows.map { row ->
                    AppLimitUi(
                        uid = row.uid,
                        label = uidLabels[row.uid] ?: "uid ${row.uid}",
                        category = row.category?.let { AppCategory.fromName(it) },
                        autoCategory = classifier.classify(row.uid),
                        maxConns = row.maxConns,
                        source = row.source,
                    )
                }
            val manual = settings.categoryPercentsManual.first()
            val previous = _state.value
            _state.value =
                ResourceUiState(
                    installedApps = previous.installedApps,
                    // 刷新不能丢掉分析结果/撤销快照, 否则 applyAnalysis() 后立刻 refresh()
                    // 会把撤销按钮变成不可达 (analysisUndo = null)。
                    analysis = previous.analysis,
                    analysisUndo = previous.analysisUndo,
                    tier = tier,
                    limits = limitsNow,
                    quotas = quotas,
                    customMaxConns = customMax ?: limitsNow.maxConnections,
                    usage = usage,
                    appCaps = caps,
                    recommendations = recs,
                    appLimits = appLimits,
                    autoOptimize = settings.autoOptimize.first(),
                    autoSummary = limits.lastAutoSummary,
                    categoryManual = manual,
                    uidLabels = uidLabels,
                    busy = false,
                )
        }

        private suspend fun quotasFor(
            tier: ResourceTier,
            limits: ProfileLimits,
        ): Map<AppCategory, CategoryQuota> {
            val defaults = tier.defaultQuotas()
            val csv = settings.categoryPercents.first()
            if (csv.isBlank()) return defaults
            val percents =
                csv
                    .split(',')
                    .mapNotNull { it.trim().toIntOrNull() }
                    .takeIf { it.size == AppCategory.entries.size }
                    ?: return defaults
            val quotas =
                AppCategory.entries
                    .mapIndexed { index, category ->
                        category to (defaults[category] ?: CategoryQuota(0, 0)).copy(percent = percents[index])
                    }.toMap()
            return if (limits.validateQuotas(quotas) == null) quotas else defaults
        }

        /** 首次连接 (用户没选过档位) 与 VpnController 用同一套设备推荐, 页面与实际生效一致。 */
        private fun recommendedTierForDevice(): ResourceTier =
            try {
                val am = context.getSystemService(android.app.ActivityManager::class.java)
                ResourceTier.recommendFor(
                    isLowRamDevice = am?.isLowRamDevice == true,
                    memoryClassMb = am?.largeMemoryClass ?: 512,
                )
            } catch (_: Exception) {
                ResourceTier.DAY
            }

        private companion object {
            const val USAGE_DAYS = 7
            const val CUSTOM_MIN = 32
        }
    }
