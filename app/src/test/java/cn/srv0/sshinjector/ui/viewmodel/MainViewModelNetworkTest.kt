package cn.srv0.sshinjector.ui.viewmodel

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ConnectionStats
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.testing.MainDispatcherRule
import cn.srv0.sshinjector.vpn.VpnNetworkMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * `MainViewModel` 的网络信息刷新 (N2 backlog: 网络观察者)。
 *
 * 覆盖四条链路:
 * 1. init 的首次 `loadNetworkInfo` 填充 IPv4/IPv6/DNS 字段;
 * 2. [VpnNetworkMonitor.physicalNetworkState] 的新 revision 经 500ms 去抖后刷新一次;
 * 3. 连续 revision 由 `collectLatest` 合并成一次刷新 (只保留最后一次);
 * 4. VPN 状态兜底: 非 Connected 迁移刷新, Connected 跳过 (由 `observeVpnState` 负责,
 *    否则同一事件刷新两次)。
 *
 * 基座: [MainDispatcherRule] 提供 [kotlinx.coroutines.test.StandardTestDispatcher] 作 Main
 * (与 `runTest` 共享 scheduler), 依赖全部 mock, 虚拟时间精确推进。
 * `loadNetworkInfo` 里有一段真实的 `withContext(Dispatchers.IO)`, 它的续体只能由测试线程
 * 自己 `runCurrent()` 取回: **不能**在测试体里挂起等待 (如常见的
 * `withContext(Dispatchers.Default) { withTimeout { … } }`) —— `MainViewModel` 的 init
 * 还有 `while(true)` 轮询, `runTest` 会在测试体挂起期间把虚拟时间不断推进到下一个延迟
 * 任务, 永不收敛。所以等待统一走 [runMainUntil] (有界自旋, 不 sleep)。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelNetworkTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    // 进程级 object: 节流表与 replay 缓存会跨用例残留 (VpnNetworkMonitor 的回调会写 INFO 日志)
    @Before
    fun setUp() {
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @Test
    fun `initial refresh populates ipv4 ipv6 and dns mode`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                runMainUntil { fixture.dnsCollections >= INITIAL_COLLECTIONS }
                assertEquals(
                    "observeDnsModeChanges + 首次 loadNetworkInfo 各收集一次",
                    INITIAL_COLLECTIONS,
                    fixture.dnsCollections,
                )

                val ui = fixture.ui
                assertEquals(DNS_MODE_WHITELIST, ui.dnsModeValue)
                assertEquals("res-${R.string.dashboard_dns_whitelist}", ui.dnsMode)
                // IPv4/IPv6 来自真实 NetworkInterface, JVM 里不可注入 → 只断言"地址或安全占位符"
                assertTrue(
                    "IPv4 必须是地址或安全占位符: ${ui.deviceIpv4}",
                    ui.deviceIpv4 == "---" || ui.deviceIpv4.matches(IPV4),
                )
                assertTrue(
                    "IPv6 必须是地址或安全占位符: ${ui.deviceIpv6}",
                    ui.deviceIpv6 == "---" || ui.deviceIpv6.contains(":"),
                )
                assertEquals("没有活动网络时详情是安全占位符", "-", ui.networkDetail)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `one physical network revision refreshes exactly once after the debounce`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                runMainUntil { fixture.dnsCollections >= INITIAL_COLLECTIONS }
                val base = fixture.dnsCollections

                fixture.publishNetworkRevision(NETWORK_ID)
                advanceTimeBy(MainViewModel.NETWORK_INFO_REFRESH_DEBOUNCE_MS - 1)
                runCurrent()
                assertEquals("去抖窗口内不得刷新", base, fixture.dnsCollections)

                advanceTimeBy(1)
                runCurrent()
                runMainUntil { fixture.dnsCollections >= base + 1 }
                assertEquals("新 revision 必须刷新一次", base + 1, fixture.dnsCollections)

                advanceTimeBy(1_000)
                runCurrent()
                assertEquals("同一 revision 只刷新一次", base + 1, fixture.dnsCollections)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `rapid physical network revisions collapse into a single refresh`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                runMainUntil { fixture.dnsCollections >= INITIAL_COLLECTIONS }
                val base = fixture.dnsCollections

                // 300ms 一条: 三条之后只应保留最后一条的去抖窗口 (collectLatest 取消前一次)
                fixture.publishNetworkRevision(1L)
                advance(300)
                fixture.publishNetworkRevision(2L)
                advance(300)
                fixture.publishNetworkRevision(3L)
                advance(MainViewModel.NETWORK_INFO_REFRESH_DEBOUNCE_MS - 1)
                assertEquals("最后一次 revision 的去抖窗口未到", base, fixture.dnsCollections)

                advance(1)
                runMainUntil { fixture.dnsCollections >= base + 1 }
                assertEquals("三次 revision 只能刷新一次", base + 1, fixture.dnsCollections)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `vpn state fallback refreshes on non connected transitions and skips connected`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                runMainUntil { fixture.dnsCollections >= INITIAL_COLLECTIONS }
                val base = fixture.dnsCollections

                // 非 Connected 迁移 → 500ms 后刷新一次
                fixture.vpnState.value = VpnState(status = VpnState.VpnStatus.Disconnecting)
                advance(MainViewModel.NETWORK_INFO_REFRESH_DEBOUNCE_MS - 1)
                assertEquals("兜底刷新同样有 500ms 去抖", base, fixture.dnsCollections)
                advance(1)
                runMainUntil { fixture.dnsCollections >= base + 1 }
                assertEquals(base + 1, fixture.dnsCollections)

                // Connected → observeVpnState 立即刷新, 兜底必须跳过 (不得排队第二次)
                fixture.networkDetailCalls.clear()
                fixture.vpnState.value = VpnState(status = VpnState.VpnStatus.Connected, verified = true)
                runMainUntil { fixture.dnsCollections >= base + 2 }
                assertEquals("Connected 由 observeVpnState 立即刷新", base + 2, fixture.dnsCollections)
                assertNotNull("Connected 的刷新必须已进入 IO 段", fixture.networkDetailCalls.poll())

                advance(MainViewModel.NETWORK_INFO_REFRESH_DEBOUNCE_MS)
                assertNull(
                    "兜底不得为 Connected 再排一次刷新",
                    fixture.networkDetailCalls.poll(NEGATIVE_WINDOW_MS, TimeUnit.MILLISECONDS),
                )
                assertEquals(base + 2, fixture.dnsCollections)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `the view model never registers its own connectivity callback`() =
        runTest(mainRule.testDispatcher) {
            val fixture = Fixture(this)
            try {
                // 全进程唯一一份网络监听在 VpnNetworkMonitor (服务侧): ViewModel 不得再注册
                verify(fixture.connectivity, never())
                    .registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>())
                verify(fixture.connectivity, never())
                    .registerDefaultNetworkCallback(any<ConnectivityManager.NetworkCallback>())
                verify(fixture.connectivity, never())
                    .requestNetwork(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `view model sources consume the monitor snapshot instead of registering a callback`() {
        val viewModelFiles =
            listOf("MainViewModel.kt", "MainViewModelNetwork.kt", "MainViewModelSession.kt")
                .map { mainSource("cn/srv0/sshinjector/ui/viewmodel/$it") }
        for (source in viewModelFiles) {
            val code = codeOnly(source.readText())
            assertFalse("${source.name} 不得自注册网络回调", code.contains("registerNetworkCallback"))
            assertFalse("${source.name} 不得持有 NetworkCallback", code.contains("NetworkCallback"))
        }
        val mainViewModel = codeOnly(mainSource("cn/srv0/sshinjector/ui/viewmodel/MainViewModel.kt").readText())
        assertTrue(
            "MainViewModel 必须消费 VpnNetworkMonitor 的唯一快照",
            mainViewModel.contains("VpnNetworkMonitor.physicalNetworkState"),
        )
        // 基线: 上面那条"不存在"的守卫必须对着真的注册点, 而不是全仓都没有
        val monitor = codeOnly(mainSource("cn/srv0/sshinjector/vpn/VpnNetworkMonitor.kt").readText())
        assertTrue("唯一注册点应在 VpnNetworkMonitor", monitor.contains("registerNetworkCallback"))
    }

    // ---------------------------------------------------------------- harness

    /**
     * 有界地推进 Main 队列直到 [condition] 成立 (不 sleep、不挂起)。
     *
     * `loadNetworkInfo` 的 `withContext(Dispatchers.IO)` 段跑在真实线程上, 结束后把续体投回
     * Main 队列; 测试调度器管不到那条线程, 只能"跑当前队列 + 让出 CPU"等它。
     * **不能换成挂起式等待**: `MainViewModel` 的 init 有 `while(true)` 轮询, 测试体一旦挂起,
     * `runTest` 就会不断推进虚拟时间跑它们, 永不收敛。
     */
    private fun TestScope.runMainUntil(
        timeoutMs: Long = MAIN_QUEUE_TIMEOUT_MS,
        condition: () -> Boolean,
    ) {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            if (System.nanoTime() >= deadlineNs) fail("Main 队列在 ${timeoutMs}ms 内没有推进到预期状态")
            runCurrent()
            Thread.yield()
        }
        runCurrent()
    }

    /** [advanceTimeBy] 的惯用组合: 推进虚拟时间并立即执行落在新时刻的任务。 */
    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    /**
     * 取消 ViewModel 作用域并等子协程收敛 (仓库既有约定): 只 cancel 不 join 会让在途续体
     * 落到下个用例的 `resetMain()` 之后。取消之后没有永不结束的轮询, 才允许挂起等待;
     * 超时必须按真实时间计, 所以 join 放在 Default 上。
     */
    private suspend fun MainViewModel.cancelAndDrain() {
        viewModelScope.cancel()
        val job = viewModelScope.coroutineContext[Job] ?: return
        withContext(Dispatchers.Default) {
            withTimeout(SCOPE_DRAIN_TIMEOUT_MS) { job.join() }
        }
    }

    /** 源码门禁用: 工作目录是 `app/` (Gradle 单测) 或仓库根 (IDE), 两种都接受。 */
    private fun mainSource(relative: String): File =
        checkNotNull(
            listOf(File("src/main/java/$relative"), File("app/src/main/java/$relative"))
                .firstOrNull { it.isFile },
        ) { "找不到源码 $relative (cwd=${System.getProperty("user.dir")})" }

    /** 只留代码行: 注释里提到 `NetworkCallback` 不该让守卫误报。 */
    private fun codeOnly(text: String): String =
        text
            .lines()
            .filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")
            }.joinToString("\n")

    /**
     * MainViewModel 的最小构造基座。
     *
     * 构造前 `setMain(StandardTestDispatcher)` 已由 [MainDispatcherRule] 完成; `init` 末尾
     * `runCurrent()` 让 init 的收集器先处理首帧 (首次 `loadNetworkInfo` 仍在真实 IO 线程上,
     * 由用例里的 [runMainUntil] 收敛)。
     *
     * 物理网络事件通过 [VpnNetworkMonitor] 的真实回调发布: `physicalNetworkState` 是进程级
     * 只读流, 没有 (也不该有) 测试专用的写入入口。回调实例只能从实例字段取出,
     * 再直接调用 `onAvailable`: `register()` 里的 `NetworkRequest.Builder` 在 JVM 的
     * mockable android.jar 上是空 stub (链式调用拿回 null), 单测里根本注册不了。
     */
    private inner class Fixture(
        scope: TestScope,
    ) {
        val context: Context = mock()
        val connectivity: ConnectivityManager = mock()
        val networkDetailCalls = LinkedBlockingQueue<Unit>()
        val dnsMode = CountingDnsModeFlow(DNS_MODE_WHITELIST)
        val vpnState = MutableStateFlow(VpnState())
        val connectionStats = MutableStateFlow(ConnectionStats())
        val activeServer = MutableStateFlow<ServerConfig?>(null)
        val vpnController: VpnController = mock()
        val viewModel: MainViewModel
        private val callback: ConnectivityManager.NetworkCallback

        init {
            whenever(context.getString(anyInt())).thenAnswer { invocation ->
                "res-${invocation.getArgument<Int>(0)}"
            }
            whenever(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenAnswer {
                networkDetailCalls.offer(Unit)
                connectivity
            }
            whenever(connectivity.activeNetwork).thenReturn(null)
            whenever(vpnController.vpnState).thenReturn(vpnState)
            whenever(vpnController.connectionStats).thenReturn(connectionStats)

            val serverRepository: ServerRepository = mock()
            whenever(serverRepository.allServersFlow).thenReturn(MutableStateFlow(emptyList<ServerConfig>()))
            whenever(serverRepository.activeServerFlow).thenReturn(activeServer)

            val settingsDataStore: SettingsDataStore = mock()
            whenever(settingsDataStore.dnsMode).thenReturn(dnsMode)

            val monitor =
                VpnNetworkMonitor(
                    service = context,
                    vpnController = vpnController,
                    serviceState = { vpnState.value },
                    canReconnect = { false },
                    isReconnecting = { false },
                    onScheduleReconnect = {},
                )
            callback = networkCallbackOf(monitor)

            viewModel =
                MainViewModel(
                    context,
                    vpnController,
                    serverRepository,
                    mock<ServerDeleter>(),
                    settingsDataStore,
                )
            scope.runCurrent()
        }

        /** 真实回调对象 (私有字段, 只在测试里读取; 名字变了会立刻 NoSuchField)。 */
        private fun networkCallbackOf(monitor: VpnNetworkMonitor): ConnectivityManager.NetworkCallback {
            val field = VpnNetworkMonitor::class.java.getDeclaredField("networkCallback")
            field.isAccessible = true
            return field.get(monitor) as ConnectivityManager.NetworkCallback
        }

        val ui get() = viewModel.uiState.value

        val dnsCollections: Int get() = dnsMode.collections

        /** 经真实回调发布一版物理网络快照, 并确认真的产生了新 revision。 */
        fun publishNetworkRevision(id: Long) {
            val before = VpnNetworkMonitor.physicalNetworkState.value.revision
            val network: Network = mock()
            whenever(network.networkHandle).thenReturn(id)
            callback.onAvailable(network)
            assertEquals(
                "网络回调必须发布新 revision",
                before + 1,
                VpnNetworkMonitor.physicalNetworkState.value.revision,
            )
        }

        suspend fun close() {
            viewModel.cancelAndDrain()
        }
    }
}

/**
 * 每被收集一次就计一次数的 dnsMode 流。
 *
 * `loadNetworkInfo` 在每个入口恰好 `first()` 一次, 所以计数就是刷新次数;
 * `observeDnsModeChanges` 的常驻收集也计一次 (首次基线的偏移是固定的)。
 */
private class CountingDnsModeFlow(
    private val mode: Int,
) : Flow<Int> {
    private val count = AtomicInteger()

    val collections: Int get() = count.get()

    override suspend fun collect(collector: FlowCollector<Int>) {
        count.incrementAndGet()
        collector.emit(mode)
    }
}

private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

/** 首次刷新落地后的收集数: 1 = observeDnsModeChanges, 1 = init 的 loadNetworkInfo。 */
private const val INITIAL_COLLECTIONS = 2

/** 真实 IO 段收敛的上限 (超时即失败, 不会挂死 CI)。 */
private const val MAIN_QUEUE_TIMEOUT_MS = 5_000L

/** ViewModel 作用域收敛的上限。 */
private const val SCOPE_DRAIN_TIMEOUT_MS = 2_000L

/** 负向断言的观察窗: 正确的实现里不应再有事件。 */
private const val NEGATIVE_WINDOW_MS = 1_000L

private const val NETWORK_ID = 100L
