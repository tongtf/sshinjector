package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.AdBlockRemoteState
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.testing.MainDispatcherRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.wheneverBlocking
import kotlin.time.Duration.Companion.seconds

/**
 * 广告过滤设置页 ViewModel (测试计划 P2-3, 2026-12-23): 初始读取 / 规则保存与保护 /
 * 远程源与刷新状态镜像 / 搜索计数与预览上限。
 *
 * 基座按计划 §3.1: [SettingsDataStore] 与 [AdBlockManager] 都是 mock (后者只暴露 `state`
 * 与 suspend `update()`), 全程 [MainDispatcherRule] 的 `StandardTestDispatcher` 虚拟时间,
 * 不 sleep、不无界等待; 每个用例结束取消 `viewModelScope`。
 *
 * 范围说明: 本 VM **没有** enabled 开关 / 统计与建议计数 / 一次性消息通道
 * (开关在 `SettingsViewModel.setAdBlockEnabled`, 失败只经 `remoteState` 暴露), 所以这里锁
 * 它实际暴露的 StateFlow 与 6 个写入口。写入口的失败经 `saveFailed` + 一条节流 WARNING 暴露:
 * 断言异常不外逃、状态不被半写、告警只记一次、后续成功写清除标志、取消不算失败。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AdBlockSettingsViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    /** 日志节流用的假时钟 (默认 0, 用例内显式推进, 不依赖墙钟)。 */
    private var nowMs = 0L

    @Before
    fun setUp() {
        // 进程级单例: 节流表与 replay 缓存会跨用例残留 (照抄 AppLogHubTest 的隔离方式)
        nowMs = 0
        AppLogHub.resetForTest { nowMs }
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    // ===== 1. 初始读取 =====

    @Test
    fun `initial state mirrors the store after collection`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val saved = "||ads.example^\n@@||good.example^"
            val store =
                settings(
                    rules = flowOf(saved),
                    remoteUrl = "https://lists.example/ads.txt",
                    refreshInterval = 90,
                )
            val vm = newVm(store = store)
            try {
                assertEquals("stateIn 收集前是空串初值", "", vm.remoteUrl.value)
                assertEquals(
                    "stateIn 收集前是默认间隔",
                    SettingsDataStore.DEFAULT_ADBLOCK_REFRESH_MINUTES,
                    vm.refreshInterval.value,
                )
                assertEquals("init 的初始读取是 launch, 推进前草案为空", "", vm.rulesText.value)

                runCurrent()

                assertEquals("已保存规则原样作为可编辑起点", saved, vm.rulesText.value)
                assertEquals("https://lists.example/ads.txt", vm.remoteUrl.value)
                assertEquals(90, vm.refreshInterval.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `blank stored rules load as an empty draft`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val vm = newVm(store = settings(rules = flowOf("  \n\t")))
            try {
                runCurrent()

                assertEquals("空白内容等价于未保存", "", vm.rulesText.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `initial read failure keeps the draft empty and protects the store from a blank save`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings(rules = flow<String> { throw IllegalStateException("disk gone") })
            val vm = newVm(store = store)
            try {
                runCurrent()
                assertEquals("读取失败只留空草案", "", vm.rulesText.value)

                vm.setRules("")
                vm.setRules("  \n")
                runCurrent()

                verify(store, never()).setAdBlockRules(anyOrNull())
                assertEquals("空草案仍可见可编辑", "  ", vm.rulesText.value)

                vm.setRules("||ads.example^")
                runCurrent()
                verify(store, times(1)).setAdBlockRules("||ads.example^")
                assertEquals("||ads.example^", vm.rulesText.value)

                // 非空保存解除了保护: 之后用户清空才会真的落库 null
                vm.setRules("")
                runCurrent()
                verify(store, times(1)).setAdBlockRules(null)
                assertEquals("", vm.rulesText.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 2. 规则保存 =====

    @Test
    fun `setRules strips trailing newlines and persists blank as null`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings(rules = flowOf("||ads.example^\n"))
            val vm = newVm(store = store)
            try {
                runCurrent()
                assertEquals("初始加载不裁剪 (与保存路径不对称)", "||ads.example^\n", vm.rulesText.value)

                vm.setRules("||ads.example^\n\n")
                runCurrent()

                verify(store, times(1)).setAdBlockRules("||ads.example^")
                assertEquals("||ads.example^", vm.rulesText.value)

                vm.setRules("\n")
                runCurrent()

                verify(store, times(1)).setAdBlockRules(null)
                assertEquals("", vm.rulesText.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `resetToDefault clears the stored override and the draft`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings(rules = flow<String> { throw IllegalStateException("disk gone") })
            val vm = newVm(store = store)
            try {
                runCurrent()

                vm.resetToDefault()
                runCurrent()

                verify(store, times(1)).setAdBlockRules(null)
                assertEquals("", vm.rulesText.value)

                // 显式重置解除了"初始读取失败"的保护, 空保存重新被允许
                vm.setRules("")
                runCurrent()
                verify(store, times(2)).setAdBlockRules(null)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 3. 远程源与刷新间隔 =====

    @Test
    fun `setRefreshInterval clamps to the documented range`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val vm = newVm(store = store)
            val min = SettingsDataStore.MIN_ADBLOCK_REFRESH_MINUTES.toInt()
            val max = SettingsDataStore.MAX_ADBLOCK_REFRESH_MINUTES.toInt()
            try {
                vm.setRefreshInterval(0)
                vm.setRefreshInterval(min)
                vm.setRefreshInterval(60)
                vm.setRefreshInterval(max + 1)
                vm.setRefreshInterval(Int.MAX_VALUE)
                runCurrent()

                verify(store, times(2)).setAdBlockRefreshInterval(min)
                verify(store, times(1)).setAdBlockRefreshInterval(60)
                verify(store, times(2)).setAdBlockRefreshInterval(max)
                verify(store, times(5)).setAdBlockRefreshInterval(any())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `saveRemoteUrlAndRefresh trims persists once and refreshes once`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val manager = fakeManager()
            val vm = newVm(store = store, manager = manager)
            try {
                vm.saveRemoteUrlAndRefresh("  https://lists.example/ads.txt \n")
                runCurrent()

                verify(store, times(1)).setAdBlockRemoteUrl("https://lists.example/ads.txt")
                verify(manager, times(1)).update()
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `saveRemoteUrlAndRefresh performs no url validation and refreshes even for blank`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val manager = fakeManager()
            val vm = newVm(store = store, manager = manager)
            try {
                // 与 DomainListSettingsViewModel 不同: 广告源这里没有校验器, 原样 trim 后落库。
                vm.saveRemoteUrlAndRefresh("ftp://not-a-url")
                vm.saveRemoteUrlAndRefresh("   ")
                runCurrent()

                verify(store, times(1)).setAdBlockRemoteUrl("ftp://not-a-url")
                verify(store, times(1)).setAdBlockRemoteUrl("")
                // 空白 URL 仍请求一次刷新 (AdBlockManager.update 自己按空 URL no-op)
                verify(manager, times(2)).update()
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `resetRemoteUrlToDefault persists the built-in url without refreshing`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val manager = fakeManager()
            val vm = newVm(store = store, manager = manager)
            try {
                vm.resetRemoteUrlToDefault()
                runCurrent()

                verify(store, times(1)).setAdBlockRemoteUrl(SettingsDataStore.DEFAULT_ADBLOCK_REMOTE_URL)
                verify(manager, never()).update()
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 4. 远程状态镜像 =====

    @Test
    fun `remoteState mirrors the manager and does not stay on Loading after a failure`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val state = MutableStateFlow<AdBlockRemoteState>(AdBlockRemoteState.Loading)
            val vm = newVm(manager = fakeManager(remoteState = state))
            try {
                runCurrent()
                assertEquals(AdBlockRemoteState.Loading, vm.remoteState.value)

                state.value = AdBlockRemoteState.Error("网络不可达")
                runCurrent()
                assertEquals(
                    "失败必须离开 Loading",
                    AdBlockRemoteState.Error("网络不可达"),
                    vm.remoteState.value,
                )
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `remoteText tracks Ready states only and survives Error and Idle`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val state = MutableStateFlow<AdBlockRemoteState>(AdBlockRemoteState.Idle)
            val vm = newVm(manager = fakeManager(remoteState = state))
            try {
                runCurrent()
                assertEquals("", vm.remoteText.value)

                state.value = AdBlockRemoteState.Ready("||ads.example^", null)
                runCurrent()
                assertEquals("||ads.example^", vm.remoteText.value)

                state.value = AdBlockRemoteState.Error("网络不可达")
                runCurrent()
                assertEquals("失败后保留最后一次 Ready 文本", "||ads.example^", vm.remoteText.value)

                state.value = AdBlockRemoteState.Loading
                runCurrent()
                assertEquals("||ads.example^", vm.remoteText.value)

                state.value = AdBlockRemoteState.Ready("||new.example^", 1L)
                runCurrent()
                assertEquals("||new.example^", vm.remoteText.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `refreshNow asks the manager for exactly one refresh per call`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val manager = fakeManager()
            val vm = newVm(manager = manager)
            try {
                vm.refreshNow()
                runCurrent()
                verify(manager, times(1)).update()

                vm.refreshNow()
                runCurrent()
                verify(manager, times(2)).update()
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 5. 搜索计数与预览 =====

    @Test
    fun `rule counting ignores comments headers and blanks and matches case insensitively`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val text =
                listOf(
                    "! 注释",
                    "[Adblock Plus 2.0]",
                    "",
                    "||ads.example^",
                    "  ||Ads.Example.NET^  ",
                    "@@||good.example^",
                    "||tracker.example^",
                ).joinToString("\n")
            val vm = newVm(store = settings(rules = flowOf(text)))
            try {
                runCurrent()
                assertEquals("注释/头行/空行都不计数", 4, vm.visibleRuleCount.value)
                assertEquals(
                    listOf("||ads.example^", "||Ads.Example.NET^", "@@||good.example^", "||tracker.example^"),
                    vm.filteredLines.value,
                )

                vm.setQuery("ADS.EXAMPLE")
                runCurrent()
                assertEquals("搜索框原文不被改写", "ADS.EXAMPLE", vm.query.value)
                assertEquals("大小写不敏感匹配两行", 2, vm.visibleRuleCount.value)
                assertEquals(listOf("||ads.example^", "||Ads.Example.NET^"), vm.filteredLines.value)

                vm.setQuery("adblock")
                runCurrent()
                assertEquals("头行不参与匹配", 0, vm.visibleRuleCount.value)
                assertTrue(vm.filteredLines.value.isEmpty())

                vm.setQuery("")
                runCurrent()
                assertEquals(4, vm.visibleRuleCount.value)

                // 保存后的草案 (而不是 mock 的 store flow) 是计数与预览的数据源
                vm.setQuery("new")
                vm.setRules("||new.example^")
                runCurrent()
                assertEquals(1, vm.visibleRuleCount.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `filtered preview is capped at 200 while the count stays total`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val many = (0 until 260).joinToString("\n") { "||d$it.example^" }
            val vm = newVm(store = settings(rules = flowOf(many)))
            try {
                runCurrent()

                assertEquals("计数是全量", 260, vm.visibleRuleCount.value)
                assertEquals("预览只保留上限内的行", 200, vm.filteredLines.value.size)
                assertEquals("||d0.example^", vm.filteredLines.value.first())
                assertEquals("||d199.example^", vm.filteredLines.value.last())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 6. 重复写入 =====

    @Test
    fun `identical repeats are not deduplicated by the view model`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                vm.setRules("||ads.example^")
                vm.setRules("||ads.example^")
                vm.setRefreshInterval(60)
                vm.setRefreshInterval(60)
                runCurrent()

                // 去重闸门在屏幕层 (commitInterval 比较 lastPersistedInterval), ViewModel 每次都写。
                verify(store, times(2)).setAdBlockRules("||ads.example^")
                verify(store, times(2)).setAdBlockRefreshInterval(60)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 7. 写失败不逃逸 (saveFailed + 节流 WARNING) =====

    @Test
    fun `setRules failure keeps the old draft and flags once, a later save clears it`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings(rules = flowOf("||old.example^"))
            wheneverBlocking { store.setAdBlockRules(anyOrNull()) }
                .thenThrow(IllegalStateException("disk full"))
                .thenReturn(Unit)
            val vm = newVm(store = store)
            try {
                runCurrent()
                assertFalse("初始无失败", vm.saveFailed.value)

                vm.setRules("||bad.example^")
                runCurrent()

                assertTrue("失败必须置位", vm.saveFailed.value)
                assertEquals("失败不得半写草案", "||old.example^", vm.rulesText.value)
                val warning = saveFailureWarnings().single()
                assertTrue("细节带异常信息: $warning", warning.contains("disk full"))

                vm.setRules("||good.example^")
                runCurrent()

                assertFalse("成功写清除标志", vm.saveFailed.value)
                assertEquals("||good.example^", vm.rulesText.value)
                assertEquals("成功写不再新增告警", 1, saveFailureWarnings().size)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `resetToDefault failure keeps the initial-load protection and a retry clears the flag`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings(rules = flow<String> { throw IllegalStateException("disk gone") })
            wheneverBlocking { store.setAdBlockRules(anyOrNull()) }
                .thenThrow(IllegalStateException("disk full"))
                .thenReturn(Unit)
            val vm = newVm(store = store)
            try {
                runCurrent()

                vm.resetToDefault()
                runCurrent()

                assertTrue(vm.saveFailed.value)
                assertEquals("失败不得清空草案", "", vm.rulesText.value)
                // 保护仍在: 空白保存仍不得落库 (只发生了那一次失败的重置写入)
                vm.setRules("")
                runCurrent()
                verify(store, times(1)).setAdBlockRules(anyOrNull())

                vm.resetToDefault()
                runCurrent()

                assertFalse("重试成功清除标志", vm.saveFailed.value)
                verify(store, times(2)).setAdBlockRules(null)
                assertEquals(1, saveFailureWarnings().size)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `setRefreshInterval failure flags once and a retry clears it`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val min = SettingsDataStore.MIN_ADBLOCK_REFRESH_MINUTES.toInt()
            wheneverBlocking { store.setAdBlockRefreshInterval(any()) }
                .thenThrow(IllegalStateException("locked"))
                .thenReturn(Unit)
            val vm = newVm(store = store)
            try {
                vm.setRefreshInterval(0)
                runCurrent()

                assertTrue(vm.saveFailed.value)
                verify(store, times(1)).setAdBlockRefreshInterval(min)

                vm.setRefreshInterval(99)
                runCurrent()

                assertFalse(vm.saveFailed.value)
                verify(store, times(1)).setAdBlockRefreshInterval(99)
                assertEquals(1, saveFailureWarnings().size)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `saveRemoteUrlAndRefresh url write failure skips the refresh and flags once`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val manager = fakeManager()
            wheneverBlocking { store.setAdBlockRemoteUrl(anyOrNull()) }
                .thenThrow(IllegalStateException("disk full"))
                .thenReturn(Unit)
            val vm = newVm(store = store, manager = manager)
            try {
                vm.saveRemoteUrlAndRefresh("https://a.example/ads.txt")
                runCurrent()

                assertTrue(vm.saveFailed.value)
                verify(manager, never()).update()

                vm.saveRemoteUrlAndRefresh("https://b.example/ads.txt")
                runCurrent()

                assertFalse(vm.saveFailed.value)
                verify(store, times(1)).setAdBlockRemoteUrl("https://b.example/ads.txt")
                verify(manager, times(1)).update()
                assertEquals(1, saveFailureWarnings().size)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `saveRemoteUrlAndRefresh refresh failure flags but keeps the saved url`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val manager = fakeManager()
            wheneverBlocking { manager.update() }
                .thenThrow(IllegalStateException("network died"))
                .thenReturn(AdBlockRemoteState.Idle)
            val vm = newVm(store = store, manager = manager)
            try {
                vm.saveRemoteUrlAndRefresh("  https://a.example/ads.txt \n")
                runCurrent()

                assertTrue(vm.saveFailed.value)
                verify(store, times(1)).setAdBlockRemoteUrl("https://a.example/ads.txt")

                vm.refreshNow()
                runCurrent()

                assertFalse("后续刷新成功清除标志", vm.saveFailed.value)
                verify(manager, times(2)).update()
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `resetRemoteUrlToDefault failure flags once and a retry clears it`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            wheneverBlocking { store.setAdBlockRemoteUrl(anyOrNull()) }
                .thenThrow(IllegalStateException("disk full"))
                .thenReturn(Unit)
            val vm = newVm(store = store)
            try {
                vm.resetRemoteUrlToDefault()
                runCurrent()

                assertTrue(vm.saveFailed.value)

                vm.resetRemoteUrlToDefault()
                runCurrent()

                assertFalse(vm.saveFailed.value)
                verify(store, times(2)).setAdBlockRemoteUrl(SettingsDataStore.DEFAULT_ADBLOCK_REMOTE_URL)
                assertEquals(1, saveFailureWarnings().size)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `refreshNow failure flags once and a later refresh clears it`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val manager = fakeManager()
            wheneverBlocking { manager.update() }
                .thenThrow(IllegalStateException("network died"))
                .thenReturn(AdBlockRemoteState.Idle)
            val vm = newVm(manager = manager)
            try {
                vm.refreshNow()
                runCurrent()

                assertTrue(vm.saveFailed.value)
                assertEquals(1, saveFailureWarnings().size)

                vm.refreshNow()
                runCurrent()

                assertFalse(vm.saveFailed.value)
                verify(manager, times(2)).update()
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `repeated failures are throttled to one warning per window while the flag stays true`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            wheneverBlocking { store.setAdBlockRules(anyOrNull()) }
                .thenThrow(IllegalStateException("disk full"))
            val vm = newVm(store = store)
            try {
                vm.setRules("||a.example^")
                runCurrent()
                vm.setRules("||b.example^")
                runCurrent()

                assertTrue(vm.saveFailed.value)
                assertEquals("同一窗口内只记一条", 1, saveFailureWarnings().size)

                nowMs += 10_000
                vm.setRules("||c.example^")
                runCurrent()

                assertEquals("窗口过后再记一条", 2, saveFailureWarnings().size)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `cancellation from a write is rethrown, not reported as a failure`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            wheneverBlocking { store.setAdBlockRules(anyOrNull()) }
                .thenThrow(CancellationException("save cancelled"))
                .thenReturn(Unit)
            val vm = newVm(store = store)
            try {
                vm.setRules("||a.example^")
                runCurrent()

                assertFalse("取消不是失败", vm.saveFailed.value)
                assertTrue(saveFailureWarnings().isEmpty())
                assertEquals("", vm.rulesText.value)

                vm.setRules("||b.example^")
                runCurrent()
                assertEquals("取消不毒化后续写入", "||b.example^", vm.rulesText.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 8. 完成序不得覆盖启动序 (启动票据) =====

    @Test
    fun `slow failing earlier write cannot flag failure after a fast successful later write`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val release = CompletableDeferred<Unit>()
            wheneverBlocking { store.setAdBlockRules(anyOrNull()) } doSuspendableAnswer {
                release.await()
                error("disk full")
            }
            val vm = newVm(store = store)
            try {
                vm.setRules("||slow.example^")
                runCurrent() // 先启动的写挂起在 release 上

                vm.setRefreshInterval(60)
                runCurrent() // 后启动的写完成: 成功
                assertFalse("后启动的成功写先落地", vm.saveFailed.value)

                release.complete(Unit)
                runCurrent() // 先启动的失败写此刻才完成

                assertFalse("更早启动的失败写不得把最新写的成功结果改成失败", vm.saveFailed.value)
                assertEquals("失败仍记一条告警 (诊断面不受票据影响)", 1, saveFailureWarnings().size)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `slow successful earlier write cannot clear failure flagged by a fast later write`() =
        runTest(mainRule.testDispatcher, timeout = 30.seconds) {
            val store = settings()
            val release = CompletableDeferred<Unit>()
            wheneverBlocking { store.setAdBlockRules(anyOrNull()) } doSuspendableAnswer {
                release.await()
                Unit
            }
            wheneverBlocking { store.setAdBlockRefreshInterval(any()) }
                .thenThrow(IllegalStateException("locked"))
            val vm = newVm(store = store)
            try {
                vm.setRules("||slow.example^")
                runCurrent() // 先启动的写挂起在 release 上

                vm.setRefreshInterval(60)
                runCurrent() // 后启动的写完成: 失败
                assertTrue("后启动的失败写先落地", vm.saveFailed.value)

                release.complete(Unit)
                runCurrent() // 先启动的成功写此刻才完成

                assertTrue("更早启动的成功写不得清除最新写的失败标志", vm.saveFailed.value)
                assertEquals(1, saveFailureWarnings().size)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ---------------------------------------------------------------- harness

    /** 本 VM 写失败产生的 WARNING 文案 (节流后)。 */
    private fun saveFailureWarnings(): List<String> =
        AppLogHub.logFlow.replayCache
            .filter { it.level == LogLevel.WARNING }
            .map { it.message }
            .filter { it.startsWith("广告过滤设置保存失败") }

    private fun newVm(
        store: SettingsDataStore = settings(),
        manager: AdBlockManager = fakeManager(),
    ): AdBlockSettingsViewModel = AdBlockSettingsViewModel(store, manager)

    /** 只暴露 ViewModel 用到的两面: `state` 镜像与 suspend `update()`。 */
    private fun fakeManager(
        remoteState: MutableStateFlow<AdBlockRemoteState> = MutableStateFlow(AdBlockRemoteState.Idle),
    ): AdBlockManager =
        mock {
            on { state } doReturn remoteState
            onBlocking { update() } doReturn AdBlockRemoteState.Idle
        }

    /** 三个被 stateIn/init 读取的 flow + 三个 suspend setter (显式 `doReturn Unit`)。 */
    private fun settings(
        rules: Flow<String> = flowOf(""),
        remoteUrl: String = SettingsDataStore.DEFAULT_ADBLOCK_REMOTE_URL,
        refreshInterval: Int = SettingsDataStore.DEFAULT_ADBLOCK_REFRESH_MINUTES,
    ): SettingsDataStore =
        mock {
            on { adBlockRules } doReturn rules
            on { adBlockRemoteUrl } doReturn flowOf(remoteUrl)
            on { adBlockRefreshInterval } doReturn flowOf(refreshInterval)
            onBlocking { setAdBlockRules(anyOrNull()) } doReturn Unit
            onBlocking { setAdBlockRemoteUrl(anyOrNull()) } doReturn Unit
            onBlocking { setAdBlockRefreshInterval(any()) } doReturn Unit
        }
}
