package cn.srv0.sshinjector.ui.screen.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.vpn.DomainSuffixSet
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.ui.component.BackNavIcon
import kotlinx.coroutines.launch

/**
 * 域名访问统计 (P0 只读展示 + P1 名单动作入口): 本会话访问过的域名 / 真实 IP / 连接数 / 上下行 /
 * 最近访问 / 端口, 支持搜索 (300ms debounce)、排序、筛选、单域名手动解析真实 IP、导出 CSV、清空。
 *
 * P1: 每个**域名**行右侧两个 chip「广告」「代理」——点击只是**进 / 出待确认建议列表**,
 * 不直接改任何名单; 复核页 (onOpenSuggestions) 里勾选后统一应用并可撤销。
 *
 * 排序/筛选/快照/名单成员判定全在 ViewModel 的 `Dispatchers.Default` 里做; 本文件只做展示与交互分发。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DomainStatsScreen(
    onBack: () -> Unit = {},
    onOpenSuggestions: () -> Unit = {},
    viewModel: DomainStatsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    // 展开的域名 (行内详情) 用 rememberSaveable: 旋转后不该把用户展开的那一行收起来。
    // 菜单/确认弹窗/出口下拉都是瞬时交互态, 保持普通 remember (旋转即收起, 不恢复)。
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var showMore by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val snackbarHost = remember { SnackbarHostState() }

    // 一次性结果文案在组合作用域解析 (lint: 不允许用 LocalContext 查资源)
    val msgCleared = stringResource(R.string.domain_stats_cleared)
    val msgExportOk = stringResource(R.string.domain_stats_export_ok)
    val msgExportFailed = stringResource(R.string.domain_stats_export_failed)
    val msgRefreshFailed = stringResource(R.string.domain_stats_refresh_failed)
    val msgResolveFailed = stringResource(R.string.domain_stats_resolve_failed)
    val msgIpUnavailable = stringResource(R.string.domain_stats_ip_unavailable)
    val msgRemoteUnavailable = stringResource(R.string.domain_stats_remote_unavailable)

    // 路由 (一键出口) 结果: 走 Snackbar 的一半带「撤销」, 另一半只是失败提示
    val routingApplied = stringResource(R.string.domain_routing_applied)
    val routingAppliedDisabled = stringResource(R.string.domain_routing_applied_disabled)
    val routingFailed = stringResource(R.string.domain_routing_failed)
    val routingFailedApply = stringResource(R.string.domain_routing_failed_apply)
    val routingUnchanged = stringResource(R.string.routing_unchanged)
    val routingUndo = stringResource(R.string.domain_routing_undo)

    LaunchedEffect(state.routingMessage) {
        val code = state.routingMessage ?: return@LaunchedEffect
        val text =
            when (code) {
                DomainStatsViewModel.MSG_ROUTING_APPLIED -> routingApplied
                DomainStatsViewModel.MSG_ROUTING_APPLIED_DISABLED -> routingAppliedDisabled
                DomainStatsViewModel.MSG_ROUTING_FAILED -> routingFailed
                DomainStatsViewModel.MSG_ROUTING_FAILED_APPLY -> routingFailedApply
                DomainStatsViewModel.MSG_ROUTING_UNCHANGED -> routingUnchanged
                else -> null
            }
        if (text == null) {
            viewModel.consumeRoutingMessage()
            return@LaunchedEffect
        }
        val canUndo =
            code == DomainStatsViewModel.MSG_ROUTING_APPLIED ||
                code == DomainStatsViewModel.MSG_ROUTING_APPLIED_DISABLED
        val result =
            snackbarHost.showSnackbar(
                message = text,
                actionLabel = if (canUndo && state.routingCanUndo) routingUndo else null,
                duration = SnackbarDuration.Long,
            )
        viewModel.consumeRoutingMessage()
        if (result == SnackbarResult.ActionPerformed) viewModel.undoRouting()
    }

    LaunchedEffect(state.message) {
        val code = state.message ?: return@LaunchedEffect
        val text =
            when (code) {
                DomainStatsViewModel.MSG_CLEARED -> msgCleared
                DomainStatsViewModel.MSG_EXPORT_OK -> msgExportOk
                DomainStatsViewModel.MSG_EXPORT_FAILED -> msgExportFailed
                DomainStatsViewModel.MSG_REFRESH_FAILED -> msgRefreshFailed
                DomainStatsViewModel.MSG_RESOLVE_FAILED -> msgResolveFailed
                DomainStatsViewModel.MSG_IP_UNAVAILABLE -> msgIpUnavailable
                DomainStatsViewModel.MSG_REMOTE_UNAVAILABLE -> msgRemoteUnavailable
                else -> null
            }
        if (text != null) Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        viewModel.consumeMessage()
    }

    // 「UID 归属探针」结果: 弹一个**可复制**的弹窗 —— 无 adb 的现场, 用户要能把结论贴出来回报
    // (原来是 Toast: 既不能选也不能复制, 且弹一次就被消费掉 —— 真机反馈"且无法复制")。
    // 关闭弹窗时才消费, 避免每次重组重弹。
    val probeResult = state.appUidProbe
    val probeFormat = stringResource(R.string.domain_stats_app_uid_probe_result)
    if (probeResult != null) {
        val probeText =
            buildString {
                append(
                    probeFormat.format(
                        probeResult.ownerUid.name,
                        if (probeResult.uidLabelResolvable) "ok" else "n/a",
                    ),
                )
                // 成因 + 数据面命中率: 环回探针的 NO_OWNER 是预期结果, 判定 ④ 是否可用看后面这行
                if (probeResult.detail.isNotEmpty()) append("\n").append(probeResult.detail)
                if (probeResult.dataPlane.isNotEmpty()) append("\n").append(probeResult.dataPlane)
            }
        AppUidProbeDialog(text = probeText, onDismiss = { viewModel.consumeAppUidProbe() })
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.domain_stats_clear)) },
            text = { Text(stringResource(R.string.domain_stats_clear_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        viewModel.clear()
                    },
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.domain_stats_title)) },
                navigationIcon = { BackNavIcon(onBack) },
                actions = {
                    IconButton(onClick = { viewModel.refresh() }) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.settings_ad_block_refresh_now),
                        )
                    }
                    // 导出跑在 ViewModel 作用域: 界面离开组合 (切页/配置变更) 不会取消写文件;
                    // 传 applicationContext, 避免把 Activity Context 持有到导出结束。
                    IconButton(
                        onClick = {
                            viewModel.viewModelScope.launch {
                                viewModel.exportCsv(context.applicationContext)
                            }
                        },
                    ) {
                        Icon(
                            Icons.Default.Share,
                            contentDescription = stringResource(R.string.domain_stats_export),
                        )
                    }
                    Box {
                        IconButton(onClick = { showMore = true }) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = stringResource(R.string.domain_stats_more),
                            )
                        }
                        DropdownMenu(
                            expanded = showMore,
                            onDismissRequest = { showMore = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.domain_stats_app_uid_probe)) },
                                onClick = {
                                    showMore = false
                                    viewModel.probeAppUid()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.domain_stats_clear)) },
                                onClick = {
                                    showMore = false
                                    expanded = null
                                    confirmClear = true
                                },
                            )
                        }
                    }
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
            )
        },
        snackbarHost = { SnackbarHost(snackbarHost) },
        bottomBar = {
            if (state.pendingCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.domain_stats_pending_bar, state.pendingCount),
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onOpenSuggestions) {
                        Text(stringResource(R.string.domain_stats_view_pending), fontSize = 13.sp)
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
        ) {
            // 远端解析开关 (设计 §9.2 顶部开关区; 默认关): 打开后"解析真实 IP"走池内会话 exec
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
            ) {
                Text(
                    text = stringResource(R.string.domain_stats_use_remote_resolve),
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = state.useRemoteResolve,
                    onCheckedChange = { viewModel.setUseRemoteResolve(it) },
                )
            }
            if (state.useRemoteResolve && state.remoteUnavailable) {
                Text(
                    text = stringResource(R.string.domain_stats_remote_unavailable),
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            OutlinedTextField(
                value = state.query,
                onValueChange = { viewModel.setQuery(it) },
                placeholder = { Text(stringResource(R.string.domain_stats_search_hint)) },
                singleLine = true,
                maxLines = 1,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
            )

            ChipRow {
                DomainStatsSort.entries.forEach { sort ->
                    FilterChip(
                        selected = state.sort == sort,
                        onClick = { viewModel.setSort(sort) },
                        label = { Text(sortLabel(sort), fontSize = 12.sp) },
                    )
                }
            }

            ChipRow {
                DomainStatsFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = state.filter == filter,
                        onClick = { viewModel.setFilter(filter) },
                        label = { Text(filterLabel(filter), fontSize = 12.sp) },
                    )
                }
            }

            Text(
                text = stringResource(R.string.domain_stats_count, state.total, state.cap, state.trimmed),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )

            if (state.rows.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.domain_stats_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    // 列表首项: 路由建议 (失败多 / 下行大且未固定出口的域名) —— 非空才出现
                    if (state.routingSuggestions.isNotEmpty()) {
                        item(key = ROUTING_SUGGESTIONS_KEY) {
                            RoutingSuggestionCard(
                                suggestions = state.routingSuggestions,
                                exits = state.routingExits,
                                onApply = { domain, exitId -> viewModel.applySuggestion(domain, exitId) },
                            )
                        }
                    }
                    items(state.rows, key = { it.domain }) { row ->
                        DomainStatCard(
                            row = row,
                            marks = state.marks[DomainSuffixSet.normalize(row.domain)],
                            appLabels = state.appLabels,
                            exitId = state.domainExits[row.domain] ?: ExitId.DEFAULT,
                            exits = state.routingExits,
                            expanded = expanded == row.domain,
                            resolving = state.resolving == row.domain,
                            onToggle = {
                                expanded = if (expanded == row.domain) null else row.domain
                            },
                            onResolve = { viewModel.resolveRealIp(row.domain) },
                            onToggleChip = { target -> viewModel.toggleSuggestion(row.domain, target) },
                            onSelectExit = { exitId -> viewModel.setDomainExit(row.domain, exitId) },
                        )
                    }
                }
            }
        }
    }
}
