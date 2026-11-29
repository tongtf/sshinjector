package cn.srv0.sshinjector.domain.vpn

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import android.util.Log
import cn.srv0.sshinjector.domain.model.AppCategory
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 应用分类器 (P1): 按 uid 查包名 → 内置映射/系统标记/平台 category → [AppCategory]。
 *
 * 结果**按 uid 缓存** (分类一旦定下, 会话内不再变): 分类抖动会让同一应用的连接在两个配额之间
 * 反复搬家, 表现为"时好时坏"。用户改分类时调 [invalidate]。
 *
 * 所有 Android 调用都在**调用线程**上完成 (只在 accept 时调用, 频率 = 连接数);
 * `PackageManager` 查询有系统级缓存, 不加锁。
 */
@Singleton
class AppCategoryClassifier
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        private val cache = ConcurrentHashMap<Int, AppCategory>()

        private val rules: Map<String, AppCategory> by lazy { loadRules() }

        fun classify(uid: Int): AppCategory {
            if (uid < 0) return AppCategory.OTHER
            cache[uid]?.let { return it }
            val category = compute(uid)
            cache[uid] = category
            return category
        }

        fun invalidate() {
            cache.clear()
        }

        private fun compute(uid: Int): AppCategory {
            val pm = context.packageManager
            val packages =
                try {
                    pm.getPackagesForUid(uid)?.toList().orEmpty()
                } catch (_: Exception) {
                    emptyList()
                }
            var isSystem = uid < Process.FIRST_APPLICATION_UID
            var platformCategory: Int? = null
            if (packages.isNotEmpty()) {
                try {
                    @Suppress("DEPRECATION")
                    val info: ApplicationInfo = pm.getApplicationInfo(packages.first(), 0)
                    isSystem = isSystem || (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    platformCategory = info.category
                } catch (_: PackageManager.NameNotFoundException) {
                    // 包已被卸载/不可见: 保持未知, 归 OTHER
                } catch (_: Exception) {
                }
            }
            val result = AppCategoryRules.classify(uid, packages, isSystem, platformCategory, rules)
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                Log.d(TAG, "uid=$uid pkgs=$packages → $result")
            }
            return result
        }

        private fun loadRules(): Map<String, AppCategory> =
            try {
                val text =
                    context.assets
                        .open(ASSET_NAME)
                        .bufferedReader()
                        .use { it.readText() }
                AppCategoryRules.parseRules(text)
            } catch (e: Exception) {
                Log.w(TAG, "app_categories.txt 加载失败: ${e.message}")
                emptyMap()
            }

        private companion object {
            const val TAG = "AppCategory"
            const val ASSET_NAME = "app_categories.txt"
        }
    }
