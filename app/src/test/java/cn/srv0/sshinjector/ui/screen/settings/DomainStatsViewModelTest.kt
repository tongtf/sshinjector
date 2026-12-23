package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.vpn.CloseKind
import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.StatsSuggestionStore
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * DomainStatsViewModel 的搜索 debounce 与发布代际 (测试计划 N2-02, 2026-12-23),
 * 以及 `MAX_APP_LABELS` 应用名解析预算 (`collectAppLabel` / `publishRows`)。
 *
 * 基座按计划 §3.1: 真实 [DomainStatsStore]/[StatsSuggestionStore] (纯 JVM, `recordClose` 灌数据),
 * 其余重依赖 mock。虚拟时间只由 `advanceTimeBy` 推进; ViewModel 内部 `Dispatchers.Default/IO`
 * 的真实线程结果用有界 [awaitState] (5s 真实时间) 等待, 不 sleep、不无界 first。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DomainStatsViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `search is debounced and only the last query publishes`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm) { !it.loading && it.total == 3 }
                val base = vm.publishGeneration.get()

                vm.setQuery("alpha")
                advanceTimeBy(100)
                val firstJob = vm.queryJob
                vm.setQuery("beta")
                advanceTimeBy(100)
                vm.setQuery("gamma")
                advanceTimeBy(DomainStatsViewModel.QUERY_DEBOUNCE_MS - 1)

                assertEquals("debounce 未到期不得发布", base, vm.publishGeneration.get())
                assertEquals("query 立刻进 state", "gamma", vm.state.value.query)
                assertNotSame("新输入必须替换旧任务", firstJob, vm.queryJob)
                assertTrue("旧任务必须被取消", firstJob!!.isCancelled)

                advanceTimeBy(1)
                runCurrent()
                assertEquals("到期只发布一次", base + 1, vm.publishGeneration.get())

                advanceTimeBy(1_000)
                runCurrent()
                assertEquals("取消的任务不得再发布", base + 1, vm.publishGeneration.get())

                awaitState(vm) { it.rows.map { row -> row.domain } == listOf("gamma.com") }
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `stale publish generation cannot overwrite newer rows`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm) { !it.loading && it.total == 3 }
                val published = vm.state.value.rows

                vm.allRows = listOf(row("delta.net"))
                val stale = vm.publishGeneration.incrementAndGet()
                vm.allRows = listOf(row("epsilon.org"))
                val fresh = vm.publishGeneration.incrementAndGet()

                vm.publishRows(generation = stale, total = 111)
                assertEquals("过期代际不得写 rows", published, vm.state.value.rows)
                assertEquals("过期代际不得写 total", 3, vm.state.value.total)

                vm.publishRows(generation = fresh, total = 222)
                assertEquals(
                    listOf("epsilon.org"),
                    vm.state.value.rows
                        .map { it.domain },
                )
                assertEquals(222, vm.state.value.total)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `replaceAllRowsIfCurrent only accepts the latest data generation`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm) { !it.loading && it.total == 3 }

                val generation = vm.dataGeneration.incrementAndGet()
                assertTrue("最新代际必须写入", vm.replaceAllRowsIfCurrent(generation, listOf(row("delta.net"))))
                assertEquals(listOf("delta.net"), vm.allRows.map { it.domain })

                vm.dataGeneration.incrementAndGet()
                assertFalse(
                    "更新的请求已占代, 旧快照不得写缓存",
                    vm.replaceAllRowsIfCurrent(generation, listOf(row("epsilon.org"))),
                )
                assertEquals("旧快照不得覆盖新缓存", listOf("delta.net"), vm.allRows.map { it.domain })
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `sort and filter publish immediately and use the latest query`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm) { !it.loading && it.total == 3 }
                val base = vm.publishGeneration.get()

                // query 已进 state 但 debounce 未到期: 排序/筛选必须立刻发布。
                // 两条断言之间不得有任何挂起: runTest 会在测试体等待真实线程时自动推进虚拟时间,
                // 挂起一次就可能让 debounce 提前触发, 代际计数就不再确定。
                vm.setQuery("beta")
                vm.setSort(DomainStatsSort.DOMAIN)
                runCurrent()
                assertEquals("排序不经过 debounce", base + 1, vm.publishGeneration.get())
                vm.setFilter(DomainStatsFilter.FAILED)
                runCurrent()
                assertEquals("筛选同样立刻发布", base + 2, vm.publishGeneration.get())

                // 两次立即发布都按最新 query "beta" 渲染: beta 无失败连接 → 空列表
                awaitState(vm) { it.rows.isEmpty() }
                assertEquals("beta", vm.state.value.query)
                assertEquals(DomainStatsFilter.FAILED, vm.state.value.filter)

                // 无论 debounce 是在上面的真实等待里被自动推进, 还是在这里到期, 都只发布一次
                advanceTimeBy(DomainStatsViewModel.QUERY_DEBOUNCE_MS)
                runCurrent()
                assertEquals("debounce 到期只再发布一次", base + 3, vm.publishGeneration.get())
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `a query with no matches empties rows but keeps the store total`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm) { !it.loading && it.total == 3 }

                vm.setQuery("zzz")
                advanceTimeBy(DomainStatsViewModel.QUERY_DEBOUNCE_MS)
                runCurrent()
                awaitState(vm) { it.rows.isEmpty() }
                assertEquals("total 是 store 口径, 不是筛选后的行数", 3, vm.state.value.total)
                assertEquals(DomainStatsStore.MAX_DOMAINS, vm.state.value.cap)

                vm.setQuery("")
                advanceTimeBy(DomainStatsViewModel.QUERY_DEBOUNCE_MS)
                runCurrent()
                awaitState(vm) { it.rows.size == 3 }
                assertEquals("", vm.state.value.query)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `empty store keeps state consistent`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = DomainStatsStore()
            val vm = createVm(store)
            try {
                runCurrent()
                awaitState(vm) { !it.loading }
                assertEquals(emptyList<DomainStatSnapshot>(), vm.state.value.rows)
                assertEquals(0, vm.state.value.total)
                assertEquals(0L, vm.state.value.trimmed)
                assertEquals(DomainStatsStore.MAX_DOMAINS, vm.state.value.cap)
                assertEquals(null, vm.state.value.message)

                val base = vm.publishGeneration.get()
                store.maxDomains = 4096
                vm.setQuery("anything")
                advanceTimeBy(DomainStatsViewModel.QUERY_DEBOUNCE_MS)
                runCurrent()
                assertEquals(base + 1, vm.publishGeneration.get())
                awaitState(vm) { it.cap == 4096 }
                assertEquals(emptyList<DomainStatSnapshot>(), vm.state.value.rows)
            } finally {
                vm.cancelAndDrain()
            }
        }

    /**
     * 预算上限: 64 个 distinct uid 解析完即封顶, 第 65 个**不再调用** [AppUidLabels.label]。
     * 页面 `appText` 对 map 里没有的 uid 退化成 `uid N`, 所以"没进 map"就是"显示 uid N"。
     */
    @Test
    fun `app label budget resolves at most 64 distinct uids`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val (uidLabels, calls) = countingAppUidLabels()
            val vm = createVm(DomainStatsStore(), uidLabels)
            try {
                vm.allRows = (0 until DomainStatsViewModel.MAX_APP_LABELS + 1).map { uid -> uidRow(uid) }
                vm.publishRows(generation = vm.publishGeneration.incrementAndGet())

                assertEquals(DomainStatsViewModel.MAX_APP_LABELS, vm.state.value.appLabels.size)
                // `calls` 是 HashSet 语义的记录, 顺序无意义; 断言"恰好解析了 64 个不同 uid"。
                assertEquals(DomainStatsViewModel.MAX_APP_LABELS, calls.size)
                assertEquals(calls.toSet(), vm.state.value.appLabels.keys)
                assertTrue("所有 uid 都来自输入范围", calls.all { it in 0..DomainStatsViewModel.MAX_APP_LABELS })
                assertEquals(
                    "预算满后必须恰有一个 uid 未解析 (UI 退化成 `uid N`)",
                    1,
                    (0..DomainStatsViewModel.MAX_APP_LABELS).count { it !in calls },
                )
            } finally {
                vm.cancelAndDrain()
            }
        }

    /**
     * 预算按 **distinct uid** 计, 不按出现次数: 同一 uid 重复出现 (同一行三个槽 / 后续行)
     * 只解析一次; 预算满后再出现直接跳过, 连 `containsKey` 都不必走到。
     */
    @Test
    fun `repeating a uid does not consume another budget slot`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val (uidLabels, calls) = countingAppUidLabels()
            val vm = createVm(DomainStatsStore(), uidLabels)
            try {
                val rows =
                    buildList {
                        add(uidRow(7, 7, 7))
                        for (uid in 100 until 163) add(uidRow(uid))
                        add(uidRow(7))
                    }
                vm.allRows = rows
                vm.publishRows(generation = vm.publishGeneration.incrementAndGet())

                assertEquals(DomainStatsViewModel.MAX_APP_LABELS, vm.state.value.appLabels.size)
                assertEquals(DomainStatsViewModel.MAX_APP_LABELS, calls.size)
                assertEquals("重复 uid 只解析一次", 1, calls.count { it == 7 })
            } finally {
                vm.cancelAndDrain()
            }
        }

    /**
     * 空白 label 照样占预算槽: [DomainStatsViewModel.collectAppLabel] 把 [AppUidLabels.label]
     * 的返回值原样放进 map, 判据是 `labels.size`, 与值无关 (同一轮发布里不会重试)。
     *
     * null 不可达: 生产 [AppUidLabels.label] 的返回类型是非空 `String`
     * (空串只对 uid < 0 返回, 而那种 uid 在调用前已被过滤), 所以只覆盖空白。
     * 若真 mock 出 null, `HashMap` 会把它当值存下, 预算同样被占用 (判据仍是 size) ——
     * 但那是 mock 才能造出的状态, 不是实现的行为。
     */
    @Test
    fun `blank label still occupies a budget slot`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val (uidLabels, calls) = countingAppUidLabels { "" }
            val vm = createVm(DomainStatsStore(), uidLabels)
            try {
                vm.allRows = (0 until DomainStatsViewModel.MAX_APP_LABELS + 1).map { uid -> uidRow(uid) }
                vm.publishRows(generation = vm.publishGeneration.incrementAndGet())

                assertEquals(DomainStatsViewModel.MAX_APP_LABELS, vm.state.value.appLabels.size)
                assertEquals("", vm.state.value.appLabels[0])
                assertEquals(DomainStatsViewModel.MAX_APP_LABELS, calls.size)
            } finally {
                vm.cancelAndDrain()
            }
        }

    /** 没有任何 uid (空行列表 / 三个槽全是 -1) 时: 空 map + 零次应用名查询。 */
    @Test
    fun `empty uid list produces an empty labels map`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val (uidLabels, calls) = countingAppUidLabels()
            val vm = createVm(DomainStatsStore(), uidLabels)
            try {
                assertEquals(emptyMap<Int, String>(), vm.resolveAppLabels(emptyList()))
                assertEquals(emptyMap<Int, String>(), vm.resolveAppLabels(listOf(row("no-uid.com"))))
                assertTrue("无 uid 时不得查询应用名", calls.isEmpty())
            } finally {
                vm.cancelAndDrain()
            }
        }

    /**
     * map 每次发布都重建 (新 HashMap), 旧 map 不被后续发布改写; 每轮都受 64 条上限约束。
     */
    @Test
    fun `labels map is rebuilt per publish and never exceeds the budget`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val (uidLabels, _) = countingAppUidLabels()
            val vm = createVm(DomainStatsStore(), uidLabels)
            try {
                vm.allRows = (0 until 100).map { uid -> uidRow(uid) }
                vm.publishRows(generation = vm.publishGeneration.incrementAndGet())
                val first = vm.state.value.appLabels
                assertEquals(DomainStatsViewModel.MAX_APP_LABELS, first.size)

                vm.allRows = listOf(uidRow(500))
                vm.publishRows(generation = vm.publishGeneration.incrementAndGet())
                val second = vm.state.value.appLabels
                assertEquals(mapOf(500 to "app 500"), second)
                assertNotSame("每次发布都重建 map, 不复用上一轮", first, second)
                assertEquals("旧 map 不被后续发布改写", DomainStatsViewModel.MAX_APP_LABELS, first.size)
            } finally {
                vm.cancelAndDrain()
            }
        }

    /**
     * 真实 store + 其余 mock 的 ViewModel。
     *
     * `adBlockMatcherSnapshot` 刻意不 stub: 生产代码对它 `runCatching`, null 即"广告侧未知",
     * 正好覆盖 matcher 不可用的分支。
     */
    private fun createVm(
        store: DomainStatsStore,
        uidLabels: AppUidLabels = mock(),
    ): DomainStatsViewModel {
        val settings =
            mock<SettingsDataStore> {
                on { useRemoteResolve } doReturn flowOf(false)
            }
        val domainList =
            mock<DomainListManager> {
                on { overlayVersion } doReturn MutableStateFlow(0L)
                on { matches(any()) } doReturn false
            }
        val exits =
            mock<ProxyExitRepository> {
                on { allExitsFlow } doReturn flowOf(emptyList<ProxyExit>())
            }
        val routing =
            mock<RoutingTableStore> {
                on { current() } doReturn RoutingSnapshot.DISABLED
                onBlocking { refresh() } doReturn RoutingSnapshot.DISABLED
            }
        return DomainStatsViewModel(
            store = store,
            suggestionStore = StatsSuggestionStore(),
            domainListManager = domainList,
            vpnController = mock(),
            domainIpResolver = mock(),
            settingsDataStore = settings,
            appUidProbe = mock(),
            appUidLabels = uidLabels,
            proxyExitRepository = exits,
            routingTableStore = routing,
            routingRuleEditor = mock(),
        )
    }

    /** 三行数据: alpha 1 次连接 / beta 3 次 (带真实 IP) / gamma 2 次。 */
    private fun seededStore(): DomainStatsStore =
        DomainStatsStore().apply {
            recordClose("alpha.com", false, 443, 10, 20, 0, CloseKind.CLIENT_CLOSED, 1_000)
            repeat(3) { recordClose("beta.com", false, 443, 10, 20, 0, CloseKind.CLIENT_CLOSED, 1_000) }
            repeat(2) { recordClose("gamma.com", false, 443, 10, 20, 0, CloseKind.CLIENT_CLOSED, 1_000) }
            attachRealIp("beta.com", listOf("1.2.3.4"))
        }

    private fun row(domain: String): DomainStatSnapshot =
        DomainStatSnapshot(
            domain = domain,
            isIpLiteral = false,
            connCount = 1,
            failedConnCount = 0,
            upBytes = 0,
            downBytes = 0,
            firstSeenAt = 0,
            lastSeenAt = 0,
            lastPort = 443,
            realIp = null,
            realIp2 = null,
        )

    /** 一行带 uid 槽的快照 (最多 3 槽, 其余保持 -1)。 */
    private fun uidRow(vararg uids: Int): DomainStatSnapshot {
        val slots = IntArray(DomainStatsStore.MAX_APP_UID_SLOTS) { -1 }
        uids.take(slots.size).forEachIndexed { index, uid -> slots[index] = uid }
        return row("row-${uids.joinToString("-")}.com")
            .copy(appUid1 = slots[0], appUid2 = slots[1], appUid3 = slots[2])
    }

    /**
     * 计数用 [AppUidLabels] mock: 按调用顺序记录每个 uid, 返回值由 [answer] 决定。
     * 用例里 [DomainStatsViewModel.resolveAppLabels] 都在测试线程同步调用, 普通 list 即可。
     */
    private fun countingAppUidLabels(answer: (Int) -> String = { "app $it" }): Pair<AppUidLabels, MutableList<Int>> {
        val calls = mutableListOf<Int>()
        val labels = mock<AppUidLabels>()
        whenever(labels.label(any())).thenAnswer { invocation ->
            val uid = invocation.arguments[0] as Int
            calls += uid
            answer(uid)
        }
        return labels to calls
    }

    /**
     * 有界等待 ViewModel 状态 (计划 §3.2 允许的词汇): ViewModel 的 `withContext(Default/IO)`
     * 跑在真实线程上, 所以等待也必须在真实调度器上按真实时间计时。
     */
    private suspend fun awaitState(
        vm: DomainStatsViewModel,
        predicate: (DomainStatsUiState) -> Boolean,
    ): DomainStatsUiState =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { vm.state.first(predicate) }
        }

    /**
     * 取消 ViewModel 作用域并等它的子协程全部结束。
     *
     * 只 `cancel()` 不 join 会偶发失败 (实测 1/40): 在途 `withContext(Dispatchers.Default)`
     * 的续体可能在下个用例的 `Dispatchers.resetMain()` 之后才回到 Main, JUnit 报
     * `Dispatchers.Main was accessed ... after Dispatchers.resetMain()`。join 之后 Main 仍处于
     * 已设置状态, 取消链完整收尾。超时有界 (join 本身没有延迟, 正常是毫秒级)。
     */
    private suspend fun DomainStatsViewModel.cancelAndDrain() {
        viewModelScope.cancel()
        val job = viewModelScope.coroutineContext[Job] ?: return
        // 超时必须按真实时间计: runTest 会在测试体挂起时自动推进虚拟时间, 虚拟超时会先于
        // 真实线程上的收尾触发 (实测 5/40), 所以把有界 join 放到真实调度器上。
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { job.join() }
        }
    }

    private companion object {
        /** 真实线程等待的上限; 超时即用例失败 (不会挂死 CI)。 */
        const val AWAIT_TIMEOUT_MS = 5_000L
    }
}
