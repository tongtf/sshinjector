package cn.srv0.sshinjector.ui.screen.routing

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.WhitelistApp
import cn.srv0.sshinjector.domain.repository.ProxyExitStore
import cn.srv0.sshinjector.domain.repository.ServerStore
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleEditor
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableSource
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTextStore
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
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
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

/**
 * 多出口页 ViewModel 的不支持原因矩阵、行映射与出口变更闸门
 * (测试计划 N2-06 / P1-6, `docs/specs/next-phase/2026-12-23-ui-viewmodel-test-plan.md` §2-15)。
 *
 * 锁住的语义:
 * 1. DNS 模式 → `supported`/`unsupportedReason`: SYSTEM 与空白名单真的不可用,
 *    域名分流可用但要保留原因;
 * 2. 行映射: 无服务器名显示 "—", `referencedRules` 按规则文本计数,
 *    运行态只来自 `TunnelManager.exitsState` 快照;
 * 3. 出口变更闸门: 有活跃连接时改名/删除必须拒绝且不写库; 成功后才刷新路由快照;
 *    删除可连带清理规则行; 禁用出口要通知控制器; 连接中打开多出口要提示重连。
 *
 * 基座: 真实 [RoutingTableStore]/[RoutingRuleEditor] + 假 [RoutingTextStore], `SettingsDataStore` /
 * `VpnController` / `TunnelManager` 用 mock, 出口与服务器用假实现。`init` 的 combine 带
 * `flowOn(Dispatchers.Default)`, 只对它做 §3.2 允许的有界真实等待
 * (`withTimeout` 在真实调度器上计时),
 * 其余全部走 `StandardTestDispatcher` 虚拟时间。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultiExitViewModelTest {
    private val createdViewModels = mutableListOf<MultiExitViewModel>()

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ===== 1. DNS 模式 → 支持矩阵 =====

    @Test
    fun `dns mode matrix decides supported flag and reason`() =
        runVmTest {
            val system = newVm(VmConfig(dnsMode = DNS_MODE_SYSTEM)).ready()
            assertEquals(
                "SYSTEM DNS 不产生 TUN 流量 → 不可用",
                MultiExitUiState.UnsupportedReason.SYSTEM_DNS,
                system.unsupportedReason,
            )
            assertFalse(system.supported)

            val emptyWhitelist = newVm(VmConfig(dnsMode = DNS_MODE_WHITELIST)).ready()
            assertEquals(
                "白名单模式但名单为空 → 不可用",
                MultiExitUiState.UnsupportedReason.EMPTY_WHITELIST,
                emptyWhitelist.unsupportedReason,
            )
            assertFalse(emptyWhitelist.supported)

            val whitelist =
                newVm(
                    VmConfig(
                        dnsMode = DNS_MODE_WHITELIST,
                        whitelist = listOf(WhitelistApp("com.example.app", "Example")),
                    ),
                ).ready()
            assertNull("非空白名单没有限制", whitelist.unsupportedReason)
            assertTrue(whitelist.supported)

            val domainSplit = newVm(VmConfig(dnsMode = DNS_MODE_DOMAIN_SPLIT)).ready()
            assertEquals(
                "域名分流只有域名规则可见 → 可用但必须保留原因",
                MultiExitUiState.UnsupportedReason.DOMAIN_SPLIT,
                domainSplit.unsupportedReason,
            )
            assertTrue(domainSplit.supported)

            val remote = newVm(VmConfig(dnsMode = DNS_MODE_REMOTE)).ready()
            assertNull(remote.unsupportedReason)
            assertTrue(remote.supported)
        }

    // ===== 2. 行映射 =====

    @Test
    fun `exit rows map server name, referenced rules and runtime snapshot`() =
        runVmTest {
            val fixture =
                newVm(
                    VmConfig(
                        exits = listOf(exit(1, "hk", serverId = 10), exit(2, "ghost", serverId = 99)),
                        servers = listOf(server(10, "HK Node")),
                        rules = "a.com -> hk\nb.com -> hk\ndefault -> jp",
                        runtime = listOf(snapshot("hk", active = 3, health = ExitHealth.Degraded, fail = 7)),
                    ),
                )
            val state = fixture.ready()

            assertFalse(state.loading)
            assertEquals(listOf("hk", "ghost"), state.exits.map { it.exit.name })
            val hk = state.exits.first { it.exit.name == "hk" }
            assertEquals("服务器名按 serverId 解析", "HK Node", hk.serverName)
            assertEquals("引用数按规则行统计", 2, hk.referencedRules)
            assertEquals(
                "运行态只来自 exitsState 快照",
                ExitRuntimeUi(ExitHealth.Degraded, 3, 7),
                hk.runtime,
            )

            val ghost = state.exits.first { it.exit.name == "ghost" }
            assertEquals("找不到服务器时显示占位符", "—", ghost.serverName)
            assertEquals(0, ghost.referencedRules)
            assertNull("没有运行态时不造默认值", ghost.runtime)
            assertEquals(listOf("HK Node"), state.servers.map { it.name })
        }

    // ===== 3. 新增出口: 上限与失败映射 =====

    @Test
    fun `addExit enforces the limit and maps failure messages`() =
        runVmTest {
            val full = newVm(VmConfig(exits = (1L..4L).map { exit(it, "e$it", enabled = true) }))
            full.ready()
            full.vm.addExit("new", 1)
            advanceUntilIdle()
            assertEquals(MultiExitViewModel.MSG_MAX_EXITS, full.vm.state.value.message)
            assertTrue("超过上限不得建行", full.exitStore.created.isEmpty())

            val duplicate = newVm()
            duplicate.ready()
            duplicate.exitStore.createResult = { _, _ ->
                Result.failure(IllegalStateException("UNIQUE constraint failed: proxy_exits.name"))
            }
            duplicate.vm.addExit("hk", 1)
            advanceUntilIdle()
            assertEquals(MultiExitViewModel.MSG_NAME_TAKEN, duplicate.vm.state.value.message)
            assertEquals(listOf("hk" to 1L), duplicate.exitStore.created)

            val broken = newVm()
            broken.ready()
            broken.exitStore.createResult = { _, _ -> Result.failure(IllegalStateException("disk I/O error")) }
            broken.vm.addExit("x", 1)
            advanceUntilIdle()
            assertEquals(MultiExitViewModel.MSG_ADD_FAILED, broken.vm.state.value.message)

            val ok = newVm()
            ok.ready()
            ok.exitStore.createResult = { _, _ -> Result.success(42L) }
            ok.vm.addExit("fine", 3)
            advanceUntilIdle()
            assertNull("成功不产生消息", ok.vm.state.value.message)
        }

    // ===== 4. 出口变更闸门: 有活跃连接时拒绝 =====

    @Test
    fun `rename and delete are refused while the exit has active connections`() =
        runVmTest {
            val fixture = newVm(VmConfig(runtime = listOf(snapshot("hk", active = 2))))
            fixture.ready()

            fixture.vm.renameExit(1, "hk2", updateRules = true)
            assertEquals(MultiExitViewModel.MSG_EXIT_BUSY, fixture.vm.state.value.message)
            assertTrue("忙时不得改名写库", fixture.exitStore.renamed.isEmpty())
            assertTrue("忙时不得改写规则", fixture.textStore.writes.isEmpty())

            fixture.vm.deleteExit(1, deleteRules = true)
            assertEquals(MultiExitViewModel.MSG_EXIT_BUSY, fixture.vm.state.value.message)
            assertTrue("忙时不得删除", fixture.exitStore.deleted.isEmpty())
            assertTrue(fixture.textStore.writes.isEmpty())

            // 连接排空后同一操作必须放行
            fixture.runtime.value = emptyList()
            fixture.vm.renameExit(1, "hk2", updateRules = true)
            advanceUntilIdle()
            assertEquals(listOf(1L to "hk2"), fixture.exitStore.renamed)
        }

    // ===== 5. 改名/删除对规则文本的联动 =====

    @Test
    fun `rename rewrites rule lines and delete removes them when asked`() =
        runVmTest {
            val fixture = newVm(VmConfig(rules = "a.com -> hk\nb.com -> jp\nc.com -> hk\n"))
            fixture.ready()

            val refreshCallsBefore = fixture.exitStore.enabledCalls
            fixture.vm.renameExit(1, "hk2", updateRules = true)
            advanceUntilIdle()
            assertEquals(
                "改名必须逐行改写引用且保留行序/结尾换行",
                listOf("a.com -> hk2\nb.com -> jp\nc.com -> hk2\n"),
                fixture.textStore.writes,
            )
            assertEquals(listOf(1L to "hk2"), fixture.exitStore.renamed)
            assertTrue("成功后必须刷新路由快照", fixture.exitStore.enabledCalls > refreshCallsBefore)

            fixture.vm.deleteExit(2, deleteRules = true)
            advanceUntilIdle()
            assertEquals("a.com -> hk2\nc.com -> hk2\n", fixture.textStore.writes.last())
            assertEquals(listOf(2L), fixture.exitStore.deleted)
            verify(fixture.vpnController).onExitDisabled("jp")

            val writesBefore = fixture.textStore.writes.size
            fixture.vm.renameExit(1, "hk3", updateRules = false)
            advanceUntilIdle()
            assertEquals("不联动规则时不得写文本", writesBefore, fixture.textStore.writes.size)
            assertEquals(listOf(1L to "hk2", 1L to "hk3"), fixture.exitStore.renamed)
        }

    // ===== 6. 启用/禁用出口的副作用 =====

    @Test
    fun `setExitEnabled notifies the controller only when disabling`() =
        runVmTest {
            val fixture = newVm()
            fixture.ready()

            fixture.vm.setExitEnabled(1, true)
            advanceUntilIdle()
            verify(fixture.vpnController, never()).onExitDisabled(any())
            assertEquals(listOf(1L to true), fixture.exitStore.enabledWrites)
            assertTrue("写成功后必须刷新路由快照", fixture.exitStore.enabledCalls >= 1)

            fixture.vm.setExitEnabled(1, false)
            advanceUntilIdle()
            verify(fixture.vpnController, times(1)).onExitDisabled("hk")
            assertEquals(listOf(1L to true, 1L to false), fixture.exitStore.enabledWrites)

            fixture.vm.setExitEnabled(99, false)
            advanceUntilIdle()
            verify(fixture.vpnController, times(1)).onExitDisabled("hk")
            assertEquals("未知 id 仍写库, 但没有名字可通知", 3, fixture.exitStore.enabledWrites.size)
        }

    // ===== 7. 连接中打开多出口 = 必须提示重连 =====

    @Test
    fun `enabling multi exit while connected asks for a reconnect`() =
        runVmTest {
            val running = newVm(VmConfig(vpnRunning = true))
            running.ready()

            running.vm.setEnabled(true)
            advanceUntilIdle()
            assertEquals(listOf("enabled:true"), running.settingsWrites)
            assertEquals(MultiExitViewModel.MSG_RECONNECT_REQUIRED, running.vm.state.value.message)

            running.vm.clearMessage()
            assertNull(running.vm.state.value.message)
            running.vm.setEnabled(false)
            advanceUntilIdle()
            assertNull("关闭多出口不需要重连提示", running.vm.state.value.message)
            assertEquals(listOf("enabled:true", "enabled:false"), running.settingsWrites)

            running.vm.setFailoverEnabled(false)
            advanceUntilIdle()
            assertTrue("回退开关同样落库", running.settingsWrites.contains("failover:false"))

            val idle = newVm(VmConfig(vpnRunning = false))
            idle.ready()
            idle.vm.setEnabled(true)
            advanceUntilIdle()
            assertNull("未连接时打开多出口不提示重连", idle.vm.state.value.message)
        }

    // ---------------------------------------------------------------- harness

    private fun runVmTest(block: suspend TestScope.() -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                block()
            } finally {
                // ViewModel 作用域不是 runTest 的子协程, 必须显式取消并等收尾 (仓库既有约定)
                for (vm in createdViewModels) vm.cancelAndDrain()
                createdViewModels.clear()
            }
        }

    /**
     * 取消 ViewModel 作用域并等它的子协程全部结束。
     *
     * 只 `cancel()` 不 join 会偶发失败 (实测 1/40, 见 `DomainStatsViewModelTest` 同名注释): 在途续体
     * 可能在下个用例的 `Dispatchers.resetMain()` 之后才回到 Main。join 没有延迟, 但超时必须按
     * 真实时间计 (runTest 会在测试体挂起时推进虚拟时间), 所以放在真实调度器上。
     */
    private suspend fun MultiExitViewModel.cancelAndDrain() {
        viewModelScope.cancel()
        val job = viewModelScope.coroutineContext[Job] ?: return
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { job.join() }
        }
    }

    /**
     * 等 `init` 的 combine 发布第一帧。
     *
     * `MultiExitViewModel` 的 init 带 `flowOn(Dispatchers.Default)`: 计算在真实线程上完成, 结果再投回
     * 测试调度器。所以只能用 §3.2 允许的有界真实等待,
     * `withTimeout` 也必须跑在真实调度器上才按真实时间计。
     */
    private suspend fun Fixture.ready(): MultiExitUiState =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { vm.state.first { !it.loading } }
        }

    private fun newVm(config: VmConfig = VmConfig()): Fixture {
        val textStore = FakeRoutingTextStore(config.rules)
        val exitStore = FakeProxyExitStore(config.exits)
        val serverStore = FakeServerStore(config.servers, config.whitelist)
        val runtime = MutableStateFlow(config.runtime)
        val settingsWrites = mutableListOf<String>()
        val settings =
            mock<SettingsDataStore> {
                on { multiExitEnabled } doReturn MutableStateFlow(false)
                on { multiExitFailoverEnabled } doReturn MutableStateFlow(true)
                on { multiExitRules } doReturn textStore.multiExitRules
                on { dnsMode } doReturn MutableStateFlow(config.dnsMode)
                onBlocking { setMultiExitEnabled(any()) } doSuspendableAnswer { invocation ->
                    settingsWrites += "enabled:${invocation.getArgument<Boolean>(0)}"
                }
                onBlocking { setMultiExitFailoverEnabled(any()) } doSuspendableAnswer { invocation ->
                    settingsWrites += "failover:${invocation.getArgument<Boolean>(0)}"
                }
            }
        val vpnController =
            mock<VpnController> {
                on { isVpnRunning() } doReturn config.vpnRunning
            }
        val tunnelManager =
            mock<TunnelManager> {
                on { exitsState } doReturn runtime
            }
        val routingTableStore = RoutingTableStore(FakeRoutingTableSource(textStore), exitStore)
        val editor = RoutingRuleEditor(textStore, routingTableStore)
        val vm =
            MultiExitViewModel(
                settings,
                exitStore,
                serverStore,
                routingTableStore,
                vpnController,
                tunnelManager,
                editor,
            )
        createdViewModels += vm
        return Fixture(vm, exitStore, textStore, runtime, vpnController, settingsWrites)
    }

    private class Fixture(
        val vm: MultiExitViewModel,
        val exitStore: FakeProxyExitStore,
        val textStore: FakeRoutingTextStore,
        val runtime: MutableStateFlow<List<TunnelManager.ExitSnapshot>>,
        val vpnController: VpnController,
        val settingsWrites: MutableList<String>,
    )

    private companion object {
        /** 真实线程等待的上限: 只防挂死, 不赌时序 (超时即用例失败)。 */
        const val AWAIT_TIMEOUT_MS = 2_000L
    }
}

