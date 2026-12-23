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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.vpn.CategoryQuotaMath
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.component.rememberFieldHintsEnabled
import cn.srv0.sshinjector.ui.viewmodel.AppLimitUi
import cn.srv0.sshinjector.ui.viewmodel.ResourceProfileViewModel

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
