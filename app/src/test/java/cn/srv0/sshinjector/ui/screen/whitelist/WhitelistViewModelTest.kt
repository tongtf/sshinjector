package cn.srv0.sshinjector.ui.screen.whitelist

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.WhitelistApp
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.repository.ServerStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.wheneverBlocking
import java.io.IOException

/**
 * WhitelistViewModel 的写路径串行、批量增量、加载单飞与失败兜底
 * (测试计划 N2-04, 2026-12-23)。
 *
 * 基座: 假 [ServerStore] (白名单状态用 [MutableStateFlow] 承载, 写操作可被 [FakeServerStore.writeGate]
 * 闸住) + mock 的 [InstalledAppsSource]/[SettingsDataStore]。全程 `StandardTestDispatcher` 虚拟时间,
 * 不 sleep、不无界等待; 每个用例结束取消 `viewModelScope`, 错误分支的用例隔离 [AppLogHub]。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WhitelistViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        // 进程级 object: 节流表与 replay 缓存会跨用例残留 (照抄 AppLogHubTest 的隔离方式)
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    // ===== 1. 写路径串行 + 最后一次请求胜出 =====

    @Test
    fun `overlapping enable and disable writes serialize and the last request wins`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = FakeServerStore()
            val vm = WhitelistViewModel(store, mock(), settings())
            try {
                runCurrent()
                store.writeGate = CompletableDeferred()
                vm.togglePackage(PKG, "App", enabled = true)
                runCurrent()
                assertEquals("第一条写必须已进入 store 并被闸住", listOf("add:$PKG"), store.writeLog)

                vm.togglePackage(PKG, "App", enabled = false)
                runCurrent()
                assertEquals("第一条未完成时第二条不得先落库", listOf("add:$PKG"), store.writeLog)

                store.writeGate!!.complete(Unit)
                advanceUntilIdle()

                assertEquals("落库顺序 = 调用顺序", listOf("add:$PKG", "remove:$PKG"), store.writeLog)
                assertEquals(
                    "最终 store 状态 = 最后一次请求 (取消)",
                    emptyList<WhitelistApp>(),
                    store.whitelist.value,
                )
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 2. 批量增量: 只写差异, 一次事务 =====

    @Test
    fun `batch enable writes only the added packages in one transaction`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = FakeServerStore(listOf(WhitelistApp(OLD, "Old")))
            val vm = WhitelistViewModel(store, mock(), settings())
            try {
                runCurrent()
                val emissions = mutableListOf<Set<String>>()
                // 前台收集: advanceUntilIdle 在 coroutines-test 1.10.1 不执行 backgroundScope 的任务。
                val collectJob = vm.enabledPackages.onEach { emissions += it }.launchIn(this)
                runCurrent()
                assertEquals("基线只有已启用的一条", listOf(setOf(OLD)), emissions)

                val apps =
                    listOf(
                        InstalledApp(OLD, "Old", isSystem = false),
                        InstalledApp(N1, "N1", isSystem = false),
                        InstalledApp(N2, "N2", isSystem = false),
                        InstalledApp(N1, "N1 duplicate", isSystem = false),
                    )
                vm.setPackagesEnabled(apps, enabled = true)
                advanceUntilIdle()

                assertEquals("批量写只能有一次事务", 1, store.batchWrites.size)
                assertEquals(
                    "只提交与最新集合不同的条目 (去重)",
                    listOf(N1, N2),
                    store.batchWrites
                        .single()
                        .first
                        .map { it.packageName },
                )
                assertTrue(store.batchWrites.single().second)
                assertTrue("不得逐条写", store.writeLog.isEmpty())
                assertEquals("UI 状态只更新一次", 2, emissions.size)
                assertEquals(setOf(OLD, N1, N2), emissions.last())
                collectJob.cancel()
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `batch disable writes only the removed packages`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store =
                FakeServerStore(
                    listOf(
                        WhitelistApp("com.example.a", "A"),
                        WhitelistApp("com.example.b", "B"),
                        WhitelistApp("com.example.c", "C"),
                    ),
                )
            val vm = WhitelistViewModel(store, mock(), settings())
            try {
                runCurrent()
                vm.setPackagesEnabled(
                    listOf(
                        InstalledApp("com.example.a", "A", isSystem = false),
                        InstalledApp("com.example.c", "C", isSystem = false),
                    ),
                    enabled = false,
                )
                advanceUntilIdle()

                assertEquals(1, store.batchWrites.size)
                assertEquals(
                    listOf("com.example.a", "com.example.c"),
                    store.batchWrites
                        .single()
                        .first
                        .map { it.packageName },
                )
                assertFalse(store.batchWrites.single().second)
                assertEquals(setOf("com.example.b"), vm.enabledPackages.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 3. 加载单飞 =====

    @Test
    fun `loadApps is single flight while in flight and reads again after completion`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val gate = CompletableDeferred<Unit>()
            val forceFlags = mutableListOf<Boolean>()
            val source = mock<InstalledAppsSource>()
            wheneverBlocking { source.load(any()) } doSuspendableAnswer { invocation ->
                forceFlags += invocation.getArgument<Boolean>(0)
                gate.await()
                listOf(InstalledApp("com.example.one", "One", isSystem = false))
            }
            val vm = WhitelistViewModel(FakeServerStore(), source, settings())
            try {
                vm.loadApps()
                runCurrent()
                assertEquals("首次加载进入 source", 1, forceFlags.size)
                assertTrue(vm.isLoading.value)

                vm.loadApps()
                vm.refreshApps()
                runCurrent()
                assertEquals("在途期间重复调用必须被单飞闸忽略", 1, forceFlags.size)

                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(listOf("com.example.one"), vm.cachedApps.value.map { it.packageName })
                assertTrue(vm.appsLoaded.value)
                assertFalse(vm.isLoading.value)

                vm.refreshApps()
                advanceUntilIdle()
                assertEquals("完成后再次调用必须重新读取", 2, forceFlags.size)
                assertFalse("首次加载用缓存", forceFlags[0])
                assertTrue("refresh 必须强制刷新", forceFlags[1])
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 4. 失败路径: 消息可见 + 不卡加载旗标 + 保留旧缓存 =====

    @Test
    fun `load failure is logged and clears the loading flag while keeping the old cache`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var fail = false
            var calls = 0
            val source = mock<InstalledAppsSource>()
            wheneverBlocking { source.load(any()) } doSuspendableAnswer {
                calls++
                if (fail) throw IOException("package manager unavailable")
                listOf(InstalledApp("com.example.kept", "Kept", isSystem = false))
            }
            val vm = WhitelistViewModel(FakeServerStore(), source, settings())
            try {
                vm.loadApps()
                advanceUntilIdle()
                assertEquals(listOf("com.example.kept"), vm.cachedApps.value.map { it.packageName })

                fail = true
                vm.loadApps()
                advanceUntilIdle()

                assertTrue("失败必须提示重试", vm.loadFailed.value)
                assertTrue("失败也要结束首载标记, 不能永久转圈", vm.appsLoaded.value)
                assertFalse("加载旗标必须收起", vm.isLoading.value)
                assertEquals(
                    "失败不得清空旧缓存",
                    listOf("com.example.kept"),
                    vm.cachedApps.value.map { it.packageName },
                )
                val failureLogs =
                    AppLogHub.logFlow.replayCache.filter {
                        it.level == LogLevel.WARNING && it.message.startsWith("应用列表加载失败")
                    }
                assertEquals("失败必须进应用内日志 (无 adb 时唯一可见面)", 1, failureLogs.size)

                fail = false
                vm.refreshApps()
                advanceUntilIdle()
                assertEquals("失败后必须还能重试", 3, calls)
                assertFalse("重试成功后清掉失败提示", vm.loadFailed.value)
                assertTrue(vm.appsLoaded.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 5. 空选/已是目标状态 = no-op =====

    @Test
    fun `empty or already-satisfied selections never write`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = FakeServerStore(listOf(WhitelistApp("com.example.on", "On")))
            val vm = WhitelistViewModel(store, mock(), settings())
            try {
                runCurrent()
                vm.setPackagesEnabled(emptyList(), enabled = true)
                vm.setPackagesEnabled(
                    listOf(InstalledApp("com.example.on", "On", isSystem = false)),
                    enabled = true,
                )
                vm.togglePackage("com.example.on", "On", enabled = true)
                advanceUntilIdle()

                assertTrue("空选/已是目标状态都不得写库", store.writeLog.isEmpty())
                assertTrue(store.batchWrites.isEmpty())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 辅助 =====

    private fun settings(): SettingsDataStore =
        mock<SettingsDataStore> {
            on { dnsMode } doReturn flowOf(0)
        }

    private companion object {
        const val PKG = "com.example.app"
        const val OLD = "com.example.old"
        const val N1 = "com.example.n1"
        const val N2 = "com.example.n2"
    }
}

/**
 * 白名单写路径的假 [ServerStore]。
 *
 * - [whitelist] 是白名单权威状态, ViewModel 的 init 收集器从它同步 UI 状态;
 * - [writeGate] 非空时每条写先记 [writeLog] 再等闸 (模拟慢事务), 用来证明第二条写
 *   在第一条完成前进不了 store (writeMutex 串行);
 * - [batchWrites] 记录批量事务的入参, 用于断言"只提交差异 + 只调一次"。
 */