/** 构造 ViewModel 的一组输入 (默认 = 远程 DNS, 两个出口, 两台服务器)。 */
private data class VmConfig(
    val dnsMode: Int = DNS_MODE_REMOTE,
    val whitelist: List<WhitelistApp> = emptyList(),
    val exits: List<ProxyExit> = listOf(exit(1, "hk", 1), exit(2, "jp", 2)),
    val servers: List<ServerConfig> = listOf(server(1, "HK"), server(2, "JP")),
    val rules: String = "",
    val runtime: List<TunnelManager.ExitSnapshot> = emptyList(),
    val vpnRunning: Boolean = false,
)

private fun exit(
    id: Long,
    name: String,
    serverId: Long = id,
    enabled: Boolean = true,
): ProxyExit = ProxyExit(id = id, name = name, serverId = serverId, enabled = enabled, priority = id.toInt() * 10)

private fun server(
    id: Long,
    name: String,
): ServerConfig =
    ServerConfig(
        id = id,
        name = name,
        host = "10.0.0.$id",
        username = "user",
        keyAlias = "key-$id",
    )

private fun snapshot(
    id: String,
    active: Int = 0,
    health: ExitHealth = ExitHealth.Ready,
    fail: Long = 0,
): TunnelManager.ExitSnapshot =
    TunnelManager.ExitSnapshot(
        id = id,
        label = id,
        serverHost = "$id.example.com",
        health = health,
        activeConnections = active,
        connTotal = 0,
        failTotal = fail,
        degradeTotal = 0,
        lastError = "",
        startedAt = 0,
    )

