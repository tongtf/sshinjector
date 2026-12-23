package cn.srv0.sshinjector.ui.screen.keymanager

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.remote.ssh.KeyKind

@Composable
fun KeyListItem(
    alias: String,
    algorithm: String,
    createdAt: String,
    kind: KeyKind,
    isBiometricProtected: Boolean,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    isActive: Boolean = false,
    onSelect: () -> Unit = {},
) {
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onSelect() },
        shape = RoundedCornerShape(12.dp),
        color =
            if (isActive) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
            },
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                KeyKindIcon(
                    kind = kind,
                    isBiometricProtected = isBiometricProtected,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(alias, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "$algorithm • $createdAt",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onCopy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.copy), fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = onDelete,
                    colors =
                        ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.delete), fontSize = 12.sp)
                }
            }
        }
    }
}

/**
 * 密钥加密状态图标:
 * - 本地生成 + 生物识别: 锁 (主色)
 * - 本地生成 (无生物识别): 开锁
 * - 导入私钥 (AES 加密存储): 编辑
 * - 仅导入公钥: 公开
 */
@Composable
fun KeyKindIcon(
    kind: KeyKind,
    isBiometricProtected: Boolean,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val imageVector: androidx.compose.ui.graphics.vector.ImageVector
    val color: Color
    when {
        kind == KeyKind.GENERATED && isBiometricProtected -> {
            imageVector = Icons.Default.Lock
            color = MaterialTheme.colorScheme.primary
        }
        kind == KeyKind.GENERATED -> {
            imageVector = Icons.Default.Lock
            color = tint
        }
        kind == KeyKind.IMPORTED_PRIVATE -> {
            imageVector = Icons.Default.Edit
            color = MaterialTheme.colorScheme.tertiary
        }
        else -> {
            imageVector = Icons.AutoMirrored.Filled.Send
            color = tint
        }
    }
    Icon(imageVector = imageVector, contentDescription = null, modifier = modifier, tint = color)
}
