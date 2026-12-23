package cn.srv0.sshinjector.ui.screen.dashboard

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.ui.screen.keymanager.KeyInfo
import cn.srv0.sshinjector.ui.screen.keymanager.KeyKindIcon
import cn.srv0.sshinjector.ui.screen.keymanager.KeyManagerViewModel

@Composable
internal fun ColumnScope.KeysSection(
    keysList: List<KeyInfo>,
    context: Context,
    keyViewModel: KeyManagerViewModel,
    onNavigateToKeys: () -> Unit,
    onNavigateToKeyAdd: () -> Unit,
) {
    if (keysList.isEmpty()) {
        EmptyState(
            icon = Icons.Default.VpnKey,
            title =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_no_keys,
                ),
            subtitle =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_no_keys_hint,
                ),
            actionText =
                stringResource(
                    cn.srv0.sshinjector.R.string.dashboard_add_key,
                ),
            onAction = onNavigateToKeyAdd,
        )
    } else {
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(keysList, key = { it.alias }) { key ->
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onNavigateToKeys() }
                            .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KeyKindIcon(
                            kind = key.kind,
                            isBiometricProtected = key.isBiometricProtected,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = key.alias,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = key.algorithm,
                                fontSize = 12.sp,
                                color =
                                    MaterialTheme
                                        .colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Box(
                        modifier =
                            Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .clickable {
                                    val success =
                                        keyViewModel.copyPublicKey(
                                            key.publicKey,
                                        )
                                    val label =
                                        context.resources.getString(
                                            if (success) {
                                                cn.srv0.sshinjector.R.string.dashboard_key_copied
                                            } else {
                                                cn.srv0.sshinjector.R.string.dashboard_copy_failed
                                            },
                                        )
                                    Toast
                                        .makeText(
                                            context,
                                            label,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription =
                                stringResource(
                                    cn.srv0.sshinjector.R.string.copy,
                                ),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}
