package cn.srv0.sshinjector.data.remote.tunnel

import cn.srv0.sshinjector.data.remote.ssh.JschSshClient
import cn.srv0.sshinjector.domain.vpn.ConnectionBudgetHolder
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.SshChannelFactory
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking

/**
 * [Socks5TunnelPlugin] 的启动/关闭语义 (原先零覆盖)。
 *
 * 每条用例都对应生产代码里一个可删除的分支, 删掉它就会变红:
 * 1. connect 成功 → 真监听 (端口 0 由内核分配) + 凭据公布 + disconnect 归零;
 * 2. 每次连接新凭据 (RFC 1929) —— 复用上一次的凭据会变红;
 * 3. SSH 建池失败 → Result.failure 且回收池 —— 忽略 `result.success` 或漏回收会变红;
 * 4. P1-13 启动途中被关闭 → 失败 + 自我回收刚起的监听/池 —— 删掉 `closing` 复查会变红;
 * 5. 取消不折叠成 failure —— 删掉 `catch (CancellationException)` 会变红;
 * 6. isHealthy 必须同时看端口与 SSH 池 —— 只判端口会变红。
 *
 * 真实 [Socks5ProxyServer] + 端口 0 (不 mock 监听器), 所有等待都有界 (5s), 不用 sleep 赌时序。
 */
class Socks5TunnelPluginTest {
    private fun config() =
        TunnelConfig.Socks5(
            sshHost = "127.0.0.1",
            sshPort = 22,
            sshUsername = "u",
            sshKeyAlias = "k",
            socksPort = 0,
        )

    private fun newPlugin(client: JschSshClient) =
        Socks5TunnelPlugin(
            client = client,
            dnsInterceptor = DnsInterceptor(),
            sshIoDispatcher = SshIoDispatcher(),
            budgetHolder = ConnectionBudgetHolder(),
            resourceLimits = ResourceLimits(),
            exitId = "test-exit",
            label = "",
        )

    @Test
    fun `connect starts a real listener and disconnect tears it down`() =
        runBlocking {
            val client =
                mock<JschSshClient> {
                    on { hasLiveSession() } doReturn true
                    onBlocking { connect(any()) } doReturn SshChannelFactory.ConnectionResult(true)
                }
            val plugin = newPlugin(client)
            try {
                val result = withTimeout(5_000) { plugin.connect(config()) }

                assertTrue("connect 必须成功: ${result.exceptionOrNull()}", result.isSuccess)
                assertTrue("socksPort=0 必须由内核分配出真实端口", plugin.localSocksPort > 0)
                assertNotNull("启动后必须公布本次会话的 SOCKS 凭据", plugin.socksAuth)
                assertTrue("端口在且池有活口 = 健康", plugin.isHealthy)
                assertEquals("刚启动时不应有活跃连接", 0, plugin.activeConnections)

                plugin.disconnect()

                assertEquals("断开后不得再暴露端口", 0, plugin.localSocksPort)
                assertNull("断开后不得再暴露凭据", plugin.socksAuth)
                assertFalse("断开后不再健康", plugin.isHealthy)
            } finally {
                plugin.disconnect()
            }
        }

    @Test
    fun `every connect generates fresh socks credentials`() =
        runBlocking {
            val client =
                mock<JschSshClient> {
                    on { hasLiveSession() } doReturn true
                    onBlocking { connect(any()) } doReturn SshChannelFactory.ConnectionResult(true)
                }
            val plugin = newPlugin(client)
            try {
                assertTrue(withTimeout(5_000) { plugin.connect(config()) }.isSuccess)
                val first = plugin.socksAuth
                assertNotNull(first)
                plugin.disconnect()

                assertTrue(withTimeout(5_000) { plugin.connect(config()) }.isSuccess)
                val second = plugin.socksAuth
                assertNotNull(second)

                assertTrue(
                    "RFC 1929 凭据必须每次连接重新生成 (复用 = 旧会话凭据跨会话可用): $first / $second",
                    first != second,
                )
                plugin.disconnect()
            } finally {
                plugin.disconnect()
            }
        }

