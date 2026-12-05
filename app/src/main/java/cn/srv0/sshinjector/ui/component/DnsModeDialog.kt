package cn.srv0.sshinjector.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST

/**
 * 连接模式选择 (2026-12 UI 梳理)。
 *
 * 首页此前点一下 chip 就轮换 4 种模式：无说明、易误触。设置页本来就有带说明的对话框，
 * 这里抽成唯一实现，两处共用；选中项用 Check 而不是齿轮，语义更准确。
 */
@Composable
fun DnsModeDialog(
    selected: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val options =
        listOf(
            DNS_MODE_REMOTE to stringResource(R.string.dashboard_dns_remote) to
                stringResource(R.string.dns_remote_desc),
            DNS_MODE_SYSTEM to stringResource(R.string.dashboard_dns_direct) to
                stringResource(R.string.dns_direct_desc),
            DNS_MODE_WHITELIST to stringResource(R.string.dashboard_dns_whitelist) to
                stringResource(R.string.dns_whitelist_desc),
            DNS_MODE_DOMAIN_SPLIT to stringResource(R.string.dashboard_dns_domain) to
                stringResource(R.string.dns_domain_desc),
        )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_connection_mode_title)) },
        text = {
            Column {
                options.forEach { (item, desc) ->
                    val (value, label) = item
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                // selectable 而不是 clickable: 让 TalkBack 读出"已选中/未选中"
                                // 并把整行声明为单选按钮 (Role.RadioButton)。
                                .selectable(
                                    selected = selected == value,
                                    role = Role.RadioButton,
                                    onClick = { onSelect(value) },
                                ).padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(label, fontSize = 16.sp)
                            Text(
                                desc,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (selected == value) {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
