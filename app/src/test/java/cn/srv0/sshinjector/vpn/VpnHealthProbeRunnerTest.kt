package cn.srv0.sshinjector.vpn

import android.content.Context
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.JschSshClient
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.time.Duration.Companion.seconds

/**
 * S-D / N1-14: [VpnHealthProbeRunner.fetchExitIpGuarded] 的三重闸门契约 (L2, 假 fetch + `runTest` 虚拟时间)。
 *
 * 锁住的不变量:
 * - **单飞**: 并发调用只发一次 fetch, 抢占失败的一方直接返回 (由在途那轮写结果);
 * - **配额**: 每会话最多 2 轮, 一次调用 (即使 fetch 失败) 只消耗一轮, 第 3 次被拒;
 * - **会话代际**: 断开/重连后在飞的旧结果被丢弃, 不写进新会话;
 * - **结果落状态**: 成功的出口 IP 只发布一次, 之后短路不再取证。
 *
 * 全程无 sleep: 并发用 [CompletableDeferred] 闩锁排序, 等待由 `runTest` 的调度与超时兜底。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VpnHealthProbeRunnerTest {
    private lateinit var state: MutableStateFlow<VpnState>
    private lateinit var vpnController: VpnController

    private fun newRunner(scope: CoroutineScope): VpnHealthProbeRunner {
        state = MutableStateFlow(VpnState())
        vpnController =
            mock {
                on { vpnState } doReturn state
            }
        doAnswer { invocation ->
            state.update { it.copy(exitIp = invocation.getArgument<String?>(0)) }
        }.whenever(vpnController).reportExitIp(anyOrNull())
        return VpnHealthProbeRunner(
            context = mock<Context>(),
            scope = scope,
            vpnController = vpnController,
            settingsDataStore = mock<SettingsDataStore>(),
            jschSshClient = mock<JschSshClient>(),
            tunnelManager = mock<TunnelManager>(),
            currentConfig = { null },
        )
    }

    @Test
    fun `concurrent callers share one fetch`() =
        runTest(timeout = 30.seconds) {
            val runner = newRunner(backgroundScope)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var fetches = 0
            val fetch: suspend () -> String? = {
                fetches++
                entered.complete(Unit)
                release.await()
                "203.0.113.7"
            }

            val first = async { runner.fetchExitIpGuarded(fetch) }
            entered.await()
            val second = async { runner.fetchExitIpGuarded(fetch) }

            assertNull("the second caller must not start or join a second fetch", second.await())
            assertEquals("only one fetch may be in flight", 1, fetches)

            release.complete(Unit)
            assertEquals("203.0.113.7", first.await())
            assertEquals("the in-flight result must reach state", "203.0.113.7", state.value.exitIp)
            assertEquals("the second caller never refetched", 1, fetches)
        }

    @Test
    fun `the fetched exit ip is published once and short circuits later calls`() =
        runTest(timeout = 30.seconds) {
            val runner = newRunner(backgroundScope)
            var fetches = 0
            val fetch: suspend () -> String? = {
                fetches++
                "203.0.113.7"
            }

            assertEquals("203.0.113.7", runner.fetchExitIpGuarded(fetch))
            assertEquals("203.0.113.7", state.value.exitIp)

            assertNull("an already published exit ip must not be fetched again", runner.fetchExitIpGuarded(fetch))
            assertEquals(1, fetches)
            verify(vpnController).reportExitIp("203.0.113.7")
        }

    @Test
    fun `a failed fetch consumes exactly one attempt and the third call is rejected`() =
        runTest(timeout = 30.seconds) {
            val runner = newRunner(backgroundScope)
            var fetches = 0
            val fetch: suspend () -> String? = {
                fetches++
                null
            }

            assertNull(runner.fetchExitIpGuarded(fetch))
            assertEquals("one failed fetch consumes one attempt", 1, fetches)
            verify(vpnController, never()).addLog(EXIT_IP_FAILED_MESSAGE, LogLevel.INFO)

            assertNull(runner.fetchExitIpGuarded(fetch))
            assertEquals("the second attempt is still allowed", 2, fetches)
            verify(vpnController).addLog(EXIT_IP_FAILED_MESSAGE, LogLevel.INFO)

            assertNull("the per-session quota is exhausted", runner.fetchExitIpGuarded(fetch))
            assertEquals("a rejected call must not start another fetch", 2, fetches)
        }

    @Test
    fun `a new session re-enables the exit ip fetch`() =
        runTest(timeout = 30.seconds) {
            val runner = newRunner(backgroundScope)
            var fetches = 0
            val fetch: suspend () -> String? = {
                fetches++
                null
            }

            repeat(2) { runner.fetchExitIpGuarded(fetch) }
            assertNull(runner.fetchExitIpGuarded(fetch))
            assertEquals(2, fetches)

            // 会话边界: stop 推进代际, start 把配额清零。探测循环在 StandardTestDispatcher 上
            // 尚未被调度就随第二个 stop 取消, 因此不会真的跑探测 (只走同步的生命周期部分)。
            runner.startHealthMonitor(sessionServerConfig())
            runner.stopHealthMonitor()

            assertNull("null result, but the fetch must run again", runner.fetchExitIpGuarded(fetch))
            assertEquals("the new session has a fresh quota", 3, fetches)
        }

    @Test
    fun `an in-flight fetch from a previous session is discarded`() =
        runTest(timeout = 30.seconds) {
            val runner = newRunner(backgroundScope)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fetch: suspend () -> String? = {
                entered.complete(Unit)
                release.await()
                "198.51.100.9"
            }

            val first = async { runner.fetchExitIpGuarded(fetch) }
            entered.await()
            runner.stopHealthMonitor()
            release.complete(Unit)

            assertNull("a stale result must be discarded", first.await())
            assertNull("a stale result must not reach the new session state", state.value.exitIp)
            verify(vpnController, never()).reportExitIp(anyOrNull())
        }
}

private const val EXIT_IP_FAILED_MESSAGE = "出口 IP 获取失败 · 回显端点均不可达 — 不影响隧道"

private fun sessionServerConfig(): ServerConfig =
    ServerConfig(
        name = "session",
        host = "session.example.com",
        username = "tester",
        keyAlias = "key",
    )
