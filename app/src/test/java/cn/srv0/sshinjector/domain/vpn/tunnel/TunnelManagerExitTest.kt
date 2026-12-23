package cn.srv0.sshinjector.domain.vpn.tunnel

import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinator
import cn.srv0.sshinjector.data.remote.ssh.JschSshClient
import cn.srv0.sshinjector.data.remote.tunnel.Socks5TunnelPluginFactory
import cn.srv0.sshinjector.data.remote.tunnel.TunnelPluginFactory
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.obs.LogLine
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.usecase.emitDataPlaneSnapshot
import cn.srv0.sshinjector.domain.usecase.reclaimDisabledExit
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.testing.VpnControllerFixture
import cn.srv0.sshinjector.testing.awaitChannelValue
import cn.srv0.sshinjector.testing.awaitDeferred
import cn.srv0.sshinjector.testing.awaitUntil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 出口注册表语义 (设计 §8.4 / I-5 / I-7):
 * - 同 id 幂等启动 (不重建池); "启动中" 的重复调用必须明确失败, 不能假装成功;
 * - `stopAll()` 必须断开**全部**出口并清空;
 * - 断开之后才完成的启动必须**自我回收**, 不得登记 (否则端口/SSH 会话跨会话复活)。
 *
 * 全部等待有界 (5s): 并发用例只挂在假件的 `CompletableDeferred` 上, 不 sleep 赌时序。
 */
class TunnelManagerExitTest {
    private val controllerFixture = VpnControllerFixture()

    @Before
    fun setUp() {
        // 进程级单例: 节流表 / 审计环 / replay 缓存 / 失败归因计数必须逐用例隔离
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        controllerFixture.close()
        AppLogHub.clearLogs()
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    private class FakePlugin(
        override val exitId: String,
        private val gate: CompletableDeferred<Unit>? = null,
        private val disconnectFails: Boolean = false,
        /** 跨插件的断开顺序记录 (验证 stopAll 的确定性排序); null = 不记录。 */
        private val disconnectLog: MutableList<String>? = null,
    ) : TunnelPlugin {
        override val id = "socks5"
        val connects = CopyOnWriteArrayList<String>()
        val disconnects = CopyOnWriteArrayList<String>()
        val connectStarted = CompletableDeferred<Unit>()

        /** 单一真相源 = 插件连接表; 快照必须在发布时取它 (P0-2)。 */
        override var activeConnections: Int = 0

        override suspend fun connect(config: TunnelConfig): Result<Unit> {
            connects += exitId
            connectStarted.complete(Unit)
            gate?.await()
            return Result.success(Unit)
        }

        override suspend fun disconnect() {
            disconnectLog?.add(exitId)
            disconnects += exitId
            if (disconnectFails) error("disconnect failed: $exitId")
        }
    }

    private class FakeFactory(
        private val gate: CompletableDeferred<Unit>? = null,
        private val disconnectFails: Boolean = false,
    ) : TunnelPluginFactory {
        override val protocolId = "socks5"
        val created = CopyOnWriteArrayList<FakePlugin>()
        val firstCreated = CompletableDeferred<FakePlugin>()

        override fun create(
            exitId: String,
            label: String,
        ): TunnelPlugin =
            FakePlugin(exitId, gate, disconnectFails).also {
                created += it
                firstCreated.complete(it)
            }
    }

    private fun config() =
        TunnelConfig.Socks5(
            sshHost = "127.0.0.1",
            sshUsername = "u",
            sshKeyAlias = "k",
        )

    @Test
    fun `startExit registers the exit and exposes the primary plugin`() =
        runBlocking {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            val result =
                withTimeout(5_000) {
                    manager.startExit(ExitId.DEFAULT, "socks5", "", "hk.example.com", config())
                }

            assertTrue(result.isSuccess)
            assertNotNull(manager.exit(ExitId.DEFAULT))
            assertEquals("hk.example.com", manager.exit(ExitId.DEFAULT)?.serverHost)
            assertNotNull(manager.getActiveOrFallback())
        }

    @Test
    fun `startExit is idempotent for the same id`() =
        runBlocking {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            withTimeout(5_000) {
                manager.startExit(ExitId.DEFAULT, "socks5", "", "h", config())
                manager.startExit(ExitId.DEFAULT, "socks5", "", "h", config())
            }

            assertEquals("只应创建/连接一个插件", 1, factory.created.size)
            val plugin = factory.created.single()
            assertEquals(1, plugin.connects.size)
        }

    @Test
    fun `stopAll disconnects every exit and clears the registry`() =
        runBlocking {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            withTimeout(5_000) {
                manager.startExit(ExitId.DEFAULT, "socks5", "", "h", config())
                manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
            }
            assertEquals(2, manager.exitsSnapshot().size)

            withTimeout(5_000) { manager.stopAll() }

            assertTrue(manager.exitsSnapshot().isEmpty())
            assertNull(manager.getActiveOrFallback())
            assertEquals(setOf(ExitId.DEFAULT, "hk"), factory.created.map { it.exitId }.toSet())
            assertTrue(factory.created.all { it.disconnects.isNotEmpty() })
        }

    @Test
    fun `an exit is observable as Starting while its pool connects`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val factory = FakeFactory(gate)
            val manager = TunnelManager(mapOf("socks5" to factory))

            val starting =
                launch {
                    manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                }
            val plugin = withTimeout(5_000) { factory.firstCreated.await() }
            withTimeout(5_000) { plugin.connectStarted.await() }

            assertEquals(
                "建池期间必须是 Starting: 快照要能区分'起来了'和'还在连'",
                ExitHealth.Starting,
                manager.exit("hk")?.health,
            )
            assertTrue("Starting 也必须出现在出口列表里", manager.exitsSnapshot().any { it.id == "hk" })

            gate.complete(Unit)
            withTimeout(5_000) { starting.join() }
            assertEquals(ExitHealth.Ready, manager.exit("hk")?.health)
        }

    @Test
    fun `a second start while the exit is still starting fails instead of pretending success`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val factory = FakeFactory(gate)
            val manager = TunnelManager(mapOf("socks5" to factory))

            val starting =
                launch {
                    manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                }
            val plugin = withTimeout(5_000) { factory.firstCreated.await() }
            withTimeout(5_000) { plugin.connectStarted.await() }

            val second = withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            assertTrue("启动中的重复调用不能返回 success (调用方会以为出口可用)", second.isFailure)
            assertEquals("不得再创建一个池", 1, factory.created.size)

