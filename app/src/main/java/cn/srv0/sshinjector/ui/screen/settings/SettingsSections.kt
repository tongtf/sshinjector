package cn.srv0.sshinjector.ui.screen.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.ui.component.SettingsRow
import cn.srv0.sshinjector.ui.component.SettingsSection
import cn.srv0.sshinjector.ui.component.SettingsTextButton
import cn.srv0.sshinjector.ui.locale.LocaleManager
import cn.srv0.sshinjector.ui.viewmodel.dnsModeLabel
import java.net.URI
import java.net.URISyntaxException

/** 设置页 · 管理分组: 服务器/密钥/白名单/资源档位/日志/语言/提示开关。 */
@Composable
internal fun SettingsManagementSection(
    language: String,
    showHints: Boolean,
    onSetShowHints: (Boolean) -> Unit,
    onNavigateToServerManagement: () -> Unit,
    onNavigateToKeyManagement: () -> Unit,
    onNavigateToWhitelist: () -> Unit,
    onNavigateToResourceProfile: () -> Unit,
    onNavigateToLogs: () -> Unit,
    onShowLanguageDialog: () -> Unit,
) {
    val context = LocalContext.current
    SettingsSection(stringResource(R.string.settings_management)) {
        SettingsRow(
            title = stringResource(R.string.settings_server_management),
            subtitle = stringResource(R.string.settings_server_management_desc),
            trailing = { SettingsArrowIcon() },
            onClick = onNavigateToServerManagement,
        )
        SettingsRow(
            title = stringResource(R.string.settings_key_management),
            subtitle = stringResource(R.string.settings_key_management_desc),
            trailing = { SettingsArrowIcon() },
            onClick = onNavigateToKeyManagement,
        )
        SettingsRow(
            title = stringResource(R.string.settings_whitelist),
            subtitle = stringResource(R.string.settings_whitelist_desc),
            trailing = { SettingsArrowIcon() },
            onClick = onNavigateToWhitelist,
        )
        SettingsRow(
            title = stringResource(R.string.settings_resource_profile),
            subtitle = stringResource(R.string.settings_resource_profile_desc),
            trailing = { SettingsArrowIcon() },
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
            onClick = onShowLanguageDialog,
        )

        SettingsRow(
            title = stringResource(R.string.settings_show_hints),
            subtitle = stringResource(R.string.settings_show_hints_desc),
            trailing = {
                Switch(
                    checked = showHints,
                    onCheckedChange = { onSetShowHints(it) },
                )
            },
        )
    }
}

/** 设置页 · 网络分组: MTU/保活/探测地址/IPv6/连接模式/域名统计与名单/多出口。 */
@Composable
internal fun SettingsNetworkSection(
    mtu: Int?,
    mtuSliderPosition: Float,
    onMtuSliderPositionChange: (Float) -> Unit,
    onSetMtu: (Int) -> Unit,
    onShowMtuInput: () -> Unit,
    onClearMtu: () -> Unit,
    keepAlive: Int?,
    keepAliveSliderPosition: Float,
    onKeepAliveSliderPositionChange: (Float) -> Unit,
    onSetKeepAlive: (Int) -> Unit,
    onShowKeepAliveInput: () -> Unit,
    onClearKeepAlive: () -> Unit,
    probeDraft: String,
    probeUrl: String?,
    probeError: Boolean,
    showHints: Boolean,
    onProbeDraftChange: (String) -> Unit,
    onProbeErrorChange: (Boolean) -> Unit,
    onSetProbeUrl: (String) -> Unit,
    enableIPv6: Boolean?,
    onSetEnableIPv6: (Boolean) -> Unit,
    dnsMode: Int,
    statsCount: Int,
    statsPending: Int,
    onShowDnsDialog: () -> Unit,
    onNavigateToDomainStats: () -> Unit,
    onNavigateToDomainListSettings: () -> Unit,
    onNavigateToMultiExit: () -> Unit,
) {
    SettingsSection(stringResource(R.string.settings_network)) {
        NetworkTuningRows(
            mtu = mtu,
            mtuSliderPosition = mtuSliderPosition,
            onMtuSliderPositionChange = onMtuSliderPositionChange,
            onSetMtu = onSetMtu,
            onShowMtuInput = onShowMtuInput,
            onClearMtu = onClearMtu,
            keepAlive = keepAlive,
            keepAliveSliderPosition = keepAliveSliderPosition,
            onKeepAliveSliderPositionChange = onKeepAliveSliderPositionChange,
            onSetKeepAlive = onSetKeepAlive,
            onShowKeepAliveInput = onShowKeepAliveInput,
            onClearKeepAlive = onClearKeepAlive,
        )
        ProbeUrlField(
            probeDraft = probeDraft,
            probeUrl = probeUrl,
            probeError = probeError,
            showHints = showHints,
            onProbeDraftChange = onProbeDraftChange,
            onProbeErrorChange = onProbeErrorChange,
            onSetProbeUrl = onSetProbeUrl,
        )
        NetworkRoutingRows(
            enableIPv6 = enableIPv6,
            onSetEnableIPv6 = onSetEnableIPv6,
            dnsMode = dnsMode,
            statsCount = statsCount,
            statsPending = statsPending,
            onShowDnsDialog = onShowDnsDialog,
            onNavigateToDomainStats = onNavigateToDomainStats,
            onNavigateToDomainListSettings = onNavigateToDomainListSettings,
            onNavigateToMultiExit = onNavigateToMultiExit,
        )
    }
}

