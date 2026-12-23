package cn.srv0.sshinjector.ui.screen.whitelist

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** 图标显示尺寸 (dp)。与行内 48.dp 方框保持一致。 */
private const val ICON_TARGET_DP = 48

/** 极小/极大密度下的目标像素边界, 防止缓存条目过大或位图过小。 */
private const val ICON_MIN_PX = 48
private const val ICON_MAX_PX = 192

/** 图标缓存容量 (KB)。约可容纳 50~200 个缩放后的图标, 滚动时不重复解码。 */
private const val ICON_CACHE_KB = 8 * 1024

/**
 * 按显示尺寸加载应用图标 (带进程内缓存)。
 *
 * 图标只在 48.dp 的方框里显示, 按密度换算成像素后直接绘制到目标尺寸, 绝不再按 adaptive icon
 * 的 intrinsic 尺寸 (可达 512x512 ≈ 1MB) 分配位图。频繁滚动时 LazyColumn 会反复销毁/重建行,
 * 因此位图按 (包名, 目标像素) 进小缓存复用; 命中缓存时直接以缓存位图作为初始值, 避免滚动
 * 回看时先闪一下首字母占位。
 */
@Composable
internal fun rememberWhitelistAppIcon(packageName: String): ImageBitmap? {
    val context = LocalContext.current
    val iconSizePx =
        with(LocalDensity.current) {
            ICON_TARGET_DP.dp.roundToPx().coerceIn(ICON_MIN_PX, ICON_MAX_PX)
        }
    val initialIcon =
        remember(packageName, iconSizePx) {
            AppIconCache.get(iconCacheKey(packageName, iconSizePx))
        }
    val iconBitmap by produceState<ImageBitmap?>(
        initialIcon,
        packageName,
        iconSizePx,
    ) {
        value = loadWhitelistAppIcon(context, packageName, iconSizePx)
    }
    return iconBitmap
}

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
