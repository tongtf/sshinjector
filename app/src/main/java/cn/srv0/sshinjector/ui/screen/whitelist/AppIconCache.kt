package cn.srv0.sshinjector.ui.screen.whitelist

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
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
import cn.srv0.sshinjector.ui.component.SingleFlightLruCache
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
 * 按显示尺寸加载应用图标 (带进程内缓存 + 同 key 单飞)。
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
    val cacheKey = iconCacheKey(packageName, iconSizePx)
    val initialIcon =
        remember(cacheKey) {
            AppIconCache.get(cacheKey)
        }
    val iconBitmap by produceState<ImageBitmap?>(
        initialIcon,
        cacheKey,
    ) {
        value =
            AppIconCache.getOrLoad(cacheKey) {
                // 解码/缩放是 Android 位图操作, 留在 IO 线程; 缓存与单飞逻辑本身是纯 JVM 的。
                withContext(Dispatchers.IO) {
                    decodeWhitelistAppIcon(context, packageName, iconSizePx)
                }
            }
    }
    return iconBitmap
}

/**
 * 包名 → 已按显示尺寸缩放的图标。
 *
 * LRU + 按 key 单飞由 [SingleFlightLruCache] 提供 (纯 JVM 可测): 同一包名的并发请求只解码
 * 一次, 容量按缩放后位图的实际字节数 (KB) 淘汰, 所以不会因为应用数量多而无限增长。缓存的是
 * 缩小后的位图 (≤ 192x192, 单个约 36~147KB) 而不是 adaptive icon 的 intrinsic 尺寸
 * (512x512 ≈ 1MB)。缓存失效无需手动处理: 进程重启即可, 图标更新在下次刷新/重启后生效。
 */
private object AppIconCache {
    private val cache =
        SingleFlightLruCache<String, ImageBitmap>(
            maxWeight = ICON_CACHE_KB,
            sizeOf = { _, value -> (value.asAndroidBitmap().allocationByteCount / 1024).coerceAtLeast(1) },
        )

    fun get(key: String): ImageBitmap? = cache.get(key)

    suspend fun getOrLoad(
        key: String,
        loader: suspend () -> ImageBitmap?,
    ): ImageBitmap? = cache.getOrLoad(key, loader)
}

/**
 * 读取应用图标并直接绘制到 [sizePx] 的目标框内 (保持宽高比)。
 *
 * 旧实现按 `intrinsicWidth/intrinsicHeight` 建位图, 对 adaptive icon 就是 512x512 的
 * ARGB_8888 (≈1MB) —— 一屏只显示 48.dp, 滚动几百个应用会累积几十 MB 并触发 GC 抖动/OOM。
 * 解码失败返回 null, 由调用方回退首字母。
 */
private fun decodeWhitelistAppIcon(
    context: Context,
    packageName: String,
    sizePx: Int,
): ImageBitmap? =
    runCatching {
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
    }.getOrNull()

/**
 * 图标缓存键 = 包名 + '@' + 目标像素。
 *
 * 纯函数: 只做字符串拼接, 不触碰任何 Android 类型, 因此可以在 JVM 单测里直接调用。
 * internal 仅为测试可见 (AppIconCacheKeyTest), 不是模块对外 API。
 */
internal fun iconCacheKey(
    packageName: String,
    sizePx: Int,
): String = "$packageName@$sizePx"
