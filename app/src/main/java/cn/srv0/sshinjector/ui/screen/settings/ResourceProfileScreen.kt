package cn.srv0.sshinjector.ui.screen.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.vpn.AppRecommendation
import cn.srv0.sshinjector.domain.vpn.AppUsageSummary
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.viewmodel.ResourceProfileViewModel
import java.util.Locale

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
    val snackbar = remember { SnackbarHostState() }
    val cleared = stringResource(R.string.resource_usage_cleared)

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.dismissMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_resource_profile)) },
                navigationIcon = { BackNavIcon(onBack = onNavigateBack) },
                actions = {
                    IconButton(onClick = { viewModel.clearUsage() }) {
                        Icon(Icons.Default.Refresh, contentDescription = cleared)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { TierRow(state.tier, viewModel::selectTier) }

            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            stringResource(
                                R.string.resource_summary,
                                state.limits.targetPssMb,
                                state.limits.maxConnections,
                                state.limits.backgroundRatePercent,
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
                        Text(
                            stringResource(R.string.resource_next_connect_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (state.tier == ResourceTier.CUSTOM) {
                item {
                    LabeledSlider(
                        label = stringResource(R.string.resource_conn_limit),
                        value = state.customMaxConns,
                        range = 24..256,
                        step = 8,
                        onChange = viewModel::setCustomConnections,
                    )
                }
                item {
                    LabeledSlider(
                        label = stringResource(R.string.resource_bg_rate),
                        value = state.customBackgroundRate,
                        range = 0..100,
                        step = 5,
                        onChange = viewModel::setCustomBackgroundRate,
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
                    onChange = { viewModel.setCategoryPercent(category, it) },
                )
            }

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
                    label = viewModel.labelOf(summary.uid),
                    currentCap = state.appCaps[summary.uid] ?: 0,
                    recommendation = state.recommendations.firstOrNull { it.uid == summary.uid },
                    onApply = viewModel::applyRecommendation,
                    onClear = viewModel::clearLimit,
                )
            }

            if (state.usage.isNotEmpty()) {
                item {
                    TextButton(onClick = { viewModel.clearUsage() }) {
                        Text(stringResource(R.string.resource_usage_clear_all))
                    }
                }
            }
        }
    }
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
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text("$value", style = MaterialTheme.typography.bodyMedium)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.toInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = ((range.last - range.first) / step).coerceAtLeast(0) - 1,
        )
    }
}

@Composable
private fun CategoryRow(
    category: AppCategory,
    percent: Int,
    onChange: (Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(categoryLabel(category)), style = MaterialTheme.typography.bodyMedium)
            Text("$percent%", style = MaterialTheme.typography.bodyMedium)
        }
        Slider(
            value = percent.toFloat(),
            onValueChange = { onChange(it.toInt()) },
            valueRange = 0f..100f,
            steps = 19,
        )
    }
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
