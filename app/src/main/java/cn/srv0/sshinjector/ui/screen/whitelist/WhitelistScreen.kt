package cn.srv0.sshinjector.ui.screen.whitelist

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.LruCache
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.ui.component.BackNavIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhitelistScreen(
    onNavigateBack: () -> Unit,
    onNavigateToSettings: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: WhitelistViewModel = hiltViewModel(),
) {
    var searchQuery by remember { mutableStateOf("") }
    var isSearchActive by remember { mutableStateOf(false) }
    var hideSystemApps by remember { mutableStateOf(true) }
    var filterMode by remember { mutableIntStateOf(WHITELIST_FILTER_ALL) }

    val enabledPackages by viewModel.enabledPackages.collectAsState()
    val dnsMode by viewModel.dnsMode.collectAsState()
    val allApps by viewModel.cachedApps.collectAsState()
    val loaded by viewModel.appsLoaded.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val loadFailed by viewModel.loadFailed.collectAsState()

    // 初始加载与"从系统设置/安装器返回"共用这一条路径: `loadApps` 只在 ViewModel 内起协程,
    // 真正的 PackageManager 全量扫描由 InstalledAppsSource 切到 Dispatchers.IO —— 主线程
    // 不再有任何扫描。清单已声明 QUERY_ALL_PACKAGES, 旧的主线程权限探测/权限页不可达, 已删除。
    LifecycleResumeEffect(Unit) {
        viewModel.loadApps()
        onPauseOrDispose {}
    }

    val filteredApps by remember(
        allApps,
        searchQuery,
        hideSystemApps,
        filterMode,
        enabledPackages,
    ) {
        derivedStateOf {
            filterWhitelistApps(
                allApps = allApps,
                searchQuery = searchQuery,
                hideSystemApps = hideSystemApps,
                filterMode = filterMode,
                enabledPackages = enabledPackages,
            )
        }
    }

    // 三个 chip 的计数口径见 countWhitelistFilters: 每个 chip 显示「切到那一页会看到多少行」。
    // 旧实现取当前页的 filteredApps.size, 「已选」页会把「全部」显示成已选数, 默认
    // hideSystemApps=true 下「系统」恒为 0 —— 计数与页面内容不一致。
    val filterCounts by remember(allApps, searchQuery, hideSystemApps, enabledPackages) {
        derivedStateOf {
            countWhitelistFilters(allApps, searchQuery, hideSystemApps, enabledPackages)
        }
    }

    // T-13: 全选状态由当前过滤集派生 (不再是一个永不消费的本地布尔)
    val allSelected = areAllSelected(filteredApps, enabledPackages)

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    if (!isSearchActive) {
                        Text(stringResource(R.string.whitelist_title))
                    } else {
                        TextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                Text(
                                    stringResource(
                                        R.string.whitelist_search_hint,
                                    ),
                                )
                            },
                            singleLine = true,
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription =
                                        stringResource(
                                            R.string.search,
                                        ),
                                )
                            },
                            trailingIcon = {
                                IconButton(onClick = {
                                    searchQuery = ""
                                    isSearchActive = false
                                }) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription =
                                            stringResource(
                                                R.string.close,
                                            ),
                                    )
                                }
                            },
                        )
                    }
                },
                navigationIcon = {
                    BackNavIcon(onNavigateBack)
                },
                actions = {
                    if (!isSearchActive) {
                        IconButton(onClick = { isSearchActive = true }) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription =
                                    stringResource(
                                        R.string.whitelist_search,
                                    ),
                            )
                        }
                    }
                    IconButton(
                        onClick = { viewModel.refreshApps() },
                        enabled = !isLoading,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription =
                                stringResource(
                                    R.string.whitelist_refresh,
                                ),
                        )
                    }
                    IconButton(onClick = {
                        hideSystemApps = !hideSystemApps
                    }) {
                        Text(
                            text =
                                if (hideSystemApps) {
                                    stringResource(R.string.whitelist_show_system)
                                } else {
                                    stringResource(R.string.whitelist_hide_system)
                                },
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(onClick = {
                        viewModel.setPackagesEnabled(filteredApps, enabled = !allSelected)
                    }) {
                        Icon(
                            imageVector =
                                if (allSelected) {
                                    Icons.Default.Check
                                } else {
                                    Icons.Default.Done
                                },
                            contentDescription =
                                if (allSelected) {
                                    stringResource(R.string.whitelist_deselect_all)
                                } else {
                                    stringResource(R.string.whitelist_select_all)
                                },
                        )
                    }
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
            )
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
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
                        onClick = { filterMode = WHITELIST_FILTER_ALL },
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
                        onClick = { filterMode = WHITELIST_FILTER_SELECTED },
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
                        onClick = { filterMode = WHITELIST_FILTER_SYSTEM },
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

            if (loadFailed) {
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
                    TextButton(onClick = { viewModel.refreshApps() }) {
                        Text(stringResource(R.string.wizard_retry))
                    }
                }
            }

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
            } else if (filteredApps.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            stringResource(R.string.whitelist_no_results),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = {
                            searchQuery = ""
                            isSearchActive = false
                        }) {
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
                    items(filteredApps, key = { it.packageName }) { app ->
                        AppListItem(
                            app = app,
                            isEnabled = app.packageName in enabledPackages,
                            onToggle = { pkg, enabled ->
                                viewModel.togglePackage(
                                    pkg,
                                    app.name,
                                    enabled,
                                )
                            },
                        )
                    }
                }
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
    val context = LocalContext.current
    // 图标只在 48.dp 的方框里显示, 按密度换算成像素后直接绘制到目标尺寸,
    // 绝不再按 adaptive icon 的 intrinsic 尺寸 (可达 512x512 ≈ 1MB) 分配位图。
    // 频繁滚动时 LazyColumn 会反复销毁/重建行, 因此位图按 (包名, 目标像素) 进小缓存复用。
    val iconSizePx =
        with(LocalDensity.current) {
            ICON_TARGET_DP.dp.roundToPx().coerceIn(ICON_MIN_PX, ICON_MAX_PX)
        }
    // 命中缓存时直接以缓存位图作为初始值, 避免滚动回看时先闪一下首字母占位。
    val initialIcon =
        remember(app.packageName, iconSizePx) {
            AppIconCache.get(iconCacheKey(app.packageName, iconSizePx))
        }
    val iconBitmap by produceState<ImageBitmap?>(
        initialIcon,
        app.packageName,
        iconSizePx,
    ) {
        value = loadWhitelistAppIcon(context, app.packageName, iconSizePx)
    }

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
                val bitmap = iconBitmap
                if (bitmap != null) {
                    androidx.compose.foundation.Image(
                        bitmap = bitmap,
                        contentDescription = app.name,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text(
                        // 应用标签可能为空: first() 会抛 NoSuchElementException 直接崩列表
                        text = app.name.firstOrNull()?.uppercase() ?: "?",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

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

/** 图标显示尺寸 (dp)。与行内 48.dp 方框保持一致。 */
private const val ICON_TARGET_DP = 48

/** 极小/极大密度下的目标像素边界, 防止缓存条目过大或位图过小。 */
private const val ICON_MIN_PX = 48
private const val ICON_MAX_PX = 192

/** 图标缓存容量 (KB)。约可容纳 50~200 个缩放后的图标, 滚动时不重复解码。 */
private const val ICON_CACHE_KB = 8 * 1024

/**
 * 包名 → 已按显示尺寸缩放的图标。
 *
 * [android.util.LruCache] 自身线程安全, 且按位图实际字节数淘汰, 所以不会因为应用数量多
 * 而无限增长。缓存的是缩小后的位图 (≤ 192x192), 单个约 36~147KB —— 而不是 adaptive icon
 * 的 intrinsic 尺寸 (512x512 ≈ 1MB)。缓存失效无需手动处理: 进程重启即可, 图标更新在
 * 下次刷新/重启后生效。
 */
private object AppIconCache {
    private val cache =
        object : LruCache<String, ImageBitmap>(ICON_CACHE_KB) {
            override fun sizeOf(
                key: String,
                value: ImageBitmap,
            ): Int = (value.asAndroidBitmap().allocationByteCount / 1024).coerceAtLeast(1)
        }

    fun get(key: String): ImageBitmap? = cache.get(key)

    fun put(
        key: String,
        value: ImageBitmap,
    ) {
        cache.put(key, value)
    }
}

/**
 * 读取应用图标并直接绘制到 [sizePx] 的目标框内 (保持宽高比)。
 *
 * 旧实现按 `intrinsicWidth/intrinsicHeight` 建位图, 对 adaptive icon 就是 512x512 的
 * ARGB_8888 (≈1MB) —— 一屏只显示 48.dp, 滚动几百个应用会累积几十 MB 并触发 GC 抖动/OOM。
 * 这里先查缓存, 未命中才在 IO 线程解码并缩放; 解码失败返回 null, 由调用方回退首字母。
 */
private suspend fun loadWhitelistAppIcon(
    context: Context,
    packageName: String,
    sizePx: Int,
): ImageBitmap? {
    val cacheKey = iconCacheKey(packageName, sizePx)
    AppIconCache.get(cacheKey)?.let { return it }
    return withContext(Dispatchers.IO) {
        AppIconCache.get(cacheKey) ?: runCatching {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            val srcW = drawable.intrinsicWidth.takeIf { it > 0 } ?: sizePx
            val srcH = drawable.intrinsicHeight.takeIf { it > 0 } ?: sizePx
            val scale = minOf(sizePx.toFloat() / srcW, sizePx.toFloat() / srcH)
            val targetW = (srcW * scale).roundToInt().coerceAtLeast(1)
            val targetH = (srcH * scale).roundToInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, targetW, targetH)
            drawable.draw(Canvas(bitmap))
            bitmap.asImageBitmap()
        }.getOrNull()?.also { AppIconCache.put(cacheKey, it) }
    }
}

private fun iconCacheKey(
    packageName: String,
    sizePx: Int,
): String = "$packageName@$sizePx"