            gate.complete(Unit)
            withTimeout(5_000) { starting.join() }
        }

    @Test
    fun `stopAll reclaims an exit that is still connecting`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val factory = FakeFactory(gate)
            val manager = TunnelManager(mapOf("socks5" to factory))

            val starting =
                launch {
                    manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                }
            val plugin = withTimeout(5_000) { factory.firstCreated.await() }
            withTimeout(5_000) { plugin.connectStarted.await() }

            withTimeout(5_000) { manager.stopAll() }

            // 关键: 不释放 gate 就必须已经 disconnect —— 否则这套池要等 connect 返回才有人收,
            // 中途取消时它会一直残留 (这就是"先登记再 connect"要解决的问题)
            assertTrue("正在建池的出口必须被 stopAll 立刻回收", plugin.disconnects.isNotEmpty())
            assertNull(manager.exit("hk"))

            gate.complete(Unit)
            withTimeout(5_000) { starting.join() }
        }

    @Test
    fun `exit counters accumulate connection failures and degradations`() =
        runBlocking {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            manager.noteConnection("hk")
            manager.noteHandshakeFailure("hk", "握手 12ms 即失败")
            manager.noteDegraded("hk", "SSH 池无活口")

            val exit = manager.exit("hk")!!
            assertEquals(1L, exit.connTotal)
            assertEquals(1L, exit.failTotal)
            assertEquals(1L, exit.degradeTotal)
            assertEquals("SSH 池无活口", exit.lastError)

            manager.noteRecovered("hk")
            assertEquals("恢复后要清掉最后一次失败原因", "", manager.exit("hk")!!.lastError)

            // 不存在的出口不得抛 (快照/巡检可能在出口已摘除后调用)
            manager.noteConnection("gone")
            manager.noteDegraded("gone", "x")
        }

    /**
     * P0-2: UI 只消费 `exitsState` 的不可变快照, 所以"内容变了就必须真的发射"是硬约束 ——
     * 发布的若是可变条目 (旧实现), `StateFlow` 永远认为值没变, chip 停在第一帧。
     */
    @Test
    fun `exitsState emits a new snapshot when an exit health changes`() =
        runBlocking {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            // 用无界 Channel 收全部发射: 先收到"起步帧", 触发变更后**必须再收到一帧**。
            // 不用 `drop(1).first()`: 那个写法要求订阅严格早于变更 (withTimeout 的子协程是**派发**上
            // 事件循环的, 订阅可能晚于变更而把变更帧当成"第一帧"丢掉 → 5s 后超时失败)。
            // 无界 Channel 不丢帧, 两种时序下断言都成立; 等待本身有界 (awaitChannelValue 5s)。
            val frames = Channel<List<TunnelManager.ExitSnapshot>>(Channel.UNLIMITED)
            val collector = launch { manager.exitsState.collect { frames.trySend(it) } }

            val before = awaitChannelValue(frames, timeoutMs = 5_000, description = "exitsState 起步帧")
            assertEquals("起步帧必须是未降级的", 0L, before.single { it.id == "hk" }.degradeTotal)

            // noteDegraded 只记账 (health 由巡检在判定窗口内先改), 但快照内容变了就必须发射
            manager.noteDegraded("hk", "SSH 池无活口")

            val after = awaitChannelValue(frames, timeoutMs = 5_000, description = "noteDegraded 之后的变更帧")
            val hk = after.single { it.id == "hk" }
            assertEquals(1L, hk.degradeTotal)
            assertEquals("SSH 池无活口", hk.lastError)
            assertEquals("快照必须带展示名/服务器地址 (UI 不读 plugin)", "hk", hk.label)
            assertEquals("hk.example.com", hk.serverHost)
            assertEquals("health 仍由巡检改, 这里只锁'变更可见'", ExitHealth.Ready, hk.health)

            collector.cancel()
        }

    /**
     * `publishExitsNow()` 是给"直接改 `ActiveExit.health`/瞬时连接数"的路径 (健康巡检) 补帧用的:
     * 快照里的连接数必须在发布那一刻从插件取, 而不是构造 `ActiveExit` 时的 0。
     */
    @Test
    fun `publishExitsNow refreshes the connection count from the plugin`() =
        runBlocking {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            factory.created.single().activeConnections = 3
            manager.publishExitsNow()

            val hk = manager.exitsState.value.single { it.id == "hk" }
            assertEquals("快照必须携带发布瞬间的活跃连接数", 3, hk.activeConnections)
        }

    @Test
    fun `exit started across a stopAll is discarded instead of registered`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val factory = FakeFactory(gate)
            val manager = TunnelManager(mapOf("socks5" to factory))

            // connect() 挂在 gate 上 —— 模拟"SSH 建池进行中用户点了断开"
            val starting =
                launch {
                    manager.startExit(ExitId.DEFAULT, "socks5", "", "h", config())
                }
            withTimeout(5_000) { factory.firstCreated.await() }
            val plugin = factory.created.single()
            withTimeout(5_000) { plugin.connectStarted.await() }

            withTimeout(5_000) { manager.stopAll() }
            gate.complete(Unit)
            withTimeout(5_000) { starting.join() }

            assertTrue("代际变了之后完成的启动不得登记", manager.exitsSnapshot().isEmpty())
            assertNull(manager.exit(ExitId.DEFAULT))
            assertTrue("必须自我回收刚建的池", plugin.disconnects.isNotEmpty())
        }

    // ------------------------------------------------------------------ P1-13 / P1-14

    /** 按出口 id 分配闸门: A/B 并发启动用例需要 A 卡住、B 正常返回。 */
    private class PerExitGateFactory(
        private val gates: Map<String, CompletableDeferred<Unit>> = emptyMap(),
    ) : TunnelPluginFactory {
        override val protocolId = "socks5"
        val created = CopyOnWriteArrayList<FakePlugin>()
        val firstCreated = CompletableDeferred<FakePlugin>()
        val secondCreated = CompletableDeferred<FakePlugin>()

        override fun create(
            exitId: String,
            label: String,
        ): TunnelPlugin =
            FakePlugin(exitId, gates[exitId]).also {
                created += it
                firstCreated.complete(it)
                if (created.size == 2) secondCreated.complete(it)
            }
    }

    /** 模拟"插件连接被取消": 必须向上传播成 CancellationException, 而不是 Result.failure。 */
    private class CancellingPlugin(
        override val exitId: String,
    ) : TunnelPlugin {
        override val id = "socks5"
        val disconnects = CopyOnWriteArrayList<String>()

        override suspend fun connect(config: TunnelConfig): Result<Unit> = throw CancellationException("启动被取消")

        override suspend fun disconnect() {
            disconnects += exitId
        }
    }

    private class CancellingFactory : TunnelPluginFactory {
        override val protocolId = "socks5"
        val plugins = CopyOnWriteArrayList<CancellingPlugin>()

        override fun create(
            exitId: String,
            label: String,
        ): TunnelPlugin = CancellingPlugin(exitId).also { plugins += it }
    }

    @Test
    fun `stopExit during connect releases the entry and late success does not revive it`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val factory = PerExitGateFactory(mapOf("hk" to gate))
            val manager = TunnelManager(mapOf("socks5" to factory))

            // connect() 挂在闸门上 —— 模拟"SSH 建池进行中用户禁用了这个出口"
            var result: Result<Unit>? = null
            val starting =
                launch {
                    result = manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                }
            val plugin = withTimeout(5_000) { factory.firstCreated.await() }
            val entry = manager.exit("hk")
            assertNotNull(entry)
            withTimeout(5_000) { plugin.connectStarted.await() }

            withTimeout(5_000) { manager.stopExit("hk") }

            // 不等 connect 返回就必须已经回收: 否则这套池要等建连结束才有人看见 (孤儿出口)
            assertNull("stopExit 之后条目必须不存在", manager.exit("hk"))
            assertTrue("必须断开正在建池的插件", plugin.disconnects.isNotEmpty())
            assertEquals("条目被摘掉时健康状态必须是 Stopped", ExitHealth.Stopped, entry?.health)

            gate.complete(Unit)
            withTimeout(5_000) { starting.join() }

            assertNull("late success 不得把条目复活", manager.exit("hk"))
            assertEquals("late success 不得置 Ready", ExitHealth.Stopped, entry?.health)
            assertTrue("late success 也必须补一次 disconnect", plugin.disconnects.isNotEmpty())
            assertTrue(
                "启动结果必须是失败 (调用方不能以为出口可用, 实际: $result)",
                result?.isFailure == true,
            )
        }

    @Test
    fun `stopExit of one exit does not abort another exit that is still starting`() =
        runBlocking {
            // A 卡在建连, B 立即成功 —— 若 stopExit 递增全局代际, B 会被连带判为过期
            val gate = CompletableDeferred<Unit>()
            val factory = PerExitGateFactory(mapOf("hk" to gate))
            val manager = TunnelManager(mapOf("socks5" to factory))

            val startingA =
                launch {
                    manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                }
            val pluginA = withTimeout(5_000) { factory.firstCreated.await() }
            withTimeout(5_000) { pluginA.connectStarted.await() }

            // B 在 A 仍处于 Starting 时启动, 必须成功 Ready
            val resultB =
                withTimeout(5_000) {
                    manager.startExit("jp", "socks5", "jp", "jp.example.com", config())
                }
            val pluginB = withTimeout(5_000) { factory.secondCreated.await() }
            assertTrue("B 必须正常启动", resultB.isSuccess)
            assertEquals(ExitHealth.Ready, manager.exit("jp")?.health)

            withTimeout(5_000) { manager.stopExit("hk") }
            assertNull(manager.exit("hk"))

            // 禁用 A 不得殃及 B (per-entry 身份复查, 不是全局代际)
            assertEquals("stopExit(A) 不得影响 B", ExitHealth.Ready, manager.exit("jp")?.health)
            assertTrue("B 不得被断开", pluginB.disconnects.isEmpty())

            gate.complete(Unit)
            withTimeout(5_000) { startingA.join() }
            assertEquals(ExitHealth.Ready, manager.exit("jp")?.health)
        }

    @Test
    fun `a cancelled connect propagates instead of being folded into failure`() =
        runBlocking {
            val factory = CancellingFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            // runCatching 捕获的必须仍是 CancellationException (发布层要能识别"取消"而不是"连接失败")
            val thrown =
                runCatching {
                    manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                }.exceptionOrNull()

            assertTrue(
                "取消必须向上传播, 不能被 catch(Exception) 折叠成 Result.failure (实际: $thrown)",
                thrown is CancellationException,
            )
            assertNull(manager.exit("hk"))
            val plugin = factory.plugins.single()
            assertTrue("取消路径也必须回收刚建的池", plugin.disconnects.isNotEmpty())
        }

    /** 可切换 "下一次启动失败/成功" 的工厂: 验证 Failed 记录保留 + 同会话重建。 */
    private class FlakyFactory(
        /** 非 null 时 `connect()` 挂在它上面: 把"启动中"变成确定的可观测状态 (合并快照用例)。 */
        private val gate: CompletableDeferred<Unit>? = null,
    ) : TunnelPluginFactory {
        override val protocolId = "socks5"

        @Volatile var failNext = true

        /** 失败原因 (诊断截断用例要造超长 message; 默认保持既有断言用的 "boom")。 */
        @Volatile var failMessage: String = "boom"
        val created = CopyOnWriteArrayList<TunnelPlugin>()
        val disconnects = CopyOnWriteArrayList<String>()

        /** 第一次 `connect()` 已经开始 (可能已挂在 [gate] 上)。 */
        val connectStarted = CompletableDeferred<Unit>()

        override fun create(
            exitId: String,
            label: String,
        ): TunnelPlugin =
            object : TunnelPlugin {
                override val id = "socks5"
                override val exitId: String = exitId

                override suspend fun connect(config: TunnelConfig): Result<Unit> {
                    connectStarted.complete(Unit)
                    gate?.await()
                    return if (failNext) {
                        Result.failure(IllegalStateException(failMessage))
                    } else {
                        Result.success(Unit)
                    }
                }

                override suspend fun disconnect() {
                    disconnects += exitId
                }
            }.also { created += it }
    }

    @Test
    fun `failed start is kept as Failed and can be rebuilt in the same session`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            val first = withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            assertTrue(first.isFailure)

            // 方案 A 的轻量化: 失败出口仍在快照里 (health=Failed), 但活动表里只摘不留。
            assertNull("失败出口不得留在活动出口表里 (否则插件对象被一直引用)", manager.exit("hk"))
            assertTrue("exitsSnapshot 只含活动出口", manager.exitsSnapshot().isEmpty())
            val failed = manager.exitsState.value.single { it.id == "hk" }
            assertEquals(ExitHealth.Failed, failed.health)
            assertTrue("失败原因要可见", failed.lastError.isNotEmpty())
            assertEquals(1L, failed.failTotal)
            assertEquals("失败也要回收已建的一半资源", 1, factory.disconnects.size)

            // 同 id 再启动: 必须真的重建 (旧实现对非 Starting 直接假 success)
            factory.failNext = false
            val second = withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            assertTrue(second.isSuccess)
            assertEquals(ExitHealth.Ready, manager.exit("hk")?.health)
            assertEquals("必须创建了第二个插件", 2, factory.created.size)
            assertEquals("失败记录不持插件, 重建时没有第二次断开", 1, factory.disconnects.size)
            assertEquals(
                "重建后失败记录必须被 Ready 条目替换 (不得并存)",
                listOf(ExitHealth.Ready),
                manager.exitsState.value.map { it.health },
            )
        }

    /**
     * L6: 失败出口只留轻量记录 —— 快照仍显示 Failed (方案 A), 但活动表里没有插件对象。
     *
     * 退役风险: 把 `ActiveExit` (含插件) 留在 `exits` 里 → 已断开的插件与其引用活到重建/全停。
     */
    @Test
    fun `failed start stays visible as Failed while exits holds no plugin`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            val result = withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            assertTrue(result.isFailure)
            assertNull("失败出口不得留在活动出口表里 (插件对象会被一直引用)", manager.exit("hk"))
            assertTrue("exitsSnapshot 只含活动出口", manager.exitsSnapshot().isEmpty())
            assertNull(manager.getActiveOrFallback())

            val failed = manager.exitsState.value.single { it.id == "hk" }
            assertEquals(ExitHealth.Failed, failed.health)
            assertEquals("hk", failed.label)
            assertEquals("hk.example.com", failed.serverHost)
            assertTrue("失败原因要可见: ${failed.lastError}", failed.lastError.contains("boom"))
            assertEquals(1L, failed.failTotal)
            assertEquals("失败出口没有插件, 连接数只能是 0", 0, failed.activeConnections)
            assertTrue("时间戳要带出来", failed.startedAt > 0)
        }

    /**
     * L6: 主出口失败时 `getActiveOrFallback` 必须是 null (失败记录不持插件), 快照仍可见。
     */
    @Test
    fun `failed primary exit is not exposed as the active plugin`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            val result =
                withTimeout(5_000) { manager.startExit(ExitId.DEFAULT, "socks5", "", "hk.example.com", config()) }

            assertTrue(result.isFailure)
            assertNull("失败的主出口不能把死插件交给 getActiveOrFallback", manager.getActiveOrFallback())
            assertEquals(
                ExitHealth.Failed,
                manager.exitsState.value
                    .single { it.id == ExitId.DEFAULT }
                    .health,
            )
        }

    /**
     * L6: 只有失败记录的 id 也能被 stopExit 清掉, 且不再触发第二次 disconnect。
     */
    @Test
    fun `stopExit clears a failed exit record without disconnecting again`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            assertEquals(1, factory.disconnects.size)

            withTimeout(5_000) { manager.stopExit("hk") }

            assertNull(manager.exit("hk"))
            assertTrue("失败记录必须从快照移除", manager.exitsState.value.isEmpty())
            assertEquals("插件在失败时已经断开, stopExit 不得再碰它", 1, factory.disconnects.size)
        }

    /**
     * L6: `stopAll()` 同时清活动出口与失败记录; 失败插件不会因全停被二次断开。
     */
    @Test
    fun `stopAll clears both active exits and failed records`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            factory.failNext = false
            withTimeout(5_000) { manager.startExit("jp", "socks5", "jp", "jp.example.com", config()) }
            assertEquals(
                "快照必须同时含失败的 hk 与就绪的 jp",
                setOf("hk" to ExitHealth.Failed, "jp" to ExitHealth.Ready),
                manager.exitsState.value
                    .map { it.id to it.health }
                    .toSet(),
            )
            assertEquals("活动出口表里只有 jp", listOf("jp"), manager.exitsSnapshot().map { it.id })

            withTimeout(5_000) { manager.stopAll() }

            assertTrue("失败记录也必须被 stopAll 清掉", manager.exitsState.value.isEmpty())
            assertTrue(manager.exitsSnapshot().isEmpty())
            assertNull(manager.exit("hk"))
            assertNull(manager.exit("jp"))
            assertEquals(
                "hk 只在失败时断开过一次, jp 由 stopAll 断开",
                mapOf("hk" to 1, "jp" to 1),
                factory.disconnects.groupingBy { it }.eachCount(),
            )
        }

    /**
     * L6: 失败记录不干扰其它出口, 也不改写主出口插件的发布。
     */
    @Test
    fun `a failed additional exit does not disturb the primary plugin`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))

            factory.failNext = false
            withTimeout(5_000) { manager.startExit(ExitId.DEFAULT, "socks5", "", "hk.example.com", config()) }
            val primary = manager.getActiveOrFallback()
            assertNotNull(primary)

            factory.failNext = true
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            assertSame("附加出口失败不得影响主出口插件", primary, manager.getActiveOrFallback())
            assertNotNull(manager.exit(ExitId.DEFAULT))
            assertNull(manager.exit("hk"))
            assertEquals(
                ExitHealth.Failed,
                manager.exitsState.value
                    .single { it.id == "hk" }
                    .health,
            )
        }

    // ------------------------------------------------------------------ N1-15 禁用出口的空闲回收

    /** 回收路径的可观测出口 = 应用内日志 (replay 缓存); 条件驱动、有界, 不 sleep。 */
    private fun lastLog(fragment: String): LogLine {
        awaitUntil(5_000, "等待应用日志: $fragment") {
            AppLogHub.logFlow.replayCache.any { it.message.contains(fragment) }
        }
        return AppLogHub.logFlow.replayCache.last { it.message.contains(fragment) }
    }

    /** 路由快照: 该出口已被禁用 (不在启用出口集合里)。 */
    private fun disabledRouting(): RoutingTableStore =
        mock<RoutingTableStore>().also {
            whenever(it.current()).thenReturn(RoutingSnapshot.DISABLED)
        }

    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式/单参数换行: 规则互斥
    private fun proxyExit(name: String): ProxyExit =
        ProxyExit(id = 1, name = name, serverId = 1, enabled = true, priority = 0)

    private suspend fun TunnelManager.startTestExit(id: String) {
        startExit(id, "socks5", id, "$id.example.com", config())
    }

    /**
     * 回收用例的控制器: 只钉住路由快照与出口对账的上游。
     *
     * `allExitsFlow` 换成**永不发射**的流: 对账 collector 在 200ms 去抖后会回收"出口表里有、
     * 仓库里没有"的出口, 而本文件的出口是手工 `startExit` 的 (不在任何仓库行里) —— 让它发射就会
     * 与用例抢着 `stopExit`, "恰好一次" 的断言必然不稳。
     */
    private fun newReclaimController(
        tunnelManager: TunnelManager,
        routingTableStore: RoutingTableStore,
    ): VpnController =
        controllerFixture.newController(
            tunnelManager = tunnelManager,
            routingTableStore = routingTableStore,
            proxyExitRepository =
                mock<ProxyExitRepository>().also {
                    // 显式类型参数: 否则 thenReturn 的期望类型要反推 MutableSharedFlow 的类型实参
                    whenever(it.allExitsFlow).thenReturn(MutableSharedFlow<List<ProxyExit>>())
                },
        )

    /**
     * 禁用 + 空闲 → 立刻 `stopExit` 恰好一次, 条目摘除并标 Stopped, 快照同步移除。
     *
     * 退役风险: `stopExit` 少调 = SSH 池与监听端口泄漏; 多调 = 同一条出口被断开两次。
     */
    @Test
    fun `reclaim stops a disabled idle exit exactly once and removes it`() =
        runTest {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            manager.startTestExit("hk")
            val entry = manager.exit("hk")!!
            val plugin = factory.created.single()
            val controller = newReclaimController(manager, disabledRouting())
            controller.markRunningForTest()

            controller.reclaimDisabledExit("hk")

            awaitUntil(5_000, "禁用的空闲出口必须被回收") { manager.exit("hk") == null }
            assertEquals("回收不是告警", LogLevel.INFO, lastLog("出口 hk 已停止").level)
            assertEquals("stopExit 只能发生一次", 1, plugin.disconnects.size)
            assertEquals("被摘除的条目必须标记 Stopped", ExitHealth.Stopped, entry.health)
            assertTrue("exitsState 必须反映移除", manager.exitsState.value.isEmpty())
        }

    /**
     * 回收只动目标出口: 兄弟出口仍是**同一个实例**、健康态不变、不被断开。
     *
     * 退役风险: 复用全局代际或整表重建会把其它出口的状态/会话一并作废。
     */
    @Test
    fun `reclaim leaves other enabled exits running untouched`() =
        runTest {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            manager.startTestExit("hk")
            manager.startTestExit("jp")
            val jpEntry = manager.exit("jp")!!
            val jpPlugin = factory.created.single { it.exitId == "jp" }
            val controller = newReclaimController(manager, disabledRouting())
            controller.markRunningForTest()

            controller.reclaimDisabledExit("hk")

            awaitUntil(5_000, "hk 被回收") { manager.exit("hk") == null }
            assertSame("其它出口必须是同一个实例 (不得重建)", jpEntry, manager.exit("jp"))
            assertEquals("其它出口健康态不变", ExitHealth.Ready, jpEntry.health)
            assertTrue("其它出口不得被断开", jpPlugin.disconnects.isEmpty())
        }

    /**
     * 等待窗口内又被启用 → 放弃回收, 出口继续服务。
     *
     * 退役风险: 停掉刚重新启用的出口, 本会话又不会拉起它, 用户看到开关自己弹回去。
     */
    @Test
    fun `reclaim is cancelled when the exit was re-enabled during the wait`() =
        runTest {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            manager.startTestExit("hk")
            val plugin = factory.created.single()
            val routing = mock<RoutingTableStore>()
            whenever(routing.current()).thenReturn(RoutingSnapshot(enabled = true, exits = listOf(proxyExit("hk"))))
            val controller = newReclaimController(manager, routing)
            controller.markRunningForTest()

            controller.reclaimDisabledExit("hk")

            assertEquals(LogLevel.INFO, lastLog("已重新启用 · 取消回收").level)
            assertNotNull("重新启用后出口必须仍在", manager.exit("hk"))
            assertEquals(ExitHealth.Ready, manager.exit("hk")?.health)
            assertTrue("不得断开重新启用的出口", plugin.disconnects.isEmpty())
        }

    /**
     * 已经不在表里的 id 是 no-op: 只查询一次、绝不 `stopExit` (第二次回收不得重复断开)。
     *
     * 用 mock 出口表 + 在 `exit()` 的 Answer 里放行, 因为"什么都没发生"需要一个正向同步点:
     * 协程确实跑到了查询那一步, 之后的断言才有判定力。
     */
    @Test
    fun `reclaim of an absent exit is a no-op`() =
        runTest {
            val queried = CompletableDeferred<Unit>()
            val tunnelManager = mock<TunnelManager>()
            whenever(tunnelManager.exit("gone")).thenAnswer {
                queried.complete(Unit)
                null as TunnelManager.ActiveExit?
            }
            val routing = disabledRouting()
            val controller = newReclaimController(tunnelManager, routing)
            controller.markRunningForTest()

            controller.reclaimDisabledExit("gone")

            awaitDeferred(queried, 5_000, "回收协程必须查询一次出口表")
            verify(tunnelManager, times(1)).exit("gone")
            verify(tunnelManager, never()).stopExit(any())
            verify(routing, never()).current()
        }

    /**
     * 失败记录也必须被禁用回收收口: `exit(id)` 只看活动出口, 不查失败快照的话
     * 一条 Failed 会一直挂到会话结束 (`stopAll`)。
     *
     * 退役风险: 记录不收 → 禁用出口在 UI 上永远显示 Failed; 误断开 → 已断开的插件被二次 disconnect。
     */
    @Test
    fun `reclaim drops a failed record of a disabled exit without touching the plugin`() =
        runTest {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            manager.startTestExit("hk") // 启动失败 → 只留无插件的 Failed 记录
            assertEquals(listOf("hk"), manager.failedExitsSnapshot().map { it.id })
            val controller = newReclaimController(manager, disabledRouting())
            controller.markRunningForTest()

            controller.reclaimDisabledExit("hk")

            // 日志在 stopExit 之后写: 等到它就是等到快照已发布
            assertEquals(LogLevel.INFO, lastLog("失败记录已清理").level)
            assertTrue("失败记录必须被回收", manager.failedExitsSnapshot().isEmpty())
            assertTrue("快照里不得再留 Failed", manager.exitsState.value.isEmpty())
            assertNull(manager.exit("hk"))
            assertEquals("失败插件早已断开, 回收不得再碰它", 1, factory.disconnects.size)
        }

    /**
     * 出口对账也必须看失败 id: 服务器/出口行删除后, 只剩 Failed 记录 (无插件) 的出口
     * 不在 `exitsSnapshot()` 里, 不并进 running 就永远收不掉, 挂到会话结束。
     *
     * 退役风险: 只并活动出口 → 失败记录跨会话残留并占着 UI chip; 误把 DEFAULT 并进来 →
     * 主出口的失败记录每轮对账都被清掉 (它不是 proxy_exits 行, 永远"过期")。
     */
    @Test
    fun `reconciliation drops a failed record whose exit row is gone`() =
        runTest {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            manager.startTestExit("hk")
            assertEquals(listOf("hk"), manager.failedExitsSnapshot().map { it.id })
            val exitsFlow = MutableSharedFlow<List<ProxyExit>>(replay = 1)
            val controller =
                controllerFixture.newController(
                    tunnelManager = manager,
                    routingTableStore = disabledRouting(),
                    proxyExitRepository =
                        mock<ProxyExitRepository>().also { whenever(it.allExitsFlow).thenReturn(exitsFlow) },
                )
            controller.markRunningForTest()

            exitsFlow.emit(emptyList()) // hk 的行已删除

            // 日志在 stopExit 之后写: 等到它就是等到快照已发布
            assertEquals(LogLevel.INFO, lastLog("出口对账 · 已回收 1 个").level)
            assertTrue("失败记录必须被对账回收", manager.failedExitsSnapshot().isEmpty())
            assertTrue("快照里不得再留 Failed", manager.exitsState.value.isEmpty())
            assertEquals("失败插件早已断开, 对账不得再碰它", 1, factory.disconnects.size)
        }

    /**
     * 断开失败不再静默: 条目照样摘除、标 Stopped (停止是一次性的, 不重试),
     * 回收照常打 INFO, 另有一条带出口 id 的 WARNING 让"端口/SSH 池可能仍在"可见。
     */
    @Test
    fun `a failing plugin disconnect is surfaced as a WARNING and the exit still ends removed`() =
        runTest {
            val factory = FakeFactory(disconnectFails = true)
            val manager = TunnelManager(mapOf("socks5" to factory))
            manager.startTestExit("hk")
            val entry = manager.exit("hk")!!
            val plugin = factory.created.single()
            val controller = newReclaimController(manager, disabledRouting())
            controller.markRunningForTest()

            controller.reclaimDisabledExit("hk")

            awaitUntil(5_000, "断开失败也必须完成回收") { manager.exit("hk") == null }
            assertEquals(LogLevel.INFO, lastLog("出口 hk 已停止").level)
            val warning = lastLog("出口 hk 断开失败")
            assertEquals(LogLevel.WARNING, warning.level)
            assertTrue(
                "WARNING 必须带出口 id 与原因: ${warning.message}",
                warning.message.contains("hk") && warning.message.contains("disconnect failed"),
            )
            assertEquals("条目摘除后只尝试一次断开 (无重试)", 1, plugin.disconnects.size)
            assertEquals(ExitHealth.Stopped, entry.health)
        }

    /**
     * `stopExit` 本身 (不经回收协程) 也必须把断开失败记成一条 WARNING 且照常摘除条目:
     * 失败可见性与"停止是一次性的"互不改写。
     */
    @Test
    fun `stopExit surfaces a failing disconnect as one WARNING and still removes the exit`() =
        runBlocking {
            val factory = FakeFactory(disconnectFails = true)
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startTestExit("hk") }
            val entry = manager.exit("hk")!!
            val plugin = factory.created.single()

            withTimeout(5_000) { manager.stopExit("hk") }

            assertNull("断开失败也照样摘除 (不假装保留待重试)", manager.exit("hk"))
            assertEquals(ExitHealth.Stopped, entry.health)
            assertEquals("不重试", 1, plugin.disconnects.size)
            val warning = lastLog("出口 hk 断开失败")
            assertEquals(LogLevel.WARNING, warning.level)
            assertEquals(
                "同一次失败只能产生一条 WARNING",
                1,
                AppLogHub.logFlow.replayCache.count { it.message.contains("出口 hk 断开失败") },
            )
        }

    /** 断开时抛取消 = 会话被取消: 插件实现见 [CancellingDisconnectPlugin]。 */
    private class CancellingDisconnectFactory : TunnelPluginFactory {
        override val protocolId = "socks5"
        val plugins = CopyOnWriteArrayList<CancellingDisconnectPlugin>()

        override fun create(
            exitId: String,
            label: String,
        ): TunnelPlugin = CancellingDisconnectPlugin(exitId).also { plugins += it }
    }

    private class CancellingDisconnectPlugin(
        override val exitId: String,
    ) : TunnelPlugin {
        override val id = "socks5"

        override suspend fun connect(config: TunnelConfig): Result<Unit> = Result.success(Unit)

        override suspend fun disconnect(): Unit = throw CancellationException("停止被取消")
    }

    /**
     * 取消不是失败: 必须原样上抛给调用方 (结构化并发), 不得折叠成"断开失败" WARNING。
     */
    @Test
    fun `stopExit rethrows cancellation from disconnect instead of logging a failure`() =
        runBlocking {
            val factory = CancellingDisconnectFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            val thrown =
                runCatching {
                    withTimeout(5_000) { manager.stopExit("hk") }
                }.exceptionOrNull()

            assertTrue("必须是 CancellationException: $thrown", thrown is CancellationException)
            assertEquals("取消必须原样上抛 (消息不得被改写)", "停止被取消", thrown?.message)
            assertNull(manager.exit("hk"))
            assertTrue(
                "取消不是失败, 不得进 WARNING 归因",
                AppLogHub.logFlow.replayCache.none { it.message.contains("断开失败") },
            )
        }

    /**
     * `exitsState` 只在出口表真的变化时发射: 移除恰好一帧, 取消回收一帧都不发。
     *
     * 退役风险: 发布可变对象或无关路径重复 publish → UI 永远停在第一帧/抖动。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `exitsState emits exactly the removal and nothing on the cancel path`() =
        runTest {
            val factory = FakeFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            manager.startTestExit("hk")
            manager.startTestExit("jp")
            val routing = mock<RoutingTableStore>()
            whenever(routing.current()).thenReturn(RoutingSnapshot.DISABLED)
            val controller = newReclaimController(manager, routing)
            controller.markRunningForTest()

            val frames = Channel<List<TunnelManager.ExitSnapshot>>(Channel.UNLIMITED)
            val collector = launch { manager.exitsState.collect { frames.trySend(it) } }
            val initial = awaitChannelValue(frames, 5_000, "exitsState 起步帧")
            assertEquals(setOf("hk", "jp"), initial.map { it.id }.toSet())

            // 重新启用: 只取消回收, 不改出口表 → 不得发布快照
            whenever(routing.current()).thenReturn(RoutingSnapshot(enabled = true, exits = listOf(proxyExit("hk"))))
            controller.reclaimDisabledExit("hk")
            lastLog("已重新启用 · 取消回收")
            runCurrent()
            assertTrue("取消回收不得发布出口快照", frames.tryReceive().isFailure)

            // 禁用: 停止出口并发布恰好一帧 (只少了 hk)
            whenever(routing.current()).thenReturn(RoutingSnapshot.DISABLED)
            controller.reclaimDisabledExit("hk")
            lastLog("出口 hk 已停止")
            val afterRemoval = awaitChannelValue(frames, 5_000, "移除帧")
            assertEquals(listOf("jp"), afterRemoval.map { it.id })
            runCurrent()
            assertTrue("移除之后不得再发布", frames.tryReceive().isFailure)
            collector.cancel()
        }

    /**
     * 未运行时不排队回收: `isRunning` 是同步闸门, 不启动任何协程、也不读出口表/路由表。
     *
     * 判据是控制器 Job 的子协程数 (结构信号), 而不是"睡一会儿再看没发生"。
     */
    @Test
    fun `reclaim is a no-op while the vpn is not running`() =
        runTest {
            val tunnelManager = mock<TunnelManager>()
            val routing = disabledRouting()
            val controller = newReclaimController(tunnelManager, routing)
            assertFalse(controller.isVpnRunning())

            controller.reclaimDisabledExit("hk")

            assertEquals("未运行不得启动回收协程", 0, controller.coroutineContext[Job]!!.children.count())
            verify(tunnelManager, never()).exit(any())
            verify(tunnelManager, never()).stopExit(any())
            verify(routing, never()).current()
        }

    // ------------------------------------------------------------------ stopAll 的断开失败语义

    /** 按出口 id 决定"断开必失败": 同一次 stopAll 里要同时出现一个失败、一个成功。 */
    private class SelectiveDisconnectFactory(
        private val failingExitIds: Set<String>,
    ) : TunnelPluginFactory {
        override val protocolId = "socks5"
        val created = CopyOnWriteArrayList<FakePlugin>()
        val disconnectOrder = CopyOnWriteArrayList<String>()

        override fun create(
            exitId: String,
            label: String,
        ): TunnelPlugin =
            FakePlugin(
                exitId,
                disconnectFails = exitId in failingExitIds,
                disconnectLog = disconnectOrder,
            ).also { created += it }
    }

    /** replay 缓存里"断开失败" WARNING 的条数 (节流窗口的可见性判据)。 */
    private fun disconnectFailureWarnings(): Int = AppLogHub.logFlow.replayCache.count { it.message.contains("断开失败") }

    /**
     * 一个出口断开失败: 条目照样全部摘除 (与 stopExit 同一终态契约), 其它出口继续被断开,
     * 失败作为恰好一条带 id/原因的 WARNING 可见。
     */
    @Test
    fun `stopAll surfaces one WARNING for a failing exit and still disconnects the others`() =
        runBlocking {
            val factory = SelectiveDisconnectFactory(failingExitIds = setOf("hk"))
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) {
                manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                manager.startExit("jp", "socks5", "jp", "jp.example.com", config())
            }
            assertEquals(2, manager.exitsSnapshot().size)

            withTimeout(5_000) { manager.stopAll() }

            assertTrue("失败也不得留下条目", manager.exitsSnapshot().isEmpty())
            assertTrue("最终快照必须为空", manager.exitsState.value.isEmpty())
            assertNull(manager.exit("hk"))
            assertNull(manager.exit("jp"))
            assertTrue("一个出口失败不得跳过其它出口", factory.created.all { it.disconnects.isNotEmpty() })

            val warning = lastLog("出口 hk 断开失败")
            assertEquals(LogLevel.WARNING, warning.level)
            assertTrue(
                "WARNING 必须带出口 id 与原因: ${warning.message}",
                warning.message.contains("hk") && warning.message.contains("disconnect failed"),
            )
            assertEquals("每个失败出口恰好一条 WARNING", 1, disconnectFailureWarnings())
        }

    /**
     * 取消不是失败: stopAll 必须原样上抛 (与 stopExit 同契约), 不得折叠成"断开失败" WARNING。
     */
    @Test
    fun `stopAll rethrows cancellation from disconnect without logging a failure`() =
        runBlocking {
            val factory = CancellingDisconnectFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            val thrown =
                runCatching {
                    withTimeout(5_000) { manager.stopAll() }
                }.exceptionOrNull()

            assertTrue("必须是 CancellationException: $thrown", thrown is CancellationException)
            assertEquals("取消必须原样上抛 (消息不得被改写)", "停止被取消", thrown?.message)
            assertTrue("条目在断开前已摘除", manager.exitsSnapshot().isEmpty())
            assertNull(manager.exit("hk"))
            assertEquals("取消不是失败, 不得进 WARNING 归因", 0, disconnectFailureWarnings())
        }

    /** 指定 id 的 disconnect 抛 [CancellationException] (模拟会话取消), 其余正常; 记录全部断开尝试。 */
    private class SelectiveCancellationFactory(
        private val cancellingExitIds: Set<String>,
    ) : TunnelPluginFactory {
        override val protocolId = "socks5"
        val disconnectAttempts = CopyOnWriteArrayList<String>()

        override fun create(
            exitId: String,
            label: String,
        ): TunnelPlugin =
            object : TunnelPlugin {
                override val id = "socks5"
                override val exitId: String = exitId

                override suspend fun connect(config: TunnelConfig): Result<Unit> = Result.success(Unit)

                override suspend fun disconnect() {
                    disconnectAttempts += exitId
                    if (exitId in cancellingExitIds) throw CancellationException("停止被取消: $exitId")
                }
            }
    }

    /**
     * 一个出口的断开被取消: 其余出口仍必须全部断开, 首个取消在循环结束后原样上抛。
     *
     * 退役风险: 旧实现 catch 到 CancellationException 立即 rethrow → 条目已整表摘除,
     * 它之后的插件再也没人可达 (端口/SSH 池泄漏到进程结束), 且日志里没有任何痕迹。
     */
    @Test
    fun `stopAll still disconnects remaining exits when one disconnect is cancelled`() =
        runBlocking {
            val factory = SelectiveCancellationFactory(cancellingExitIds = setOf("hk"))
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) {
                manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                manager.startExit("jp", "socks5", "jp", "jp.example.com", config())
                manager.startExit("sg", "socks5", "sg", "sg.example.com", config())
            }

            val thrown =
                runCatching {
                    withTimeout(5_000) { manager.stopAll() }
                }.exceptionOrNull()

            assertTrue("首个取消必须原样上抛: $thrown", thrown is CancellationException)
            assertEquals("取消的消息不得被改写", "停止被取消: hk", thrown?.message)
            assertEquals(
                "一个出口的取消不得中断其余出口的断开 (顺序 = 字典序)",
                listOf("hk", "jp", "sg"),
                factory.disconnectAttempts.toList(),
            )
            assertTrue("条目在断开前已摘除", manager.exitsSnapshot().isEmpty())
            assertTrue("快照必须为空", manager.exitsState.value.isEmpty())
            assertEquals("取消不是失败, 不得进 WARNING 归因", 0, disconnectFailureWarnings())
        }

    /**
     * 重复失败共享同一个节流窗口 (静态 key, 不是动态出口 id): 窗口内只留一条 WARNING,
     * 窗口过期后重新可见。
     */
    @Test
    fun `repeated stopAll disconnect failures share the throttle window`() =
        runBlocking {
            var now = 0L
            AppLogHub.resetForTest(newClock = { now })
            AppLogHub.clearLogs()
            val factory = SelectiveDisconnectFactory(failingExitIds = setOf("hk"))
            val manager = TunnelManager(mapOf("socks5" to factory))

            suspend fun failOnce() {
                withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
                withTimeout(5_000) { manager.stopAll() }
            }

            failOnce()
            assertEquals(1, disconnectFailureWarnings())

            now += 1_000
            failOnce()
            assertEquals("同一窗口内不得刷第二条", 1, disconnectFailureWarnings())

            now += AppLogHub.APP_LOG_THROTTLE_MS
            failOnce()
            assertEquals("窗口过期后必须重新可见", 2, disconnectFailureWarnings())
        }

    /**
     * 同一次 `stopAll()` 里两个出口断开失败:
     * - 两个插件都必须真的被尝试断开 (一个失败不中断循环), 正常出口也照常断开;
     * - 静态节流键 `出口断开失败` 让 10s 窗口内只留**一条** WARNING (窗口过期后重新可见);
     * - 断开顺序按出口 id 字典序, 所以存活的那条必定是**字典序第一个失败出口** `hk` (不是"hk 或 jp"的随机一个);
     * - 失败不得从 `stopAll()` 逸出, 注册表与 `exitsState` 必须收空。
     *
     * 退役风险: 用动态出口 id 当 throttleKey → 每个失败出口各占一个窗口, 节流失效;
     * 第一个失败就 `return`/重抛 → 后续出口 (含正常出口) 的端口与 SSH 池泄漏且无人可见;
     * 去掉排序 → 存活 WARNING 的归属随 `ConcurrentHashMap` 遍历顺序漂移, 本用例不可复现。
     */
    @Test
    fun `stopAll logs one throttled WARNING for two failing exits and still disconnects the rest`() =
        runTest {
            var now = 0L
            AppLogHub.resetForTest(newClock = { now })
            AppLogHub.clearLogs()
            val factory = SelectiveDisconnectFactory(failingExitIds = setOf("hk", "jp"))
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) {
                manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                manager.startExit("jp", "socks5", "jp", "jp.example.com", config())
                manager.startExit("sg", "socks5", "sg", "sg.example.com", config())
            }
            assertEquals(3, manager.exitsSnapshot().size)

            val escaped =
                runCatching {
                    withTimeout(5_000) { manager.stopAll() }
                }.exceptionOrNull()

            assertNull("单个出口断开失败不得从 stopAll 逸出 (实际: $escaped)", escaped)
            assertTrue("注册表必须清空", manager.exitsSnapshot().isEmpty())
            assertTrue("exitsState 最终必须为空", manager.exitsState.value.isEmpty())
            assertNull(manager.exit("hk"))
            assertNull(manager.exit("jp"))
            assertNull(manager.exit("sg"))
            assertNull("主出口插件必须摘除", manager.getActiveOrFallback())

            // 失败的两个都尝试过, 正常的那个也必须断开 (恰好一次, 没有重试)
            assertEquals(
                "每个出口都必须恰好尝试断开一次",
                mapOf("hk" to 1, "jp" to 1, "sg" to 1),
                factory.created.associate { it.exitId to it.disconnects.size },
            )

            // 静态 throttleKey: 两个失败共享一个 10s 窗口 → 只留下一条
            assertEquals("同一窗口内只允许一条 WARNING", 1, disconnectFailureWarnings())
            val warning = AppLogHub.logFlow.replayCache.single { it.message.contains("断开失败") }
            assertEquals(LogLevel.WARNING, warning.level)
            assertEquals(
                "存活 WARNING 必须归到字典序第一个失败出口 (hk < jp), 不能是随机的某一个",
                "出口 hk 断开失败 · disconnect failed: hk",
                warning.message,
            )

            // 窗口过期后同样的失败重新可见: 证明上一条是被节流, 不是被丢弃
            now += AppLogHub.APP_LOG_THROTTLE_MS
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            withTimeout(5_000) { manager.stopAll() }
            assertEquals("窗口过期后必须重新可见", 2, disconnectFailureWarnings())
        }

    /**
     * 断开顺序固定为出口 id 字典序: 与启动顺序、`ConcurrentHashMap` 遍历顺序无关。
     *
     * 这不是语义变化: 每个出口各自恰好断开一次, 断开集合与次数完全不变;
     * 排序只让节流后唯一可见的失败 WARNING 有确定归属 (见上一条用例)。
     * 逆序启动三个出口, 确保断言不是碰巧等于插入顺序。
     */
    @Test
    fun `stopAll disconnects exits in id order regardless of start order`() =
        runBlocking {
            val factory = SelectiveDisconnectFactory(failingExitIds = setOf("jp"))
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) {
                manager.startExit("sg", "socks5", "sg", "sg.example.com", config())
                manager.startExit("jp", "socks5", "jp", "jp.example.com", config())
                manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
            }
            assertEquals(3, manager.exitsSnapshot().size)

            withTimeout(5_000) { manager.stopAll() }

            assertEquals(
                "断开顺序必须按出口 id 字典序 (可复现的 WARNING 归因), 与启动/注册顺序无关",
                listOf("hk", "jp", "sg"),
                factory.disconnectOrder.toList(),
            )
            assertEquals(
                "排序不得改变'每个出口恰好断开一次' (失败的 jp 只尝试一次, 正常出口照常停止)",
                mapOf("hk" to 1, "jp" to 1, "sg" to 1),
                factory.created.associate { it.exitId to it.disconnects.size },
            )
            assertTrue("注册表必须清空", manager.exitsSnapshot().isEmpty())
            assertTrue("最终快照必须为空", manager.exitsState.value.isEmpty())
        }

    // ------------------------------------------------------------------ L6 残留: 失败出口诊断可见性

    /**
     * 诊断段只在多出口启用时出现 (`exitDiagnostics` 的第一个闸门), 所以这组用例必须给一个
     * enabled 的路由快照; 空表格 = 没有未解析规则, 输出只受出口列表影响。
     */
    private fun enabledRouting(): RoutingTableStore =
        mock<RoutingTableStore>().also {
            whenever(it.current()).thenReturn(RoutingSnapshot(enabled = true))
        }

    /**
     * 快照用例的控制器: 真 [TunnelManager] + enabled 路由。
     *
     * packetProcessor 手配: 夹具默认的 mock 没配 `routingDiagnostics()` (快照尾部会拼出 "null"),
     * 其余五个诊断是 `emitDataPlaneSnapshot` 必经的非空返回。
     */
    private fun newDiagnosticsController(tunnelManager: TunnelManager): VpnController =
        controllerFixture.newController(
            tunnelManager = tunnelManager,
            routingTableStore = enabledRouting(),
            packetProcessor =
                mock<PacketProcessor>().also {
                    whenever(it.routingDiagnostics()).thenReturn("出口命中 主 1")
                    whenever(it.tcpDiagnostics()).thenReturn("")
                    whenever(it.udpDiagnostics()).thenReturn("")
                    whenever(it.ipv6Diagnostics()).thenReturn("")
                    whenever(it.domainStatsDiagnostics()).thenReturn("")
                    whenever(it.appUidDiagnostics()).thenReturn("")
                },
        )

    /** 最近一条已输出的数据面快照 (AppLogHub replay 缓存; 其它日志不参与断言)。 */
    private fun lastSnapshotText(): String =
        AppLogHub.logFlow.replayCache
            .last { it.message.startsWith("数据面快照") }
            .message

    /**
     * L6 残留 #1: 启动失败的出口必须重新出现在 60s 多出口诊断段里, 带原因。
     *
     * 退役风险: 只读 `exitsSnapshot()` (活动出口) → 失败出口在无 adb 现场的唯一观测面上
     * 完全消失, "规则配了但出口没起来"重新变成不可排的形态。
     */
    @Test
    fun `snapshot diagnostics lists a failed exit with its reason beside active exits in id order`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            // hk 启动失败 → 只留无插件的 Failed 记录
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            factory.failNext = false
            withTimeout(5_000) { manager.startExit("jp", "socks5", "jp", "jp.example.com", config()) }
            val controller = newDiagnosticsController(manager)

            controller.emitDataPlaneSnapshot(force = true)

            val text = lastSnapshotText()
            assertTrue(
                "失败出口必须出现在诊断里 (id/主机/状态/原因): $text",
                text.contains("出口 hk(hk.example.com): 0 连 · Failed · 失败 1 · boom"),
            )
            assertTrue(
                "活动出口的既有格式不得变化: $text",
                text.contains("出口 jp(jp.example.com): 0 连 · Ready"),
            )
            assertTrue(
                "合并后按 id 稳定排序 (hk < jp): $text",
                text.indexOf("出口 hk") < text.indexOf("出口 jp"),
            )
        }

    /** L6 残留 #1: `stopExit` 摘掉失败记录后, 诊断段不得再列出它 (只剩原兜底文案)。 */
    @Test
    fun `stopping a failed exit removes it from the snapshot diagnostics`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            val controller = newDiagnosticsController(manager)
            controller.emitDataPlaneSnapshot(force = true)
            assertTrue("前置: 失败出口必须先在诊断里", lastSnapshotText().contains("出口 hk"))

            withTimeout(5_000) { manager.stopExit("hk") }
            controller.emitDataPlaneSnapshot(force = true)

            val text = lastSnapshotText()
            assertFalse("停止后不得再列出该出口: $text", text.contains("出口 hk"))
            assertTrue("没有出口时保留原兜底文案: $text", text.contains("无运行中的出口"))
        }

    /**
     * L6 残留 #1: 诊断段有界 —— 失败记录多于上限时只列前 8 条 (按 id) 并报出剩余数量。
     *
     * 退役风险: 不设上限时快照行随失败出口数增长, 挤掉 replay=500 里的其它证据。
     */
    @Test
    fun `snapshot diagnostics bounds the number of failed exits`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            val ids = (0 until 12).map { "e" + it.toString().padStart(2, '0') }
            withTimeout(5_000) {
                ids.forEach { manager.startExit(it, "socks5", it, "$it.example.com", config()) }
            }
            assertEquals("12 条失败记录都在只读快照里", 12, manager.failedExitsSnapshot().size)
            val controller = newDiagnosticsController(manager)

            controller.emitDataPlaneSnapshot(force = true)

            val text = lastSnapshotText()
            assertEquals(
                "诊断段最多列出 8 条失败出口: $text",
                8,
                Regex("""出口 e\d\d\(""").findAll(text).count(),
            )
            assertTrue("被截断的必须报数量: $text", text.contains("另 4 个失败出口"))
            assertFalse("第 9 条起不得再列出: $text", text.contains("出口 e08"))
        }

    /**
     * L6 残留 #1: 失败原因的渲染有界 —— 超长异常 message 截到 160 字符 + 省略号。
     *
     * 退役风险: 一个带长 URL/长服务器响应的异常 message 就能把快照行撑爆。
     */
    @Test
    fun `snapshot diagnostics truncates an overlong failure reason`() =
        runBlocking {
            val factory = FlakyFactory().also { it.failMessage = "x".repeat(400) }
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            val controller = newDiagnosticsController(manager)

            controller.emitDataPlaneSnapshot(force = true)

            val text = lastSnapshotText()
            assertTrue("必须保留前缀 + 省略号: $text", text.contains("x".repeat(160) + "…"))
            assertFalse("超出上限的部分不得进快照: $text", text.contains("x".repeat(161)))
        }

    /**
     * L6 残留 #1: 只读访问器本身 —— 按 id 排序、无插件、停止/全停都会清掉。
     *
     * 退役风险: 访问器返回可变条目或把失败记录塞回活动表 → 选路重新碰到已断开的插件。
     */
    @Test
    fun `failedExitsSnapshot is id sorted, plugin free and cleared by stop`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            withTimeout(5_000) {
                manager.startExit("jp", "socks5", "jp", "jp.example.com", config())
                manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
            }

            val snapshots = manager.failedExitsSnapshot()

            assertEquals("必须按 id 稳定排序", listOf("hk", "jp"), snapshots.map { it.id })
            assertEquals(listOf(ExitHealth.Failed, ExitHealth.Failed), snapshots.map { it.health })
            assertTrue("失败原因必须带出来: $snapshots", snapshots.all { it.lastError.contains("boom") })
            assertTrue("失败出口没有插件: 0 连接", snapshots.all { it.activeConnections == 0 })
            assertTrue("失败记录不得混进活动表", manager.exitsSnapshot().isEmpty())
            assertNull(manager.exit("hk"))

            withTimeout(5_000) { manager.stopExit("hk") }
            assertEquals("单个停止只摘它自己", listOf("jp"), manager.failedExitsSnapshot().map { it.id })

            withTimeout(5_000) { manager.stopAll() }
            assertTrue("全停必须清空失败快照", manager.failedExitsSnapshot().isEmpty())
        }

    // ------------------------------------------------------------------ 单次读取的合并快照 (S12 残留)

    /**
     * 合并快照 = 活动 + 失败: 活动在前、失败映射为 Failed、按 id 去重。
     *
     * 退役风险: 走两次独立读取 ([exitsSnapshot] / [failedExitsSnapshot]) 时, 两次之间出口
     * 可能正好在两张表之间搬动 → 同一个 id 在诊断段里双现 (活动 + 失败各一条) 或整体消失。
     */
    @Test
    fun `diagnosticsExitsSnapshot merges active and failed exits without duplicates`() =
        runBlocking {
            val factory = FlakyFactory()
            val manager = TunnelManager(mapOf("socks5" to factory))
            factory.failNext = false
            withTimeout(5_000) { manager.startExit("jp", "socks5", "jp", "jp.example.com", config()) }
            factory.failNext = true
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }

            val merged = manager.diagnosticsExitsSnapshot()

            assertEquals("活动出口在前, 失败记录在后", listOf("jp", "hk"), merged.map { it.id })
            assertEquals(listOf(ExitHealth.Ready, ExitHealth.Failed), merged.map { it.health })
            assertEquals("同一 id 只能出现一次", merged.map { it.id }, merged.map { it.id }.distinct())
            // 两个旧访问器的语义保持不变 (其它调用方仍按各自口径消费)
            assertEquals(listOf("jp"), manager.exitsSnapshot().map { it.id })
            assertEquals(listOf("hk"), manager.failedExitsSnapshot().map { it.id })
        }

    /**
     * 强制走完 "启动中 → 失败 → 同 id 重建成功" 三次搬动, 每次读取都恰好一条。
     *
     * 可闩锁的 `connect()` 把"过渡中"变成确定状态: 每次读取都发生在已知的表状态下,
     * 不用 sleep 赌时序。
     */
    @Test
    fun `diagnosticsExitsSnapshot lists an id exactly once across forced transitions`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val factory = FlakyFactory(gate)
            val manager = TunnelManager(mapOf("socks5" to factory))

            // ① 启动中: connect 挂在闸门上 → 活动表里是 Starting
            val starting =
                launch {
                    manager.startExit("hk", "socks5", "hk", "hk.example.com", config())
                }
            withTimeout(5_000) { factory.connectStarted.await() }
            val duringStart = manager.diagnosticsExitsSnapshot()
            assertEquals(listOf("hk"), duringStart.map { it.id })
            assertEquals(ExitHealth.Starting, duringStart.single().health)

            // ② 失败: 同一个 id 从活动表搬进失败表 → 仍恰好一条
            gate.complete(Unit)
            withTimeout(5_000) { starting.join() }
            val afterFailure = manager.diagnosticsExitsSnapshot()
            assertEquals(listOf("hk"), afterFailure.map { it.id })
            assertEquals(ExitHealth.Failed, afterFailure.single().health)

            // ③ 同 id 重建成功: 失败记录摘除 + 活动条目登记 → 仍恰好一条
            factory.failNext = false
            withTimeout(5_000) { manager.startExit("hk", "socks5", "hk", "hk.example.com", config()) }
            val afterRebuild = manager.diagnosticsExitsSnapshot()
            assertEquals(listOf("hk"), afterRebuild.map { it.id })
            assertEquals(ExitHealth.Ready, afterRebuild.single().health)
        }
}

