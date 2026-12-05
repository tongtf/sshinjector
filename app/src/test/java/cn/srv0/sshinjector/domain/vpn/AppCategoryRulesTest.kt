package cn.srv0.sshinjector.domain.vpn

import android.content.pm.ApplicationInfo
import cn.srv0.sshinjector.domain.model.AppCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应用分类的纯逻辑 (P1): 内置映射 → 系统标记 → 平台 category → OTHER。
 *
 * 分类错误只会让某个应用拿到错误配额 (不会断路), 但"系统应用被判成普通应用"会把
 * GMS/Play 塞进 5% 的 OTHER 桶 —— 这是必须锁死的用例。
 */
class AppCategoryRulesTest {
    private val rules =
        AppCategoryRules.parseRules(
            """
            # 注释行
            BROWSER com.android.chrome
            VIDEO   com.google.android.youtube
            SOCIAL com.tencent.mm
            broken-line-without-package
            UNKNOWN com.example.unknown
            BROWSER com.example.will-be-overwritten
            VIDEO com.example.will-be-overwritten
            """.trimIndent(),
        )

    @Test
    fun `parser skips malformed lines and applies last-wins`() {
        assertEquals(AppCategory.BROWSER, rules["com.android.chrome"])
        assertEquals(AppCategory.VIDEO, rules["com.google.android.youtube"])
        assertEquals(
            "后出现的同名包覆盖先出现的",
            AppCategory.VIDEO,
            rules["com.example.will-be-overwritten"],
        )
        assertTrue("未知分类行必须被忽略", "com.example.unknown" !in rules)
        assertTrue("缺包名的行必须被忽略", rules.values.none { it == AppCategory.OTHER })
    }

    @Test
    fun `builtin map wins over platform category`() {
        val category =
            AppCategoryRules.classify(
                uid = 10123,
                packages = listOf("com.android.chrome"),
                isSystemApp = false,
                platformCategory = ApplicationInfo.CATEGORY_VIDEO,
                rules = rules,
            )
        assertEquals(AppCategory.BROWSER, category)
    }

    @Test
    fun `builtin table wins over the system flag`() {
        // 内置表优先于 FLAG_SYSTEM/系统 uid: 预装浏览器必须归 BROWSER, 否则表项永远不可达
        assertEquals(
            AppCategory.BROWSER,
            AppCategoryRules.classify(1000, listOf("com.android.chrome"), false, null, rules),
        )
        // 表里没有的系统包 (以及系统 uid) 才落到 SYSTEM 兜底
        assertEquals(
            AppCategory.SYSTEM,
            AppCategoryRules.classify(1000, listOf("com.vendor.unknown"), false, null, rules),
        )
        assertEquals(
            AppCategory.SYSTEM,
            AppCategoryRules.classify(10050, listOf("com.google.android.gms"), isSystemApp = true, null, rules),
        )
    }

    @Test
    fun `platform category is the fallback`() {
        assertEquals(
            AppCategory.VIDEO,
            AppCategoryRules.classify(
                10200,
                listOf("com.unknown.player"),
                false,
                ApplicationInfo.CATEGORY_VIDEO,
                rules,
            ),
        )
        assertEquals(
            AppCategory.SOCIAL,
            AppCategoryRules.classify(
                10201,
                listOf("com.unknown.chat"),
                false,
                ApplicationInfo.CATEGORY_SOCIAL,
                rules,
            ),
        )
        assertEquals(
            AppCategory.OTHER,
            AppCategoryRules.classify(
                10202,
                listOf("com.unknown.tool"),
                false,
                ApplicationInfo.CATEGORY_UNDEFINED,
                rules,
            ),
        )
    }

    @Test
    fun `unknown uid never guesses`() {
        assertEquals(
            "uid 未知时必须归 OTHER (只拿 5% 份额且不硬拒), 不能按包名猜",
            AppCategory.OTHER,
            AppCategoryRules.classify(-1, listOf("com.android.chrome"), false, null, rules),
        )
    }

    @Test
    fun `shared uid takes the first matching package`() {
        assertEquals(
            AppCategory.SOCIAL,
            AppCategoryRules.classify(
                uid = 10300,
                packages = listOf("com.unlisted.a", "com.tencent.mm", "com.android.chrome"),
                isSystemApp = false,
                platformCategory = null,
                rules = rules,
            ),
        )
    }
}
