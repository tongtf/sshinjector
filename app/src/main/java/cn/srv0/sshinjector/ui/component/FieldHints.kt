package cn.srv0.sshinjector.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.ui.viewmodel.HintSettingsViewModel

/**
 * 输入框常驻说明是否显示。
 *
 * 熟手可在「设置 → 显示输入提示」一键关闭; 错误提示**不受影响** (永远显示)。
 * 每个页面独立取同一份 DataStore Flow, 不需要改造各页 ViewModel。
 */
@Composable
fun rememberFieldHintsEnabled(): Boolean {
    val viewModel: HintSettingsViewModel = hiltViewModel()
    return viewModel.enabled.collectAsState().value
}
