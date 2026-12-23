package cn.srv0.sshinjector.ui.screen.dashboard

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.ui.viewmodel.MainViewModel

@Composable
internal fun ColumnScope.ServersSection(
    state: MainViewModel.UiState,
    servers: List<ServerConfig>,
    viewModel: MainViewModel,
    onConnectServer: (ServerConfig) -> Unit,
    onDisconnect: () -> Unit,
    onAddServer: () -> Unit,
    onNavigateToServerEdit: (Long) -> Unit,
    onServerLongClick: (Long) -> Unit,
) {
    if (servers.isEmpty()) {
        EmptyState(
            icon = Icons.Default.Cloud,
            title =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_no_servers,
                ),
            subtitle =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_no_servers_hint,
                ),
            actionText =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_add_server,
                ),
            onAction = onAddServer,
        )
    } else {
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(servers, key = { it.id }) { server ->
                val isCurrent = state.currentServerId == server.id
                val isConnectedToThis = state.isConnected && isCurrent
                val serverStatus = state.serverConnectionStatus[server.id]

                ServerListItem(
                    serverName = server.name,
                    serverInfo = "${server.username}@${server.host}:${server.port}",
                    isDefault = server.isActive,
                    isConnected = isConnectedToThis,
                    connectionStatus = serverStatus,
                    onToggleDefault = {
                        viewModel.toggleDefaultServer(server.id)
                    },
                    onClickEdit = { onNavigateToServerEdit(server.id) },
                    onClickConnect = {
                        if (isConnectedToThis) onDisconnect() else onConnectServer(server)
                    },
                    onMenuClick = { onServerLongClick(server.id) },
                    onLongClick = { onServerLongClick(server.id) },
                )
            }
        }
    }
}

@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = title,
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = subtitle,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionText != null && onAction != null) {
            Spacer(modifier = Modifier.height(16.dp))
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable { onAction() },
            ) {
                Text(
                    text = actionText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ServerListItem(
    serverName: String,
    serverInfo: String,
    isDefault: Boolean,
    isConnected: Boolean,
    connectionStatus: String?,
    onToggleDefault: () -> Unit,
    onClickEdit: () -> Unit,
    onClickConnect: () -> Unit,
    onMenuClick: () -> Unit,
    onLongClick: () -> Unit = {},
) {
    val isTransitioning =
        connectionStatus in
            listOf(
                "Connecting",
                "Authenticating",
                "Disconnecting",
            )
    val containerColor by animateColorAsState(
        targetValue =
            when {
                // 会话已建立但端到端验证未过 (Degraded): 与主状态区「验证中/异常」保持一致, 不用已连接色
                connectionStatus == "Degraded" -> MaterialTheme.colorScheme.tertiaryContainer
                isConnected -> MaterialTheme.colorScheme.primaryContainer
                isDefault -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
            },
        label = "containerColor",
    )
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        modifier =
            Modifier.combinedClickable(
                onClick = onClickEdit,
                onLongClick = onLongClick,
            ),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onToggleDefault,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    Icons.Default.Star,
                    contentDescription =
                        stringResource(
                            cn.srv0.sshinjector.R.string.dashboard_default,
                        ),
                    modifier = Modifier.size(18.dp),
                    tint =
                        if (isDefault) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        },
                )
            }
            Row(
                modifier =
                    Modifier
                        .weight(2f)
                        .fillMaxSize()
                        .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = serverName,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = serverInfo,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (isTransitioning) {
                Box(
                    modifier = Modifier.size(48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    // 动画只在这一分支里创建: 空闲行不进无限动画, 不保留动画帧。
                    PulsingProgressIndicator()
                }
            } else {
                TextButton(
                    onClick = onClickConnect,
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(
                        text =
                            stringResource(
                                if (isConnected) {
                                    cn.srv0.sshinjector.R.string.dashboard_disconnect
                                } else {
                                    cn.srv0.sshinjector.R.string.dashboard_connect
                                },
                            ),
                        fontSize = 12.sp,
                    )
                }
            }
            IconButton(
                onClick = onMenuClick,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    Icons.Default.MoreVert,
                    contentDescription =
                        stringResource(
                            cn.srv0.sshinjector.R.string.dashboard_edit_server,
                        ),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun ServerContextMenu(
    serverName: String,
    isDefault: Boolean,
    onEdit: () -> Unit,
    onToggleDefault: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(serverName) },
        text = {
            Column {
                ContextMenuItem(
                    icon = Icons.Default.Create,
                    text =
                        stringResource(
                            cn.srv0.sshinjector.R.string.dashboard_edit_server,
                        ),
                    onClick = onEdit,
                )
                ContextMenuItem(
                    icon = Icons.Default.Star,
                    text =
                        if (isDefault) {
                            stringResource(
                                cn.srv0.sshinjector.R.string.dashboard_unset_default,
                            )
                        } else {
                            stringResource(
                                cn.srv0.sshinjector.R.string.dashboard_set_default,
                            )
                        },
                    onClick = onToggleDefault,
                )
                ContextMenuItem(
                    icon = Icons.Default.Close,
                    text =
                        stringResource(
                            cn.srv0.sshinjector.R.string.dashboard_delete_server,
                        ),
                    onClick = onDelete,
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(cn.srv0.sshinjector.R.string.cancel))
            }
        },
    )
}

@Composable
fun ContextMenuItem(
    icon: ImageVector,
    text: String,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onClick() }
                .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = tint,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = text,
            fontSize = 16.sp,
            color = tint,
        )
    }
}