/** MTU / keepAlive 滑杆 + 精确输入 + "跟随服务器" 两个区块。 */
@Composable
private fun NetworkTuningRows(
    mtu: Int?,
    mtuSliderPosition: Float,
    onMtuSliderPositionChange: (Float) -> Unit,
    onSetMtu: (Int) -> Unit,
    onShowMtuInput: () -> Unit,
    onClearMtu: () -> Unit,
    keepAlive: Int?,
    keepAliveSliderPosition: Float,
    onKeepAliveSliderPositionChange: (Float) -> Unit,
    onSetKeepAlive: (Int) -> Unit,
    onShowKeepAliveInput: () -> Unit,
    onClearKeepAlive: () -> Unit,
) {
    Text(
        stringResource(R.string.settings_mtu, mtuSliderPosition.toInt()),
        fontSize = 14.sp,
        modifier = Modifier.padding(start = 16.dp, top = 8.dp),
    )
    Slider(
        value = mtuSliderPosition,
        onValueChange = { onMtuSliderPositionChange(it.coerceIn(576f, 1500f)) },
        onValueChangeFinished = {
            onSetMtu(mtuSliderPosition.toInt().coerceIn(576, 1500))
        },
        valueRange = 576f..1500f,
        steps = 0,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
    )
    SettingsTextButton(onClick = onShowMtuInput) {
        Text(stringResource(R.string.settings_exact_value))
    }
    if (mtu != null) {
        SettingsTextButton(onClick = onClearMtu) {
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
        onValueChange = { onKeepAliveSliderPositionChange(it.coerceIn(0f, 3600f)) },
        onValueChangeFinished = {
            onSetKeepAlive(keepAliveSliderPosition.toInt().coerceIn(0, 3600))
        },
        valueRange = 0f..3600f,
        steps = 0,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
    )
    SettingsTextButton(onClick = onShowKeepAliveInput) {
        Text(stringResource(R.string.settings_exact_value))
    }
    if (keepAlive != null) {
        SettingsTextButton(onClick = onClearKeepAlive) {
            Text(stringResource(R.string.settings_follow_server))
        }
    }
}

/** 探测地址输入框: 失焦提交, 非法草稿丢弃并亮出原本的错误提示。 */
@Composable
private fun ProbeUrlField(
    probeDraft: String,
    probeUrl: String?,
    probeError: Boolean,
    showHints: Boolean,
    onProbeDraftChange: (String) -> Unit,
    onProbeErrorChange: (Boolean) -> Unit,
    onSetProbeUrl: (String) -> Unit,
) {
    // 焦点只是本地 UI 状态 (不需跨旋转保留), 与草稿/错误状态分开记。
    var probeFocused by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = probeDraft,
        onValueChange = {
            onProbeDraftChange(it)
            onProbeErrorChange(false)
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
                            onSetProbeUrl(cleaned)
                            onProbeErrorChange(false)
                        } else {
                            onProbeErrorChange(true)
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
                                onProbeDraftChange(stored)
                                onProbeErrorChange(false)
                            }
                            cleaned.isEmpty() || isValidProbeUrl(cleaned) -> {
                                onProbeDraftChange(cleaned)
                                onProbeErrorChange(false)
                                onSetProbeUrl(cleaned)
                            }
                            else -> {
                                // 非法草稿不落库: 丢弃并回到已保存值, 亮出既有错误提示
                                onProbeDraftChange(stored)
                                onProbeErrorChange(true)
                            }
                        }
                    }
                },
    )
}

