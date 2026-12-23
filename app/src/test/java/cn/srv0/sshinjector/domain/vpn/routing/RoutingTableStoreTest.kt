package cn.srv0.sshinjector.domain.vpn.routing

import cn.srv0.sshinjector.data.local.SettingsRoutingTableSource
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * 路由快照持有者 (设计 §8.10): 从 DataStore + Room 组装 [RoutingSnapshot], 数据面无锁读 [RoutingTableStore.current]。
 *
 * 两条纪律在这里被钉住:
 * ① `enabled=false` 必须是**同一个规范对象** [RoutingSnapshot.DISABLED] (逐字节零行为变化, 且不解析规则文本);
 * ② [RoutingTableStore.refresh] 与 [RoutingTableStore.reset] 共用一把 `refreshMutex` —— 断开时的 reset
 *    不能被"断开前就已经在途的旧 refresh"覆盖回去 (跨会话残留的 enabled 快照)。
 */
class RoutingTableStoreTest {
    private val ip = InetAddress.getByName("93.184.216.34")

    private fun exit(
        name: String,
        priority: Int = 100,
    ) = ProxyExit(id = name.hashCode().toLong(), name = name, serverId = 1, enabled = true, priority = priority)

    private fun settings(
        enabled: Boolean = true,
        failover: Boolean = true,
        rules: String = "",
    ): SettingsDataStore =
        mock {
            on { multiExitEnabled } doReturn flowOf(enabled)
            on { multiExitFailoverEnabled } doReturn flowOf(failover)
            on { multiExitRules } doReturn flowOf(rules)
        }

    @Test
    fun `refresh builds the snapshot from settings and enabled exits`() =
        runTest(timeout = 30.seconds) {
            val hk = exit("hk")
            val jp = exit("jp", priority = 200)
            val repo =
                mock<ProxyExitRepository> {
                    onBlocking { getEnabled() } doReturn listOf(hk, jp)
                }
            val store =
                RoutingTableStore(SettingsRoutingTableSource(settings(failover = false, rules = "a.com -> hk")), repo)

            store.refresh()

            val snapshot = store.current()
            assertTrue(snapshot.enabled)
            assertFalse("failover 来自 settings", snapshot.failoverEnabled)
            assertEquals("exits 原样保留 priority 顺序", listOf(hk, jp), snapshot.exits)
            assertEquals(setOf("hk", "jp"), snapshot.knownExitNames)
            assertEquals(
                "hk",
                snapshot.table.select(RouteTarget(domain = "a.com", ip = ip, port = 443)),
            )
            verify(repo, times(1)).getEnabled()
        }

    @Test
    fun `disabled switch yields the canonical disabled snapshot and parses nothing`() =
        runTest(timeout = 30.seconds) {
            val repo =
                mock<ProxyExitRepository> {
                    onBlocking { getEnabled() } doReturn listOf(exit("hk"))
                }
            // 关闭态下规则文本仍被读取 (refresh 无条件 first()), 但**绝不能解析**:
            // 语法垃圾不得产生 issues, 关闭时用户根本看不到这些配置。
            val store =
                RoutingTableStore(SettingsRoutingTableSource(settings(enabled = false, rules = "garbage -> [[[")), repo)

            store.refresh()

            assertSame("关闭态必须是同一个规范对象", RoutingSnapshot.DISABLED, store.current())
            assertTrue("关闭态不暴露任何出口", store.current().exits.isEmpty())
            assertTrue("规则表必须是空的", store.current().table.isEmpty)
            assertTrue(
                "关闭态不得解析规则文本 (垃圾文本也不产生 issue)",
                store
                    .current()
                    .table.issues
                    .isEmpty(),
            )
        }

    @Test
    fun `reset returns to the canonical disabled snapshot`() =
        runTest(timeout = 30.seconds) {
            val repo =
                mock<ProxyExitRepository> {
                    onBlocking { getEnabled() } doReturn listOf(exit("hk"))
                }
            val store = RoutingTableStore(SettingsRoutingTableSource(settings(rules = "a.com -> hk")), repo)
            store.refresh()
            assertTrue("前置: 先有一个启用态快照", store.current().enabled)

            store.reset()

            assertSame(RoutingSnapshot.DISABLED, store.current())
        }

    @Test
    fun `reset is serialized after an in flight refresh and is not overwritten`() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val repo =
                mock<ProxyExitRepository> {
                    onBlocking { getEnabled() } doSuspendableAnswer {
                        entered.complete(Unit)
                        release.await()
                        listOf(exit("hk"))
                    }
                }
            val store = RoutingTableStore(SettingsRoutingTableSource(settings(rules = "a.com -> hk")), repo)

            val refreshJob = launch(Dispatchers.Default) { store.refresh() }
            withTimeout(5_000) { entered.await() }

            // UNDISPATCHED: reset 在**当前线程**跑到第一次挂起点。refreshMutex 被占时它必须挂起等待;
            // 没有这把锁它会立刻把 current 置成 DISABLED 并完成 → 随后旧 refresh 又把 enabled 写回来。
            val resetJob = launch(start = CoroutineStart.UNDISPATCHED) { store.reset() }
            release.complete(Unit)
            withTimeout(5_000) {
                refreshJob.join()
                resetJob.join()
            }

            assertSame("reset 之后不得被旧 refresh 的快照覆盖", RoutingSnapshot.DISABLED, store.current())
        }

    @Test
    fun `concurrent refreshes publish one complete snapshot, never a mix`() =
        runBlocking {
            val hk = exit("hk")
            val jp = exit("jp")
            val rulesCalls = AtomicInteger(0)
            val exitsCalls = AtomicInteger(0)
            val rulesFlow =
                flow {
                    val n = rulesCalls.getAndIncrement()
                    emit(if (n == 0) "a.com -> hk" else "a.com -> jp")
                }
            val settings =
                mock<SettingsDataStore> {
                    on { multiExitEnabled } doReturn flowOf(true)
                    on { multiExitFailoverEnabled } doReturn flowOf(true)
                    on { multiExitRules } doReturn rulesFlow
                }
            val repo =
                mock<ProxyExitRepository> {
                    onBlocking { getEnabled() } doSuspendableAnswer {
                        val n = exitsCalls.getAndIncrement()
                        if (n == 0) listOf(hk) else listOf(jp)
                    }
                }
            val store = RoutingTableStore(SettingsRoutingTableSource(settings), repo)

            val first = async(Dispatchers.Default) { store.refresh() }
            val second = async(Dispatchers.Default) { store.refresh() }
            withTimeout(5_000) {
                first.await()
                second.await()
            }

            val snapshot = store.current()
            val hit = snapshot.table.select(RouteTarget(domain = "a.com", ip = ip, port = 443))
            val names = snapshot.exits.map { it.name }
            val consistent =
                (hit == "hk" && names == listOf("hk")) || (hit == "jp" && names == listOf("jp"))
            assertTrue("table=$hit 与 exits=$names 必须来自同一次 refresh", consistent)
        }
}