/**
 * 附加出口的 SSH 客户端必须携带与主出口**同一个**进程级主机密钥信任协调器
 * (`HostKeyTrustModule` 的 `@Singleton`): 每个出口各建一个会让同一台服务器按出口重复弹窗,
 * 并发 KEX 的两把不同主机密钥也会被分别确认, 而不是判成 CONFLICT。
 *
 * `Socks5TunnelPlugin.client` 是私有字段, 所以断言走工厂上最小的可测缝隙
 * [Socks5TunnelPluginFactory.clientFor] ([Socks5TunnelPluginFactory.create] 用的就是它),
 * 不给生产类加可变测试状态。
 */
class Socks5TunnelPluginFactoryHostKeyTrustTest {
    private fun newFactory(
        primary: JschSshClient = JschSshClient(mock(), mock(), mock()),
        coordinator: HostKeyTrustCoordinator? = null,
    ): Socks5TunnelPluginFactory =
        Socks5TunnelPluginFactory(
            primaryClient = primary,
            keyManager = mock(),
            knownHosts = mock(),
            serverDao = mock(),
            dnsInterceptor = mock(),
            sshIoDispatcher = mock(),
            budgetHolder = mock(),
            resourceLimits = ResourceLimits(),
            hostKeyTrust = coordinator,
        )

    @Test
    fun `additional exit client receives the same coordinator instance`() {
        val coordinator = HostKeyTrustCoordinator(ui = null)

        val client = newFactory(coordinator = coordinator).clientFor("hk")

        assertSame("附加出口必须复用进程级协调器, 不能各建一个", coordinator, client.hostKeyTrust)
        assertEquals("出口标签仍按出口设置", "hk", client.exitLabel)
    }

    @Test
    fun `without a coordinator the additional client keeps the null default`() {
        assertNull("null 时必须保持接线前的 fail-closed 行为", newFactory().clientFor("hk").hostKeyTrust)
    }

    @Test
    fun `default exit reuses the primary client instead of building another`() {
        val primary = JschSshClient(mock(), mock(), mock())

        assertSame(primary, newFactory(primary = primary).clientFor("default"))
    }
}
