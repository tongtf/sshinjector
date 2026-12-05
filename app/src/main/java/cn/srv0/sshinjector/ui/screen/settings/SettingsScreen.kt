package cn.srv0.sshinjector.ui.screen.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.ui.component.DnsModeDialog
import cn.srv0.sshinjector.ui.locale.LocaleManager
import cn.srv0.sshinjector.ui.viewmodel.HintSettingsViewModel
import cn.srv0.sshinjector.ui.viewmodel.dnsModeLabel
import java.net.URI
import java.net.URISyntaxException

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("CyclomaticComplexMethod") // 设置项多; 分支来自开关/对话框, 拆页反而更难维护
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    onNavigateToAdBlock: () -> Unit = {},
    onNavigateToDomainListSettings: () -> Unit = {},
    onNavigateToWhitelist: () -> Unit = {},
    onNavigateToServerManagement: () -> Unit = {},
    onNavigateToKeyManagement: () -> Unit = {},
    onNavigateToLogs: () -> Unit = {},
    onNavigateToDomainStats: () -> Unit = {},
    onNavigateToMultiExit: () -> Unit = {},
    onNavigateToResourceProfile: () -> Unit = {},
    onNavigateToHelp: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val biometricUnlock by viewModel.biometricUnlock.collectAsState()
    val mtu by viewModel.mtu.collectAsState()
    val keepAlive by viewModel.keepAlive.collectAsState()
    val probeUrl by viewModel.probeUrl.collectAsState()
    val enableIPv6 by viewModel.enableIPv6.collectAsState()
    val dnsMode by viewModel.dnsMode.collectAsState()
    val adBlockEnabled by viewModel.adBlockEnabled.collectAsState()
    val language by viewModel.language.collectAsState()
    val statsPending by viewModel.statsSuggestionCount.collectAsState()
    val statsCount by viewModel.domainStatsCount.collectAsState()
    val hintSettings: HintSettingsViewModel = hiltViewModel()
    val showHints by hintSettings.enabled.collectAsState()
    var showDnsDialog by remember { mutableStateOf(false) }
    var showBiometricDialog by remember { mutableStateOf(false) }
    var showLangDialog by remember { mutableStateOf(false) }
    var showLicenseDialog by remember { mutableStateOf(false) }
    var showMtuInput by remember { mutableStateOf(false) }
    var showKeepAliveInput by remember { mutableStateOf(false) }
    // 滑杆位置只在本地状态里跟手, 松手 (onValueChangeFinished) 才落 DataStore ——
    // 旧实现每帧拖拽 (~60/s) 都 DataStore.edit + 重组。
    // 位置本身是未提交的草稿 (旋转/进程重建后应保留), 所以走 rememberSaveable;
    // lastSynced* 记录"已同步过的持久值", 首次组合 (含恢复后) 不覆盖草稿, 只有持久值真的变了才回写。
    var mtuSliderPosition by rememberSaveable { mutableFloatStateOf((mtu ?: 1500).toFloat()) }
    var keepAliveSliderPosition by rememberSaveable { mutableFloatStateOf((keepAlive ?: 30).toFloat()) }
    var lastSyncedMtu by rememberSaveable { mutableStateOf(mtu) }
    var lastSyncedKeepAlive by rememberSaveable { mutableStateOf(keepAlive) }
    LaunchedEffect(mtu) {
        if (mtu != lastSyncedMtu) {
            lastSyncedMtu = mtu
            mtuSliderPosition = (mtu ?: 1500).coerceIn(576, 1500).toFloat()
        }
    }
    LaunchedEffect(keepAlive) {
        if (keepAlive != lastSyncedKeepAlive) {
            lastSyncedKeepAlive = keepAlive
            keepAliveSliderPosition = (keepAlive ?: 30).coerceIn(0, 3600).toFloat()
        }
    }
    // probe URL 草稿: 只在失焦/初始时与存储同步 — 旧实现每敲一键写一次 DataStore 且立即
    // 生效, 半截 URL 会让 ConnectivityProber 误判 invalid endpoint → 2 连败降级显示"连接异常"。
    // 失焦时提交: 合法 (或清空 = 恢复默认) 就落库, 非法则丢弃草稿并回到已保存值。
    var probeDraft by rememberSaveable { mutableStateOf(probeUrl ?: "") }
    var probeFocused by remember { mutableStateOf(false) }
    var probeError by rememberSaveable { mutableStateOf(false) }
    // lastSyncedProbeUrl = 上次已同步过的持久值: 旋转/进程重建后首次组合不覆盖已恢复的草稿,
    // 只有持久值真的变化、且草稿没被用户改过时才回写 (与 DomainListSettingsScreen 同款守卫)。
    var lastSyncedProbeUrl by rememberSaveable { mutableStateOf(probeUrl ?: "") }
    LaunchedEffect(probeUrl) {
        val stored = probeUrl ?: ""
        if (stored != lastSyncedProbeUrl) {
            val draftUnmodified = probeDraft == lastSyncedProbeUrl
            lastSyncedProbeUrl = stored
            if (draftUnmodified) {
                probeDraft = stored
                probeError = false
            }
        }
    }
    val context = LocalContext.current
    // 静态文案在组合期解析 (LocalContext.getString 会被 Android Lint 判定非配置感知)
    val githubUrl = stringResource(R.string.settings_github_url)
    val verifyIdentityTitle = stringResource(R.string.settings_verify_identity)
    val fragmentActivity = context as? androidx.fragment.app.FragmentActivity
    val biometricAuth =
        fragmentActivity?.let {
            cn.srv0.sshinjector.ui.biometric.BiometricAuth
                .from(it)
        }
    val versionName =
        remember {
            try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
            } catch (_: Exception) {
                "unknown"
            }
        }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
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
                    .verticalScroll(rememberScrollState()),
        ) {
            SettingsSection(stringResource(R.string.settings_management)) {
                SettingsRow(
                    title = stringResource(R.string.settings_server_management),
                    subtitle = stringResource(R.string.settings_server_management_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToServerManagement,
                )
                SettingsRow(
                    title = stringResource(R.string.settings_key_management),
                    subtitle = stringResource(R.string.settings_key_management_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToKeyManagement,
                )
                SettingsRow(
                    title = stringResource(R.string.settings_whitelist),
                    subtitle = stringResource(R.string.settings_whitelist_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToWhitelist,
                )
                SettingsRow(
                    title = stringResource(R.string.settings_resource_profile),
                    subtitle = stringResource(R.string.settings_resource_profile_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToResourceProfile,
                )

                SettingsRow(
                    title = stringResource(R.string.settings_logs),
                    subtitle = stringResource(R.string.settings_logs_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.List,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToLogs,
                )
                SettingsRow(
                    title = stringResource(R.string.settings_language),
                    subtitle = LocaleManager.getDisplayLabel(language, context),
                    trailing = {
                        Text(
                            text = LocaleManager.getDisplayLabel(language, context),
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = { showLangDialog = true },
                )

                SettingsRow(
                    title = stringResource(R.string.settings_show_hints),
                    subtitle = stringResource(R.string.settings_show_hints_desc),
                    trailing = {
                        Switch(
                            checked = showHints,
                            onCheckedChange = { hintSettings.setEnabled(it) },
                        )
                    },
                )
            }

            SettingsSection(stringResource(R.string.settings_network)) {
                Text(
                    stringResource(R.string.settings_mtu, mtuSliderPosition.toInt()),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp),
                )
                Slider(
                    value = mtuSliderPosition,
                    onValueChange = { mtuSliderPosition = it.coerceIn(576f, 1500f) },
                    onValueChangeFinished = {
                        viewModel.setMtu(mtuSliderPosition.toInt().coerceIn(576, 1500))
                    },
                    valueRange = 576f..1500f,
                    steps = 0,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                )
                TextButton(onClick = { showMtuInput = true }) {
                    Text(stringResource(R.string.settings_exact_value))
                }
                if (mtu != null) {
                    TextButton(onClick = { viewModel.clearMtu() }) {
                        Text(stringResource(R.string.settings_follow_server))
                    }
                }

                Text(
                    stringResource(R.string.settings_keepalive, keepAliveSliderPosition.toInt()),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp),
                )
                Slider(
                    value = keepAliveSliderPosition,
                    onValueChange = { keepAliveSliderPosition = it.coerceIn(0f, 3600f) },
                    onValueChangeFinished = {
                        viewModel.setKeepAlive(keepAliveSliderPosition.toInt().coerceIn(0, 3600))
                    },
                    valueRange = 0f..3600f,
                    steps = 0,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                )
                TextButton(onClick = { showKeepAliveInput = true }) {
                    Text(stringResource(R.string.settings_exact_value))
                }
                if (keepAlive != null) {
                    TextButton(onClick = { viewModel.clearKeepAlive() }) {
                        Text(stringResource(R.string.settings_follow_server))
                    }
                }

                OutlinedTextField(
                    value = probeDraft,
                    onValueChange = {
                        probeDraft = it
                        probeError = false
                    },
                    label = { Text(stringResource(R.string.settings_probe_url)) },
                    placeholder = { Text(stringResource(R.string.settings_probe_url_hint)) },
                    singleLine = true,
                    isError = probeError,
                    supportingText = {
                        Text(
                            if (probeError) {
                                stringResource(R.string.settings_probe_url_invalid)
                            } else if (showHints) {
                                stringResource(R.string.settings_probe_url_help)
                            } else {
                                ""
                            },
                        )
                    },
                    trailingIcon = {
                        if (probeDraft.trim() != (probeUrl ?: "")) {
                            IconButton(
                                onClick = {
                                    val cleaned = probeDraft.trim()
                                    if (cleaned.isEmpty() || isValidProbeUrl(cleaned)) {
                                        viewModel.setProbeUrl(cleaned)
                                        probeError = false
                                    } else {
                                        probeError = true
                                    }
                                },
                            ) {
                                Icon(Icons.Filled.Save, contentDescription = stringResource(R.string.save))
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .onFocusChanged { focusState ->
                                val wasFocused = probeFocused
                                probeFocused = focusState.hasFocus
                                if (wasFocused && !focusState.hasFocus) {
                                    val cleaned = probeDraft.trim()
                                    val stored = probeUrl ?: ""
                                    when {
                                        cleaned == stored -> {
                                            // 只有首尾空白差异: 规整回已保存值, 不触发写入
                                            probeDraft = stored
                                            probeError = false
                                        }
                                        cleaned.isEmpty() || isValidProbeUrl(cleaned) -> {
                                            probeDraft = cleaned
                                            probeError = false
                                            viewModel.setProbeUrl(cleaned)
                                        }
                                        else -> {
                                            // 非法草稿不落库: 丢弃并回到已保存值, 亮出既有错误提示
                                            probeDraft = stored
                                            probeError = true
                                        }
                                    }
                                }
                            },
                )

                SettingsRow(
                    title = stringResource(R.string.settings_ipv6),
                    subtitle = stringResource(R.string.settings_ipv6_desc),
                    trailing = {
                        Switch(
                            checked = enableIPv6 ?: true,
                            onCheckedChange = { viewModel.setEnableIPv6(it) },
                        )
                    },
                )

                SettingsRow(
                    title = stringResource(R.string.settings_connection_mode),
                    subtitle = dnsModeLabel(dnsMode, context),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = { showDnsDialog = true },
                )

                SettingsRow(
                    title = stringResource(R.string.settings_domain_stats),
                    subtitle =
                        if (statsCount > 0) {
                            stringResource(R.string.settings_domain_stats_count, statsCount)
                        } else {
                            stringResource(R.string.settings_domain_stats_desc)
                        },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (statsPending > 0) {
                                Text(
                                    text =
                                        stringResource(
                                            R.string.domain_stats_pending_badge,
                                            statsPending,
                                        ),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    },
                    onClick = onNavigateToDomainStats,
                )

                SettingsRow(
                    title = stringResource(R.string.settings_domain_list),
                    subtitle = stringResource(R.string.settings_domain_list_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToDomainListSettings,
                )

                SettingsRow(
                    title = stringResource(R.string.settings_multi_exit),
                    subtitle = stringResource(R.string.settings_multi_exit_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToMultiExit,
                )
            }

            SettingsSection(stringResource(R.string.settings_ad_block)) {
                SettingsRow(
                    title = stringResource(R.string.settings_ad_block),
                    subtitle = stringResource(R.string.settings_ad_block_desc),
                    trailing = {
                        Switch(
                            checked = adBlockEnabled,
                            onCheckedChange = { viewModel.setAdBlockEnabled(it) },
                        )
                    },
                )

                SettingsRow(
                    title = stringResource(R.string.settings_ad_block_custom_title),
                    subtitle = stringResource(R.string.settings_ad_block_custom_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToAdBlock,
                )
            }

            SettingsSection(stringResource(R.string.settings_security)) {
                SettingsRow(
                    title = stringResource(R.string.settings_biometric_unlock),
                    subtitle = stringResource(R.string.settings_biometric_unlock_desc),
                    trailing = {
                        Switch(
                            checked = biometricUnlock,
                            onCheckedChange = { enabled ->
                                if (!enabled && biometricUnlock) {
                                    showBiometricDialog = true
                                } else {
                                    viewModel.setBiometricUnlock(enabled)
                                }
                            },
                        )
                    },
                )
            }

            SettingsSection(stringResource(R.string.settings_about)) {
                SettingsRow(
                    title = stringResource(R.string.settings_version),
                    subtitle = versionName,
                    trailing = {},
                )
                SettingsRow(
                    title = stringResource(R.string.settings_license),
                    subtitle = stringResource(R.string.settings_license_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = { showLicenseDialog = true },
                )
                SettingsRow(
                    title = stringResource(R.string.settings_help),
                    subtitle = stringResource(R.string.settings_help_desc),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = onNavigateToHelp,
                )
                SettingsRow(
                    title = stringResource(R.string.settings_github),
                    subtitle = stringResource(R.string.settings_github_url),
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = {
                        val intent =
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(githubUrl),
                            )
                        try {
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            cn.srv0.sshinjector.domain.usecase.VpnController.appLogThrottled(
                                "打开源码链接失败 — ${e.message}",
                                level = cn.srv0.sshinjector.ui.viewmodel.LogLevel.WARNING,
                                throttleKey = "打开源码链接失败",
                            )
                        }
                    },
                )
            }
        }
    }

    if (showLicenseDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showLicenseDialog = false },
            title = { Text(stringResource(R.string.settings_license_dialog_title)) },
            text = {
                Text(
                    text = stringResource(R.string.settings_license_content),
                    fontSize = 12.sp,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { showLicenseDialog = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    if (showMtuInput) {
        ExactValueDialog(
            title = stringResource(R.string.settings_mtu, mtu ?: 1500),
            hints = showHints,
            initial = mtu ?: 1500,
            range = 576..1500,
            onConfirm = {
                viewModel.setMtu(it)
                showMtuInput = false
            },
            onDismiss = { showMtuInput = false },
        )
    }

    if (showKeepAliveInput) {
        ExactValueDialog(
            title = stringResource(R.string.settings_keepalive, keepAlive ?: 30),
            hints = showHints,
            initial = keepAlive ?: 30,
            range = 0..3600,
            onConfirm = {
                viewModel.setKeepAlive(it)
                showKeepAliveInput = false
            },
            onDismiss = { showKeepAliveInput = false },
        )
    }

    if (showLangDialog) {
        val langOptions =
            listOf(
                LocaleManager.LANGUAGE_SYSTEM,
                LocaleManager.LANGUAGE_CHINESE,
                LocaleManager.LANGUAGE_ENGLISH,
                LocaleManager.LANGUAGE_RUSSIAN,
            )
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showLangDialog = false },
            title = { Text(stringResource(R.string.language_dialog_title)) },
            text = {
                Column {
                    langOptions.forEach { code ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        viewModel.setLanguage(code)
                                        showLangDialog = false
                                    }.padding(vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(LocaleManager.getDisplayLabel(code, context), fontSize = 16.sp)
                            if (language == code) {
                                Icon(
                                    Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.language_after_change),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showLangDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showDnsDialog) {
        DnsModeDialog(
            selected = dnsMode,
            onSelect = {
                viewModel.setDnsMode(it)
                showDnsDialog = false
            },
            onDismiss = { showDnsDialog = false },
        )
    }

    if (showBiometricDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showBiometricDialog = false },
            title = { Text(stringResource(R.string.settings_biometric_disable_title)) },
            text = { Text(stringResource(R.string.settings_biometric_disable_msg)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBiometricDialog = false
                        val activity = fragmentActivity
                        if (activity != null && biometricAuth != null) {
                            biometricAuth.authenticate(
                                activity = activity,
                                title = verifyIdentityTitle,
                                onSuccess = { viewModel.setBiometricUnlock(false) },
                                onCancelled = {},
                            )
                        }
                    },
                ) { Text(stringResource(R.string.settings_biometric_verify)) }
            },
            dismissButton = {
                TextButton(onClick = { showBiometricDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
fun SettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
    ) {
        Text(
            text = title,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
        Card(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(Modifier.padding(vertical = 4.dp)) {
                content()
            }
        }
    }
}

@Composable
fun SettingsRow(
    title: String,
    subtitle: String,
    trailing: @Composable () -> Unit,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, fontSize = 16.sp)
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        trailing()
    }
}

@Composable
private fun TextButton(
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    androidx.compose.material3.TextButton(onClick = onClick) { content() }
}

/** 探测地址校验: http/https + 可解析 host (保存时一次性校验, 不在按键路径上)。 */
@Composable
private fun ExactValueDialog(
    title: String,
    hints: Boolean,
    initial: Int,
    range: IntRange,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf(initial.toString()) }
    val parsed = draft.toIntOrNull()
    val valid = parsed != null && parsed in range
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.filter(Char::isDigit) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = draft.isNotEmpty() && !valid,
                    supportingText = {
                        Text(
                            if (hints) {
                                if (valid) {
                                    stringResource(R.string.settings_value_range, range.first, range.last)
                                } else {
                                    stringResource(R.string.settings_value_range_invalid, range.first, range.last)
                                }
                            } else {
                                ""
                            },
                        )
                    },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { parsed?.let(onConfirm) },
                enabled = valid,
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

private fun isValidProbeUrl(raw: String): Boolean =
    try {
        val uri = URI(raw)
        (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
    } catch (_: URISyntaxException) {
        false
    }
