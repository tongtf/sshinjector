package cn.srv0.sshinjector.ui.screen.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.ui.component.BackNavIcon

private data class HelpItem(
    @StringRes val title: Int,
    @StringRes val body: Int,
    val destination: HelpDestination? = null,
)

private data class ResolvedHelpItem(
    val id: Int,
    val title: String,
    val body: String,
    val destination: HelpDestination?,
)

/**
 * 离线操作手册 (2026-12)。
 *
 * 设计目标不是“介绍功能”，而是**解决用户当下问题**：
 * - 按“我遇到什么”组织，不按功能模块组织；
 * - 可搜索；
 * - 每条给具体步骤，并在能直达页面时提供按钮 (添加服务器/白名单/日志/多出口/统计/资源)；
 * - 全部本地资源，不依赖网络。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HelpScreen(
    onBack: () -> Unit,
    onOpen: (HelpDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    val items =
        listOf(
            HelpItem(R.string.help_item_add_title, R.string.help_item_add_body, HelpDestination.ADD_SERVER),
            HelpItem(R.string.help_item_connect_title, R.string.help_item_connect_body, HelpDestination.CONNECT),
            HelpItem(R.string.help_item_ssh_title, R.string.help_item_ssh_body),
            HelpItem(R.string.help_item_nonet_title, R.string.help_item_nonet_body),
            HelpItem(R.string.help_item_whitelist_title, R.string.help_item_whitelist_body, HelpDestination.WHITELIST),
            HelpItem(R.string.help_item_play_title, R.string.help_item_play_body),
            HelpItem(R.string.help_item_quic_title, R.string.help_item_quic_body),
            HelpItem(R.string.help_item_multi_title, R.string.help_item_multi_body, HelpDestination.MULTI_EXIT),
            HelpItem(R.string.help_item_stats_title, R.string.help_item_stats_body, HelpDestination.STATS),
            HelpItem(R.string.help_item_quota_title, R.string.help_item_quota_body, HelpDestination.RESOURCE),
            HelpItem(R.string.help_item_logs_title, R.string.help_item_logs_body, HelpDestination.LOGS),
            HelpItem(R.string.help_item_key_title, R.string.help_item_key_body),
            HelpItem(R.string.help_item_tuning_title, R.string.help_item_tuning_body, HelpDestination.RESOURCE),
        )
    val resolved = mutableListOf<ResolvedHelpItem>()
    for (item in items) {
        resolved +=
            ResolvedHelpItem(
                id = item.title,
                title = stringResource(item.title),
                body = stringResource(item.body),
                destination = item.destination,
            )
    }
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf<Int?>(null) }
    // 键盘输入常带尾部空格; 不 trim 时 `"播放 "` 会让所有条目都匹配不上。
    val trimmedQuery = query.trim()
    val filtered =
        if (trimmedQuery.isEmpty()) {
            resolved
        } else {
            resolved.filter {
                it.title.contains(trimmedQuery, ignoreCase = true) ||
                    it.body.contains(trimmedQuery, ignoreCase = true)
            }
        }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.help_title)) },
                navigationIcon = { BackNavIcon(onBack) },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    leadingIcon = {
                        Icon(Icons.Default.Search, contentDescription = null)
                    },
                    placeholder = { Text(stringResource(R.string.help_search_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                )
            }
            item {
                QuickStartCard(onOpen = onOpen)
            }
            if (filtered.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.help_no_results),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 24.dp),
                    )
                }
            } else {
                items(filtered, key = { it.id }) { item ->
                    val isExpanded = expanded == item.id
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors =
                            CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                            ),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    ) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { expanded = if (isExpanded) null else item.id }
                                    .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    imageVector =
                                        if (isExpanded) {
                                            Icons.Default.KeyboardArrowUp
                                        } else {
                                            Icons.Default.KeyboardArrowDown
                                        },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            if (isExpanded) {
                                Text(
                                    text = item.body,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                item.destination?.let { destination ->
                                    TextButton(
                                        onClick = { onOpen(destination) },
                                        contentPadding = PaddingValues(horizontal = 0.dp),
                                    ) {
                                        Text(stringResource(actionLabel(destination)))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickStartCard(onOpen: (HelpDestination) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
            ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.help_quick_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                text = stringResource(R.string.help_quick_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Button(
                onClick = { onOpen(HelpDestination.ADD_SERVER) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.help_action_add_server))
            }
            OutlinedButton(
                onClick = { onOpen(HelpDestination.WHITELIST) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.help_action_whitelist))
            }
            OutlinedButton(
                onClick = { onOpen(HelpDestination.CONNECT) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.help_action_connect))
            }
        }
    }
}

@StringRes
private fun actionLabel(destination: HelpDestination): Int =
    when (destination) {
        HelpDestination.ADD_SERVER -> R.string.help_action_add_server
        HelpDestination.CONNECT -> R.string.help_action_connect
        HelpDestination.WHITELIST -> R.string.help_action_whitelist
        HelpDestination.LOGS -> R.string.help_action_logs
        HelpDestination.MULTI_EXIT -> R.string.help_action_multi_exit
        HelpDestination.STATS -> R.string.help_action_stats
        HelpDestination.RESOURCE -> R.string.help_action_resource
    }
