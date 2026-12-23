package cn.srv0.sshinjector.ui.screen.settings

import android.content.Context
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.ConnectivityProber
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.domain.vpn.DomainStatsStore
import cn.srv0.sshinjector.domain.vpn.ProbeUrlValidator
import cn.srv0.sshinjector.domain.vpn.StatsSuggestionStore
import cn.srv0.sshinjector.domain.vpn.SuggestionDirection
import cn.srv0.sshinjector.domain.vpn.SuggestionNote
import cn.srv0.sshinjector.domain.vpn.SuggestionTarget
import cn.srv0.sshinjector.testing.MainDispatcherRule
import cn.srv0.sshinjector.ui.viewmodel.dnsModeLabel
import cn.srv0.sshinjector.ui.viewmodel.nextDnsMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File

/**
 * 设置页 ViewModel (测试计划 N2-07, 2026-12-23): 各 StateFlow 镜像 / 存储委托 / DNS 模式副作用 /
 * 域名统计轮询。
 *
 * 基座按计划 §3.1: [SettingsDataStore] 与 [VpnController] 是 mock, [StatsSuggestionStore] 用真实
 * 实例 (纯 JVM), [DomainStatsStore] 只关心 `size()` 所以也是 mock。全程 [MainDispatcherRule]
 * 提供的 `StandardTestDispatcher` 虚拟时间, 不 sleep、不无界等待; 每个用例结束取消 `viewModelScope`, 错误分支隔离 [AppLogHub]。
 *
 * 边界: probe URL 的校验规则已收敛到 [cn.srv0.sshinjector.domain.vpn.ProbeUrlValidator] (domain 单源),
 * 输入框与 ViewModel 共用; 这里同时锁 ViewModel 的受理/拒绝契约、输入框不再持有私有副本,
 * 以及"校验器接受的 URL 探测器必然能解析"的上下游一致性。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    @Before
    fun setUp() {
        // 进程级 object: 节流表与 replay 缓存会跨用例残留 (照抄 AppLogHubTest 的隔离方式)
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

    // ===== 1. 初始默认值 =====

    @Test
    fun `state flows start from their documented defaults before collection`() =
        runTest(mainRule.testDispatcher) {
            val vm = newVm()
            try {
                assertTrue("autoConnect 默认开", vm.autoConnect.value)
                assertFalse("biometricUnlock 的 stateIn 初值是 false", vm.biometricUnlock.value)
                assertNull(vm.mtu.value)
                assertNull(vm.keepAlive.value)
                assertNull(vm.enableIPv6.value)
                assertEquals(DNS_MODE_REMOTE, vm.dnsMode.value)
                assertTrue("广告过滤默认开", vm.adBlockEnabled.value)
                assertEquals("system", vm.language.value)
                assertNull(vm.probeUrl.value)
                assertEquals(0, vm.statsSuggestionCount.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 2. 镜像 DataStore / 内存 store =====

    @Test
    fun `state flows mirror the store and the in-memory stores after collection`() =
        runTest(mainRule.testDispatcher) {
            val store =
                settings(
                    autoConnectValue = false,
                    biometricUnlockValue = true,
                    mtuValue = 1400,
                    keepAliveValue = 45,
                    enableIPv6Value = false,
                    dnsModeValue = DNS_MODE_WHITELIST,
                    adBlockEnabledValue = false,
                    languageValue = "ru",
                    probeUrlValue = "https://probe.example/health",
                )
            val suggestions =
                StatsSuggestionStore().apply {
                    put("ad.example", SuggestionTarget.AD_BLOCK, SuggestionDirection.ADD, note())
                    put("proxy.example", SuggestionTarget.DOMAIN_LIST, SuggestionDirection.REMOVE, note())
                }
            val domainStats: DomainStatsStore = mock { on { size() } doReturn 7 }
            val vm = newVm(store = store, suggestions = suggestions, domainStats = domainStats)
            try {
                runCurrent()

                assertFalse(vm.autoConnect.value)
                assertTrue(vm.biometricUnlock.value)
                assertEquals(1400, vm.mtu.value)
                assertEquals(45, vm.keepAlive.value)
                assertEquals(false, vm.enableIPv6.value)
                assertEquals(DNS_MODE_WHITELIST, vm.dnsMode.value)
                assertFalse(vm.adBlockEnabled.value)
                assertEquals("ru", vm.language.value)
                assertEquals("https://probe.example/health", vm.probeUrl.value)
                assertEquals("待确认建议条数 = store 大小", 2, vm.statsSuggestionCount.value)
                assertEquals(7, vm.domainStatsCount.value)

                suggestions.clear()
                runCurrent()
                assertEquals("建议条数随 store 变化", 0, vm.statsSuggestionCount.value)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 3. MTU / keepAlive 委托 =====

    @Test
    fun `mtu and keepAlive setters and clears delegate exactly once`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                vm.setMtu(1400)
                runCurrent()
                verify(store, times(1)).setMtu(1400)

                vm.clearMtu()
                runCurrent()
                verify(store, times(1)).clearMtu()

                vm.setKeepAlive(45)
                runCurrent()
                verify(store, times(1)).setKeepAlive(45)

                vm.clearKeepAlive()
                runCurrent()
                verify(store, times(1)).clearKeepAlive()
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 4. probe URL =====

    @Test
    fun `setProbeUrl forwards the value verbatim and maps blank input to null`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                vm.setProbeUrl("https://probe.example/health")
                runCurrent()
                verify(store, times(1)).setProbeUrl("https://probe.example/health")

                vm.setProbeUrl("   ")
                runCurrent()
                verify(store, times(1)).setProbeUrl(null)

                vm.setProbeUrl("")
                runCurrent()
                verify(store, times(2)).setProbeUrl(null)
                verify(store, times(3)).setProbeUrl(anyOrNull())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `setProbeUrl accepts http and https including port and path`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                assertTrue(vm.setProbeUrl("http://probe.example"))
                assertTrue(vm.setProbeUrl("https://probe.example:8443/health?q=1"))
                runCurrent()
                verify(store, times(1)).setProbeUrl("http://probe.example")
                verify(store, times(1)).setProbeUrl("https://probe.example:8443/health?q=1")
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `setProbeUrl rejects invalid input without any store write`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                val invalid =
                    listOf(
                        "ftp://probe.example",
                        "probe.example/health",
                        "http://",
                        "http://probe example.com",
                        "http://probe.example\nX-Injected: y",
                    )
                for (url in invalid) {
                    assertFalse("必须拒绝: [$url]", vm.setProbeUrl(url))
                }
                runCurrent()
                verify(store, never()).setProbeUrl(anyOrNull())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 4b. probe URL 校验: domain 单源 =====

    @Test
    fun `probe url validator accepts http and https shapes`() {
        val valid =
            listOf(
                "http://probe.example",
                "https://probe.example/health",
                "http://probe.example:8080/health?q=1",
                "https://probe.example:443",
            )
        for (url in valid) {
            assertTrue("合法: [$url]", ProbeUrlValidator.isValid(url))
        }
    }

    @Test
    fun `probe url validator rejects blank malformed scheme host and whitespace`() {
        val invalid =
            listOf(
                "",
                "   ",
                "probe.example/health",
                "ftp://probe.example",
                "http://",
                "https://",
                "https:/probe.example",
                "http://:8080/",
                "http://probe.example:abc/",
                "http://probe example.com",
                "http://probe.example/pa th",
                "http://probe.example\nX-Injected: y",
            )
        for (url in invalid) {
            assertFalse("非法: [$url]", ProbeUrlValidator.isValid(url))
        }
    }

    @Test
    fun `settings sections uses the domain validator instead of a private duplicate`() {
        val code =
            codeOnly(
                mainSource("cn/srv0/sshinjector/ui/screen/settings/SettingsSections.kt").readText(),
            )
        assertTrue("输入框必须调用域校验器", code.contains("ProbeUrlValidator.isValid"))
        assertFalse("私有的 URI 校验副本必须删除", code.contains("private fun isValidProbeUrl"))
        assertFalse("校验逻辑不得再自己解析 URI", code.contains("URISyntaxException"))
    }

    @Test
    fun `every accepted probe url is parseable by the prober`() {
        val prober =
            ConnectivityProber(
                socksPort = 1080,
                socksAuth = null,
                endpointUrl = ConnectivityProber.DEFAULT_ENDPOINT,
            )
        val accepted =
            listOf(
                "http://probe.example",
                "https://probe.example/health",
                "http://probe.example:8080/health?q=1",
            )
        for (url in accepted) {
            assertTrue("前置: 校验器接受 [$url]", ProbeUrlValidator.isValid(url))
            // 不抛异常 = 下游消费者 (ConnectivityProber) 与校验器结论一致
            prober.parseEndpoint(url)
        }
    }

    // ===== 5. 各开关各写各的键 =====

    @Test
    fun `each toggle writes exactly its own key once`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val vm = newVm(store = store)
            try {
                vm.setAutoConnect(false)
                vm.setBiometricUnlock(true)
                vm.setEnableIPv6(false)
                vm.setAdBlockEnabled(false)
                vm.setLanguage("ru")
                runCurrent()

                verify(store, times(1)).setAutoConnect(false)
                verify(store, times(1)).setBiometricUnlock(true)
                verify(store, times(1)).setEnableIPv6(false)
                verify(store, times(1)).setAdBlockEnabled(false)
                verify(store, times(1)).setLanguage("ru")
                verify(store, never()).setDnsMode(any())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 6. DNS 模式的副作用 =====

    @Test
    fun `setDnsMode persists the mode and does not touch the service when disconnected`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val context: Context = mock()
            val vpnController: VpnController = mock { on { isVpnRunning() } doReturn false }
            val vm = newVm(context = context, store = store, vpnController = vpnController)
            try {
                vm.setDnsMode(DNS_MODE_WHITELIST)
                runCurrent()

                verify(store, times(1)).setDnsMode(DNS_MODE_WHITELIST)
                verify(context, never()).startService(any())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `setDnsMode asks a running service to rebuild exactly once`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val context: Context = mock()
            val vpnController: VpnController = mock { on { isVpnRunning() } doReturn true }
            val vm = newVm(context = context, store = store, vpnController = vpnController)
            try {
                vm.setDnsMode(DNS_MODE_DOMAIN_SPLIT)
                runCurrent()

                verify(store, times(1)).setDnsMode(DNS_MODE_DOMAIN_SPLIT)
                verify(context, times(1)).startService(any())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `a failing service start is logged as a WARNING and the mode is still persisted`() =
        runTest(mainRule.testDispatcher) {
            val store = settings()
            val context: Context = mock()
            whenever(context.startService(any())).thenThrow(SecurityException("blocked"))
            val vpnController: VpnController = mock { on { isVpnRunning() } doReturn true }
            val vm = newVm(context = context, store = store, vpnController = vpnController)
            try {
                vm.setDnsMode(DNS_MODE_SYSTEM)
                runCurrent()

                verify(store, times(1)).setDnsMode(DNS_MODE_SYSTEM)
                val warning =
                    requireNotNull(AppLogHub.logFlow.replayCache.lastOrNull { it.level == LogLevel.WARNING }) {
                        "startService 失败必须写一条 WARNING: ${AppLogHub.logFlow.replayCache}"
                    }
                assertTrue("静态前缀用于故障归因: ${warning.message}", warning.message.startsWith("重建 VPN 触发失败"))
                assertTrue("细节必须带异常信息: ${warning.message}", warning.message.contains("blocked"))
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ===== 7. DNS 模式循环与文案 =====

    @Test
    fun `dns mode cycling wraps and labels resolve through the context`() {
        assertEquals(DNS_MODE_SYSTEM, nextDnsMode(DNS_MODE_REMOTE))
        assertEquals(DNS_MODE_WHITELIST, nextDnsMode(DNS_MODE_SYSTEM))
        assertEquals(DNS_MODE_DOMAIN_SPLIT, nextDnsMode(DNS_MODE_WHITELIST))
        assertEquals("最后一个模式必须回到第一个", DNS_MODE_REMOTE, nextDnsMode(DNS_MODE_DOMAIN_SPLIT))

        val context: Context = mock()
        whenever(context.getString(anyInt())).thenAnswer { "label-${it.getArgument<Int>(0)}" }
        assertEquals("label-${R.string.dashboard_dns_remote}", dnsModeLabel(DNS_MODE_REMOTE, context))
        assertEquals("label-${R.string.dashboard_dns_direct}", dnsModeLabel(DNS_MODE_SYSTEM, context))
        assertEquals("label-${R.string.dashboard_dns_whitelist}", dnsModeLabel(DNS_MODE_WHITELIST, context))
        assertEquals("label-${R.string.dashboard_dns_domain}", dnsModeLabel(DNS_MODE_DOMAIN_SPLIT, context))
        assertEquals(
            "未知模式回退远程文案",
            "label-${R.string.dashboard_dns_remote}",
            dnsModeLabel(99, context),
        )
    }

    // ===== 8. 域名统计轮询 (30s + WhileSubscribed 5s) =====

    @Test
    fun `domain stats count polls every 30 seconds while subscribed and stops after the timeout`() =
        runTest(mainRule.testDispatcher) {
            var sizeCalls = 0
            val domainStats: DomainStatsStore = mock()
            whenever(domainStats.size()).thenAnswer { ++sizeCalls }
            val vm = newVm(domainStats = domainStats)
            try {
                assertEquals("构造时的 eager 初值取一次", 1, sizeCalls)
                assertEquals(1, vm.domainStatsCount.value)

                val subscription = launch { vm.domainStatsCount.collect { } }
                runCurrent()
                assertEquals("订阅后立即轮询一次", 2, sizeCalls)
                assertEquals(2, vm.domainStatsCount.value)

                advanceTimeBy(29_999)
                runCurrent()
                assertEquals("未满 30s 不轮询", 2, sizeCalls)

                advanceTimeBy(1)
                runCurrent()
                assertEquals("满 30s 再轮询一次", 3, sizeCalls)
                assertEquals(3, vm.domainStatsCount.value)

                subscription.cancel()
                advanceTimeBy(5_000)
                runCurrent()
                advanceTimeBy(30_000)
                runCurrent()
                assertEquals("取消订阅 5s 后停止轮询", 3, sizeCalls)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    // ---------------------------------------------------------------- harness

    /** 源码门禁用: 工作目录是 `app/` (Gradle 单测) 或仓库根 (IDE), 两种都接受。 */
    private fun mainSource(relative: String): File =
        checkNotNull(
            listOf(File("src/main/java/$relative"), File("app/src/main/java/$relative"))
                .firstOrNull { it.isFile },
        ) { "找不到源码 $relative (cwd=${System.getProperty("user.dir")})" }

    /** 只留代码行: 注释里提到 `URISyntaxException` 不该让守卫误报。 */
    private fun codeOnly(text: String): String =
        text
            .lines()
            .filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")
            }.joinToString("\n")

    private fun note() = SuggestionNote(connCount = 1, downBytes = 2, failedConnCount = 0)

    private fun newVm(
        context: Context = mock(),
        store: SettingsDataStore = settings(),
        suggestions: StatsSuggestionStore = StatsSuggestionStore(),
        domainStats: DomainStatsStore = mock(),
        vpnController: VpnController = mock(),
    ): SettingsViewModel = SettingsViewModel(context, store, suggestions, domainStats, vpnController)

    /**
     * 九个被 `stateIn` 读取的 flow + 全部 setter。
     *
     * setter 显式 `doReturn Unit`: 挂起函数的 mock 默认返回 null, 显式 Unit 让"调用真的完成"
     * 与断言的时序无关。参数名带 `Value` 后缀, 避免与外层同名局部量在 `on { }` 里歧义。
     */
    @Suppress("LongParameterList") // 测试构造器: 一屏设置的全部字段
    private fun settings(
        autoConnectValue: Boolean = true,
        biometricUnlockValue: Boolean = false,
        mtuValue: Int? = null,
        keepAliveValue: Int? = null,
        enableIPv6Value: Boolean? = null,
        dnsModeValue: Int = DNS_MODE_REMOTE,
        adBlockEnabledValue: Boolean = true,
        languageValue: String = "system",
        probeUrlValue: String? = null,
    ): SettingsDataStore =
        mock {
            on { autoConnect } doReturn flowOf(autoConnectValue)
            on { biometricUnlock } doReturn flowOf(biometricUnlockValue)
            on { mtu } doReturn flowOf(mtuValue)
            on { keepAlive } doReturn flowOf(keepAliveValue)
            on { enableIPv6 } doReturn flowOf(enableIPv6Value)
            on { dnsMode } doReturn flowOf(dnsModeValue)
            on { adBlockEnabled } doReturn flowOf(adBlockEnabledValue)
            on { language } doReturn flowOf(languageValue)
            on { probeUrl } doReturn flowOf(probeUrlValue)

            onBlocking { setAutoConnect(any()) } doReturn Unit
            onBlocking { setBiometricUnlock(any()) } doReturn Unit
            onBlocking { setMtu(any()) } doReturn Unit
            onBlocking { setKeepAlive(any()) } doReturn Unit
            onBlocking { clearMtu() } doReturn Unit
            onBlocking { clearKeepAlive() } doReturn Unit
            onBlocking { setProbeUrl(anyOrNull()) } doReturn Unit
            onBlocking { setEnableIPv6(any()) } doReturn Unit
            onBlocking { setDnsMode(any()) } doReturn Unit
            onBlocking { setAdBlockEnabled(any()) } doReturn Unit
            onBlocking { setLanguage(any()) } doReturn Unit
        }
}
