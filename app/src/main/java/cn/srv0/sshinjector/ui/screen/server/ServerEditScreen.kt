package cn.srv0.sshinjector.ui.screen.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.ui.component.rememberClickGuard
import cn.srv0.sshinjector.ui.component.rememberFieldHintsEnabled
import kotlinx.coroutines.launch

@Composable
fun ServerEditScreen(
    serverId: Long,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onNavigateToWizard: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: ServerEditViewModel = hiltViewModel(),
) {
    val isNew = serverId == -1L
    val snackbarHostState = remember { SnackbarHostState() }

    // 表单状态用 rememberSaveable：旋转/进程重建后未保存的编辑不再丢失。
    // 本页没有密码/私钥输入 (密钥只存别名)，与凭据相关的只有 storedHasPassword 这个
    // 布尔派生标记 —— 非敏感，可安全进 SavedState。
    var name by rememberSaveable { mutableStateOf("") }
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("22") }
    var username by rememberSaveable { mutableStateOf("") }
    var keyAlias by rememberSaveable { mutableStateOf("") }
    var showKeyDropdown by remember { mutableStateOf(false) }
    var enableIPv6 by rememberSaveable { mutableStateOf(true) }
    var mtu by rememberSaveable { mutableStateOf("1500") }
    var keepAlive by rememberSaveable { mutableStateOf("30") }
    var setAsDefault by rememberSaveable { mutableStateOf(false) }
    var socksPort by rememberSaveable { mutableStateOf("1080") }
    // T-17: 老版本可能存过纯密码认证的服务器 (本页无密码输入框), 这类条目不能强行要求密钥
    var storedHasPassword by rememberSaveable { mutableStateOf(false) }
    // 一次性 DB 加载守卫：rememberSaveable 已恢复表单后不能再跑一次 load 覆盖未保存的编辑。
    // key = serverId，真正切换服务器时守卫随 key 重置为 false, 仍会重新加载。
    var detailLoaded by rememberSaveable(serverId) { mutableStateOf(false) }

    val availableKeys by viewModel.keyAliases.collectAsState()
    val globalSettings by viewModel.globalSettings.collectAsState()
    val storedFingerprint by viewModel.storedFingerprint.collectAsState()
    val guard = rememberClickGuard()
    val scope = rememberCoroutineScope()
    var saveAttempted by rememberSaveable { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val showHints = rememberFieldHintsEnabled()

    ServerEditEffects(
        serverId = serverId,
        isNew = isNew,
        host = host,
        port = port,
        detailLoaded = detailLoaded,
        onDetailLoaded = { detailLoaded = true },
        onLoaded = { entity ->
            name = entity.name
            host = entity.host
            port = entity.port.toString()
            username = entity.username
            keyAlias = entity.keyAlias
            enableIPv6 = entity.enableIPv6
            mtu = entity.mtu.toString()
            keepAlive = entity.keepAliveInterval.toString()
            setAsDefault = entity.isActive
            socksPort = entity.socksPort.toString()
            storedHasPassword = !entity.password.isNullOrBlank()
        },
        snackbarHostState = snackbarHostState,
        viewModel = viewModel,
    )

    val errors =
        serverFormErrors(
            name = name,
            host = host,
            port = port,
            username = username,
            socksPort = socksPort,
            mtu = mtu,
            keepAlive = keepAlive,
            keyAlias = keyAlias,
            storedHasPassword = storedHasPassword,
            saveAttempted = saveAttempted,
        )

    val onSaveClick: () -> Unit = {
        guard {
            saveAttempted = true
            if (errors.firstError != null) {
                scope.launch { snackbarHostState.showSnackbar(errors.firstErrorMessage) }
                return@guard
            }
            viewModel.save(
                serverId,
                buildServerConfig(
                    serverId,
                    isNew,
                    name,
                    host,
                    port,
                    username,
                    keyAlias,
                    setAsDefault,
                    enableIPv6,
                    mtu,
                    keepAlive,
                    socksPort,
                ),
                onSave,
                setAsDefault,
            )
        }
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            ServerEditTopBar(isNew = isNew, onBack = onCancel, onSave = onSaveClick)
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ServerBasicInfoCard(
                isNew = isNew,
                showHints = showHints,
                name = name,
                onNameChange = { name = it },
                nameErrorText = errors.name,
                host = host,
                onHostChange = { host = it },
                hostErrorText = errors.host,
                port = port,
                onPortChange = { port = it },
                portErrorText = errors.port,
                username = username,
                onUsernameChange = { username = it },
                usernameErrorText = errors.username,
                onNavigateToWizard = onNavigateToWizard,
            ) {
                ServerKeySection(
                    isNew = isNew,
                    showHints = showHints,
                    keyAlias = keyAlias,
                    availableKeys = availableKeys,
                    showKeyDropdown = showKeyDropdown,
                    onSelectKey = {
                        keyAlias = it
                        showKeyDropdown = false
                    },
                    onToggleKeyDropdown = {
                        viewModel.refreshKeys()
                        showKeyDropdown = !showKeyDropdown
                    },
                    onGenerateKey = {
                        viewModel.generateAndAssociate { newAlias ->
                            keyAlias = newAlias
                        }
                    },
                    keyAliasErrorText = errors.keyAlias,
                    storedFingerprint = storedFingerprint,
                    onResetHostKey = {
                        guard {
                            viewModel.resetHostKey(serverId, host, port.toIntOrNull() ?: 22)
                        }
                    },
                )
            }
            ServerTunnelCard(
                showHints = showHints,
                socksPort = socksPort,
                onSocksPortChange = { socksPort = it },
                socksPortErrorText = errors.socksPort,
            )
            ServerNetworkCard(
                showHints = showHints,
                setAsDefault = setAsDefault,
                onSetAsDefaultChange = { setAsDefault = it },
                enableIPv6 = enableIPv6,
                onEnableIPv6Change = { enableIPv6 = it },
                mtu = mtu,
                onMtuChange = { mtu = it },
                mtuErrorText = errors.mtu,
                keepAlive = keepAlive,
                onKeepAliveChange = { keepAlive = it },
                keepAliveErrorText = errors.keepAlive,
                globalSettings = globalSettings,
            )
            if (!isNew) {
                ServerDeleteCard(onRequestDelete = { showDeleteConfirm = true })
            }
        }
    }

    if (showDeleteConfirm) {
        ServerDeleteConfirmDialog(
            serverName = name,
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                guard { viewModel.delete(serverId, onSave) }
            },
        )
    }
}
