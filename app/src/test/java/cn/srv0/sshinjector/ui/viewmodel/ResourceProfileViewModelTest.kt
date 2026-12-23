package cn.srv0.sshinjector.ui.viewmodel

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.vpn.AppCategoryClassifier
import cn.srv0.sshinjector.domain.vpn.AppLimitOverride
import cn.srv0.sshinjector.domain.vpn.AppUsageStore
import cn.srv0.sshinjector.domain.vpn.AppUsageSummary
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.ui.screen.settings.AppUidLabels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * ResourceProfileViewModel 的档位/配额/应用限制/选择器/撤销 (测试计划 N2, 2026-12-23)。
 *
 * 基座按计划 §3.1: 真实 [ResourceLimits] (纯 JVM 无参构造) + 其余 Android/重依赖全 mock
 * ([SettingsDataStore]/[AppUsageStore]/[AppUidLabels]/[AppCategoryClassifier]/[Context])。
 * ViewModel 的 `withContext(Dispatchers.Default)` 段跑在真实线程上, 所以等待用真实调度器计时的
 * 有界 [awaitState] (5s), 不 sleep、不用无界 `first()`。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ResourceProfileViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `init refresh publishes tier limits quotas caps labels and rows`() =
        runTest {
            val f = Fixture(this, tier = MutableStateFlow("BULK"))
            try {
                f.stubStoreDefaults()
                f.limits.setAppCaps(mapOf(42 to 5))
                whenever(f.usageStore.summaries(any())).thenReturn(
                    listOf(summary(uid = 7, days = 3, conns = 20, peak = 5, bytes = 10L * 1024 * 1024)),
                )
                whenever(f.usageStore.loadLimits()).thenReturn(
                    listOf(
                        AppLimitOverride(
                            uid = 9,
                            category = "SOCIAL",
                            maxConns = 8,
                            source = AppLimitOverride.SOURCE_AUTO,
                        ),
                        AppLimitOverride(uid = 11),
                    ),
                )
                whenever(f.labels.label(7)).thenReturn("浏览器")
                whenever(f.labels.label(9)).thenReturn("社交")
                whenever(f.labels.label(11)).thenReturn("未知")
                whenever(f.classifier.classify(9)).thenReturn(AppCategory.VIDEO)
                whenever(f.classifier.classify(11)).thenReturn(AppCategory.OTHER)

                val state = f.ready()

                assertEquals(ResourceTier.BULK, state.tier)
                assertEquals(ResourceTier.BULK.preset(), state.limits)
                assertEquals(ResourceTier.BULK.defaultQuotas(), state.quotas)
                assertEquals(mapOf(42 to 5), state.appCaps)
                assertEquals(mapOf(7 to "浏览器", 9 to "社交", 11 to "未知"), state.uidLabels)
                assertEquals(
                    listOf(
                        AppLimitUi(9, "社交", AppCategory.SOCIAL, AppCategory.VIDEO, 8, AppLimitOverride.SOURCE_AUTO),
                        AppLimitUi(11, "未知", null, AppCategory.OTHER, -1, AppLimitOverride.SOURCE_MANUAL),
                    ),
                    state.appLimits,
                )
                assertEquals("用量够门槛的 uid 必须进推荐列表", listOf(7), state.recommendations.map { it.uid })
                assertEquals(READY_MARKER, state.autoSummary)
                assertFalse(state.busy)
                assertTrue(state.autoOptimize)
            } finally {
                f.close()
            }
        }

    @Test
    fun `selecting custom applies the stored custom connection cap`() =
        runTest {
            val f = Fixture(this, tier = MutableStateFlow("DAY"), customMax = MutableStateFlow(120))
            try {
                f.stubStoreDefaults()
                f.ready()
                f.tier.value = "CUSTOM"
                f.viewModel.selectTier(ResourceTier.CUSTOM)
                val state = f.await { it.tier == ResourceTier.CUSTOM && it.limits.maxConnections == 120 }

                assertEquals(120, state.customMaxConns)
                assertEquals(120, f.limits.limits.maxConnections)
                assertEquals(ResourceTier.CUSTOM, f.limits.tier)
                verify(f.settings).setResourceTier("CUSTOM")
            } finally {
                f.close()
            }
        }

    @Test
    fun `selecting a preset tier ignores the stored custom cap`() =
        runTest {
            val f = Fixture(this, tier = MutableStateFlow("DAY"), customMax = MutableStateFlow(120))
            try {
                f.stubStoreDefaults()
                f.ready()
                f.tier.value = "LITE"
                f.viewModel.selectTier(ResourceTier.LITE)
                val state = f.await { it.tier == ResourceTier.LITE && it.quotas == ResourceTier.LITE.defaultQuotas() }

                assertEquals(ResourceTier.LITE.preset().maxConnections, state.limits.maxConnections)
                // 自定义值仍保留在设置里, 只是预设档不用它
                assertEquals(120, state.customMaxConns)
                verify(f.settings).setResourceTier("LITE")
            } finally {
                f.close()
            }
        }

    @Test
    fun `custom connection cap is clamped into the supported range`() =
        runTest {
            val f = Fixture(this)
            try {
                f.stubStoreDefaults()
                f.ready()
                f.viewModel.setCustomConnections(10)
                advanceUntilIdle()
                assertEquals(32, f.state.customMaxConns)
                assertEquals(32, f.limits.limits.maxConnections)
                verify(f.settings).setCustomMaxConnections(32)

                f.viewModel.setCustomConnections(10_000)
                advanceUntilIdle()
                assertEquals(SshIoDispatcher.MAX_THREADS, f.state.customMaxConns)
                assertEquals(SshIoDispatcher.MAX_THREADS, f.limits.limits.maxConnections)
            } finally {
                f.close()
            }
        }

    @Test
    fun `category slider change normalizes to 100 and pins manual quotas`() =
        runTest {
            val f = Fixture(this)
            try {
                f.stubStoreDefaults()
                f.ready()
                f.viewModel.setCategoryPercent(AppCategory.BROWSER, 60)
                advanceUntilIdle()
                val state = f.state
                val csv = argumentCaptor<String>()
                verify(f.settings).setCategoryPercents(csv.capture())
                verify(f.settings).setCategoryPercentsManual(true)
                val written = csv.firstValue.split(",").map { it.toInt() }

                assertEquals(100, state.quotas.values.sumOf { it.percent })
                assertEquals(60, state.quotas.getValue(AppCategory.BROWSER).percent)
                // validateQuotas 覆盖: 总和 100 / 保底和 <= 上限 / 每类保底不超过自身份额
                assertNull(f.limits.limits.validateQuotas(state.quotas))
                assertTrue(state.categoryManual)
                assertEquals(state.quotas, f.limits.quotas)
                assertEquals(AppCategory.entries.size, written.size)
                assertEquals(100, written.sum())
                assertEquals(60, written[AppCategory.entries.indexOf(AppCategory.BROWSER)])
            } finally {
                f.close()
            }
        }

    @Test
    fun `reset quotas clears the manual keys and returns to tier defaults`() =
        runTest {
            val csv = AppCategory.entries.joinToString(",") { if (it == AppCategory.OTHER) "50" else "10" }
            val f = Fixture(this, categoryCsv = MutableStateFlow(csv), manualQuotas = MutableStateFlow(true))
            try {
                f.stubStoreDefaults()
                val before = f.ready()
                assertEquals(50, before.quotas.getValue(AppCategory.OTHER).percent)

                f.viewModel.resetCategoryQuotas()
                advanceUntilIdle()

                assertEquals(ResourceTier.DAY.defaultQuotas(), f.state.quotas)
                assertFalse(f.state.categoryManual)
                assertEquals(ResourceTier.DAY.defaultQuotas(), f.limits.quotas)
                verify(f.settings).clearCategoryPercents()
            } finally {
                f.close()
            }
        }

    @Test
    fun `malformed quota csv falls back to tier defaults`() =
        runTest {
            val f = Fixture(this, tier = MutableStateFlow("LITE"), categoryCsv = MutableStateFlow("1,2,3"))
            try {
                f.stubStoreDefaults()
                // LITE 默认配额与初始 DAY state 不同, 断言不是空转
                assertEquals(ResourceTier.LITE.defaultQuotas(), f.ready().quotas)
            } finally {
                f.close()
            }
        }

    @Test
    fun `limit edit actions forward their clear flags`() =
        runTest {
            val f = Fixture(this)
            try {
                f.stubStoreDefaults()
                f.ready()
                f.viewModel.setAppLimit(5, AppCategory.VIDEO, 12)
                f.viewModel.setAppLimit(6, null, 0, clearCap = true, clearCategory = true)
                f.viewModel.clearLimit(7)
                f.viewModel.deleteAppLimit(8)
                f.viewModel.applyRecommendation(9, 15)
                advanceUntilIdle()

                verify(f.usageStore).setAppLimit(5, AppCategory.VIDEO, 12, AppLimitOverride.SOURCE_MANUAL, false, false)
                verify(f.usageStore).setAppLimit(6, null, 0, AppLimitOverride.SOURCE_MANUAL, true, true)
                verify(f.usageStore).clearAppCap(7, AppLimitOverride.SOURCE_MANUAL)
                verify(f.usageStore).clearLimits(listOf(8))
                verify(f.usageStore).setLimit(9, 15)
            } finally {
                f.close()
            }
        }

    @Test
    fun `saving an app limit refreshes the limit rows`() =
        runTest {
            val f = Fixture(this)
            try {
                f.stubStoreDefaults()
                whenever(f.labels.label(5)).thenReturn("视频")
                whenever(f.classifier.classify(5)).thenReturn(AppCategory.VIDEO)
                whenever(f.usageStore.loadLimits())
                    .thenReturn(emptyList())
                    .thenReturn(listOf(AppLimitOverride(uid = 5, category = "VIDEO", maxConns = 12)))
                f.ready()

                f.viewModel.setAppLimit(5, AppCategory.VIDEO, 12)
                val state = f.await { it.appLimits.any { row -> row.uid == 5 } }

                val expected =
                    AppLimitUi(5, "视频", AppCategory.VIDEO, AppCategory.VIDEO, 12, AppLimitOverride.SOURCE_MANUAL)
                assertEquals(listOf(expected), state.appLimits)
            } finally {
                f.close()
            }
        }

    @Test
    fun `installed app picker loads filters dedupes sorts and is single-shot`() =
        runTest {
            val pm = mock<PackageManager>()
            val f = Fixture(this, pm = pm)
            // 先构造列表再 stub: resolveInfo 内部也会 stub appInfo, 嵌套在 thenReturn 之前会触发
            // Mockito 的 UnfinishedStubbingException。
            val infos =
                listOf(
                    resolveInfo(pm, uid = 101, pkg = "com.b.beta", label = null),
                    resolveInfo(pm, uid = 100, pkg = "com.a.alpha", label = "Alpha"),
                    resolveInfo(pm, uid = 100, pkg = "com.a.alpha.dup", label = "Alpha dup"),
                    mock(), // 没有 activityInfo 的行必须被过滤
                )
            whenever(pm.queryIntentActivities(any(), anyInt())).thenReturn(infos)
            try {
                f.stubStoreDefaults()
                f.ready()
                f.viewModel.loadInstalledApps()
                val state = f.await { it.installedApps.isNotEmpty() }

                assertEquals(listOf(100, 101), state.installedApps.map { it.uid })
                // 解析不出 label 的行退化成包名 (runCatching 兜底), 不是空串
                assertEquals(listOf("Alpha", "com.b.beta"), state.installedApps.map { it.label })
                f.viewModel.loadInstalledApps()
                advanceUntilIdle()
                verify(pm, times(1)).queryIntentActivities(any(), anyInt())
            } finally {
                f.close()
            }
        }

    @Test
    fun `installed app picker failure keeps the list empty and allows a retry`() =
        runTest {
            val pm = mock<PackageManager>()
            val f = Fixture(this, pm = pm)
            whenever(pm.queryIntentActivities(any(), anyInt())).thenThrow(RuntimeException("binder died"))
            try {
                f.stubStoreDefaults()
                f.ready()
                f.viewModel.loadInstalledApps()
                // 空列表不拦重试: 第二次仍会查询
                f.viewModel.loadInstalledApps()
                verify(pm, timeout(2_000).times(2)).queryIntentActivities(any(), anyInt())
                assertEquals(emptyList<InstalledAppUi>(), f.state.installedApps)
            } finally {
                f.close()
            }
        }

    @Test
    fun `applying analysis records an undo snapshot that restores the previous settings`() =
        runTest {
            val f =
                Fixture(
                    this,
                    tier = MutableStateFlow("BULK"),
                    customMax = MutableStateFlow(120),
                    autoOptimize = MutableStateFlow(false),
                    manualQuotas = MutableStateFlow(true),
                )
            try {
                f.stubStoreDefaults()
                f.limits.setAppCaps(mapOf(7 to 5))
                whenever(f.labels.label(100)).thenReturn("A")
                whenever(f.labels.label(200)).thenReturn("B")
                whenever(f.classifier.classify(100)).thenReturn(AppCategory.VIDEO)
                whenever(f.classifier.classify(200)).thenReturn(AppCategory.VIDEO)
                // 每次 refresh 拿到的行不同, 用它证明"哪一次 refresh 已完成" (排除在途竞态)
                whenever(f.usageStore.loadLimits())
                    .thenReturn(emptyList())
                    .thenReturn(listOf(AppLimitOverride(uid = 100)))
                    .thenReturn(listOf(AppLimitOverride(uid = 200)))
                f.ready()

                f.viewModel.undoAnalysis() // 没有快照 = 什么都不写
                advanceUntilIdle()
                verify(f.settings, never()).setResourceTier(any())

                f.viewModel.analyze()
                f.await { it.analysis != null }
                f.viewModel.applyAnalysis()
                f.await { it.appLimits.any { row -> row.uid == 100 } }
                // 报告指出自动优化已关闭 → 应用时重新打开 (快照里记的是关闭)
                verify(f.settings).setAutoOptimize(true)

                f.viewModel.undoAnalysis()
                f.await { it.appLimits.any { row -> row.uid == 200 } }
                verify(f.settings).setCustomMaxConnections(120)
                verify(f.settings).setCategoryPercents("")
                verify(f.settings).setCategoryPercentsManual(true)
                verify(f.settings).setAutoOptimize(false)
                verify(f.usageStore).setLimit(7, 5)
                assertNull(f.state.analysisUndo)
            } finally {
                f.close()
            }
        }

    /** 最小构造基座: 只把 Android 绑定依赖换成 mock, [ResourceLimits] 用真实实例。 */
    private class Fixture(
        private val scope: TestScope,
        val tier: MutableStateFlow<String?> = MutableStateFlow(null),
        val customMax: MutableStateFlow<Int?> = MutableStateFlow(null),
        val categoryCsv: MutableStateFlow<String> = MutableStateFlow(""),
        val autoOptimize: MutableStateFlow<Boolean> = MutableStateFlow(true),
        val manualQuotas: MutableStateFlow<Boolean> = MutableStateFlow(false),
        val pm: PackageManager = mock(),
    ) {
        val settings: SettingsDataStore = mock()
        val limits = ResourceLimits()
        val usageStore: AppUsageStore =
            mock {
                // init refresh 在构造时立刻启动: suspend 依赖必须先有默认答案, 否则背景协程拿到 null。
                onBlocking { summaries(any()) } doReturn emptyList()
                onBlocking { loadLimits() } doReturn emptyList()
            }
        val labels: AppUidLabels = mock()
        val classifier: AppCategoryClassifier = mock()
        val context: Context = mock()
        val viewModel: ResourceProfileViewModel

        init {
            Dispatchers.setMain(StandardTestDispatcher(scope.testScheduler))
            // autoSummary 是 init refresh 的落点标记: 只有"这一轮 refresh 已发布"才会出现它
            limits.setAutoSummary(READY_MARKER)
            whenever(settings.resourceTierOrNull).thenReturn(tier)
            whenever(settings.customMaxConnections).thenReturn(customMax)
            whenever(settings.categoryPercents).thenReturn(categoryCsv)
            whenever(settings.autoOptimize).thenReturn(autoOptimize)
            whenever(settings.categoryPercentsManual).thenReturn(manualQuotas)
            whenever(context.packageManager).thenReturn(pm)
            viewModel = ResourceProfileViewModel(settings, limits, usageStore, labels, classifier, context)
        }

        val state: ResourceUiState get() = viewModel.state.value

        /**
         * 列表型 suspend 依赖必须先显式 stub: suspend 函数在 JVM 上的返回类型是 Object,
         * Mockito 默认答案给的是 null 而不是空列表 (调用方会 NPE)。用例可在其后覆盖具体返回值。
         */
        suspend fun stubStoreDefaults() {
            whenever(usageStore.summaries(any())).thenReturn(emptyList())
            whenever(usageStore.loadLimits()).thenReturn(emptyList())
        }

        /** 等 init 的那一轮 refresh 真正发布 (marker 只由 loadState 的末尾写入)。 */
        suspend fun ready(): ResourceUiState = await { !it.busy && it.autoSummary == READY_MARKER }

        suspend fun await(predicate: (ResourceUiState) -> Boolean): ResourceUiState = awaitState(viewModel, predicate)

        suspend fun close() {
            cancelAndDrain(viewModel)
            // 取消后可能还有一条已排到 Main 的续体: 在 resetMain 之前把它跑掉。
            scope.testScheduler.advanceUntilIdle()
        }
    }

    private fun summary(
        uid: Int,
        days: Int = 1,
        conns: Int = 1,
        peak: Int = 1,
        bytes: Long = 1_000,
    ) = AppUsageSummary(
        uid = uid,
        pkg = "pkg.$uid",
        days = days,
        upBytes = bytes / 2,
        downBytes = bytes - bytes / 2,
        conns = conns,
        peakConns = peak,
        activeMs = 0,
        lastSeen = 0,
    )

    private fun resolveInfo(
        pm: PackageManager,
        uid: Int,
        pkg: String,
        label: String?,
    ): ResolveInfo {
        val appInfo = mock<ApplicationInfo>()
        appInfo.uid = uid
        appInfo.packageName = pkg
        if (label != null) {
            doReturn(label).whenever(appInfo).loadLabel(pm)
        }
        val activity = mock<ActivityInfo>()
        activity.applicationInfo = appInfo
        val info = mock<ResolveInfo>()
        info.activityInfo = activity
        return info
    }
}

/** 有界等待 ViewModel 状态 (计划 §3.2 词汇): 真实线程的结果在真实调度器上按真实时间计时。 */
private suspend fun awaitState(
    vm: ResourceProfileViewModel,
    predicate: (ResourceUiState) -> Boolean,
): ResourceUiState =
    withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { vm.state.first(predicate) }
    }

/** 取消 ViewModel 作用域并等子协程结束, 避免续体在 resetMain 之后回到 Main 线程。 */
private suspend fun cancelAndDrain(vm: ResourceProfileViewModel) {
    vm.viewModelScope.cancel()
    val job = vm.viewModelScope.coroutineContext[Job] ?: return
    withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { job.join() }
    }
}

/** 真实线程等待的上限; 超时即用例失败 (不会挂死 CI)。 */
private const val AWAIT_TIMEOUT_MS = 5_000L

/** init refresh 的落点标记 (见 Fixture.ready)。 */
private const val READY_MARKER = "ready"
