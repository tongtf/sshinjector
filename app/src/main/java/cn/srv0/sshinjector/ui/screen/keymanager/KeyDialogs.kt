package cn.srv0.sshinjector.ui.screen.keymanager

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.ui.component.rememberClickGuard

@Composable
fun GenerateKeyDialog(
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
    selectedAlgorithm: Int,
    onAlgorithmChange: (Int) -> Unit,
) {
    // 直接列算法常量而不是列表下标: 旧下标 0 (P-256) 已停用, 重排下标会让历史状态指向错算法。
    val algorithms =
        listOf(
            SshKeyManager.ALG_ECDSA_P384 to stringResource(R.string.key_algorithm_ecdsa_p384),
            SshKeyManager.ALG_RSA4096 to "RSA 4096",
            SshKeyManager.ALG_ED25519 to "Ed25519",
        )
    // 旧版本 SavedState 里可能留着 0 (停用后的 P-256): 直接带进 Dialog 既不选中也会在
    // 确认时被生成闸门拒绝。这里静默归位到默认算法, 用户看到的是正常预选项。
    val effectiveAlgorithm =
        algorithms.firstOrNull { it.first == selectedAlgorithm }?.first ?: SshKeyManager.DEFAULT_ALGORITHM

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.key_generate)) },
        text = {
            Column {
                algorithms.forEach { (algorithm, name) ->
                    Surface(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp),
                        color =
                            if (effectiveAlgorithm == algorithm) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                            },
                        onClick = { onAlgorithmChange(algorithm) },
                    ) {
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(name, fontSize = 14.sp)
                            if (effectiveAlgorithm == algorithm) {
                                Text("✓", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            val guard = rememberClickGuard()
            Button(onClick = { guard { onConfirm(effectiveAlgorithm) } }) {
                Text(stringResource(R.string.generate))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
fun ImportKeyDialog(
    hints: Boolean,
    onConfirm: (isPublic: Boolean, keyContent: String, passphrase: String?) -> Unit,
    onDismiss: () -> Unit,
    isPublic: Boolean,
    onIsPublicChange: (Boolean) -> Unit,
    keyContent: String,
    onKeyContentChange: (String) -> Unit,
) {
    var passphrase by remember(isPublic) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.key_import)) },
        text = {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    listOf(
                        false to stringResource(R.string.key_private),
                        true to stringResource(R.string.key_public),
                    ).forEach { (value, label) ->
                        Surface(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .clickable { onIsPublicChange(value) },
                            shape = RoundedCornerShape(8.dp),
                            color =
                                if (isPublic == value) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                                },
                        ) {
                            Text(
                                text = label,
                                fontSize = 14.sp,
                                fontWeight = if (isPublic == value) FontWeight.Bold else FontWeight.Normal,
                                color =
                                    if (isPublic == value) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                TextField(
                    value = keyContent,
                    onValueChange = onKeyContentChange,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(150.dp),
                    label = { Text(stringResource(R.string.key_content_label)) },
                    placeholder = {
                        Text(
                            if (isPublic) "ssh-rsa AAA..." else "-----BEGIN OPENSSH PRIVATE KEY-----",
                        )
                    },
                    supportingText =
                        if (hints) {
                            { Text(stringResource(R.string.key_content_help)) }
                        } else {
                            null
                        },
                )
                if (!isPublic) {
                    Spacer(modifier = Modifier.height(12.dp))
                    TextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.key_passphrase)) },
                        placeholder =
                            if (hints) {
                                { Text(stringResource(R.string.key_passphrase_hint)) }
                            } else {
                                null
                            },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                }
            }
        },
        confirmButton = {
            val guard = rememberClickGuard()
            Button(
                onClick = {
                    guard {
                        onConfirm(isPublic, keyContent, passphrase.ifBlank { null })
                    }
                },
                enabled = keyContent.isNotBlank(),
            ) {
                Text(stringResource(R.string.import_))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/** 删除单把密钥的确认框; 删除动作由调用方执行 (只有真正成功才提示)。 */
@Composable
internal fun DeleteKeyDialog(
    alias: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.key_delete_title)) },
        text = {
            Text(
                stringResource(
                    R.string.key_delete_msg,
                    alias,
                ),
            )
        },
        confirmButton = {
            val guard = rememberClickGuard()
            Button(
                onClick = {
                    guard { onConfirm(alias) }
                },
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
            ) {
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

/** 清空全部密钥的确认框; 删除动作由调用方执行 (只有真正成功才提示)。 */
@Composable
internal fun ClearAllKeysDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.key_clear_all_title)) },
        text = { Text(stringResource(R.string.key_clear_all_msg)) },
        confirmButton = {
            val guard = rememberClickGuard()
            Button(
                onClick = {
                    guard { onConfirm() }
                },
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
            ) {
                Text(stringResource(R.string.clear))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
