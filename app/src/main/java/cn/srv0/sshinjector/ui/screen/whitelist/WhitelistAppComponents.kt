package cn.srv0.sshinjector.ui.screen.whitelist

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST

/** 顶部状态横幅: 模式不匹配 / 名单为空时转为警示色, 不匹配时给出去设置的入口。 */
@Composable
internal fun WhitelistBanner(
    dnsMode: Int,
    enabledPackages: Set<String>,
    onNavigateToSettings: () -> Unit,
) {
    val mismatch = dnsMode != DNS_MODE_WHITELIST
    val emptyList = enabledPackages.isEmpty()
    val bannerColor =
        if (mismatch || emptyList) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        }
    val bannerContent =
        if (mismatch || emptyList) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .background(bannerColor, RoundedCornerShape(8.dp))
                .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (mismatch || emptyList) Icons.Default.Warning else Icons.Default.Lock,
                contentDescription = null,
                tint = bannerContent,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text =
                    stringResource(
                        when {
                            mismatch -> R.string.whitelist_mode_mismatch
                            emptyList -> R.string.whitelist_mode_empty
                            else -> R.string.whitelist_banner
                        },
                    ),
                fontSize = 15.sp,
                color = bannerContent,
                modifier = Modifier.weight(1f),
            )
            if (mismatch) {
                TextButton(onClick = onNavigateToSettings) {
                    Text(
                        text = stringResource(R.string.whitelist_go_settings),
                        fontSize = 13.sp,
                        color = bannerContent,
                    )
                }
            }
        }
    }
}

/** 三个滤器 chip (全部 / 已选 / 系统), 每个 chip 显示切过去会看到的行数。 */
@Composable
internal fun WhitelistFilterRow(
    filterMode: Int,
    filterCounts: WhitelistFilterCounts,
    onFilterModeChange: (Int) -> Unit,
) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = filterMode == WHITELIST_FILTER_ALL,
                onClick = { onFilterModeChange(WHITELIST_FILTER_ALL) },
                label = {
                    Text(
                        stringResource(
                            R.string.whitelist_filter_all,
                            filterCounts.all,
                        ),
                    )
                },
                modifier = Modifier.weight(1f),
            )
            FilterChip(
                selected = filterMode == WHITELIST_FILTER_SELECTED,
                onClick = { onFilterModeChange(WHITELIST_FILTER_SELECTED) },
                label = {
                    Text(
                        stringResource(
                            R.string.whitelist_filter_selected,
                            filterCounts.selected,
                        ),
                    )
                },
                modifier = Modifier.weight(1f),
            )
            FilterChip(
                selected = filterMode == WHITELIST_FILTER_SYSTEM,
                onClick = { onFilterModeChange(WHITELIST_FILTER_SYSTEM) },
                label = {
                    Text(
                        stringResource(
                            R.string.whitelist_filter_system,
                            filterCounts.system,
                        ),
                    )
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 最近一次扫描失败时的提示行 (列表仍显示缓存内容)。 */
@Composable
internal fun WhitelistLoadFailedRow(onRetry: () -> Unit) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.errorContainer)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.whitelist_load_failed),
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onErrorContainer,
            fontSize = 13.sp,
        )
        TextButton(onClick = onRetry) {
            Text(stringResource(R.string.wizard_retry))
        }
    }
}

/** 列表主体: 加载中 / 无结果 / 应用行。 */
@Composable
internal fun WhitelistAppList(
    loaded: Boolean,
    apps: List<InstalledApp>,
    enabledPackages: Set<String>,
    onToggle: (InstalledApp, Boolean) -> Unit,
    onClearSearch: () -> Unit,
) {
    if (!loaded) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(R.string.whitelist_loading),
                fontSize = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else if (apps.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    stringResource(R.string.whitelist_no_results),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onClearSearch) {
                    Text(stringResource(R.string.whitelist_clear_search))
                }
            }
        }
    } else {
        LazyColumn(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(apps, key = { it.packageName }) { app ->
                AppListItem(
                    app = app,
                    isEnabled = app.packageName in enabledPackages,
                    onToggle = { _, enabled ->
                        onToggle(app, enabled)
                    },
                )
            }
        }
    }
}

@Composable
fun AppListItem(
    app: InstalledApp,
    isEnabled: Boolean,
    onToggle: (String, Boolean) -> Unit,
) {
    // 命中缓存时直接以缓存位图作为初始值, 避免滚动回看时先闪一下首字母占位。
    val iconBitmap = rememberWhitelistAppIcon(app.packageName)

    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 0.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        colors =
            CardDefaults.cardColors(
                containerColor =
                    if (isEnabled) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
            ),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIconThumb(icon = iconBitmap, appName = app.name)

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = app.name,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color =
                            if (isEnabled) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                    )
                    if (app.isSystem) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text =
                                stringResource(
                                    R.string.whitelist_system_tag,
                                ),
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                Text(
                    text = app.packageName,
                    fontSize = 12.sp,
                    color =
                        if (isEnabled) {
                            MaterialTheme.colorScheme.onPrimaryContainer.copy(
                                alpha = 0.7f,
                            )
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
            }

            Switch(
                checked = isEnabled,
                onCheckedChange = { enabled ->
                    onToggle(app.packageName, enabled)
                },
                colors =
                    SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.primary,
                        checkedTrackColor =
                            MaterialTheme
                                .colorScheme.primaryContainer,
                    ),
            )
        }
    }
}

/** 48.dp 图标框: 有位图就画图标, 否则回退应用名首字母。 */
@Composable
private fun AppIconThumb(
    icon: ImageBitmap?,
    appName: String,
) {
    Box(
        modifier =
            Modifier
                .size(48.dp)
                .background(
                    MaterialTheme.colorScheme.surfaceVariant,
                    RoundedCornerShape(12.dp),
                ).clip(RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = appName,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else {
            Text(
                // 应用标签可能为空: first() 会抛 NoSuchElementException 直接崩列表
                text = appName.firstOrNull()?.uppercase() ?: "?",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
