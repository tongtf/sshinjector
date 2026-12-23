package cn.srv0.sshinjector.ui.screen.dashboard

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.ui.theme.extendedColors
import cn.srv0.sshinjector.ui.viewmodel.MainViewModel

@Composable
internal fun ratioLevelColor(level: MainViewModel.RatioLevel): Color {
    val colors = MaterialTheme.extendedColors
    return when (level) {
        MainViewModel.RatioLevel.OK -> colors.statusOk
        MainViewModel.RatioLevel.WARNING -> colors.statusWarning
        MainViewModel.RatioLevel.BAD -> colors.statusError
    }
}

/** 内存档位分母: 50MB 满档 (与 CPU 的 10% 满档同口径, 见 [MainViewModel.ratioLevel])。 */
private const val MEMORY_RATIO_DIVISOR_MB = 50f

/**
 * 内存占用文本 → 颜色档位。
 *
 * 曾经外层只判 `contains(" MB")`、内层判 `contains(" GB")` —— 内层永远为假, 于是任何 ≥1GB 的
 * 堆都被当成 0MB 恒显绿色。这里统一先换算成 MB 再比较; 解析不出来 (`-` / 空) 给 OK,
 * 不把"没读到"报成故障色。
 */
internal fun memoryColorLevel(text: String): MainViewModel.RatioLevel {
    val mb = memoryUsageMb(text) ?: return MainViewModel.RatioLevel.OK
    return MainViewModel.ratioLevel(mb / MEMORY_RATIO_DIVISOR_MB)
}

/** `"12.3 MB"` / `"1.5 GB"` (见 [MainViewModel.formatMemorySize]) → MB; 其它形态返回 null。 */
private fun memoryUsageMb(text: String): Float? {
    val trimmed = text.trim()
    val mb =
        when {
            trimmed.endsWith("MB") -> trimmed.removeSuffix("MB").trim().toFloatOrNull()
            trimmed.endsWith("GB") ->
                trimmed
                    .removeSuffix("GB")
                    .trim()
                    .toFloatOrNull()
                    ?.times(1024f)
            else -> null
        } ?: return null
    return mb.takeIf { it >= 0f }
}

@Composable
internal fun dnsModeColors(dnsMode: Int): Pair<Color, Color> {
    val colors = MaterialTheme.extendedColors
    // 按机器可读的模式值 (DnsTransportPolicy 的 0..3) 配色。
    // 旧实现拿"文案"反查, 切语言/改文案后配色会静默失效; 文案本身仍由 state.dnsMode 渲染。
    return when (dnsMode) {
        DNS_MODE_REMOTE -> colors.dnsRemoteProxy to Color.White
        DNS_MODE_SYSTEM -> colors.dnsLocalDirect to Color.White
        DNS_MODE_WHITELIST -> colors.dnsWhitelist to Color.White
        DNS_MODE_DOMAIN_SPLIT -> colors.dnsDomainSplit to Color.White
        else ->
            MaterialTheme.colorScheme.surfaceVariant to
                MaterialTheme.colorScheme.onSurface
    }
}
