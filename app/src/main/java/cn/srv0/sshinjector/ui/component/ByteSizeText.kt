package cn.srv0.sshinjector.ui.component

import java.util.Locale

/**
 * 字节数 → 人读文本的**唯一实现** (UI 层)。
 *
 * 三处旧实现合并而来: `MainViewModel.formatBytes` / `MainViewModel.formatMemorySize` /
 * `ResourceProfileComponents` 的 private `formatBytes`。精度是**调用方契约**的一部分,
 * 不是实现细节:
 * - [formatBytes]: 负数 `-`, <1KB 整数 `B`, KB 由 [kbDecimals] 决定 (默认 1), MB 1 位, GB 2 位。
 * - [formatMemorySize]: 负数 `-`, <1GB 用 1 位小数 MB, 否则 1 位小数 GB (进程内存档位用)。
 *
 * 全程 `Locale.ROOT` —— 否则德语/法语等 locale 会把小数点渲染成逗号, 下游
 * `DashboardColors.memoryUsageMb` 这类字符串解析会静默失效。
 */
internal fun formatBytes(
    bytes: Long,
    kbDecimals: Int = 1,
): String =
    when {
        bytes < 0 -> "-"
        bytes < 1024 -> "$bytes B"
        bytes < 1024L * 1024 -> String.format(Locale.ROOT, "%.${kbDecimals}f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 ->
            String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

/**
 * 内存档位文本: 负数 `-`, <1GB 1 位小数 MB, 否则 1 位小数 GB。
 * 精度与 [formatBytes] 不同, 别合并。
 */
internal fun formatMemorySize(bytes: Long): String =
    when {
        bytes < 0 -> "-"
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    }