/** IPv6 / 连接模式 / 域名统计 / 域名名单 / 多出口 五行入口。 */
@Composable
private fun NetworkRoutingRows(
    enableIPv6: Boolean?,
    onSetEnableIPv6: (Boolean) -> Unit,
    dnsMode: Int,
    statsCount: Int,
    statsPending: Int,
    onShowDnsDialog: () -> Unit,
    onNavigateToDomainStats: () -> Unit,
    onNavigateToDomainListSettings: () -> Unit,
    onNavigateToMultiExit: () -> Unit,
) {
    val context = LocalContext.current
    SettingsRow(
        title = stringResource(R.string.settings_ipv6),
        subtitle = stringResource(R.string.settings_ipv6_desc),
        trailing = {
            Switch(
                checked = enableIPv6 ?: true,
                onCheckedChange = { onSetEnableIPv6(it) },
            )
        },
    )

    SettingsRow(
        title = stringResource(R.string.settings_connection_mode),
        subtitle = dnsModeLabel(dnsMode, context),
        trailing = { SettingsArrowIcon() },
        onClick = onShowDnsDialog,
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
                SettingsArrowIcon()
            }
        },
        onClick = onNavigateToDomainStats,
    )

    SettingsRow(
        title = stringResource(R.string.settings_domain_list),
        subtitle = stringResource(R.string.settings_domain_list_desc),
        trailing = { SettingsArrowIcon() },
        onClick = onNavigateToDomainListSettings,
    )

    SettingsRow(
        title = stringResource(R.string.settings_multi_exit),
        subtitle = stringResource(R.string.settings_multi_exit_desc),
        trailing = { SettingsArrowIcon() },
        onClick = onNavigateToMultiExit,
    )
}

/** 设置页 · 广告拦截分组: 总开关 + 自定义规则入口。 */
@Composable
internal fun SettingsAdBlockSection(
    adBlockEnabled: Boolean,
    onSetAdBlockEnabled: (Boolean) -> Unit,
    onNavigateToAdBlock: () -> Unit,
) {
    SettingsSection(stringResource(R.string.settings_ad_block)) {
        SettingsRow(
            title = stringResource(R.string.settings_ad_block),
            subtitle = stringResource(R.string.settings_ad_block_desc),
            trailing = {
                Switch(
                    checked = adBlockEnabled,
                    onCheckedChange = { onSetAdBlockEnabled(it) },
                )
            },
        )

        SettingsRow(
            title = stringResource(R.string.settings_ad_block_custom_title),
            subtitle = stringResource(R.string.settings_ad_block_custom_desc),
            trailing = { SettingsArrowIcon() },
            onClick = onNavigateToAdBlock,
        )
    }
}

/** 设置页 · 安全分组: 生物识别解锁开关 (关闭前需验证身份)。 */
@Composable
internal fun SettingsSecuritySection(
    biometricUnlock: Boolean,
    onSetBiometricUnlock: (Boolean) -> Unit,
    onShowBiometricDisableDialog: () -> Unit,
) {
    SettingsSection(stringResource(R.string.settings_security)) {
        SettingsRow(
            title = stringResource(R.string.settings_biometric_unlock),
            subtitle = stringResource(R.string.settings_biometric_unlock_desc),
            trailing = {
                Switch(
                    checked = biometricUnlock,
                    onCheckedChange = { enabled ->
                        if (!enabled && biometricUnlock) {
                            onShowBiometricDisableDialog()
                        } else {
                            onSetBiometricUnlock(enabled)
                        }
                    },
                )
            },
        )
    }
}

/** 设置页 · 关于分组: 版本号 / 开源许可 / 帮助 / 源码链接。 */
@Composable
internal fun SettingsAboutSection(
    versionName: String,
    onNavigateToHelp: () -> Unit,
    onShowLicenseDialog: () -> Unit,
) {
    val context = LocalContext.current
    val githubUrl = stringResource(R.string.settings_github_url)
    SettingsSection(stringResource(R.string.settings_about)) {
        SettingsRow(
            title = stringResource(R.string.settings_version),
            subtitle = versionName,
            trailing = {},
        )
        SettingsRow(
            title = stringResource(R.string.settings_license),
            subtitle = stringResource(R.string.settings_license_desc),
            trailing = { SettingsArrowIcon() },
            onClick = onShowLicenseDialog,
        )
        SettingsRow(
            title = stringResource(R.string.settings_help),
            subtitle = stringResource(R.string.settings_help_desc),
            trailing = { SettingsArrowIcon() },
            onClick = onNavigateToHelp,
        )
        SettingsRow(
            title = stringResource(R.string.settings_github),
            subtitle = stringResource(R.string.settings_github_url),
            trailing = { SettingsArrowIcon() },
            onClick = {
                val intent =
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse(githubUrl),
                    )
                try {
                    context.startActivity(intent)
                } catch (e: Exception) {
                    cn.srv0.sshinjector.domain.usecase.VpnController.appLogThrottled(
                        "打开源码链接失败 — ${e.message}",
                        level = cn.srv0.sshinjector.domain.obs.LogLevel.WARNING,
                        throttleKey = "打开源码链接失败",
                    )
                }
            },
        )
    }
}

/** 可进入子页面的设置行尾部箭头 (统一 primary 色)。 */
@Composable
private fun SettingsArrowIcon() {
    Icon(
        Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
    )
}

/** 探测地址校验: http/https + 可解析 host (保存时一次性校验, 不在按键路径上)。 */
private fun isValidProbeUrl(raw: String): Boolean =
    try {
        val uri = URI(raw)
        (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
    } catch (_: URISyntaxException) {
        false
    }
