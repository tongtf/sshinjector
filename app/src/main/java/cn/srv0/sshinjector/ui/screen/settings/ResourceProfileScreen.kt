package cn.srv0.sshinjector.ui.screen.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.vpn.AppRecommendation
import cn.srv0.sshinjector.domain.vpn.AppUsageSummary
import cn.srv0.sshinjector.domain.vpn.CategoryQuotaMath
import cn.srv0.sshinjector.domain.vpn.TuningDirection
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.component.rememberFieldHintsEnabled
import cn.srv0.sshinjector.ui.theme.extendedColors
import cn.srv0.sshinjector.ui.viewmodel.AppLimitUi
import cn.srv0.sshinjector.ui.viewmodel.InstalledAppUi
import cn.srv0.sshinjector.ui.viewmodel.ResourceProfileViewModel
import cn.srv0.sshinjector.ui.viewmodel.ResourceUiState
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 资源与用量 (P0-P3): 档位 / 分类配额 / 应用用量与推荐。
 *
 * 所有修改**立即写入设置**; 连接级参数 (缓冲/窗口/线程) 下次连接生效, 页面上有明确提示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResourceProfileScreen(
    onNavigateBack: () -> Unit,
    viewModel: ResourceProfileViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    var editing by remember { mutableStateOf<AppLimitUi?>(null) }
    var picking by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val showHints = rememberFieldHintsEnabled()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_resource_profile)) },
                navigationIcon = { BackNavIcon(onBack = onNavigateBack) },
                colors = TopAppBarDefaults.topAppBarColors(),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.resource_auto_optimize),
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    stringResource(R.string.resource_auto_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.autoOptimize,
                                onCheckedChange = viewModel::setAutoOptimize,
                            )
                        }
                        Text(
                            stringResource(
                                R.string.resource_summary,
                                state.limits.targetPssMb,
                                state.limits.maxConnections,
                            ),
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            stringResource(
                                R.string.resource_estimate,
                                state.limits.estimateWorstPssMb(),
                                state.limits.estimateWorstJavaMb(),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (state.autoSummary.isNotEmpty()) {
                            Text(
                                stringResource(R.string.resource_auto_applied, state.autoSummary),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            stringResource(R.string.resource_next_connect_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item { TuningCard(state = state, viewModel = viewModel) }

            item {
                Text(
                    stringResource(R.string.resource_usage_section),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            if (state.usage.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.resource_usage_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(state.usage.take(MAX_USAGE_ROWS)) { summary ->
                UsageRow(
                    summary = summary,
                    label = state.uidLabels[summary.uid] ?: "uid ${summary.uid}",
                    currentCap = state.appCaps[summary.uid] ?: 0,
                    recommendation = state.recommendations.firstOrNull { it.uid == summary.uid },
                    onApply = viewModel::applyRecommendation,
                    onClear = viewModel::clearLimit,
                )
            }
            item {
                TextButton(onClick = { advanced = !advanced }) {
                    Text(
                        stringResource(
                            if (advanced) R.string.resource_advanced_hide else R.string.resource_advanced_show,
                        ),
                    )
                }
            }

            if (advanced) {
                item { TierRow(state.tier, viewModel::selectTier) }

                if (state.tier == ResourceTier.CUSTOM) {
                    item {
                        LabeledSlider(
                            label = stringResource(R.string.resource_conn_limit),
                            value = state.customMaxConns,
                            range = 32..176,
                            step = 8,
                            onChange = viewModel::setCustomConnections,
                        )
                    }
                }

                item {
                    Text(
                        stringResource(R.string.resource_category_section),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                items(AppCategory.entries.toList()) { category ->
                    CategoryRow(
                        category = category,
                        percent = state.quotas[category]?.percent ?: 0,
                        maxPercent =
                            CategoryQuotaMath.maxPercentFor(
                                state.quotas,
                                category,
                                state.limits.maxConnections,
                            ),
                        onChange = { viewModel.setCategoryPercent(category, it) },
                    )
                }
                if (state.categoryManual) {
                    item {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.resource_category_manual),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = viewModel::resetCategoryQuotas) {
                                Text(stringResource(R.string.resource_category_reset))
                            }
                        }
                    }
                }

                item {
                    Text(
                        stringResource(R.string.resource_app_limits_section),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                if (state.appLimits.isEmpty()) {
                    item {
                        Text(
                            stringResource(R.string.resource_app_limits_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(state.appLimits) { limit ->
                    AppLimitRow(
                        limit = limit,
                        onClick = { editing = limit },
                    )
                }
                item {
                    TextButton(
                        onClick = {
                            viewModel.loadInstalledApps()
                            picking = true
                        },
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Text(stringResource(R.string.resource_app_add))
                    }
                }
            }
        }
    }

    editing?.let { limit ->
        AppLimitDialog(
            hints = showHints,
            limit = limit,
            onDismiss = { editing = null },
            onSave = { category, maxConns, clearCap, clearCategory ->
                viewModel.setAppLimit(limit.uid, category, maxConns, clearCap, clearCategory)
                editing = null
            },
            onDelete = {
                viewModel.deleteAppLimit(limit.uid)
                editing = null
            },
        )
    }

    if (picking) {
        AppPickerDialog(
            hints = showHints,
            apps = state.installedApps,
            onDismiss = { picking = false },
            onPick = { app ->
                picking = false
                // 已有限制的应用必须带出当前值, 否则对话框以空白打开, 保存时 clearCap=true 会把手动覆盖抹掉
                val existing = state.appLimits.firstOrNull { it.uid == app.uid }
                val cap = state.appCaps[app.uid] ?: existing?.maxConns ?: -1
                editing =
                    existing?.copy(label = app.label, maxConns = cap)
                        ?: AppLimitUi(
                            uid = app.uid,
                            label = app.label,
                            category = null,
                            autoCategory = viewModel.autoCategoryOf(app.uid),
                            maxConns = cap,
                        )
            },
        )
    }
}

@Composable
private fun AppLimitRow(
    limit: AppLimitUi,
    onClick: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().clickable { onClick() }) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(limit.label, fontWeight = FontWeight.Medium)
                    if (limit.source == "AUTO") {
                        Text(
                            stringResource(R.string.resource_app_auto_badge),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Text(
                    stringResource(
                        R.string.resource_app_category_current,
                        stringResource(categoryLabel(limit.category ?: limit.autoCategory)),
                    ) + if (limit.category == null) " · " + stringResource(R.string.resource_app_category_auto) else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                if (limit.maxConns > 0) {
                    stringResource(R.string.resource_usage_current_cap, limit.maxConns)
                } else {
                    stringResource(R.string.resource_app_follow_quota)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun AppLimitDialog(
    hints: Boolean,
    limit: AppLimitUi,
    onDismiss: () -> Unit,
    onSave: (AppCategory?, Int, Boolean, Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    var category by remember(limit.uid) { mutableStateOf(limit.category) }
    var conns by remember(limit.uid) { mutableStateOf(if (limit.maxConns > 0) limit.maxConns.toString() else "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(limit.label) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.resource_app_auto_hint, stringResource(categoryLabel(limit.autoCategory))),
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = category == null,
                        onClick = { category = null },
                        label = { Text(stringResource(R.string.resource_app_category_auto)) },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AppCategory.entries.take(3).forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(stringResource(categoryLabel(cat))) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AppCategory.entries.drop(3).forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(stringResource(categoryLabel(cat))) },
                        )
                    }
                }
                OutlinedTextField(
                    value = conns,
                    onValueChange = { conns = it.filter { ch -> ch.isDigit() }.take(3) },
                    label = { Text(stringResource(R.string.resource_app_max_conns)) },
                    supportingText =
                        if (hints) {
                            { Text(stringResource(R.string.resource_app_max_conns_help)) }
                        } else {
                            null
                        },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    // 留空 = 明确清除上限; 「跟随自动分类」= 明确清除分类覆盖 (与"未改动"区分)
                    onSave(category, conns.toIntOrNull() ?: -1, conns.isBlank(), category == null)
                },
            ) {
                Text(stringResource(R.string.resource_app_save))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete) {
                    Text(stringResource(R.string.resource_app_delete))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppPickerDialog(
    hints: Boolean,
    apps: List<InstalledAppUi>,
    onDismiss: () -> Unit,
    onPick: (InstalledAppUi) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = apps.filter { it.label.contains(query, ignoreCase = true) || it.packageName.contains(query) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.resource_app_picker_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.resource_app_search)) },
                    placeholder =
                        if (hints) {
                            { Text(stringResource(R.string.resource_app_search_placeholder)) }
                        } else {
                            null
                        },
                    singleLine = true,
                )
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    state = rememberLazyListState(),
                ) {
                    items(filtered.take(200)) { app ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onPick(app) }
                                .padding(vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(app.label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "uid ${app.uid}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TierRow(
    tier: ResourceTier,
    onSelect: (ResourceTier) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ResourceTier.entries.forEach { t ->
            FilterChip(
                selected = t == tier,
                onClick = { onSelect(t) },
                label = { Text(stringResource(tierLabel(t))) },
            )
        }
    }
}

@Composable
@Suppress("SpreadOperator") // stringResource 的 vararg 签名只能展开;
private fun TuningCard(
    state: ResourceUiState,
    viewModel: ResourceProfileViewModel,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
            ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = viewModel::analyze,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.tuning_button))
            }
            state.analysis?.let { report ->
                Text(
                    stringResource(R.string.tuning_title),
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    stringResource(
                        R.string.tuning_result,
                        stringResource(tierLabel(report.suggestedTier)),
                        report.suggestedMaxConns,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                report.signals.forEach { signal ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(directionLabel(signal.direction)),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = directionColor(signal.direction),
                        )
                        Spacer(Modifier.padding(horizontal = 4.dp))
                        val localizedArgs = mutableListOf<Any>()
                        for (arg in signal.args) {
                            localizedArgs +=
                                if (arg is String && arg in ResourceTier.entries.map { it.name }) {
                                    stringResource(tierLabel(ResourceTier.valueOf(arg)))
                                } else {
                                    arg
                                }
                        }
                        Text(
                            text = stringResource(signal.messageRes, *localizedArgs.toTypedArray()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = viewModel::applyAnalysis) {
                        Text(stringResource(R.string.tuning_apply))
                    }
                    if (state.analysisUndo != null) {
                        OutlinedButton(onClick = viewModel::undoAnalysis) {
                            Text(stringResource(R.string.tuning_undo))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun directionLabel(direction: TuningDirection): Int =
    when (direction) {
        TuningDirection.UP -> R.string.tuning_direction_up
        TuningDirection.DOWN -> R.string.tuning_direction_down
        TuningDirection.KEEP -> R.string.tuning_direction_keep
        TuningDirection.MANUAL -> R.string.tuning_direction_manual
    }

@Composable
private fun directionColor(direction: TuningDirection): androidx.compose.ui.graphics.Color =
    when (direction) {
        TuningDirection.UP -> MaterialTheme.extendedColors.statusOk
        TuningDirection.DOWN -> MaterialTheme.extendedColors.statusWarning
        TuningDirection.KEEP, TuningDirection.MANUAL -> MaterialTheme.colorScheme.onSurfaceVariant
    }

private fun tierLabel(tier: ResourceTier): Int =
    when (tier) {
        ResourceTier.LITE -> R.string.resource_tier_lite
        ResourceTier.DAY -> R.string.resource_tier_day
        ResourceTier.BULK -> R.string.resource_tier_bulk
        ResourceTier.CUSTOM -> R.string.resource_tier_custom
    }

private fun categoryLabel(category: AppCategory): Int =
    when (category) {
        AppCategory.BROWSER -> R.string.resource_category_browser
        AppCategory.VIDEO -> R.string.resource_category_video
        AppCategory.DOWNLOAD -> R.string.resource_category_download
        AppCategory.SOCIAL -> R.string.resource_category_social
        AppCategory.SYSTEM -> R.string.resource_category_system
        AppCategory.OTHER -> R.string.resource_category_other
    }

@Composable
private fun LabeledSlider(
    label: String,
    value: Int,
    range: IntRange,
    step: Int,
    onChange: (Int) -> Unit,
) {
    val lo = minOf(range.first, range.last)
    val hi = maxOf(range.first, range.last)
    val clamped = value.coerceIn(lo, hi)
    // 拖动期间只改本地值 (立即反馈), 松手才落库 —— 否则 DataStore/Room 每帧写一次 (~60/s)
    var drag by remember(clamped, lo, hi) { mutableStateOf(clamped) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text("$drag", style = MaterialTheme.typography.bodyMedium)
        }
        Slider(
            value = drag.coerceIn(lo, hi).toFloat(),
            onValueChange = { drag = it.roundToInt().coerceIn(lo, hi) },
            onValueChangeFinished = { if (drag != value) onChange(drag) },
            valueRange = sliderRange(lo, hi),
            steps = sliderSteps(lo, hi, step),
        )
    }
}

@Composable
private fun CategoryRow(
    category: AppCategory,
    percent: Int,
    maxPercent: Int,
    onChange: (Int) -> Unit,
) {
    val lo = CategoryQuotaMath.MIN_PERCENT
    val hi = maxPercent.coerceAtLeast(lo)
    val clamped = percent.coerceIn(lo, hi)
    var drag by remember(clamped, lo, hi) { mutableStateOf(clamped) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(categoryLabel(category)), style = MaterialTheme.typography.bodyMedium)
            Text("$drag%", style = MaterialTheme.typography.bodyMedium)
        }
        Slider(
            value = drag.coerceIn(lo, hi).toFloat(),
            onValueChange = { drag = it.roundToInt().coerceIn(lo, hi) },
            onValueChangeFinished = { if (drag != percent) onChange(drag) },
            valueRange = sliderRange(lo, hi),
            steps = sliderSteps(lo, hi, CategoryQuotaMath.MIN_PERCENT),
        )
    }
}

/** steps 不能为负: 区间放不下一个步长时退化为连续滑动。 */
private fun sliderSteps(
    lo: Int,
    hi: Int,
    step: Int,
): Int {
    if (step <= 0 || hi <= lo) return 0
    return ((hi - lo) / step - 1).coerceAtLeast(0)
}

/** valueRange 必须 start < end (Slider 内部按区间宽度做除法), 单值区间扩成最小可用区间。 */
private fun sliderRange(
    lo: Int,
    hi: Int,
): ClosedFloatingPointRange<Float> {
    val start = lo.toFloat()
    return start..(if (hi > lo) hi.toFloat() else start + 1f)
}

@Composable
private fun UsageRow(
    summary: AppUsageSummary,
    label: String,
    currentCap: Int,
    recommendation: AppRecommendation?,
    onApply: (Int, Int) -> Unit,
    onClear: (Int) -> Unit,
) {
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, fontWeight = FontWeight.Medium)
                Text(
                    stringResource(
                        R.string.resource_usage_row,
                        formatBytes(summary.downBytes),
                        summary.conns,
                        summary.peakConns,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                if (currentCap > 0) {
                    stringResource(R.string.resource_usage_current_cap, currentCap)
                } else {
                    stringResource(R.string.resource_usage_no_cap)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (recommendation != null) {
                Text(
                    if (recommendation.currentMaxConns > 0) {
                        stringResource(
                            R.string.resource_rec_raise,
                            recommendation.peakConns,
                            recommendation.currentMaxConns,
                            recommendation.suggestedMaxConns,
                        )
                    } else {
                        stringResource(
                            R.string.resource_rec_initial,
                            recommendation.peakConns,
                            recommendation.suggestedMaxConns,
                            recommendation.days,
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onApply(summary.uid, recommendation.suggestedMaxConns) }) {
                        Text(stringResource(R.string.resource_rec_apply))
                    }
                    if (currentCap > 0) {
                        TextButton(onClick = { onClear(summary.uid) }) {
                            Text(stringResource(R.string.resource_rec_clear))
                        }
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.ROOT, "%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.ROOT, "%.1f MB", mb)
    return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0)
}

private const val MAX_USAGE_ROWS = 30