    @Test
    fun `ssh connect failure is returned as failure and the pool is reclaimed`() =
        runBlocking {
            val client =
                mock<JschSshClient> {
                    onBlocking { connect(any()) } doReturn
                        SshChannelFactory.ConnectionResult(false, error = "boom")
                }
            val plugin = newPlugin(client)
            try {
                val result = withTimeout(5_000) { plugin.connect(config()) }

                assertTrue("SSH 建池失败必须冒泡成 failure", result.isFailure)
                assertEquals("失败原因必须来自 ConnectionResult.error", "boom", result.exceptionOrNull()?.message)
                assertEquals("失败路径不得留下监听端口", 0, plugin.localSocksPort)
                assertNull(plugin.socksAuth)
                verifyBlocking(client, times(1)) { disconnect() }
            } finally {
                plugin.disconnect()
            }
        }

    /**
     * P1-13: `stopExit` 在 `client.connect()` 仍挂着时到达 —— 那一刻 `socksServer` 还是 null,
     * `disconnect()` 什么也关不掉。connect 恢复后必须自己收掉刚起的监听/池并返回失败,
     * 否则就是一个没人看得见的孤儿出口 (端口一直有人 accept)。
     */
    @Test
    fun `disconnect while starting reclaims the late listener and fails the connect`() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val client =
                mock<JschSshClient> {
                    on { hasLiveSession() } doReturn true
                    onBlocking { connect(any()) } doSuspendableAnswer {
                        entered.complete(Unit)
                        withTimeout(5_000) { release.await() }
                        SshChannelFactory.ConnectionResult(true)
                    }
                }
            val plugin = newPlugin(client)
            try {
                var result: Result<Unit>? = null
                val starting =
                    launch {
                        result = withTimeout(5_000) { plugin.connect(config()) }
                    }

                // 建池进行中: 此时 socksServer 仍为 null, disconnect 只能置 closing + 关池
                withTimeout(5_000) { entered.await() }
                plugin.disconnect()
                release.complete(Unit)
                withTimeout(5_000) { starting.join() }

                val outcome = result
                assertNotNull("connect 必须返回一个结果", outcome)
                assertTrue("启动途中被关闭必须返回失败 (实际: $outcome)", outcome!!.isFailure)
                assertTrue(
                    "失败原因必须指出启动期间已被关闭: ${outcome.exceptionOrNull()?.message}",
                    outcome.exceptionOrNull()?.message?.contains("closed while starting") == true,
                )
                assertEquals("孤儿监听不得残留", 0, plugin.localSocksPort)
                assertNull(plugin.socksAuth)
                // 手动 disconnect 一次 + 启动分支自清理一次
                verifyBlocking(client, atLeast(2)) { disconnect() }
            } finally {
                release.complete(Unit)
                plugin.disconnect()
            }
        }

    /**
     * 取消不是"连接失败": 折叠成 `Result.failure` 会让发布层把用户断开记成 ERROR,
     * 也会把刚建的池留给下个会话。必须回收后原样抛出。
     */
    @Test
    fun `cancellation propagates instead of being folded into failure`() {
        val client =
            mock<JschSshClient> {
                onBlocking { connect(any()) } doSuspendableAnswer {
                    throw CancellationException("stop")
                }
            }
        val plugin = newPlugin(client)
        try {
            val thrown =
                assertThrows(CancellationException::class.java) {
                    runBlocking { plugin.connect(config()) }
                }

            assertEquals("stop", thrown.message)
            assertEquals("取消路径不得留下监听端口", 0, plugin.localSocksPort)
            runBlocking { verifyBlocking(client, times(1)) { disconnect() } }
        } finally {
            runBlocking { plugin.disconnect() }
        }
    }

    @Test
    fun `isHealthy follows the ssh pool even while the listener is up`() =
        runBlocking {
            val client =
                mock<JschSshClient> {
                    on { hasLiveSession() } doReturn false
                    onBlocking { connect(any()) } doReturn SshChannelFactory.ConnectionResult(true)
                }
            val plugin = newPlugin(client)
            try {
                assertTrue(withTimeout(5_000) { plugin.connect(config()) }.isSuccess)

                assertTrue("端口必须真的起来了 (否则本用例没测到池这一半)", plugin.localSocksPort > 0)
                assertFalse(
                    "端口在但 SSH 池无活口 = 出口不可用, 不能再把新连接导进来",
                    plugin.isHealthy,
                )
            } finally {
                plugin.disconnect()
            }
        }
}
