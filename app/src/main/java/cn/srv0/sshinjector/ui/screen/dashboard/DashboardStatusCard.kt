package cn.srv0.sshinjector.ui.screen.dashboard

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.ui.viewmodel.MainViewModel

@Composable
internal fun DashboardStatusCard(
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

/**
 * 连接过渡态专用的呼吸指示器。刻意作为独立 composable 只在 [isTransitioning]
 * 分支里调用 —— 空闲行不创建 [rememberInfiniteTransition], 不会持续请求动画帧。
 */
@Composable
internal fun PulsingProgressIndicator() {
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
