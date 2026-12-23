package cn.srv0.sshinjector.ui.screen.dashboard

import android.Manifest
import android.app.Activity
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.ui.biometric.GateAction
import cn.srv0.sshinjector.ui.biometric.biometricAvailable
import cn.srv0.sshinjector.ui.biometric.biometricGateDecision
import cn.srv0.sshinjector.ui.component.AddServerChoiceDialog
import cn.srv0.sshinjector.ui.component.DnsModeDialog
import cn.srv0.sshinjector.ui.screen.keymanager.KeyManagerViewModel
import cn.srv0.sshinjector.ui.viewmodel.MainViewModel
import cn.srv0.sshinjector.ui.viewmodel.refreshNetworkInfo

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