/** 出口读写的假实现: 记录每次写与 `getEnabled` 调用 (后者可当 refresh 的探针)。 */
private class FakeProxyExitStore(
    initial: List<ProxyExit>,
) : ProxyExitStore {
    val exits = MutableStateFlow(initial)
    override val allExitsFlow: Flow<List<ProxyExit>> = exits

    var enabledCalls = 0
    var createResult: (String, Long) -> Result<Long> = { _, _ -> Result.success(1L) }
    var renameResult: Result<Unit> = Result.success(Unit)
    var deleteResult: Result<Unit> = Result.success(Unit)

    val created = mutableListOf<Pair<String, Long>>()
    val renamed = mutableListOf<Pair<Long, String>>()
    val deleted = mutableListOf<Long>()
    val enabledWrites = mutableListOf<Pair<Long, Boolean>>()

    override suspend fun getEnabled(): List<ProxyExit> {
        enabledCalls++
        return exits.value.filter { it.enabled }.sortedBy { it.priority }
    }

    override suspend fun create(
        rawName: String,
        serverId: Long,
        priority: Int,
    ): Result<Long> {
        created += rawName to serverId
        return createResult(rawName, serverId)
    }

    override suspend fun rename(
        id: Long,
        rawName: String,
    ): Result<Unit> {
        renamed += id to rawName
        return renameResult
    }

    override suspend fun setEnabled(
        id: Long,
        enabled: Boolean,
    ): Result<Unit> {
        enabledWrites += id to enabled
        return Result.success(Unit)
    }

    override suspend fun delete(id: Long): Result<Unit> {
        deleted += id
        return deleteResult
    }
}

