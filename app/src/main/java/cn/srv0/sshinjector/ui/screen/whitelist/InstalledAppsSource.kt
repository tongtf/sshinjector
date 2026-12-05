package cn.srv0.sshinjector.ui.screen.whitelist

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 已安装应用来源 (白名单页与多出口应用选择器共用)。
 *
 * 抽出来的原因: 两次 `PackageManager.getInstalledApplications` 各有 5 分钟缓存时, 两个页面会
 * 各持一份快照 —— 用户在白名单页刚装的 app, 到多出口选择器里就找不到 (或反之)。
 * 单例 + 单缓存保证两处看到的是同一份设备事实。
 *
 * 缓存 5 分钟: 拉全量应用列表在低端机上约 200~500ms, 每次进页面都刷会明显卡顿;
 * 而 5 分钟内装上/卸掉应用属于罕见场景, 需要时用户可显式刷新 ([load] 传 `forceRefresh`)。
 *
 * 并发纪律: 两个页面可能同时进来 —— 缓存读取与全量扫描都由 [mutex] 串行化 (单飞),
 * 后到的调用方等前一次扫完直接复用结果, 不会出现"旧列表 + 新时间戳"的拼接。
 * 是否已加载由独立的 [loaded] 标记, **不能用 `cached.isNotEmpty()`** —— 设备上真的一个
 * 应用都查不到时那是合法空结果, 否则每次调用都会重扫。
 */
@Singleton
class InstalledAppsSource
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        private val mutex = Mutex()

        /** 以下三个字段只在 [mutex] 内读写 (单飞闸保证跨页面的可见性)。 */
        private var cached: List<InstalledApp> = emptyList()

        private var loadedAt: Long = 0L

        private var loaded: Boolean = false

        suspend fun load(forceRefresh: Boolean = false): List<InstalledApp> =
            mutex.withLock {
                val now = System.currentTimeMillis()
                if (!forceRefresh && loaded && now - loadedAt < CACHE_VALIDITY_MS) {
                    return@withLock cached
                }
                val apps =
                    withContext(Dispatchers.IO) {
                        val pm = context.packageManager
                        val flags = PackageManager.ApplicationInfoFlags.of(0)
                        pm
                            .getInstalledApplications(flags)
                            .map { info ->
                                InstalledApp(
                                    packageName = info.packageName,
                                    name = pm.getApplicationLabel(info).toString(),
                                    isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                                    uid = info.uid,
                                )
                            }.sortedBy { it.name.lowercase() }
                    }
                cached = apps
                loadedAt = System.currentTimeMillis()
                loaded = true
                apps
            }

        companion object {
            private const val CACHE_VALIDITY_MS = 5 * 60 * 1000L
        }
    }
