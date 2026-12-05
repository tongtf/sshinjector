package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 清理段接线守卫: `disconnect()` 与 `forceReset()` 必须走同一个 [SessionTeardown]。
 *
 * 这是审计 P0 的直接产物 —— `forceReset()` 曾经自己维护一份清理代码, 与 `disconnect()`
 * 漂移后漏掉了用量落盘 (强制断开后本会话用量丢失)。顺序本身由 `SessionTeardownTest` 钉住,
 * 这里再钉住"两条路径都接线、且 forceReset 不得重新内联清理步骤", 否则提取会慢慢失效。
 *
 * 纯文本解析 (与 `AppDatabaseVersionTest` 同思路): 这两条路径依赖 Android VpnService,
 * JVM 单测无法执行, 只能守结构。
 */
class SessionTeardownWiringTest {
    private fun controllerSource(): String {
        val file = File("src/main/java/cn/srv0/sshinjector/domain/usecase/VpnController.kt")
        assertTrue("缺少 VpnController.kt: ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        assertTrue("找不到 $signature", start >= 0)
        val bodyStart = source.indexOf('{', start)
        // 函数体在 8 空格缩进处闭合 (内部 lambda/try 都更深)
        val end = source.indexOf("\n        }", bodyStart)
        assertTrue("$signature 的函数体没有按 8 空格缩进结束", end > bodyStart)
        return source.substring(bodyStart, end)
    }

    @Test
    fun `both disconnect and forceReset run the shared teardown`() {
        val source = controllerSource()
        assertTrue(
            "disconnect() 必须走 runSessionTeardown()",
            functionBody(source, "suspend fun disconnect(").contains("runSessionTeardown()"),
        )
        assertTrue(
            "forceReset() 必须走 runSessionTeardown()",
            functionBody(source, "suspend fun forceReset()").contains("runSessionTeardown()"),
        )
    }

    @Test
    fun `forceReset does not re-inline teardown steps`() {
        val body = functionBody(controllerSource(), "suspend fun forceReset()")
        val inlinedSteps =
            listOf(
                "tunnelManager.stopAll()",
                "resource.usage.flush()",
                "dnsInterceptor.resetSessionState()",
                "packetProcessor.resetTcpState()",
                "connectionBudgetHolder.clearSession()",
                "routingTableStore.reset()",
                "closeTunWriter()",
            )
        for (step in inlinedSteps) {
            assertFalse(
                "forceReset() 又内联了 $step —— 清理段只允许走 runSessionTeardown(), 否则两条路径会再次漂移",
                body.contains(step),
            )
        }
    }
}
