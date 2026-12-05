package cn.srv0.sshinjector.ui.screen.dashboard

import android.Manifest
import android.app.Activity
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.ui.biometric.BiometricAuth
import cn.srv0.sshinjector.ui.biometric.GateAction
import cn.srv0.sshinjector.ui.biometric.biometricAvailable
import cn.srv0.sshinjector.ui.biometric.biometricGateDecision
import cn.srv0.sshinjector.ui.component.AddServerChoiceDialog
import cn.srv0.sshinjector.ui.component.DnsModeDialog
import cn.srv0.sshinjector.ui.screen.keymanager.KeyInfo
import cn.srv0.sshinjector.ui.screen.keymanager.KeyKindIcon
import cn.srv0.sshinjector.ui.screen.keymanager.KeyManagerViewModel
import cn.srv0.sshinjector.ui.theme.extendedColors
import cn.srv0.sshinjector.ui.viewmodel.MainViewModel

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DashboardScreen(
    onNavigateToServerAdd: () -> Unit,
    onNavigateToWizard: () -> Unit,
    onNavigateToServerEdit: (Long) -> Unit,
    onNavigateToKeys: () -> Unit,
    onNavigateToKeyAdd: () -> Unit,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: MainViewModel = hiltViewModel(),
    keyViewModel: KeyManagerViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()

    val vpnPermissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                state.pendingConnectServerId?.let { serverId ->
                    viewModel.onVpnPermissionGranted(serverId)
                }
            } else {
                // F12-h: 拒绝/取消后清 intent, 否则 LaunchedEffect key 不变会反复弹授权框
                viewModel.clearVpnPermissionRequest()
            }
        }

    // L5: 连接前先申请通知权限(13+), 串行避免两个授权 UI 叠加;
    // 拒绝时通知不可见属可接受降级。已授权/"不再询问"时系统直接回调, 不弹框。
    var pendingVpnIntent by remember { mutableStateOf<android.content.Intent?>(null) }
    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) {
            pendingVpnIntent?.let { intent ->
                pendingVpnIntent = null
                vpnPermissionLauncher.launch(intent)
            }
        }

    LaunchedEffect(state.vpnPermissionIntent) {
        state.vpnPermissionIntent?.let { intent ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pendingVpnIntent = intent
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                vpnPermissionLauncher.launch(intent)
            }
        }
    }

    val context = LocalContext.current
    val biometricUnavailableText = stringResource(cn.srv0.sshinjector.R.string.biometric_unavailable_message)
    val fragmentActivity = context as? androidx.fragment.app.FragmentActivity
    val biometricAuth =
        fragmentActivity?.let {
            cn.srv0.sshinjector.ui.biometric.BiometricAuth
                .from(it)
        }

    // 首页主按钮与服务器行共用同一套生物识别门禁 (fail-closed)。
    val connectWithGate: (ServerConfig) -> Unit = { server ->
        val onGranted = { viewModel.connect(server.id) }
        val activity = fragmentActivity
        val auth = biometricAuth
        val needs = auth?.needsBiometric(server.keyAlias) == true
        val available = activity != null && auth != null && biometricAvailable(context)
        when (biometricGateDecision(needs, available)) {
            GateAction.CONNECT -> onGranted()
            GateAction.PROMPT -> {
                if (activity != null && auth != null) {
                    auth.connectIfAllowed(activity, server.keyAlias, onGranted)
                }
            }
            GateAction.DENY -> {
                Toast.makeText(context, biometricUnavailableText, Toast.LENGTH_LONG).show()
            }
        }
    }

    LaunchedEffect(Unit) { keyViewModel.refresh() }

    var columnMode by rememberSaveable { mutableStateOf(false) }
    var showServerMenu by rememberSaveable { mutableStateOf<Long?>(null) }
    var showAddChoice by rememberSaveable { mutableStateOf(false) }
    var showDnsDialog by rememberSaveable { mutableStateOf(false) }
    // ServerConfig 不是 Parcelable/Serializable, 不进 SavedState: 旋转仅相当于"取消删除"。
    var pendingDelete by remember { mutableStateOf<ServerConfig?>(null) }

    val serverConnectionStatus = state.serverConnectionStatus
    val servers by viewModel.allServers.collectAsState(
        initial = emptyList<cn.srv0.sshinjector.domain.model.ServerConfig>(),
    )
    val keysList by keyViewModel.keys.collectAsState()

    val currentServer =
        servers.firstOrNull { it.id == state.currentServerId }
            ?: servers.firstOrNull { it.isActive }
            ?: servers.firstOrNull()
    val busy =
        state.connectionStatus in setOf("Connecting", "Authenticating", "Disconnecting")
    val primaryLabel =
        when {
            busy && state.connectionStatus == "Disconnecting" ->
                stringResource(cn.srv0.sshinjector.R.string.status_disconnecting)
            busy -> stringResource(cn.srv0.sshinjector.R.string.status_connecting)
            state.isConnected -> stringResource(cn.srv0.sshinjector.R.string.dashboard_disconnect)
            else -> stringResource(cn.srv0.sshinjector.R.string.dashboard_connect)
        }
    val onPrimaryAction: () -> Unit = {
        if (state.isConnected) {
            viewModel.disconnect()
        } else {
            currentServer?.let(connectWithGate)
        }
    }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            DashboardStatusCard(
                state = state,
                primaryLabel = primaryLabel,
                primaryEnabled = !busy && (state.isConnected || currentServer != null),
                onPrimary = onPrimaryAction,
                onRefresh = { viewModel.refreshNetworkInfo() },
                onDnsModeClick = { showDnsDialog = true },
                onSettingsClick = onNavigateToSettings,
            )

            Spacer(modifier = Modifier.height(14.dp))

            Card(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text =
                                    stringResource(
                                        cn.srv0.sshinjector.R.string.dashboard_servers,
                                    ),
                                fontSize = 16.sp,
                                fontWeight =
                                    if (!columnMode) {
                                        FontWeight.Bold
                                    } else {
                                        FontWeight.Normal
                                    },
                                color =
                                    if (!columnMode) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                modifier = Modifier.clickable { columnMode = false },
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = stringResource(cn.srv0.sshinjector.R.string.dashboard_keys),
                                fontSize = 16.sp,
                                fontWeight =
                                    if (columnMode) {
                                        FontWeight.Bold
                                    } else {
                                        FontWeight.Normal
                                    },
                                color =
                                    if (columnMode) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                modifier = Modifier.clickable { columnMode = true },
                            )
                        }
                        IconButton(
                            onClick = {
                                if (columnMode) onNavigateToKeyAdd() else showAddChoice = true
                            },
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription =
                                    stringResource(
                                        cn.srv0.sshinjector.R.string.dashboard_add,
                                    ),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))

                    if (!columnMode) {
                        ServersSection(
                            state = state,
                            servers = servers,
                            viewModel = viewModel,
                            onConnectServer = connectWithGate,
                            onDisconnect = { viewModel.disconnect() },
                            onAddServer = { showAddChoice = true },
                            onNavigateToServerEdit = onNavigateToServerEdit,
                            onServerLongClick = { showServerMenu = it },
                        )
                    } else {
                        KeysSection(
                            keysList = keysList,
                            context = context,
                            keyViewModel = keyViewModel,
                            onNavigateToKeys = onNavigateToKeys,
                            onNavigateToKeyAdd = onNavigateToKeyAdd,
                        )
                    }
                }
            }
        }
    }

    showServerMenu?.let { serverId ->
        val server = servers.find { it.id == serverId }
        if (server != null) {
            ServerContextMenu(
                serverName = server.name,
                isDefault = server.isActive,
                onEdit = {
                    showServerMenu = null
                    onNavigateToServerEdit(serverId)
                },
                onToggleDefault = {
                    showServerMenu = null
                    viewModel.toggleDefaultServer(serverId)
                },
                onDelete = {
                    showServerMenu = null
                    pendingDelete = server
                },
                onDismiss = { showServerMenu = null },
            )
        }
    }

    if (showAddChoice) {
        AddServerChoiceDialog(
            onWizard = {
                showAddChoice = false
                onNavigateToWizard()
            },
            onManual = {
                showAddChoice = false
                onNavigateToServerAdd()
            },
            onDismiss = { showAddChoice = false },
        )
    }

    if (showDnsDialog) {
        DnsModeDialog(
            selected = state.dnsModeValue,
            onSelect = {
                viewModel.setDnsMode(it)
                showDnsDialog = false
            },
            onDismiss = { showDnsDialog = false },
        )
    }

    pendingDelete?.let { server ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(cn.srv0.sshinjector.R.string.server_delete_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        cn.srv0.sshinjector.R.string.server_delete_confirm_msg,
                        server.name,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteServer(server.id)
                        pendingDelete = null
                    },
                ) {
                    Text(stringResource(cn.srv0.sshinjector.R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(cn.srv0.sshinjector.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun DashboardStatusCard(
    state: MainViewModel.UiState,
    primaryLabel: String,
    primaryEnabled: Boolean,
    onPrimary: () -> Unit,
    onRefresh: () -> Unit,
    onDnsModeClick: () -> Unit,
    onSettingsClick: () -> Unit,
) {
    var showAdvanced by remember { mutableStateOf(false) }
    val statusColor =
        when {
            state.isConnected -> MaterialTheme.colorScheme.primary
            state.connectionStatus == "Failed" -> MaterialTheme.colorScheme.error
            state.connectionStatus == "Degraded" -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(cn.srv0.sshinjector.R.string.dashboard_status_info),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row {
                    IconButton(onClick = onRefresh) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription =
                                stringResource(cn.srv0.sshinjector.R.string.dashboard_refresh_info),
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(onClick = onSettingsClick) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription =
                                stringResource(cn.srv0.sshinjector.R.string.dashboard_settings),
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.statusDisplay,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = statusColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = state.currentServer,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Button(onClick = onPrimary, enabled = primaryEnabled) {
                    Text(primaryLabel)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            InfoRow(
                label = stringResource(cn.srv0.sshinjector.R.string.dashboard_exit_ip),
                value = state.exitIp,
            )
            InfoRow(
                label = stringResource(cn.srv0.sshinjector.R.string.dashboard_network),
                value = state.networkDetail,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(cn.srv0.sshinjector.R.string.dashboard_mode),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val (dnsBg, dnsFg) = dnsModeColors(state.dnsModeValue)
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = dnsBg,
                    modifier = Modifier.clickable { onDnsModeClick() },
                ) {
                    Text(
                        text = state.dnsMode + " ▾",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = dnsFg,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            InfoRow(
                label = stringResource(cn.srv0.sshinjector.R.string.dashboard_traffic),
                value =
                    "↑ ${MainViewModel.formatBytes(state.bytesUp)}  " +
                        "↓ ${MainViewModel.formatBytes(state.bytesDown)}",
            )
            InfoRow(
                label = stringResource(cn.srv0.sshinjector.R.string.dashboard_duration),
                value =
                    if (state.connectedDurationMs > 0) {
                        MainViewModel.formatDuration(state.connectedDurationMs)
                    } else {
                        "-"
                    },
            )

            TextButton(onClick = { showAdvanced = !showAdvanced }) {
                Text(
                    stringResource(
                        if (showAdvanced) {
                            cn.srv0.sshinjector.R.string.dashboard_hide_advanced
                        } else {
                            cn.srv0.sshinjector.R.string.dashboard_advanced
                        },
                    ),
                )
            }
            if (showAdvanced) {
                InfoRow(
                    label = stringResource(cn.srv0.sshinjector.R.string.dashboard_ipv4),
                    value = state.deviceIpv4,
                )
                InfoRow(
                    label = stringResource(cn.srv0.sshinjector.R.string.dashboard_ipv6),
                    value = state.deviceIpv6,
                )
                InfoRow(
                    label = stringResource(cn.srv0.sshinjector.R.string.dashboard_cpu),
                    value = state.cpuUsage,
                    valueColor =
                        ratioLevelColor(
                            MainViewModel.ratioLevel(
                                state.cpuUsage
                                    .replace("%", "")
                                    .toFloatOrNull()
                                    ?.div(10f) ?: 0f,
                            ),
                        ),
                )
                InfoRow(
                    label = stringResource(cn.srv0.sshinjector.R.string.dashboard_memory),
                    value =
                        if (state.javaHeapUsage != "-" || state.nativeHeapUsage != "-") {
                            "${state.javaHeapUsage} / ${state.nativeHeapUsage}"
                        } else {
                            "-"
                        },
                    valueColor = ratioLevelColor(memoryColorLevel(state.javaHeapUsage)),
                )
                InfoRow(
                    label = stringResource(cn.srv0.sshinjector.R.string.dashboard_peak_rate),
                    value =
                        if (state.peakUpBps > 0 || state.peakDownBps > 0) {
                            "↑ ${MainViewModel.formatBytes(state.peakUpBps)}/s  " +
                                "↓ ${MainViewModel.formatBytes(state.peakDownBps)}/s"
                        } else {
                            "-"
                        },
                )
            }
        }
    }
}

@Composable
private fun InfoRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ColumnScope.ServersSection(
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
private fun ColumnScope.KeysSection(
    keysList: List<KeyInfo>,
    context: Context,
    keyViewModel: KeyManagerViewModel,
    onNavigateToKeys: () -> Unit,
    onNavigateToKeyAdd: () -> Unit,
) {
    if (keysList.isEmpty()) {
        EmptyState(
            icon = Icons.Default.VpnKey,
            title =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_no_keys,
                ),
            subtitle =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_no_keys_hint,
                ),
            actionText =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_add_key,
                ),
            onAction = onNavigateToKeyAdd,
        )
    } else {
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(keysList, key = { it.alias }) { key ->
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onNavigateToKeys() }
                            .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KeyKindIcon(
                            kind = key.kind,
                            isBiometricProtected = key.isBiometricProtected,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = key.alias,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = key.algorithm,
                                fontSize = 12.sp,
                                color =
                                    MaterialTheme
                                        .colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Box(
                        modifier =
                            Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .clickable {
                                    val success =
                                        keyViewModel.copyPublicKey(
                                            key.publicKey,
                                        )
                                    val label =
                                        context.resources.getString(
                                            if (success) {
                                                cn.srv0.sshinjector.R.string.dashboard_key_copied
                                            } else {
                                                cn.srv0.sshinjector.R.string.dashboard_copy_failed
                                            },
                                        )
                                    Toast
                                        .makeText(
                                            context,
                                            label,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription =
                                stringResource(
                                    cn.srv0.sshinjector.R.string.copy,
                                ),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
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

/**
 * 连接过渡态专用的呼吸指示器。刻意作为独立 composable 只在 [isTransitioning]
 * 分支里调用 —— 空闲行不创建 [rememberInfiniteTransition], 不会持续请求动画帧。
 */
@Composable
private fun PulsingProgressIndicator() {
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.2f,
        animationSpec =
            infiniteRepeatable(
                animation = tween(600, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
        label = "pulseScale",
    )
    CircularProgressIndicator(
        modifier = Modifier.size(20.dp).scale(pulseScale),
        color = MaterialTheme.colorScheme.primary,
        strokeWidth = 2.dp,
    )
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

@Composable
private fun ratioLevelColor(level: MainViewModel.RatioLevel): Color {
    val colors = MaterialTheme.extendedColors
    return when (level) {
        MainViewModel.RatioLevel.OK -> colors.statusOk
        MainViewModel.RatioLevel.WARNING -> colors.statusWarning
        MainViewModel.RatioLevel.BAD -> colors.statusError
    }
}

/** 内存档位分母: 50MB 满档 (与 CPU 的 10% 满档同口径, 见 [MainViewModel.ratioLevel])。 */
private const val MEMORY_RATIO_DIVISOR_MB = 50f

/**
 * 内存占用文本 → 颜色档位。
 *
 * 曾经外层只判 `contains(" MB")`、内层判 `contains(" GB")` —— 内层永远为假, 于是任何 ≥1GB 的
 * 堆都被当成 0MB 恒显绿色。这里统一先换算成 MB 再比较; 解析不出来 (`-` / 空) 给 OK,
 * 不把"没读到"报成故障色。
 */
internal fun memoryColorLevel(text: String): MainViewModel.RatioLevel {
    val mb = memoryUsageMb(text) ?: return MainViewModel.RatioLevel.OK
    return MainViewModel.ratioLevel(mb / MEMORY_RATIO_DIVISOR_MB)
}

/** `"12.3 MB"` / `"1.5 GB"` (见 [MainViewModel.formatMemorySize]) → MB; 其它形态返回 null。 */
private fun memoryUsageMb(text: String): Float? {
    val trimmed = text.trim()
    val mb =
        when {
            trimmed.endsWith("MB") -> trimmed.removeSuffix("MB").trim().toFloatOrNull()
            trimmed.endsWith("GB") ->
                trimmed
                    .removeSuffix("GB")
                    .trim()
                    .toFloatOrNull()
                    ?.times(1024f)
            else -> null
        } ?: return null
    return mb.takeIf { it >= 0f }
}

@Composable
private fun dnsModeColors(dnsMode: Int): Pair<Color, Color> {
    val colors = MaterialTheme.extendedColors
    // 按机器可读的模式值 (DnsTransportPolicy 的 0..3) 配色。
    // 旧实现拿"文案"反查, 切语言/改文案后配色会静默失效; 文案本身仍由 state.dnsMode 渲染。
    return when (dnsMode) {
        DNS_MODE_REMOTE -> colors.dnsRemoteProxy to Color.White
        DNS_MODE_SYSTEM -> colors.dnsLocalDirect to Color.White
        DNS_MODE_WHITELIST -> colors.dnsWhitelist to Color.White
        DNS_MODE_DOMAIN_SPLIT -> colors.dnsDomainSplit to Color.White
        else ->
            MaterialTheme.colorScheme.surfaceVariant to
                MaterialTheme.colorScheme.onSurface
    }
}
