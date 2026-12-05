package cn.srv0.sshinjector.domain.vpn

import android.content.pm.ApplicationInfo
import cn.srv0.sshinjector.domain.model.AppCategory

/**
 * 应用分类的**纯逻辑**部分 (可 JVM 单测)。
 *
 * 规则来源按确定性从高到低:
 * 1. 内置映射表 (`assets/app_categories.txt`, 每行 `CATEGORY package`, 支持 `#` 注释) —— 覆盖实际流量的大头,
 *    且**必须先于系统标记**: 预装/系统应用 (FLAG_SYSTEM, 如 Chrome、部分厂商浏览器) 也会出现在表里,
 *    若先短路成 [AppCategory.SYSTEM], 这些 BROWSER/DOWNLOAD 条目永远不可达;
 * 2. 系统应用 (uid < 10000 / FLAG_SYSTEM) → [AppCategory.SYSTEM];
 * 3. 开发者声明的 `ApplicationInfo.category` (大量应用是 UNDEFINED, 只作补充);
 * 4. 兜底 [AppCategory.OTHER]。
 *
 * 分类**只决定配额**, 绝不参与路由/协议决策 (与 [AppCategory] 的注释一致)。
 */
object AppCategoryRules {
    /** 与 `Process.FIRST_APPLICATION_UID` 同值; 不引 Android 依赖, 保证纯 JVM 单测。 */
    private const val FIRST_APPLICATION_UID = 10_000

    /**
     * 解析内置映射表。非法行 (未知分类/缺少包名) 直接跳过, 绝不让一条坏数据把整张表作废。
     * 后出现的同名包覆盖先出现的 (便于追加修正)。
     */
    fun parseRules(text: String): Map<String, AppCategory> {
        val out = HashMap<String, AppCategory>()
        text.lineSequence().forEach { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEach
            val parts = line.split(' ', '\t').filter { it.isNotBlank() }
            if (parts.size < 2) return@forEach
            val category = AppCategory.fromName(parts[0].uppercase())
            if (category == AppCategory.OTHER) return@forEach
            val pkg = parts[1].trim()
            if (pkg.isEmpty()) return@forEach
            out[pkg] = category
        }
        return out
    }

    /**
     * @param uid 应用 uid (负数 = 未知)
     * @param packages 该 uid 下的包名 (共享 uid 可能有多个; 取第一个命中的规则)
     * @param isSystemApp FLAG_SYSTEM 或 uid < FIRST_APPLICATION_UID
     * @param platformCategory `ApplicationInfo.category` (API 26+), 未知传 null
     */
    fun classify(
        uid: Int,
        packages: List<String>,
        isSystemApp: Boolean,
        platformCategory: Int?,
        rules: Map<String, AppCategory>,
    ): AppCategory {
        // uid 未知时不猜: 归 OTHER, 只拿 5% 份额且不硬拒 (见 ResourceArbiter)
        if (uid < 0) return AppCategory.OTHER
        // 内置表优先: 预装应用同样在表里 (Chrome/YouTube/厂商浏览器), 先按系统标记短路会让
        // 这些条目永远不可达 —— "系统" 只是兜底, 不是覆盖规则。
        packages.firstNotNullOfOrNull { rules[it] }?.let { return it }
        if (isSystemApp || uid < FIRST_APPLICATION_UID) return AppCategory.SYSTEM
        return when (platformCategory) {
            ApplicationInfo.CATEGORY_VIDEO, ApplicationInfo.CATEGORY_AUDIO -> AppCategory.VIDEO
            ApplicationInfo.CATEGORY_SOCIAL -> AppCategory.SOCIAL
            ApplicationInfo.CATEGORY_NEWS, ApplicationInfo.CATEGORY_PRODUCTIVITY -> AppCategory.BROWSER
            else -> AppCategory.OTHER
        }
    }
}