/** 服务器/白名单的假实现: 只喂 MultiExitViewModel 用到的两条 flow, 其余成员显式拒绝。 */
private class FakeServerStore(
    servers: List<ServerConfig>,
    whitelist: List<WhitelistApp>,
) : ServerStore {
    override val allServersFlow: Flow<List<ServerConfig>> = MutableStateFlow(servers)
    override val enabledWhitelistFlow: Flow<List<WhitelistApp>> = MutableStateFlow(whitelist)

    override suspend fun getAllServers(): List<ServerConfig> = unused()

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

    override suspend fun addToWhitelist(app: WhitelistApp) = unused()

    override suspend fun removeFromWhitelist(packageName: String) = unused()

    override suspend fun setWhitelistPackages(
        apps: List<WhitelistApp>,
        enabled: Boolean,
    ) = unused()

    override suspend fun getEnabledPackageNames(): List<String> = unused()
}

/** 规则文本键的假实现: 写入即更新 flow 并记账, 供断言"改了哪段文本"。 */
private class FakeRoutingTextStore(
    initialText: String,
) : RoutingTextStore {
    val text = MutableStateFlow(initialText)
    val writes = mutableListOf<String>()

    override val multiExitEnabled: Flow<Boolean> = MutableStateFlow(true)
    override val multiExitRules: Flow<String> = text

    override suspend fun setMultiExitRules(rules: String?) {
        val value = rules.orEmpty()
        writes += value
        text.value = value
    }
}

/** 路由快照源: 与 [FakeRoutingTextStore] 共用同一份文本键 (与生产同源语义)。 */
private class FakeRoutingTableSource(
    private val textStore: FakeRoutingTextStore,
) : RoutingTableSource {
    override val multiExitEnabled: Flow<Boolean> = textStore.multiExitEnabled
    override val multiExitFailoverEnabled: Flow<Boolean> = MutableStateFlow(true)
    override val multiExitRules: Flow<String> get() = textStore.multiExitRules
}

private fun unused(): Nothing = error("member not used by MultiExitViewModel in this test")
