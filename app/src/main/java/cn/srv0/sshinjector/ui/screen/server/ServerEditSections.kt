package cn.srv0.sshinjector.ui.screen.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.component.KeyAliasSelector
import cn.srv0.sshinjector.ui.component.OutlinedTextFieldRow
import cn.srv0.sshinjector.ui.component.UiMessageSnackbar
import kotlinx.coroutines.delay

/** 已信任指纹刷新的防抖窗口: 输入 host/port 时不要在每次按键都读一次 known_hosts。 */
private const val FINGERPRINT_DEBOUNCE_MS = 300L

// ---------------------------------------------------------------------------
// 表单副作用 (原 ServerEditScreen 内联的 5 个 LaunchedEffect, key 与回调逐字保留)
// ---------------------------------------------------------------------------

/**
 * 编辑页的全部副作用: 一次性 DB 加载、已信任指纹刷新、错误/提示 Snackbar、密钥列表刷新。
 *
 * 抽出来只为让 [ServerEditScreen] 保持"状态 + 拼装"的短骨架。每个 `LaunchedEffect` 的 key
 * 与原实现一致 (`serverId` / `serverId, host, port` / `Unit`) —— 指纹防抖与"已恢复表单后不再
 * 覆盖未保存编辑"的守卫都依赖它们, 不要合并或改动 key。
 */
@Composable
internal fun ServerEditEffects(
    serverId: Long,
    isNew: Boolean,
    host: String,
    port: String,
    detailLoaded: Boolean,
    onDetailLoaded: () -> Unit,
    onLoaded: (ServerConfig) -> Unit,
    snackbarHostState: SnackbarHostState,
    viewModel: ServerEditViewModel,
) {
    LaunchedEffect(serverId) {
        if (detailLoaded) return@LaunchedEffect
        if (isNew) {
            // 新建页没有 DB 行可加载, 直接落守卫, 避免重建后重复执行。
            onDetailLoaded()
            return@LaunchedEffect
        }
        viewModel.load(serverId) { entity ->
            onLoaded(entity)
            onDetailLoaded()
        }
    }

    // T-11: host/port 变化 (含加载完成) 时刷新已信任指纹, 重置后由 VM 置空。
    // 300ms 防抖: 按键会取消上一轮 effect, 停手后才起一次 IO 协程 (旧实现每敲一个字符
    // 就 launch 一次读取); 最终仍以最后的 host/port 刷新, 值正确。
    LaunchedEffect(serverId, host, port) {
        if (isNew) return@LaunchedEffect
        delay(FINGERPRINT_DEBOUNCE_MS)
        viewModel.refreshStoredFingerprint(host, port.toIntOrNull() ?: 0, serverId)
    }

    UiMessageSnackbar(snackbarHostState, viewModel.error)

    UiMessageSnackbar(snackbarHostState, viewModel.message)

    LaunchedEffect(serverId) {
        viewModel.refreshKeys()
    }
}

// ---------------------------------------------------------------------------
// 校验文案与提交映射
// ---------------------------------------------------------------------------

/** 表单逐字段错误文案 (已按 `saveAttempted` 折叠, null = 不显示) + 首个错误 (保存时用于拦下)。 */
internal data class ServerFormErrorTexts(
    val name: String?,
    val host: String?,
    val port: String?,
    val username: String?,
    val socksPort: String?,
    val mtu: String?,
    val keepAlive: String?,
    val keyAlias: String?,
    val firstError: ServerFormError?,
    val firstErrorMessage: String,
)

/**
 * 跑 [ServerFormValidator] 的全部字段校验并解析错误文案。
 *
 * 口径与原实现逐条一致: 字段级文案只在 `saveAttempted` 之后显示; `firstError` 用于保存时
 * 拦下并弹 Snackbar; `keyAlias` 在 `storedHasPassword` 时不拦 (T-17)。
 */