private class FakeServerStore(
    initial: List<WhitelistApp> = emptyList(),
) : ServerStore {
    val whitelist = MutableStateFlow(initial)
    override val enabledWhitelistFlow: Flow<List<WhitelistApp>> = whitelist

    var writeGate: CompletableDeferred<Unit>? = null
    val writeLog = mutableListOf<String>()
    val batchWrites = mutableListOf<Pair<List<WhitelistApp>, Boolean>>()

    override suspend fun addToWhitelist(app: WhitelistApp) {
        writeLog += "add:${app.packageName}"
        writeGate?.await()
        whitelist.value = whitelist.value.filterNot { it.packageName == app.packageName } + app
    }

    override suspend fun removeFromWhitelist(packageName: String) {
        writeLog += "remove:$packageName"
        writeGate?.await()
        whitelist.value = whitelist.value.filterNot { it.packageName == packageName }
    }

    override suspend fun setWhitelistPackages(
        apps: List<WhitelistApp>,
        enabled: Boolean,
    ) {
        batchWrites += apps to enabled
        writeGate?.await()
        val names = apps.map { it.packageName }.toSet()
        whitelist.value =
            if (enabled) {
                whitelist.value.filterNot { it.packageName in names } + apps
            } else {
                whitelist.value.filterNot { it.packageName in names }
            }
    }

    // 以下成员 WhitelistViewModel 不使用, 由测试假件显式拒绝以暴露误用。
    override suspend fun getAllServers(): List<ServerConfig> = unused()

    override val allServersFlow: Flow<List<ServerConfig>>
        get() = unused()

    override val activeServerFlow: Flow<ServerConfig?>
        get() = unused()

    override suspend fun getServerById(id: Long): ServerConfig? = unused()

    override suspend fun saveServerEdit(
        existingId: Long,
        incoming: ServerConfig,
        setAsDefault: Boolean,
    ): Long = unused()

    override suspend fun migrateLegacyPlaintextPasswords(): Int = unused()

    override suspend fun resetHostKeyFingerprint(serverId: Long) = unused()

    override suspend fun deleteServer(id: Long) = unused()

    override suspend fun setActiveServer(id: Long) = unused()

    override suspend fun deactivateAllServers() = unused()

    override suspend fun getEnabledPackageNames(): List<String> = unused()
}

private fun unused(): Nothing = error("FakeServerStore member not used by WhitelistViewModel")
