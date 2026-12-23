package cn.srv0.sshinjector.ui.screen.settings

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * [AppUidLabels] 的展示纪律: 任何一步拿不到名字都必须**退化**而不是崩 —— 它在 Compose 列表里
 * 逐行调用, 抛一次异常就是整页白屏。
 *
 * 退化口径 (实现即文档): 无包 / 共享 uid → `uid N`; 拿不到标签 → **包名** (比 `uid N` 更有信息量);
 * 负 uid 是"无归属"哨兵 → 空串。只有**成功解析出的名字**进缓存, 退化值下一次仍会重查。
 *
 * `MAX_APP_LABELS` 预算**不在这里测**: 它属于展示层的每次刷新预算, 由
 * `DomainStatsViewModel.collectAppLabel` (`DomainStatsPublishing.kt`) 执行, 不在本类内部
 * (AGENTS.md 里"AppUidLabels 带 MAX_APP_LABELS 预算"的描述已过时)。
 */
class AppUidLabelsTest {
    @Test
    fun `unresolvable uid degrades to a machine readable fallback`() {
        // mock Context 的 packageManager 为 null → 解析链每一步都可能失败
        val labels = AppUidLabels(mock())
        assertEquals("拿不到名字时保留机器事实", "uid 12345", labels.label(12345))
        assertEquals("负 uid 是无归属哨兵, 不解析也不伪造名字", "", labels.label(-1))
    }

    @Test
    fun `label is resolved once and then served from the cache`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10086)).thenReturn(arrayOf("com.example.app"))
        whenever(pm.getApplicationInfo("com.example.app", 0)).thenReturn(mock<ApplicationInfo>())
        whenever(pm.getApplicationLabel(any())).thenReturn("示例应用")
        val context = mock<Context>()
        whenever(context.packageManager).thenReturn(pm)

        val labels = AppUidLabels(context)

        assertEquals("示例应用", labels.label(10086))
        assertEquals("缓存命中: 第二次刷新不再问 PackageManager", "示例应用", labels.label(10086))
        verify(pm, times(1)).getPackagesForUid(10086)
        verify(pm, times(1)).getApplicationLabel(any())
    }

    @Test
    fun `uid without packages falls back to the numeric label`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(999)).thenReturn(null)
        val context = mock<Context>()
        whenever(context.packageManager).thenReturn(pm)

        assertEquals("已卸载应用的 uid 不能变成空白", "uid 999", AppUidLabels(context).label(999))
        verify(pm, times(1)).getPackagesForUid(999)
    }

    @Test
    fun `a shared uid with several packages degrades to the numeric label`() {
        // system / 外置存储 / 多包同 uid 没有"一个"应用名: 随便挑一个缓存就是撒谎
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(1000)).thenReturn(arrayOf("com.example.one", "com.example.two"))
        val context = mock<Context>()
        whenever(context.packageManager).thenReturn(pm)

        assertEquals("共享 uid 不解析应用名", "uid 1000", AppUidLabels(context).label(1000))
        verify(pm, never()).getApplicationLabel(any())
    }

    @Test
    fun `a failed package lookup is not cached`() {
        val pm = mock<PackageManager>()
        // 第一次查不到包名 (应用刚安装/正在更新), 第二次能查到
        whenever(pm.getPackagesForUid(10087)).thenReturn(null, arrayOf("com.example.late"))
        whenever(pm.getApplicationInfo("com.example.late", 0)).thenReturn(mock<ApplicationInfo>())
        whenever(pm.getApplicationLabel(any())).thenReturn("迟到应用")
        val context = mock<Context>()
        whenever(context.packageManager).thenReturn(pm)

        val labels = AppUidLabels(context)
        assertEquals("拿不到包名时退化为机器事实", "uid 10087", labels.label(10087))
        assertEquals(
            "失败结果不得永久缓存: 第二次必须重新查询并解析出真名",
            "迟到应用",
            labels.label(10087),
        )
        verify(pm, times(2)).getPackagesForUid(10087)
    }

    @Test
    fun `a blank application label falls back to the package name and is not cached`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10089)).thenReturn(arrayOf("com.example.unnamed"))
        whenever(pm.getApplicationInfo("com.example.unnamed", 0)).thenReturn(mock<ApplicationInfo>())
        // 第一次标签为空 (PackageManager 正在更新), 第二次正常
        whenever(pm.getApplicationLabel(any())).thenReturn("", "真名应用")
        val context = mock<Context>()
        whenever(context.packageManager).thenReturn(pm)

        val labels = AppUidLabels(context)
        assertEquals("空标签退化为包名 (确定且可读)", "com.example.unnamed", labels.label(10089))
        assertEquals("空标签不得缓存: 第二次必须解析出真名", "真名应用", labels.label(10089))
        verify(pm, times(2)).getApplicationLabel(any())
    }

    @Test
    fun `a label lookup failure falls back to the package name and can refresh later`() {
        val pm = mock<PackageManager>()
        whenever(pm.getPackagesForUid(10088)).thenReturn(arrayOf("com.example.installing"))
        whenever(pm.getApplicationInfo("com.example.installing", 0))
            .thenThrow(PackageManager.NameNotFoundException("com.example.installing"))
            .thenReturn(mock<ApplicationInfo>())
        whenever(pm.getApplicationLabel(any())).thenReturn("安装完成")
        val context = mock<Context>()
        whenever(context.packageManager).thenReturn(pm)

        val labels = AppUidLabels(context)
        assertEquals("解析失败退化为包名 (比 uid N 更有信息量)", "com.example.installing", labels.label(10088))
        assertEquals(
            "退化值不缓存: 第二次 getApplicationInfo 成功后必须刷新出应用名",
            "安装完成",
            labels.label(10088),
        )
    }

    @Test
    fun `concurrent resolves of the same uid agree on one label`() =
        runTest {
            val pm = mock<PackageManager>()
            whenever(pm.getPackagesForUid(10090)).thenReturn(arrayOf("com.example.concurrent"))
            whenever(pm.getApplicationInfo("com.example.concurrent", 0)).thenReturn(mock<ApplicationInfo>())
            whenever(pm.getApplicationLabel(any())).thenReturn("并发应用")
            val context = mock<Context>()
            whenever(context.packageManager).thenReturn(pm)

            val labels = AppUidLabels(context)
            // 真实线程池 + 有界超时: 缓存竞争只能表现为"多查几次", 绝不能给出不同答案
            val results =
                withContext(Dispatchers.Default) {
                    withTimeout(CONCURRENCY_TIMEOUT_MS) {
                        (1..32).map { async { labels.label(10090) } }.awaitAll()
                    }
                }

            assertEquals("32 次并发解析必须全部完成", 32, results.size)
            assertTrue("缓存竞争不得产生不同结果: ${results.toSet()}", results.all { it == "并发应用" })
        }

    private companion object {
        const val CONCURRENCY_TIMEOUT_MS = 5_000L
    }
}