@Composable
internal fun serverFormErrors(
    name: String,
    host: String,
    port: String,
    username: String,
    socksPort: String,
    mtu: String,
    keepAlive: String,
    keyAlias: String,
    storedHasPassword: Boolean,
    saveAttempted: Boolean,
): ServerFormErrorTexts {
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
    return ServerFormErrorTexts(
        name = if (saveAttempted && nameErr != null) stringResource(errorRes(nameErr)) else null,
        host = if (saveAttempted && hostErr != null) stringResource(errorRes(hostErr)) else null,
        port = if (saveAttempted && portErr != null) stringResource(errorRes(portErr)) else null,
        username = if (saveAttempted && usernameErr != null) stringResource(errorRes(usernameErr)) else null,
        socksPort = if (saveAttempted && socksPortErr != null) stringResource(errorRes(socksPortErr)) else null,
        mtu = if (saveAttempted && mtuErr != null) stringResource(errorRes(mtuErr)) else null,
        keepAlive = if (saveAttempted && keepAliveErr != null) stringResource(errorRes(keepAliveErr)) else null,
        keyAlias = if (saveAttempted && keyAliasErr != null) stringResource(errorRes(keyAliasErr)) else null,
        firstError = firstError,
        firstErrorMessage = firstError?.let { stringResource(errorRes(it)) }.orEmpty(),
    )
}

/**
 * 表单 state → 领域模型 (保存时调用)。
 *
 * 校验函数对 host 做了 trim, 但这里持久化的是 state 原值 ——
 * " example.com " 会原样落库, 之后 JSch 按带空白的域名解析必然失败。
 * 名称/用户名同理: 落库值必须与校验口径一致 (trim 后)。
 * keyAlias 例外: 它是 Keystore 里的精确别名, 任何一个字符都不能改。
 */
@Suppress("LongParameterList") // 表单字段逐一映射; 收进 data class 只是把同一份字段换个地方写
internal fun buildServerConfig(
    serverId: Long,
    isNew: Boolean,
    name: String,
    host: String,
    port: String,
    username: String,
    keyAlias: String,
    setAsDefault: Boolean,
    enableIPv6: Boolean,
    mtu: String,
    keepAlive: String,
    socksPort: String,
): ServerConfig =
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

// ---------------------------------------------------------------------------
// 顶栏
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerEditTopBar(
    isNew: Boolean,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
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
            BackNavIcon(onBack)
        },
        actions = {
            TextButton(onClick = onSave) {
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
}

// ---------------------------------------------------------------------------
// 区块: 基础信息 / 密钥 / 隧道 / 网络 / 删除
// ---------------------------------------------------------------------------

/** 基础信息卡: 名称 / 主机 / 端口 / 用户名; 密钥选择与已信任指纹经 [keySection] 槽位接在同列尾部。 */
@Composable
internal fun ServerBasicInfoCard(
    isNew: Boolean,
    showHints: Boolean,
    name: String,
    onNameChange: (String) -> Unit,
    nameErrorText: String?,
    host: String,
    onHostChange: (String) -> Unit,
    hostErrorText: String?,
    port: String,
    onPortChange: (String) -> Unit,
    portErrorText: String?,
    username: String,
    onUsernameChange: (String) -> Unit,
    usernameErrorText: String?,
    onNavigateToWizard: () -> Unit,
    keySection: @Composable () -> Unit,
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
                onNameChange,
                isError = nameErrorText != null,
                supportingText =
                    nameErrorText ?: (if (showHints) stringResource(R.string.server_hint_name) else null),
            )
            OutlinedTextFieldRow(
                stringResource(R.string.server_host),
                stringResource(R.string.server_placeholder_host),
                host,
                onHostChange,
                singleLine = true,
                isError = hostErrorText != null,
                supportingText =
                    hostErrorText ?: (if (showHints) stringResource(R.string.server_hint_host) else null),
            )
            OutlinedTextFieldRow(
                stringResource(R.string.server_port),
                stringResource(R.string.server_placeholder_port),
                port,
                onPortChange,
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
                onUsernameChange,
                singleLine = true,
                isError = usernameErrorText != null,
                supportingText =
                    usernameErrorText ?: (
                        if (showHints) stringResource(R.string.server_hint_username) else null
                    ),
            )
            keySection()
        }
    }
}

/** 指纹区块主行的展示内容 ([fingerprintLine] 的返回值; 纯数据便于 JVM 单测)。 */
internal sealed interface FingerprintLine {
    /** 合法指纹原文。 */
    data class Plain(
        val value: String,
    ) : FingerprintLine

    /** 畸形记录: [reason] 由 UI 套既有错误文案 [R.string.server_edit_error_load_fingerprint]。 */
    data class Error(
        val reason: String,
    ) : FingerprintLine
}

