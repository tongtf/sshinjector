package cn.srv0.sshinjector.ui.component

import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation

/**
 * 首次主机密钥信任确认 (TOFU → 显式信任)。
 *
 * **完全无状态**: 只渲染 [presentation] 并把用户的选择交给调用方。调用方拥有:
 * - 持久化 —— 本组件不写 known_hosts/DB, 只在 [onDecision] 里交出一个布尔决定;
 * - 120s 等待门 —— 超时/无 UI/断开取消都由门负责, 对话框本身不设定时器;
 * - 返回键/点击外部 = 取消 (fail closed): [onDismiss] 必须按「拒绝」处理, 不是「稍后再说」。
 *
 * 回调语义:
 * - [onDecision]`(true)` = 用户核对指纹后点了「信任并继续」;
 * - [onDecision]`(false)` = 用户点了「取消」, 显式拒绝;
 * - [onDismiss] = 系统返回键/点击对话框外部, 调用方同样必须按拒绝处理。
 *
 * 指纹用等宽字体并包在 [SelectionContainer] 里, 方便与服务器上
 * `ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub` 的输出逐字符比对/复制。
 */
@Composable
fun HostKeyTrustDialog(
    presentation: HostKeyPresentation,
    onDecision: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.host_key_trust_title)) },
        text = {
            // AlertDialog 是独立窗口, 不继承 Activity 的 FLAG_SECURE (窗口标志是 per-window 的):
            // 指纹是带外核对的主机身份依据, 必须不可被系统截屏/录屏/最近任务缩略图捕获。
            // 必须在这个对话框的内容里取 LocalView, 外层拿到的是 Activity 的视图 (parent 不是对话框窗口)。
            val view = LocalView.current
            DisposableEffect(Unit) {
                (view.parent as? DialogWindowProvider)
                    ?.window
                    ?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                onDispose {
                    // 窗口归本对话框所有并随其销毁, 不存在复用, 无需清除标志。
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        R.string.host_key_trust_host,
                        presentation.host,
                        presentation.port,
                    ),
                )
                Text(stringResource(R.string.host_key_trust_key_type, presentation.keyType))
                Text(
                    stringResource(R.string.host_key_trust_fingerprint_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectionContainer {
                    Text(
                        presentation.fingerprintSha256,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Text(
                    stringResource(R.string.host_key_trust_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onDecision(true) }) {
                Text(stringResource(R.string.host_key_trust_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = { onDecision(false) }) {
                Text(stringResource(R.string.host_key_trust_cancel))
            }
        },
    )
}
