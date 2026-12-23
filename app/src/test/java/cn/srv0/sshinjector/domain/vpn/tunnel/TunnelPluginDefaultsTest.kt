package cn.srv0.sshinjector.domain.vpn.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TunnelPlugin] 的默认实现与 [SessionTraffic] 的生成方法。
 *
 * 这些默认值是多出口/诊断/回调路径的“无能力”约定: 测试替身只实现抽象成员时,
 * 其余能力必须是安全的中性值 (无认证、无直通、无流量快照)。
 */
class TunnelPluginDefaultsTest {
    private class MinimalPlugin(
        override val id: String = "minimal",
        override val localSocksPort: Int = 0,
    ) : TunnelPlugin {
        override suspend fun connect(config: TunnelConfig): Result<Unit> = Result.success(Unit)

        override suspend fun disconnect() = Unit
    }

    @Test
    fun `a minimal plugin exposes neutral defaults`() {
        val plugin = MinimalPlugin()

        assertEquals("", plugin.exitId)
        assertEquals(0, plugin.activeConnections)
        assertEquals(0, plugin.localSocksPort)
        assertFalse("没有本地端口 = 不健康", plugin.isHealthy)
        assertEquals("", plugin.tunnelDiagnostics())
        assertNull(plugin.sessionTraffic)
        assertNull(plugin.socksAuth)

        // 回调默认是无操作: 调了也不能抛
        plugin.registerTunCallback(1234) { _, _, _ -> }
        plugin.removeTunCallback(1234)
        plugin.registerTargetEofCallback(1234) {}
        plugin.removeTargetEofCallback(1234)
    }

    @Test
    fun `the default health check follows the local socks port`() {
        assertTrue(MinimalPlugin(localSocksPort = 1080).isHealthy)
    }

    @Test
    fun `session traffic keeps data class semantics`() {
        val traffic = SessionTraffic(upBytes = 10, downBytes = 20, connections = 2)

        assertEquals(traffic, traffic.copy())
        assertEquals(traffic.hashCode(), traffic.copy().hashCode())
        assertEquals(10L, traffic.component1())
        assertEquals(20L, traffic.component2())
        assertEquals(2L, traffic.component3())
        assertEquals("SessionTraffic(upBytes=10, downBytes=20, connections=2)", traffic.toString())
    }
}
