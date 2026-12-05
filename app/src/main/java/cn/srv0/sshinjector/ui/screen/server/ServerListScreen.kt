package cn.srv0.sshinjector.ui.screen.server

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.ui.biometric.GateAction
import cn.srv0.sshinjector.ui.biometric.biometricAvailable
import cn.srv0.sshinjector.ui.biometric.biometricGateDecision
import cn.srv0.sshinjector.ui.component.BackNavIcon

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerListScreen(
    onAddServer: () -> Unit,
    onAddWizard: () -> Unit,
    onEditServer: (Long) -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ServerListViewModel = hiltViewModel(),
) {
    val servers by viewModel.servers.collectAsState()
    val loading by viewModel.loading.collectAsState()
    val connectingServerId by viewModel.connectingServerId.collectAsState()
    val connectedServerId by viewModel.connectedServerId.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val fragmentActivity = context as? androidx.fragment.app.FragmentActivity
    val biometricAuth =
        fragmentActivity?.let {
            cn.srv0.sshinjector.ui.biometric.BiometricAuth
                .from(it)
        }
    val disconnectingText = stringResource(R.string.dashboard_disconnecting)
    val connectingToText = stringResource(R.string.dashboard_connecting_to)
    val serverDefaultUnsetText = stringResource(R.string.server_default_unset)
    val serverDefaultSetText = stringResource(R.string.server_default_set)
    val biometricUnavailableText = stringResource(R.string.biometric_unavailable_message)

    LaunchedEffect(connectingServerId, connectedServerId) {
        // 连接成功即收起本次转圈; 不能再用 isActive (默认服务器标志) 判定 ——
        // 连接非默认服务器时永远清不掉, 而断开后默认服务器又会误清。
        if (connectingServerId != null && connectedServerId == connectingServerId) {
            viewModel.clearConnecting()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.error.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.server_title)) },
                navigationIcon = {
                    BackNavIcon(onNavigateBack)
                },
                actions = {
                    var showAddMenu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { showAddMenu = true }) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = stringResource(R.string.server_add),
                            )
                        }
                        androidx.compose.material3.DropdownMenu(
                            expanded = showAddMenu,
                            onDismissRequest = { showAddMenu = false },
                        ) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.wizard_title)) },
                                onClick = {
                                    showAddMenu = false
                                    onAddWizard()
                                },
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.server_add_manual)) },
                                onClick = {
                                    showAddMenu = false
                                    onAddServer()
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
    ) { innerPadding ->
        if (loading) {
            // 首帧 servers 还是空列表, 先转圈, 避免闪一下"没有服务器"空态
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        } else if (servers.isEmpty()) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        stringResource(R.string.server_no_servers),
                        fontSize = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.server_add_hint),
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                    Button(onClick = onAddWizard) {
                        Text(stringResource(R.string.add_server_choice_wizard))
                    }
                    OutlinedButton(onClick = onAddServer) {
                        Text(stringResource(R.string.add_server_choice_manual))
                    }
                }
            }
        } else {
            LazyColumn(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(servers, key = { it.id }) { server ->
                    ServerCard(
                        server = server,
                        isConnecting = connectingServerId == server.id,
                        isConnected = connectedServerId == server.id,
                        onEdit = { onEditServer(server.id) },
                        onConnect = {
                            if (connectedServerId == server.id || connectingServerId == server.id) {
                                viewModel.disconnect()
                                android.widget.Toast
                                    .makeText(
                                        context,
                                        disconnectingText,
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                            } else {
                                val onGranted = {
                                    viewModel.connect(server.id)
                                    android.widget.Toast
                                        .makeText(
                                            context,
                                            connectingToText.format(
                                                server.name,
                                            ),
                                            android.widget.Toast.LENGTH_SHORT,
                                        ).show()
                                }
                                val activity = fragmentActivity
                                val auth = biometricAuth
                                // T-12: 门禁 fail-closed —— 要求认证但无法认证时拒绝连接
                                val needs = auth?.needsBiometric(server.keyAlias) == true
                                val available =
                                    activity != null && auth != null && biometricAvailable(context)
                                when (biometricGateDecision(needs, available)) {
                                    GateAction.CONNECT -> onGranted()
                                    GateAction.PROMPT -> {
                                        if (activity != null && auth != null) {
                                            auth.connectIfAllowed(activity, server.keyAlias, onGranted)
                                        }
                                    }
                                    GateAction.DENY -> {
                                        android.widget.Toast
                                            .makeText(
                                                context,
                                                biometricUnavailableText,
                                                android.widget.Toast.LENGTH_LONG,
                                            ).show()
                                    }
                                }
                            }
                        },
                        onToggleDefault = {
                            viewModel.toggleDefault(server.id)
                            android.widget.Toast
                                .makeText(
                                    context,
                                    if (server.isActive) {
                                        serverDefaultUnsetText
                                    } else {
                                        serverDefaultSetText
                                    },
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun ServerCard(
    server: ServerConfig,
    isConnecting: Boolean = false,
    /** 当前**连接**的服务器 (≠ isActive: 后者是"默认服务器"标志, 断开后仍为 true)。 */
    isConnected: Boolean = false,
    onEdit: () -> Unit,
    onConnect: () -> Unit,
    onToggleDefault: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation =
            CardDefaults.cardElevation(
                defaultElevation = if (isConnected || isConnecting) 4.dp else 1.dp,
            ),
        colors =
            CardDefaults.cardColors(
                containerColor =
                    if (isConnected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
            ),
        onClick = onEdit,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    IconButton(onClick = onToggleDefault) {
                        Icon(
                            imageVector = Icons.Default.Star,
                            contentDescription =
                                if (server.isActive) {
                                    stringResource(R.string.dashboard_unset_default)
                                } else {
                                    stringResource(R.string.dashboard_set_default)
                                },
                            modifier = Modifier.size(24.dp),
                            tint =
                                if (server.isActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                },
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = server.name,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color =
                                if (isConnected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                        )
                        Text(
                            text = "${server.username}@${server.host}:${server.port}",
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color =
                                if (isConnected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                        )
                    }
                }
                if (isConnected) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.server_current),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier =
                            Modifier
                                .background(
                                    MaterialTheme.colorScheme.primaryContainer,
                                    RoundedCornerShape(4.dp),
                                ).padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                TextButton(
                    onClick = onConnect,
                    contentPadding =
                        androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 8.dp,
                            vertical = 0.dp,
                        ),
                ) {
                    if (isConnecting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Text(
                            text =
                                stringResource(
                                    if (isConnected) {
                                        R.string.server_disconnect
                                    } else {
                                        R.string.server_connect
                                    },
                                ),
                            fontSize = 12.sp,
                            color =
                                if (isConnected) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text =
                    stringResource(
                        R.string.server_mtu_info,
                        server.mtu,
                        server.keepAliveInterval,
                        if (server.enableIPv6) {
                            stringResource(R.string.server_ipv6_on)
                        } else {
                            stringResource(R.string.server_ipv6_off)
                        },
                    ),
                fontSize = 12.sp,
                color =
                    if (isConnected) {
                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.6f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
        }
    }
}