/**
 * 指纹区块主行: Present → 归一化后的指纹原文; Malformed → 错误原因; None → null (UI 显示「尚未信任」)。
 *
 * Present 但归一化后为空时按畸形行处理 ([FingerprintLine.Error]) —— 与
 * [trustRecordStatus] 的 fail-closed 口径一致, 不能静默返回 null (既无主行也无解释)。
 * 畸形记录不是读取异常, 因此不进 Snackbar, 而是在区块内做成 supporting text,
 * 重置按钮照常显示 (它是用户清除畸形记录的唯一入口)。
 */
internal fun fingerprintLine(state: StoredFingerprintUi): FingerprintLine? =
    when (state.status) {
        FingerprintStatus.PRESENT ->
            // 归一化 (去空白) 后再判空: Present 却没有可用 token = 畸形行, 与 trustRecordStatus
            // 同口径 fail closed; 不能静默返回 null (既无主行也无解释)。
            normalizedFingerprint(state.fingerprint)
                ?.let(FingerprintLine::Plain)
                ?: FingerprintLine.Error(state.malformedReason.orEmpty())
        FingerprintStatus.MALFORMED -> FingerprintLine.Error(state.malformedReason.orEmpty())
        FingerprintStatus.NONE -> null
    }

/** 基础信息卡尾部: 密钥选择器 + 错误/提示 + 已信任主机指纹区块 (非新建时)。 */
@Composable
internal fun ServerKeySection(
    isNew: Boolean,
    showHints: Boolean,
    keyAlias: String,
    availableKeys: List<String>,
    showKeyDropdown: Boolean,
    onSelectKey: (String) -> Unit,
    onToggleKeyDropdown: () -> Unit,
    onGenerateKey: () -> Unit,
    keyAliasErrorText: String?,
    storedFingerprint: StoredFingerprintUi,
    onResetHostKey: () -> Unit,
) {
    KeyAliasSelector(
        keyAlias,
        availableKeys,
        showKeyDropdown,
        onSelect = onSelectKey,
        onToggleDropdown = onToggleKeyDropdown,
        onGenerate = onGenerateKey,
    )
    if (keyAliasErrorText != null) {
        Text(
            keyAliasErrorText,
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
        when (val line = fingerprintLine(storedFingerprint)) {
            null ->
                // 只有组合状态真的是 NONE 才能说"尚未信任": DB 有钉 (DB_ONLY) 或记录冲突时
                // known_hosts 可能只是缺行, 说未信任会误导。
                if (storedFingerprint.trustStatus == TrustRecordStatus.NONE) {
                    Text(
                        stringResource(R.string.server_host_fingerprint_none),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            is FingerprintLine.Plain ->
                Text(
                    line.value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            is FingerprintLine.Error ->
                Text(
                    stringResource(R.string.server_edit_error_load_fingerprint, line.reason),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
        }
        // DB 是 check() 的权威源: 文件缺行或两份记录冲突时单独列出, 方便用户带外核对。
        if (storedFingerprint.trustStatus == TrustRecordStatus.DB_ONLY ||
            storedFingerprint.trustStatus == TrustRecordStatus.CONFLICT
        ) {
            storedFingerprint.dbFingerprint?.let { dbFingerprint ->
                Text(
                    stringResource(R.string.server_host_key_db_label),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    dbFingerprint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        when (storedFingerprint.trustStatus) {
            TrustRecordStatus.CONFLICT ->
                Text(
                    stringResource(R.string.server_host_key_conflict),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            TrustRecordStatus.DB_ONLY ->
                Text(
                    stringResource(R.string.server_host_key_db_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            else -> Unit
        }
        Text(
            stringResource(R.string.server_host_fingerprint_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 畸形记录也保留重置按钮: 它是用户清除损坏记录、重新信任的唯一入口。
        OutlinedButton(
            onClick = onResetHostKey,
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

/** 隧道卡: 本地 SOCKS 端口。 */
@Composable
internal fun ServerTunnelCard(
    showHints: Boolean,
    socksPort: String,
    onSocksPortChange: (String) -> Unit,
    socksPortErrorText: String?,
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
                stringResource(R.string.server_field_tunnel),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextFieldRow(
                stringResource(R.string.server_socks_port),
                stringResource(R.string.server_placeholder_socks),
                socksPort,
                onSocksPortChange,
                singleLine = true,
                numeric = true,
                isError = socksPortErrorText != null,
                supportingText =
                    socksPortErrorText ?: (if (showHints) stringResource(R.string.server_hint_socks) else null),
            )
        }
    }
}

/** 网络卡: 设为默认 / IPv6 / MTU / 保活; `globalSettings` 非空字段会显示"全局覆盖中"提示。 */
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
