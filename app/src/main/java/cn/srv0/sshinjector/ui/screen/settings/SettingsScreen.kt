package cn.srv0.sshinjector.ui.screen.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.ui.component.DnsModeDialog
import cn.srv0.sshinjector.ui.component.ExactValueDialog
import cn.srv0.sshinjector.ui.component.SettingsTextButton
import cn.srv0.sshinjector.ui.locale.LocaleManager
import cn.srv0.sshinjector.ui.viewmodel.HintSettingsViewModel

@OptIn(ExperimentalMaterial3Api::class)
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
            SettingsManagementSection(
                language = language,
                showHints = showHints,
                onSetShowHints = { hintSettings.setEnabled(it) },
                onNavigateToServerManagement = onNavigateToServerManagement,
                onNavigateToKeyManagement = onNavigateToKeyManagement,
                onNavigateToWhitelist = onNavigateToWhitelist,
                onNavigateToResourceProfile = onNavigateToResourceProfile,
                onNavigateToLogs = onNavigateToLogs,
                onShowLanguageDialog = { showLangDialog = true },
            )

            SettingsNetworkSection(
                mtu = mtu,
                mtuSliderPosition = mtuSliderPosition,
                onMtuSliderPositionChange = { mtuSliderPosition = it },
                onSetMtu = { viewModel.setMtu(it) },
                onShowMtuInput = { showMtuInput = true },
                onClearMtu = { viewModel.clearMtu() },
                keepAlive = keepAlive,
                keepAliveSliderPosition = keepAliveSliderPosition,
                onKeepAliveSliderPositionChange = { keepAliveSliderPosition = it },
                onSetKeepAlive = { viewModel.setKeepAlive(it) },
                onShowKeepAliveInput = { showKeepAliveInput = true },
                onClearKeepAlive = { viewModel.clearKeepAlive() },
                probeDraft = probeDraft,
                probeUrl = probeUrl,
                probeError = probeError,
                showHints = showHints,
                onProbeDraftChange = { probeDraft = it },
                onProbeErrorChange = { probeError = it },
                onSetProbeUrl = { viewModel.setProbeUrl(it) },
                enableIPv6 = enableIPv6,
                onSetEnableIPv6 = { viewModel.setEnableIPv6(it) },
                dnsMode = dnsMode,
                statsCount = statsCount,
                statsPending = statsPending,
                onShowDnsDialog = { showDnsDialog = true },
                onNavigateToDomainStats = onNavigateToDomainStats,
                onNavigateToDomainListSettings = onNavigateToDomainListSettings,
                onNavigateToMultiExit = onNavigateToMultiExit,
            )

            SettingsAdBlockSection(
                adBlockEnabled = adBlockEnabled,
                onSetAdBlockEnabled = { viewModel.setAdBlockEnabled(it) },
                onNavigateToAdBlock = onNavigateToAdBlock,
            )

            SettingsSecuritySection(
                biometricUnlock = biometricUnlock,
                onSetBiometricUnlock = { viewModel.setBiometricUnlock(it) },
                onShowBiometricDisableDialog = { showBiometricDialog = true },
            )

            SettingsAboutSection(
                versionName = versionName,
                onNavigateToHelp = onNavigateToHelp,
                onShowLicenseDialog = { showLicenseDialog = true },
            )
        }
    }

    if (showLicenseDialog) {
        AlertDialog(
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
                SettingsTextButton(onClick = { showLicenseDialog = false }) {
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
        AlertDialog(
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
                SettingsTextButton(onClick = { showLangDialog = false }) {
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
        AlertDialog(
            onDismissRequest = { showBiometricDialog = false },
            title = { Text(stringResource(R.string.settings_biometric_disable_title)) },
            text = { Text(stringResource(R.string.settings_biometric_disable_msg)) },
            confirmButton = {
                SettingsTextButton(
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
                SettingsTextButton(onClick = { showBiometricDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
