package cn.srv0.sshinjector.domain.vpn

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import cn.srv0.sshinjector.domain.model.AppCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * [AppCategoryClassifier] 的接线纪律 (N1-07): uid → PackageManager → 资产规则表 → [AppCategoryRules]。
 *
 * 纯决策 (规则优先级/系统兜底/平台 category) 已在 [AppCategoryRulesTest] 锁死,
 * 这里只锁**接线与缓存**:
 * - uid 未知时不查 PackageManager (与纯逻辑同一条短路);
 * - 同一 uid 只解析一次, [AppCategoryClassifier.invalidate] 之后才重查 ——
 *   分类抖动会让同一应用的连接在两个配额之间反复搬家, 表现为"时好时坏";
 * - 规则表从 assets 只读一次 (lazy), 读失败退化成"只剩系统兜底";
 * - PackageManager 抛异常只归 OTHER, 绝不冒到 accept 路径。
 */
class AppCategoryClassifierTest {
    @Test
    fun `negative uid is OTHER and never queries the PackageManager`() {
        val pm = mock<PackageManager>()

        assertEquals(AppCategory.OTHER, classifier(pm).classify(-1))

        verify(pm, never()).getPackagesForUid(anyInt())
        verify(pm, never()).getApplicationInfo(any(), anyInt())
    }

    @Test
    fun `asset rule table is loaded once and applied through PackageManager lookups`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10123)).thenReturn(arrayOf("com.example.browser"))
        whenever(pm.getPackagesForUid(10124)).thenReturn(arrayOf("com.example.player"))
        whenever(pm.getApplicationInfo(any(), anyInt())).thenReturn(mock<ApplicationInfo>())
        val assets = assetsWith(RULES_TEXT)
        val classifier = classifier(pm, assets)

        assertEquals(
            "分类器必须与纯逻辑同口径 (不手抄分类)",
            expected(10123, listOf("com.example.browser")),
            classifier.classify(10123),
        )
        assertEquals(
            expected(10124, listOf("com.example.player")),
            classifier.classify(10124),
        )
        verify(assets, times(1)).open(ASSET_NAME)
    }

    @Test
    fun `classification is cached per uid until invalidate`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10086))
            .thenReturn(arrayOf("com.example.browser"), arrayOf("com.example.player"))
        whenever(pm.getApplicationInfo(any(), anyInt())).thenReturn(mock<ApplicationInfo>())
        val classifier = classifier(pm)

        val first = classifier.classify(10086)
        assertEquals(expected(10086, listOf("com.example.browser")), first)
        assertEquals("缓存命中: 同一 uid 不再问 PackageManager", first, classifier.classify(10086))
        verify(pm, times(1)).getPackagesForUid(10086)

        classifier.invalidate()

        val second = classifier.classify(10086)
        assertEquals("invalidate 后必须重新解析", expected(10086, listOf("com.example.player")), second)
        assertNotEquals("用户改分类后结果必须真的变化", first, second)
        verify(pm, times(2)).getPackagesForUid(10086)
    }

    @Test
    fun `unknown package falls back to OTHER`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10200)).thenReturn(arrayOf("com.example.unknown"))
        whenever(pm.getApplicationInfo("com.example.unknown", 0)).thenReturn(mock<ApplicationInfo>())

        assertEquals(AppCategory.OTHER, classifier(pm).classify(10200))

        verify(pm).getApplicationInfo("com.example.unknown", 0)
    }

    @Test
    fun `system uid without packages is SYSTEM`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(1000)).thenReturn(null)

        assertEquals(AppCategory.SYSTEM, classifier(pm).classify(1000))
    }

    @Test
    fun `package lookup failure degrades to OTHER and stays cached`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10300)).thenThrow(SecurityException("denied"))

        val classifier = classifier(pm)
        assertEquals(AppCategory.OTHER, classifier.classify(10300))
        assertEquals(
            "失败结果同样按 uid 缓存, 不重复打平台",
            AppCategory.OTHER,
            classifier.classify(10300),
        )
        verify(pm, times(1)).getPackagesForUid(10300)
    }

    @Test
    fun `package uninstalled during lookup stays OTHER`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10400)).thenReturn(arrayOf("com.example.gone"))
        whenever(pm.getApplicationInfo("com.example.gone", 0))
            .thenThrow(PackageManager.NameNotFoundException("com.example.gone"))

        assertEquals(AppCategory.OTHER, classifier(pm).classify(10400))
    }

    @Test
    fun `missing asset rule table falls back to system heuristics only`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10500)).thenReturn(arrayOf("com.example.browser"))
        whenever(pm.getApplicationInfo("com.example.browser", 0)).thenReturn(mock<ApplicationInfo>())
        whenever(pm.getPackagesForUid(1000)).thenReturn(null)
        val classifier = classifier(pm, assetsWith(null))

        assertEquals(
            "规则表读不到时内置表不得命中 (只剩系统/平台兜底)",
            AppCategory.OTHER,
            classifier.classify(10500),
        )
        assertEquals(AppCategory.SYSTEM, classifier.classify(1000))
    }

    // ---- helpers (本文件私有: 不新建共享夹具) ----

    /** 照 [AppCategoryClassifier] 的读法提供 assets; `rules == null` 模拟资产缺失。 */
    private fun assetsWith(rules: String?): AssetManager {
        val assets = mock<AssetManager>()
        if (rules == null) {
            whenever(assets.open(ASSET_NAME)).thenThrow(IOException("app_categories.txt missing"))
        } else {
            whenever(assets.open(ASSET_NAME)).thenReturn(ByteArrayInputStream(rules.toByteArray()))
        }
        return assets
    }

    private fun classifier(
        pm: PackageManager,
        assets: AssetManager = assetsWith(RULES_TEXT),
    ): AppCategoryClassifier {
        val context = mock<Context>()
        whenever(context.packageManager).thenReturn(pm)
        whenever(context.assets).thenReturn(assets)
        return AppCategoryClassifier(context)
    }

    /**
     * 期望值由纯逻辑算出, 不手抄分类: 分类器的职责只是把平台事实喂给 [AppCategoryRules]。
     * `mock<ApplicationInfo>()` 的 flags/category 默认 0 (= 非系统 / CATEGORY_UNDEFINED)。
     */
    private fun expected(
        uid: Int,
        packages: List<String>,
    ): AppCategory =
        AppCategoryRules.classify(
            uid = uid,
            packages = packages,
            isSystemApp = false,
            platformCategory = ApplicationInfo.CATEGORY_UNDEFINED,
            rules = AppCategoryRules.parseRules(RULES_TEXT),
        )

    private companion object {
        const val ASSET_NAME = "app_categories.txt"

        val RULES_TEXT =
            """
            # 测试用规则表 (与生产 assets 同格式)
            BROWSER com.example.browser
            VIDEO com.example.player
            SOCIAL com.example.chat
            """.trimIndent()
    }
}
