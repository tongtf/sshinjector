package cn.srv0.sshinjector.ui.screen.server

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.component.rememberClickGuard
import cn.srv0.sshinjector.ui.component.rememberFieldHintsEnabled
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 已信任指纹刷新的防抖窗口: 输入 host/port 时不要在每次按键都读一次 known_hosts。 */
private const val FINGERPRINT_DEBOUNCE_MS = 300L

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("CyclomaticComplexMethod") // 表单校验/提示组合的分支; 拆成多个 composable 反而更难读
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

    LaunchedEffect(serverId) {
        if (detailLoaded) return@LaunchedEffect
        if (isNew) {
            // 新建页没有 DB 行可加载, 直接落守卫, 避免重建后重复执行。
            detailLoaded = true
            return@LaunchedEffect
        }
        viewModel.load(serverId) { entity ->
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
            detailLoaded = true
        }
    }

    // T-11: host/port 变化 (含加载完成) 时刷新已信任指纹, 重置后由 VM 置空。
    // 300ms 防抖: 按键会取消上一轮 effect, 停手后才起一次 IO 协程 (旧实现每敲一个字符
    // 就 launch 一次读取); 最终仍以最后的 host/port 刷新, 值正确。
    LaunchedEffect(serverId, host, port) {
        if (isNew) return@LaunchedEffect
        delay(FINGERPRINT_DEBOUNCE_MS)
        viewModel.refreshStoredFingerprint(host, port.toIntOrNull() ?: 0)
    }

    LaunchedEffect(Unit) {
        viewModel.error.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.message.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    LaunchedEffect(serverId) {
        viewModel.refreshKeys()
    }

    val nameErr = ServerFormValidator.nameError(name)
    val hostErr = ServerFormValidator.hostError(host)
    val portErr = ServerFormValidator.portError(port)
    val usernameErr = ServerFormValidator.usernameError(username)
    val socksPortErr = ServerFormValidator.socksPortError(socksPort)
    val mtuErr = ServerFormValidator.mtuError(mtu)
    val keepAliveErr = ServerFormValidator.keepAliveError(keepAlive)
    // T-17: 本页只支持密钥登录, keyAlias 为空即无法连接 -- 保存前必须拦住
    // (纯密码认证的历史条目除外: 本页无法改密码, 拦下来等于让用户连改名都做不了)
    val keyAliasErr = if (storedHasPassword) null else ServerFormValidator.keyAliasError(keyAlias)
    val firstError =
        listOfNotNull(nameErr, hostErr, portErr, usernameErr, socksPortErr, mtuErr, keepAliveErr, keyAliasErr)
            .firstOrNull()
    val firstErrorMessage = firstError?.let { stringResource(errorRes(it)) }
    val nameErrorText = if (saveAttempted && nameErr != null) stringResource(errorRes(nameErr)) else null
    val hostErrorText = if (saveAttempted && hostErr != null) stringResource(errorRes(hostErr)) else null
    val portErrorText = if (saveAttempted && portErr != null) stringResource(errorRes(portErr)) else null
    val usernameErrorText = if (saveAttempted && usernameErr != null) stringResource(errorRes(usernameErr)) else null
    val socksPortErrorText = if (saveAttempted && socksPortErr != null) stringResource(errorRes(socksPortErr)) else null
    val mtuErrorText = if (saveAttempted && mtuErr != null) stringResource(errorRes(mtuErr)) else null
    val keepAliveErrorText = if (saveAttempted && keepAliveErr != null) stringResource(errorRes(keepAliveErr)) else null

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (isNew) {
                            stringResource(R.string.server_add)
                        } else {
                            stringResource(R.string.server_edit)
                        },
                    )
                },
                navigationIcon = {
                    BackNavIcon(onCancel)
                },
                actions = {
                    androidx.compose.material3.TextButton(
                        onClick = {
                            guard {
                                saveAttempted = true
                                if (firstError != null) {
                                    scope.launch { snackbarHostState.showSnackbar(firstErrorMessage.orEmpty()) }
                                    return@guard
                                }
                                // 校验函数对 host 做了 trim, 但这里持久化的是 state 原值 ——
                                // " example.com " 会原样落库, 之后 JSch 按带空白的域名解析必然失败。
                                // 名称/用户名同理: 落库值必须与校验口径一致 (trim 后)。
                                // keyAlias 例外: 它是 Keystore 里的精确别名, 任何一个字符都不能改。
                                val config =
                                    ServerConfig(
                                        id = if (isNew) 0 else serverId,
                                        name = name.trim(),
                                        host = host.trim(),
                                        port = port.toIntOrNull() ?: 22,
                                        username = username.trim(),
                                        keyAlias = keyAlias,
                                        isActive = setAsDefault,
                                        enableIPv6 = enableIPv6,
                                        mtu = mtu.toIntOrNull() ?: 1500,
                                        keepAliveInterval = keepAlive.toIntOrNull() ?: 30,
                                        socksPort = socksPort.toIntOrNull() ?: 1080,
                                    )
                                viewModel.save(serverId, config, onSave, setAsDefault)
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = stringResource(R.string.save),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.server_save),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
            )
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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(R.string.server_field_basic),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (showHints) {
                        Text(
                            stringResource(R.string.server_intro_desc),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (isNew) {
                        OutlinedButton(onClick = onNavigateToWizard) {
                            Text(stringResource(R.string.server_use_wizard))
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextFieldRow(
                        stringResource(R.string.server_name),
                        stringResource(R.string.server_placeholder_name),
                        name,
                        { name = it },
                        isError = nameErrorText != null,
                        supportingText =
                            nameErrorText ?: (if (showHints) stringResource(R.string.server_hint_name) else null),
                    )
                    OutlinedTextFieldRow(
                        stringResource(R.string.server_host),
                        stringResource(R.string.server_placeholder_host),
                        host,
                        { host = it },
                        singleLine = true,
                        isError = hostErrorText != null,
                        supportingText =
                            hostErrorText ?: (if (showHints) stringResource(R.string.server_hint_host) else null),
                    )
                    OutlinedTextFieldRow(
                        stringResource(R.string.server_port),
                        stringResource(R.string.server_placeholder_port),
                        port,
                        { port = it },
                        singleLine = true,
                        numeric = true,
                        isError = portErrorText != null,
                        supportingText =
                            portErrorText ?: (if (showHints) stringResource(R.string.server_hint_port) else null),
                    )
                    OutlinedTextFieldRow(
                        stringResource(R.string.server_username),
                        stringResource(R.string.server_placeholder_username),
                        username,
                        { username = it },
                        singleLine = true,
                        isError = usernameErrorText != null,
                        supportingText =
                            usernameErrorText ?: (
                                if (showHints) stringResource(R.string.server_hint_username) else null
                            ),
                    )
                    KeyAliasSelector(
                        keyAlias,
                        availableKeys,
                        showKeyDropdown,
                        onSelect = {
                            keyAlias = it
                            showKeyDropdown = false
                        },
                        onToggleDropdown = {
                            viewModel.refreshKeys()
                            showKeyDropdown = !showKeyDropdown
                        },
                        onGenerate = {
                            viewModel.generateAndAssociate { newAlias ->
                                keyAlias = newAlias
                            }
                        },
                    )
                    if (saveAttempted && keyAliasErr != null) {
                        Text(
                            stringResource(errorRes(keyAliasErr)),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else if (showHints) {
                        Text(
                            stringResource(R.string.server_hint_key),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!isNew) {
                        Text(
                            stringResource(R.string.server_host_fingerprint_label),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            storedFingerprint ?: stringResource(R.string.server_host_fingerprint_none),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            stringResource(R.string.server_host_fingerprint_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = {
                                guard {
                                    viewModel.resetHostKey(serverId, host, port.toIntOrNull() ?: 22)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.server_reset_fingerprint))
                        }
                        Text(
                            stringResource(R.string.server_reset_fingerprint_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(R.string.server_field_tunnel),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextFieldRow(
                        stringResource(R.string.server_socks_port),
                        stringResource(R.string.server_placeholder_socks),
                        socksPort,
                        { socksPort = it },
                        singleLine = true,
                        numeric = true,
                        isError = socksPortErrorText != null,
                        supportingText =
                            socksPortErrorText ?: (if (showHints) stringResource(R.string.server_hint_socks) else null),
                    )
                }
            }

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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(R.string.server_field_network),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    SwitchRow(
                        stringResource(R.string.server_set_default),
                        setAsDefault,
                        { setAsDefault = it },
                    )
                    if (showHints) {
                        Text(
                            stringResource(R.string.server_hint_set_default),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    SwitchRow(
                        stringResource(R.string.server_enable_ipv6),
                        enableIPv6,
                        { enableIPv6 = it },
                    )
                    if (showHints) {
                        Text(
                            stringResource(R.string.server_hint_ipv6),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (showHints && globalSettings.enableIPv6 != null) {
                        GlobalOverrideHint(
                            stringResource(
                                R.string.server_global_ipv6,
                                stringResource(
                                    if (globalSettings.enableIPv6 == true) {
                                        R.string.server_enabled
                                    } else {
                                        R.string.server_disabled
                                    },
                                ),
                            ),
                        )
                    }
                    OutlinedTextFieldRow(
                        stringResource(R.string.server_mtu),
                        "1500",
                        mtu,
                        { mtu = it },
                        singleLine = true,
                        numeric = true,
                        isError = mtuErrorText != null,
                        supportingText =
                            mtuErrorText ?: (if (showHints) stringResource(R.string.server_hint_mtu) else null),
                    )
                    if (showHints && globalSettings.mtu != null) {
                        GlobalOverrideHint(
                            stringResource(R.string.server_global_mtu, globalSettings.mtu ?: 0),
                        )
                    }
                    OutlinedTextFieldRow(
                        stringResource(R.string.server_keepalive),
                        "30",
                        keepAlive,
                        { keepAlive = it },
                        singleLine = true,
                        numeric = true,
                        isError = keepAliveErrorText != null,
                        supportingText =
                            keepAliveErrorText ?: (
                                if (showHints) stringResource(R.string.server_hint_keepalive) else null
                            ),
                    )
                    if (showHints && globalSettings.keepAlive != null) {
                        GlobalOverrideHint(
                            stringResource(R.string.server_global_keepalive, globalSettings.keepAlive ?: 0),
                        )
                    }
                }
            }

            if (!isNew) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors =
                        CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { showDeleteConfirm = true },
                            colors =
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.server_delete))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.server_delete_confirm_title)) },
            text = { Text(stringResource(R.string.server_delete_confirm_msg, name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        guard { viewModel.delete(serverId, onSave) }
                    },
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
fun OutlinedTextFieldRow(
    label: String,
    placeholder: String,
    value: String,
    onValueChange: (String) -> Unit,
    singleLine: Boolean = false,
    numeric: Boolean = false,
    password: Boolean = false,
    isError: Boolean = false,
    supportingText: String? = null,
) {
    var passwordVisible by remember { mutableStateOf(false) }
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = singleLine,
        isError = isError,
        supportingText = supportingText?.let { { Text(it) } },
        visualTransformation =
            if (password && !passwordVisible) {
                androidx.compose.ui.text.input
                    .PasswordVisualTransformation()
            } else {
                androidx.compose.ui.text.input.VisualTransformation.None
            },
        trailingIcon =
            if (password) {
                {
                    IconButton(onClick = { passwordVisible = !passwordVisible }) {
                        Icon(
                            imageVector =
                                if (passwordVisible) {
                                    Icons.Default.VisibilityOff
                                } else {
                                    Icons.Default.Visibility
                                },
                            contentDescription =
                                stringResource(
                                    if (passwordVisible) R.string.hide_password else R.string.show_password,
                                ),
                        )
                    }
                }
            } else {
                null
            },
        keyboardOptions =
            KeyboardOptions(
                keyboardType =
                    when {
                        numeric -> KeyboardType.Number
                        password -> KeyboardType.Password
                        else -> KeyboardType.Text
                    },
            ),
    )
}

@Composable
private fun GlobalOverrideHint(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun errorRes(error: ServerFormError): Int =
    when (error) {
        ServerFormError.NAME_REQUIRED -> R.string.server_error_name_required
        ServerFormError.NAME_TOO_LONG -> R.string.server_error_name_too_long
        ServerFormError.HOST_REQUIRED -> R.string.server_error_host_required
        ServerFormError.HOST_INVALID -> R.string.server_error_host_invalid
        ServerFormError.PORT_RANGE -> R.string.wizard_invalid_port
        ServerFormError.SOCKS_PORT_RANGE -> R.string.server_error_socks_port_range
        ServerFormError.MTU_RANGE -> R.string.server_error_mtu_range
        ServerFormError.KEEPALIVE_RANGE -> R.string.server_error_keepalive_range
        ServerFormError.USERNAME_REQUIRED -> R.string.server_error_username_required
        ServerFormError.USERNAME_INVALID -> R.string.server_error_username_invalid
        ServerFormError.KEY_REQUIRED -> R.string.server_error_key_required
    }

@Composable
fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 16.sp)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
fun KeyAliasSelector(
    selectedAlias: String,
    availableKeys: List<String>,
    isDropdownExpanded: Boolean,
    onSelect: (String) -> Unit,
    onToggleDropdown: () -> Unit,
    onGenerate: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (availableKeys.isEmpty()) {
            Button(
                onClick = onGenerate,
                modifier = Modifier.fillMaxWidth(),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        stringResource(R.string.server_generate_and_assoc),
                        fontSize = 14.sp,
                    )
                }
            }
        } else {
            Box(modifier = Modifier.fillMaxWidth()) {
                androidx.compose.material3.OutlinedTextField(
                    value = selectedAlias,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.server_key)) },
                    placeholder = {
                        Text(
                            stringResource(R.string.server_key_placeholder),
                        )
                    },
                    trailingIcon = {
                        Icon(
                            Icons.Default.KeyboardArrowDown,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clickable { onToggleDropdown() },
                )
                Box(
                    modifier =
                        Modifier
                            .matchParentSize()
                            .clickable { onToggleDropdown() },
                )
                DropdownMenu(
                    expanded = isDropdownExpanded,
                    onDismissRequest = { onToggleDropdown() },
                ) {
                    availableKeys.forEach { key ->
                        DropdownMenuItem(
                            text = { Text(key) },
                            onClick = { onSelect(key) },
                            trailingIcon =
                                if (key == selectedAlias) {
                                    {
                                        Icon(
                                            Icons.Default.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(R.string.server_generate_key),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        },
                        onClick = onGenerate,
                        leadingIcon = {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                    )
                }
            }
        }
    }
}
