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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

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
 *
 * 缓存**有界**由 [LabelLruCache] 保证: 单元用例锁 LRU 顺序, 集成用例用真实 uid 数压过容量,
 * 断言"最旧的被淘汰、最近用过的还在"。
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
        runTest(timeout = 30.seconds) {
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

    @Test
    fun `a negative uid short circuits before touching the context`() {
        val context = mock<Context>()
        assertEquals("", AppUidLabels(context).label(-42))
        verifyNoInteractions(context)
    }

    @Test
    fun `the label cache is bounded and evicts the least recently used uid`() {
        val capacity = AppUidLabels.MAX_CACHED_LABELS
        val pm = packageManagerFor(1..(capacity + 1))
        val labels = AppUidLabels(contextOf(pm))

        for (uid in 1..(capacity + 1)) assertEquals("应用", labels.label(uid))

        // 第 capacity+1 个 uid 把最旧的 uid 1 挤出去 → 再问必须重新查 PackageManager
        assertEquals("应用", labels.label(1))
        verify(pm, times(2)).getPackagesForUid(1)
        // 最新的 uid 仍在缓存 → 不再查
        assertEquals("应用", labels.label(capacity + 1))
        verify(pm, times(1)).getPackagesForUid(capacity + 1)
    }

    @Test
    fun `a recently used uid survives eviction pressure`() {
        val capacity = AppUidLabels.MAX_CACHED_LABELS
        val pm = packageManagerFor(1..(capacity + 1))
        val labels = AppUidLabels(contextOf(pm))

        for (uid in 1..capacity) assertEquals("应用", labels.label(uid))
        // 重新访问 uid 1 → 提升为 MRU, 不再是淘汰候选
        assertEquals("应用", labels.label(1))

        // 新 uid 进来 → 被淘汰的是最久未用的 uid 2, 而不是刚访问过的 uid 1
        assertEquals("应用", labels.label(capacity + 1))

        assertEquals("应用", labels.label(1))
        verify(pm, times(1)).getPackagesForUid(1)
        assertEquals("应用", labels.label(2))
        verify(pm, times(2)).getPackagesForUid(2)
    }

    @Test
    fun `lru evicts the oldest entry when the capacity is exceeded`() {
        val cache = LabelLruCache(2)
        cache.put(1, "a")
        cache.put(2, "b")
        cache.put(3, "c")

        assertEquals("容量是硬上限", 2, cache.size)
        assertNull("最旧的条目先走", cache[1])
        assertEquals("b", cache[2])
        assertEquals("c", cache[3])
    }

    @Test
    fun `reading an entry makes it the most recently used`() {
        val cache = LabelLruCache(2)
        cache.put(1, "a")
        cache.put(2, "b")
        assertEquals("a", cache[1]) // 读 = 访问, 1 变 MRU

        cache.put(3, "c") // 淘汰 2

        assertEquals("a", cache[1])
        assertNull(cache[2])
        assertEquals("c", cache[3])
    }

    @Test
    fun `re-inserting an existing key moves it to the most recently used position`() {
        val cache = LabelLruCache(2)
        cache.put(1, "a")
        cache.put(2, "b")
        cache.put(1, "a2") // 重复 put: 更新值并变 MRU, 不增加容量

        assertEquals(2, cache.size)
        cache.put(3, "c") // 现在最旧的是 2

        assertEquals("a2", cache[1])
        assertNull(cache[2])
        assertEquals("c", cache[3])
    }

    @Test
    fun `concurrent reads and writes keep the cache bounded and never return a wrong value`() {
        val cache = LabelLruCache(LRU_CAPACITY)
        runConcurrently(LRU_THREADS) { worker ->
            for (i in 0 until LRU_OPS_PER_THREAD) {
                val key = (worker * LRU_OPS_PER_THREAD + i) % LRU_DISTINCT_KEYS
                cache.put(key, "v$key")
                val got = cache[key]
                // 并发淘汰只可能让条目消失, 命中时值必须就是该 key 的值 (绝不错配)
                if (got != null) assertEquals("命中必须是该 key 的值", "v$key", got)
            }
        }
        assertTrue("并发下容量仍是硬上限: ${cache.size}", cache.size <= LRU_CAPACITY)
    }

    /** 为 [uids] 每个 uid 配一个唯一包名 (同一个 [ApplicationInfo] 实例足够, 只关心查询次数)。 */
    private fun packageManagerFor(uids: IntRange): PackageManager {
        val pm = mock<PackageManager>()
        val info = mock<ApplicationInfo>()
        for (uid in uids) {
            whenever(pm.getPackagesForUid(uid)).thenReturn(arrayOf("com.example.app$uid"))
            whenever(pm.getApplicationInfo("com.example.app$uid", 0)).thenReturn(info)
        }
        whenever(pm.getApplicationLabel(any())).thenReturn("应用")
        return pm
    }

    private fun contextOf(pm: PackageManager): Context {
        val context = mock<Context>()
        whenever(context.packageManager).thenReturn(pm)
        return context
    }

    /**
     * 固定线程池 + 起跑门: 所有线程就位后同时开跑, 再逐个**有界** join。
     *
     * `Future.get` 把工作线程里的断言失败包成 `ExecutionException` 抛回测试线程, 超时抛
     * `TimeoutException` —— 两种情况用例都失败, 不会挂住; 线程池在 finally 里 `shutdownNow`。
     */
    private fun runConcurrently(
        threads: Int,
        task: (Int) -> Unit,
    ) {
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        try {
            val futures =
                (0 until threads).map { index ->
                    pool.submit(
                        Runnable {
                            start.await()
                            task(index)
                        },
                    )
                }
            start.countDown()
            for (future in futures) future.get(CONCURRENCY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val CONCURRENCY_TIMEOUT_MS = 5_000L

        /** LRU 并发用例的参数: 64 个 key 挤 16 的容量, 保证全程都在淘汰。 */
        const val LRU_THREADS = 8
        const val LRU_OPS_PER_THREAD = 500
        const val LRU_DISTINCT_KEYS = 64
        const val LRU_CAPACITY = 16
    }
}
