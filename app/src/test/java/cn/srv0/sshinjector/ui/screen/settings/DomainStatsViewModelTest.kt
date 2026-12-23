package cn.srv0.sshinjector.ui.screen.settings

import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.usecase.DomainIpResolver
import cn.srv0.sshinjector.domain.usecase.DomainResolveResult
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.ResolvePath
import cn.srv0.sshinjector.domain.vpn.CloseKind
import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.StatsSuggestionStore
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleEditor
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTextStore
import cn.srv0.sshinjector.testing.MainDispatcherRule
import cn.srv0.sshinjector.testing.awaitState
import cn.srv0.sshinjector.testing.cancelAndDrain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.wheneverBlocking
import java.io.IOException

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
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Test
    fun `search is debounced and only the last query publishes`() =
        runTest(mainRule.testDispatcher) {
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }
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

                awaitState(vm.state) { it.rows.map { row -> row.domain } == listOf("gamma.com") }
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `stale publish generation cannot overwrite newer rows`() =
        runTest(mainRule.testDispatcher) {
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }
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
        runTest(mainRule.testDispatcher) {
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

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
        runTest(mainRule.testDispatcher) {
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }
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
                awaitState(vm.state) { it.rows.isEmpty() }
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
        runTest(mainRule.testDispatcher) {
            val vm = createVm(seededStore())
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.setQuery("zzz")
                advanceTimeBy(DomainStatsViewModel.QUERY_DEBOUNCE_MS)
                runCurrent()
                awaitState(vm.state) { it.rows.isEmpty() }
                assertEquals("total 是 store 口径, 不是筛选后的行数", 3, vm.state.value.total)
                assertEquals(DomainStatsStore.MAX_DOMAINS, vm.state.value.cap)

                vm.setQuery("")
                advanceTimeBy(DomainStatsViewModel.QUERY_DEBOUNCE_MS)
                runCurrent()
                awaitState(vm.state) { it.rows.size == 3 }
                assertEquals("", vm.state.value.query)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `empty store keeps state consistent`() =
        runTest(mainRule.testDispatcher) {
            val store = DomainStatsStore()
            val vm = createVm(store)
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading }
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
                awaitState(vm.state) { it.cap == 4096 }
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
        runTest(mainRule.testDispatcher) {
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
        runTest(mainRule.testDispatcher) {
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
        runTest(mainRule.testDispatcher) {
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
        runTest(mainRule.testDispatcher) {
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
        runTest(mainRule.testDispatcher) {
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

    // ===== P1-4: 解析真实 IP (单飞 / 远端成功 / 回退 / 失败) =====

    /**
     * 单飞: 解析在途时第二次调用直接忽略 (不改 `resolving`, 不再进 resolver);
     * 完成后 `resolving` 归 null 且下一次调用重新被接受。
     */
    @Test
    fun `resolveRealIp is single flight and clears resolving on success`() =
        runTest(mainRule.testDispatcher) {
            val gate = CompletableDeferred<Unit>()
            val (resolver, calls) =
                resolving { _, _ ->
                    gate.await()
                    DomainResolveResult(listOf("9.9.9.9"), ResolvePath.REMOTE)
                }
            val store = seededStore()
            val vm = createVm(store, resolver = resolver)
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.resolveRealIp("alpha.com")
                runCurrent()
                assertEquals("alpha.com", vm.state.value.resolving)
                assertEquals(1, calls.size)

                vm.resolveRealIp("beta.com")
                runCurrent()
                assertEquals("在途解析期间的第二次点击必须被忽略", 1, calls.size)
                assertEquals("被忽略的调用不得改写 resolving", "alpha.com", vm.state.value.resolving)

                gate.complete(Unit)
                awaitState(vm.state) { it.resolving == null }
                assertEquals(1, calls.size)
                assertEquals(
                    "成功结果必须回写 store",
                    "9.9.9.9",
                    store.snapshot().first { it.domain == "alpha.com" }.realIp,
                )

                vm.resolveRealIp("beta.com")
                runCurrent()
                assertEquals("完成后再次解析必须被接受", 2, calls.size)
                awaitState(vm.state) { it.resolving == null }
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `resolveRealIp remote success attaches both ips and publishes the row`() =
        runTest(mainRule.testDispatcher) {
            val (resolver, calls) =
                resolving { _, _ ->
                    DomainResolveResult(listOf("8.8.4.4", "8.8.8.8"), ResolvePath.REMOTE)
                }
            val store = seededStore()
            val vm = createVm(store, resolver = resolver, remoteResolve = true)
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 && it.useRemoteResolve }

                vm.resolveRealIp("beta.com")
                runCurrent()
                awaitState(vm.state) { state ->
                    state.resolving == null && state.rows.any { it.domain == "beta.com" && it.realIp == "8.8.4.4" }
                }

                assertEquals("开关打开时远端腿必须被请求", listOf("beta.com" to true), calls)
                assertNull("成功路径不得留下一次性消息", vm.state.value.message)
                assertFalse(vm.state.value.remoteUnavailable)
                val beta = store.snapshot().first { it.domain == "beta.com" }
                assertEquals("真实 IP 整对覆盖", "8.8.4.4", beta.realIp)
                assertEquals("8.8.8.8", beta.realIp2)
                assertEquals(2, beta.realIpTotal)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `resolveRealIp local fallback flags remote unavailable`() =
        runTest(mainRule.testDispatcher) {
            val (resolver, _) =
                resolving { _, _ ->
                    DomainResolveResult(listOf("5.5.5.5"), ResolvePath.LOCAL_FALLBACK)
                }
            val store = seededStore()
            val vm = createVm(store, resolver = resolver, remoteResolve = true)
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.resolveRealIp("alpha.com")
                runCurrent()
                awaitState(vm.state) { it.resolving == null }

                assertTrue("远端不可用必须标注在页面上", vm.state.value.remoteUnavailable)
                assertEquals(DomainStatsViewModel.MSG_REMOTE_UNAVAILABLE, vm.state.value.message)
                assertEquals(
                    "回退本地仍要拿到 IP",
                    "5.5.5.5",
                    store.snapshot().first { it.domain == "alpha.com" }.realIp,
                )
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `resolveRealIp empty ips reports unavailable and keeps the fallback flag`() =
        runTest(mainRule.testDispatcher) {
            val answers =
                ArrayDeque(
                    listOf(
                        DomainResolveResult(emptyList(), ResolvePath.LOCAL),
                        DomainResolveResult(emptyList(), ResolvePath.LOCAL_FALLBACK),
                    ),
                )
            val (resolver, calls) = resolving { _, _ -> answers.removeFirst() }
            val store = seededStore()
            val vm = createVm(store, resolver = resolver, remoteResolve = true)
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.resolveRealIp("alpha.com")
                runCurrent()
                awaitState(vm.state) { it.resolving == null }
                assertEquals(DomainStatsViewModel.MSG_IP_UNAVAILABLE, vm.state.value.message)
                assertFalse("本地路径没有回退, 不得标注远端不可用", vm.state.value.remoteUnavailable)

                vm.consumeMessage()
                vm.resolveRealIp("alpha.com")
                runCurrent()
                awaitState(vm.state) { it.resolving == null && it.remoteUnavailable }
                assertEquals(
                    "空结果仍报不可用 (不是远端不可用)",
                    DomainStatsViewModel.MSG_IP_UNAVAILABLE,
                    vm.state.value.message,
                )
                assertTrue("回退路径即使无 IP 也必须标注远端不可用", vm.state.value.remoteUnavailable)
                assertEquals(2, calls.size)
                assertNull("空结果不得写 IP", store.snapshot().first { it.domain == "alpha.com" }.realIp)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `resolveRealIp failure clears resolving and reports the failure`() =
        runTest(mainRule.testDispatcher) {
            val (resolver, calls) = resolving { _, _ -> throw IllegalStateException("lookup exploded") }
            val vm = createVm(seededStore(), resolver = resolver)
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.resolveRealIp("alpha.com")
                runCurrent()
                awaitState(vm.state) { it.resolving == null }

                assertEquals("异常路径必须清掉 resolving", null, vm.state.value.resolving)
                assertEquals(DomainStatsViewModel.MSG_RESOLVE_FAILED, vm.state.value.message)
                assertEquals(1, calls.size)
            } finally {
                vm.cancelAndDrain()
            }
        }

    // ===== P1-5: 一键出口与撤销 =====

    @Test
    fun `applyDomainExit writes once through the editor and enables undo`() =
        runTest(mainRule.testDispatcher) {
            val textStore = FakeRoutingTextStore(initialRules = "")
            val routing = routingStore()
            val vm = createVm(seededStore(), routing = routing, routingEditor = RoutingRuleEditor(textStore, routing))
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.setDomainExit("alpha.com", "hk")
                runCurrent()

                assertEquals("规则只写一次 (经 RoutingRuleEditor)", 1, textStore.writes.size)
                assertTrue("新规则必须落进文本", textStore.rules.value.contains("alpha.com -> hk"))
                assertEquals("撤销凭据 = 应用前的完整文本", "", vm.routingUndoText)
                assertTrue(vm.state.value.routingCanUndo)
                assertEquals(DomainStatsViewModel.MSG_ROUTING_APPLIED, vm.state.value.routingMessage)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `applyDomainExit reports applied but disabled when multi exit is off`() =
        runTest(mainRule.testDispatcher) {
            val textStore = FakeRoutingTextStore(initialRules = "", initialEnabled = false)
            val routing = routingStore()
            val vm = createVm(seededStore(), routing = routing, routingEditor = RoutingRuleEditor(textStore, routing))
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.setDomainExit("alpha.com", "hk")
                runCurrent()

                assertEquals(1, textStore.writes.size)
                assertTrue("写成功就仍可撤销", vm.state.value.routingCanUndo)
                assertEquals(DomainStatsViewModel.MSG_ROUTING_APPLIED_DISABLED, vm.state.value.routingMessage)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `applyDomainExit unchanged target writes nothing and cannot be undone`() =
        runTest(mainRule.testDispatcher) {
            val textStore = FakeRoutingTextStore(initialRules = "alpha.com -> hk\n")
            val routing = routingStore()
            val vm = createVm(seededStore(), routing = routing, routingEditor = RoutingRuleEditor(textStore, routing))
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.setDomainExit("alpha.com", "hk")
                runCurrent()

                assertTrue("同一出口不得写库", textStore.writes.isEmpty())
                assertNull("没写成功就没有撤销凭据", vm.routingUndoText)
                assertFalse(vm.state.value.routingCanUndo)
                assertEquals(DomainStatsViewModel.MSG_ROUTING_UNCHANGED, vm.state.value.routingMessage)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `applyDomainExit rejects non domain targets without touching the editor`() =
        runTest(mainRule.testDispatcher) {
            val textStore = FakeRoutingTextStore()
            val routing = routingStore()
            val vm = createVm(seededStore(), routing = routing, routingEditor = RoutingRuleEditor(textStore, routing))
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.setDomainExit("1.2.3.4", "hk")
                runCurrent()
                assertEquals(DomainStatsViewModel.MSG_ROUTING_FAILED, vm.state.value.routingMessage)
                assertFalse(vm.state.value.routingCanUndo)

                vm.applySuggestion("1.2.3.4", "hk")
                runCurrent()
                assertEquals(
                    "建议卡片用独立失败文案",
                    DomainStatsViewModel.MSG_ROUTING_FAILED_APPLY,
                    vm.state.value.routingMessage,
                )

                vm.consumeRoutingMessage()
                vm.setDomainExit("   ", "hk")
                runCurrent()
                assertNull("空域名是静默 no-op (与实现一致)", vm.state.value.routingMessage)
                assertTrue("非法目标不得触达编辑器", textStore.writes.isEmpty())
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `applyDomainExit failure reports the failure and disables undo`() =
        runTest(mainRule.testDispatcher) {
            val textStore = FakeRoutingTextStore().apply { failWrites = true }
            val routing = routingStore()
            val vm = createVm(seededStore(), routing = routing, routingEditor = RoutingRuleEditor(textStore, routing))
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.setDomainExit("alpha.com", "hk")
                runCurrent()

                assertEquals(DomainStatsViewModel.MSG_ROUTING_FAILED, vm.state.value.routingMessage)
                assertFalse("失败不得留下撤销按钮", vm.state.value.routingCanUndo)
                assertNull(vm.routingUndoText)
                assertTrue(textStore.writes.isEmpty())
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `undoRouting restores the previous text verbatim and clears the token`() =
        runTest(mainRule.testDispatcher) {
            val initial = "example.com -> hk\n"
            val textStore = FakeRoutingTextStore(initialRules = initial)
            val routing = routingStore()
            val vm = createVm(seededStore(), routing = routing, routingEditor = RoutingRuleEditor(textStore, routing))
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.setDomainExit("alpha.com", "hk")
                runCurrent()
                val applied = textStore.rules.value
                assertEquals(initial, vm.routingUndoText)
                awaitState(vm.state) { !it.loading }

                vm.undoRouting()
                runCurrent()

                assertEquals("撤销 = 原样回写应用前快照", initial, textStore.rules.value)
                assertEquals(listOf(applied, initial), textStore.writes)
                assertNull(vm.routingUndoText)
                assertFalse(vm.state.value.routingCanUndo)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `failed undo keeps the token so it can be retried`() =
        runTest(mainRule.testDispatcher) {
            val initial = "example.com -> hk\n"
            val textStore = FakeRoutingTextStore(initialRules = initial)
            val routing = routingStore()
            val vm = createVm(seededStore(), routing = routing, routingEditor = RoutingRuleEditor(textStore, routing))
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.setDomainExit("alpha.com", "hk")
                runCurrent()
                val applied = textStore.rules.value
                awaitState(vm.state) { !it.loading }

                textStore.failWrites = true
                vm.undoRouting()
                runCurrent()

                assertEquals("失败的撤销不得丢掉凭据", initial, vm.routingUndoText)
                assertTrue("撤销按钮必须留着供重试", vm.state.value.routingCanUndo)
                assertEquals(DomainStatsViewModel.MSG_ROUTING_FAILED, vm.state.value.routingMessage)
                assertEquals("失败的撤销不得改文本", applied, textStore.rules.value)

                textStore.failWrites = false
                vm.undoRouting()
                runCurrent()
                assertEquals(initial, textStore.rules.value)
                assertNull(vm.routingUndoText)
                assertFalse(vm.state.value.routingCanUndo)
            } finally {
                vm.cancelAndDrain()
            }
        }

    @Test
    fun `undoRouting without a token does nothing`() =
        runTest(mainRule.testDispatcher) {
            val textStore = FakeRoutingTextStore()
            val routing = routingStore()
            val vm = createVm(seededStore(), routing = routing, routingEditor = RoutingRuleEditor(textStore, routing))
            try {
                runCurrent()
                awaitState(vm.state) { !it.loading && it.total == 3 }

                vm.undoRouting()
                runCurrent()

                assertTrue("没有撤销凭据时不得写库", textStore.writes.isEmpty())
                assertNull(vm.state.value.routingMessage)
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
    @Suppress("LongParameterList") // 测试装配: 每个依赖都显式可见
    private fun createVm(
        store: DomainStatsStore,
        uidLabels: AppUidLabels = mock(),
        resolver: DomainIpResolver = mock(),
        routing: RoutingTableStore = routingStore(),
        routingEditor: RoutingRuleEditor = mock(),
        remoteResolve: Boolean = false,
    ): DomainStatsViewModel {
        val settings =
            mock<SettingsDataStore> {
                on { useRemoteResolve } doReturn flowOf(remoteResolve)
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
        return DomainStatsViewModel(
            store = store,
            suggestionStore = StatsSuggestionStore(),
            domainListManager = domainList,
            vpnController = mock(),
            domainIpResolver = resolver,
            settingsDataStore = settings,
            appUidProbe = mock(),
            appUidLabels = uidLabels,
            proxyExitRepository = exits,
            routingTableStore = routing,
            routingRuleEditor = routingEditor,
        )
    }

    private fun routingStore(): RoutingTableStore =
        mock {
            on { current() } doReturn RoutingSnapshot.DISABLED
            onBlocking { refresh() } doReturn RoutingSnapshot.DISABLED
        }

    /**
     * 可挂起的 [DomainIpResolver] 替身: 记录每次 `(域名, 是否走远端)` 并返回 [answer]。
     * 用 [doSuspendableAnswer] 而不是阻塞闩锁 —— 挂起点让虚拟时钟继续可用。
     */
    private fun resolving(
        answer: suspend (domain: String, useRemote: Boolean) -> DomainResolveResult,
    ): Pair<DomainIpResolver, MutableList<Pair<String, Boolean>>> {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val resolver = mock<DomainIpResolver>()
        wheneverBlocking { resolver.resolve(any(), any()) } doSuspendableAnswer { invocation ->
            val domain = invocation.getArgument<String>(0)
            val useRemote = invocation.getArgument<Boolean>(1)
            calls += domain to useRemote
            answer(domain, useRemote)
        }
        return resolver to calls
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
     * 真实 [RoutingRuleEditor] 的文本存储替身: [writes] 记录每一次真实落盘 (含撤销的回写),
     * [failWrites] 让下一次写入抛异常以覆盖失败分支。
     * 读走 [MutableStateFlow], 与生产语义一致。
     */
    private class FakeRoutingTextStore(
        initialRules: String = "",
        initialEnabled: Boolean = true,
    ) : RoutingTextStore {
        val rules = MutableStateFlow(initialRules)
        private val enabled = MutableStateFlow(initialEnabled)
        val writes = mutableListOf<String?>()
        var failWrites = false

        override val multiExitEnabled: Flow<Boolean> get() = enabled
        override val multiExitRules: Flow<String> get() = rules

        override suspend fun setMultiExitRules(rules: String?) {
            if (failWrites) throw IOException("simulated datastore failure")
            writes += rules
            this.rules.value = rules.orEmpty()
        }
    }
}
