package cn.srv0.sshinjector.ui.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ProfileLimits
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.vpn.AppUsageStore
import cn.srv0.sshinjector.domain.vpn.AppUsageSummary
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.UsageRecommendation
import cn.srv0.sshinjector.ui.screen.settings.AppUidLabels
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
    val customBackgroundRate: Int = ResourceTier.DAY.preset().backgroundRatePercent,
    val usage: List<AppUsageSummary> = emptyList(),
    val appCaps: Map<Int, Int> = emptyMap(),
    val recommendations: List<cn.srv0.sshinjector.domain.vpn.AppRecommendation> = emptyList(),
    val appLimits: List<AppLimitUi> = emptyList(),
    val installedApps: List<InstalledAppUi> = emptyList(),
    val autoOptimize: Boolean = true,
    val autoSummary: String = "",
    val busy: Boolean = false,
    val message: String? = null,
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

        fun dismissMessage() {
            _state.value = _state.value.copy(message = null)
        }

        fun selectTier(tier: ResourceTier) {
            viewModelScope.launch {
                val base = tier.preset()
                val customMax = settings.customMaxConnections.first() ?: base.maxConnections
                val customBg = settings.customBackgroundRate.first() ?: base.backgroundRatePercent
                val applied =
                    if (tier == ResourceTier.CUSTOM) {
                        base.copy(maxConnections = customMax, backgroundRatePercent = customBg)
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
                        customBackgroundRate = customBg,
                        message = null,
                    )
                refresh()
            }
        }

        fun setCustomConnections(value: Int) {
            viewModelScope.launch {
                val v = value.coerceIn(24, 256)
                settings.setCustomMaxConnections(v)
                val current = _state.value
                val applied = current.limits.copy(maxConnections = v)
                val quotas = quotasFor(current.tier, applied)
                limits.apply(current.tier, applied, quotas)
                _state.value = current.copy(limits = applied, quotas = quotas, customMaxConns = v)
            }
        }

        fun setCustomBackgroundRate(value: Int) {
            viewModelScope.launch {
                val v = value.coerceIn(0, 100)
                settings.setCustomBackgroundRate(v)
                val current = _state.value
                val applied = current.limits.copy(backgroundRatePercent = v)
                limits.apply(current.tier, applied, current.quotas)
                _state.value = current.copy(limits = applied, customBackgroundRate = v)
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
                val next = normalize(current.quotas, category, percent.coerceIn(MIN_PERCENT, 90))
                val quotas =
                    current.quotas.mapValues { (cat, quota) ->
                        quota.copy(percent = next[cat] ?: quota.percent)
                    }
                settings.setCategoryPercents(
                    AppCategory.entries.joinToString(",") { quotas[it]?.percent?.toString() ?: "0" },
                )
                limits.applyQuotas(quotas)
                _state.value = current.copy(quotas = quotas)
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
                usageStore.clearLimits(listOf(uid))
                refresh()
            }
        }

        /** 手动保存单应用限制; [category] = null 表示跟随自动分类, [maxConns] <= 0 表示跟随分类配额。 */
        fun setAppLimit(
            uid: Int,
            category: AppCategory?,
            maxConns: Int,
        ) {
            viewModelScope.launch {
                usageStore.setAppLimit(uid, category, maxConns)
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

        fun clearUsage() {
            viewModelScope.launch {
                usageStore.clearAll()
                refresh()
            }
        }

        private suspend fun refresh() {
            _state.value = _state.value.copy(busy = true)
            val tier = ResourceTier.fromName(settings.resourceTier.first())
            val base = tier.preset()
            val customMax = settings.customMaxConnections.first()
            val customBg = settings.customBackgroundRate.first()
            val limitsNow =
                if (tier == ResourceTier.CUSTOM) {
                    base.copy(
                        maxConnections = customMax ?: base.maxConnections,
                        backgroundRatePercent = customBg ?: base.backgroundRatePercent,
                    )
                } else {
                    base
                }
            val quotas = quotasFor(tier, limitsNow)
            usageStore.refreshLimits()
            val usage = withContext(Dispatchers.Default) { usageStore.summaries(USAGE_DAYS) }
            val caps = limits.appCaps
            val recs = UsageRecommendation.recommend(usage, caps)
            val appLimits =
                usageStore.loadLimits().map { row ->
                    AppLimitUi(
                        uid = row.uid,
                        label = labels.label(row.uid),
                        category = row.category?.let { AppCategory.fromName(it) },
                        autoCategory = classifier.classify(row.uid),
                        maxConns = row.maxConns,
                        source = row.source,
                    )
                }
            _state.value =
                ResourceUiState(
                    tier = tier,
                    limits = limitsNow,
                    quotas = quotas,
                    customMaxConns = customMax ?: limitsNow.maxConnections,
                    customBackgroundRate = customBg ?: limitsNow.backgroundRatePercent,
                    usage = usage,
                    appCaps = caps,
                    recommendations = recs,
                    appLimits = appLimits,
                    autoOptimize = settings.autoOptimize.first(),
                    autoSummary = limits.lastAutoSummary,
                    busy = false,
                    message = _state.value.message,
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

        private fun normalize(
            quotas: Map<AppCategory, CategoryQuota>,
            target: AppCategory,
            newPercent: Int,
        ): Map<AppCategory, Int> {
            val others = AppCategory.entries.filter { it != target }
            val remaining = (100 - newPercent).coerceAtLeast(others.size * MIN_PERCENT)
            val oldSum = others.sumOf { quotas[it]?.percent ?: MIN_PERCENT }.coerceAtLeast(1)
            val raw =
                others
                    .associateWith { cat ->
                        val old = quotas[cat]?.percent ?: MIN_PERCENT
                        (remaining * old.toDouble() / oldSum).toInt().coerceAtLeast(MIN_PERCENT)
                    }.toMutableMap()
            // 舍入误差补给"最大的那个", 保证总和恰好 100
            val sum = raw.values.sum() + newPercent
            val biggest = raw.maxByOrNull { it.value }?.key
            if (biggest != null) raw[biggest] = raw.getValue(biggest) + (100 - sum)
            return raw + (target to newPercent)
        }

        private companion object {
            const val USAGE_DAYS = 7
            const val MIN_PERCENT = 5
        }
    }
