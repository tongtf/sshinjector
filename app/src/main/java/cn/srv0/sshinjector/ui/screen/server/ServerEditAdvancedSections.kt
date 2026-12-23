package cn.srv0.sshinjector.ui.screen.server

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
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.ui.component.OutlinedTextFieldRow
import cn.srv0.sshinjector.ui.component.SwitchRow

@Composable
internal fun ServerNetworkCard(
    showHints: Boolean,
    setAsDefault: Boolean,
    onSetAsDefaultChange: (Boolean) -> Unit,
    enableIPv6: Boolean,
    onEnableIPv6Change: (Boolean) -> Unit,
    mtu: String,
    onMtuChange: (String) -> Unit,
    mtuErrorText: String?,
    keepAlive: String,
    onKeepAliveChange: (String) -> Unit,
    keepAliveErrorText: String?,
    globalSettings: ServerEditViewModel.GlobalNetworkSettings,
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
                stringResource(R.string.server_field_network),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            SwitchRow(
                stringResource(R.string.server_set_default),
                setAsDefault,
                onSetAsDefaultChange,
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
                onEnableIPv6Change,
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
                onMtuChange,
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
                onKeepAliveChange,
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
}

/** 危险区: 删除服务器 (仅编辑已有条目时显示)。 */
@Composable
internal fun ServerDeleteCard(onRequestDelete: () -> Unit) {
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
                onClick = onRequestDelete,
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

@Composable
internal fun ServerDeleteConfirmDialog(
    serverName: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.server_delete_confirm_title)) },
        text = { Text(stringResource(R.string.server_delete_confirm_msg, serverName)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

// ---------------------------------------------------------------------------
// 共享小件
// ---------------------------------------------------------------------------

@Composable
private fun GlobalOverrideHint(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth(),
    )
}
