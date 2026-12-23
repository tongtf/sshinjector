package cn.srv0.sshinjector.vpn

import android.content.Context
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.JschSshClient
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.mock
import java.io.IOException

/**
 * N1-14: [VpnHealthProbeRunner.mapConnectFailureToStep] 的归因契约 (L1, 纯函数)。
 *
 * 不变量 (spec 2026-09-30-connectivity-health §D4 + stream 152 的歧义修复):
 * - 关键字按代码顺序判定优先级: AUTH > TUNNEL > TUN > PROXY > DNS > SSH;
 * - TUNNEL 排在 TUN 之前 (`"tunnel"` 自身含 `"tun"`, 反序则 TUNNEL 永远到不了);
 * - `permission denied` 只有带认证上下文词才归 AUTH (文件/系统权限错误仍走 SSH 兜底);
 * - `connection refused` 只有指向回环/本地代理才归 PROXY, 否则 SSH;
 * - 匹配是大小写不敏感的**子串**匹配 (不是异常类型), 所以表里同时钉住几条
 *   会"意外命中"的真实消息;
 * - String 重载只看传入的 message, 不递归 cause; Throwable 重载才拼接 cause 链。
 *
 * 被测函数不读实例状态: runner 只用 mock 依赖构造, 直接调纯函数; 无 sleep、无协程调度。
 */
class MapConnectFailureToStepTest {
    private val runner = newRunner()

    @Test
    fun `attribution table maps every representative failure message`() {
        attributionCases.forEach { case ->
            val label = case.message?.let { "\"$it\"" } ?: "null"
            assertEquals(
                "$label must be attributed to ${case.expected}",
                case.expected,
                runner.mapConnectFailureToStep(case.message),
            )
        }
    }

    @Test
    fun `the mapping only produces the documented steps`() {
        val produced = attributionCases.map { runner.mapConnectFailureToStep(it.message) }.toSet()
        assertEquals(
            "connect-failure attribution must stay within the documented steps",
            setOf(
                HealthStep.SSH,
                HealthStep.AUTH,
                HealthStep.TUN,
                HealthStep.TUNNEL,
                HealthStep.PROXY,
                HealthStep.DNS,
            ),
            produced,
        )
        assertEquals(
            "a new HealthStep must be classified here as reachable or not",
            setOf(HealthStep.REMOTE, HealthStep.FORWARD),
            HealthStep.entries.toSet() - produced,
        )
    }

    @Test
    fun `only the top level message is inspected, causes are not traversed`() {
        val wrapped = RuntimeException("connect failed", IOException("Auth fail"))
        assertEquals(
            "a generic wrapper message falls back to SSH",
            HealthStep.SSH,
            runner.mapConnectFailureToStep(wrapped.message),
        )
        val embedded = RuntimeException("connect failed: Auth fail", IOException("Auth fail"))
        assertEquals(
            "the cause text must appear in the message itself to be attributed",
            HealthStep.AUTH,
            runner.mapConnectFailureToStep(embedded.message),
        )
    }

    @Test
    fun `throwable overload attributes the root cause of a wrapped failure`() {
        val wrapped = RuntimeException("connect failed", IOException("Auth fail"))
        assertEquals(
            "the String API keeps its old semantics (wrapper message only)",
            HealthStep.SSH,
            runner.mapConnectFailureToStep(wrapped.message),
        )
        assertEquals(
            "the Throwable overload joins the cause chain before mapping",
            HealthStep.AUTH,
            runner.mapConnectFailureToStep(wrapped),
        )
    }

    @Test
    fun `cause chain joins messages in order and skips blanks and adjacent duplicates`() {
        val root = IllegalStateException("Connection refused")
        val middle = IOException("", root)
        val top = RuntimeException("connect failed", middle)
        assertEquals(
            "connect failed | Connection refused",
            runner.describeFailureChain(top),
        )
        assertEquals(
            "an adjacent duplicate message is only kept once",
            "Auth fail",
            runner.describeFailureChain(RuntimeException("Auth fail", IOException("Auth fail"))),
        )
    }

    @Test
    fun `cause cycles terminate`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertEquals("a | b", runner.describeFailureChain(a))
        assertEquals(HealthStep.SSH, runner.mapConnectFailureToStep(a))
    }

    @Test
    fun `cause chain depth is bounded`() {
        var throwable: Throwable = IOException("level-0")
        repeat(20) { index -> throwable = RuntimeException("level-${index + 1}", throwable) }
        val parts = runner.describeFailureChain(throwable)!!.split(" | ")
        assertEquals("starts at the outermost message", "level-20", parts.first())
        assertEquals("MAX_CAUSE_DEPTH = 8 keeps the chain bounded", 8, parts.size)
    }

    @Test
    fun `null failures fall back to SSH`() {
        val noMessage: String? = null
        val noThrowable: Throwable? = null
        assertEquals(HealthStep.SSH, runner.mapConnectFailureToStep(noMessage))
        assertEquals(HealthStep.SSH, runner.mapConnectFailureToStep(noThrowable))
        assertNull(runner.describeFailureChain(noThrowable))
    }

    private fun newRunner(): VpnHealthProbeRunner =
        VpnHealthProbeRunner(
            context = mock<Context>(),
            scope = mock<CoroutineScope>(),
            vpnController = mock<VpnController>(),
            settingsDataStore = mock<SettingsDataStore>(),
            jschSshClient = mock<JschSshClient>(),
            tunnelManager = mock<TunnelManager>(),
            currentConfig = { null },
        )
}

private data class AttributionCase(
    val message: String?,
    val expected: HealthStep,
)

/**
 * 归因回归表 (golden): 每个分支的代表性消息, 行注释写明来源。
 * 调整 [VpnHealthProbeRunner.mapConnectFailureToStep] 的任何一条分支, 这里必须同步更新
 * (行断言与末尾的"可达步骤集合"断言会一起变红)。
 */
private val attributionCases =
    listOf(
        // null / 空: 文档化的兜底
        AttributionCase(null, HealthStep.SSH),
        AttributionCase("", HealthStep.SSH),
        // AUTH: 只出现在认证路径的固定短语 (大小写不敏感)
        AttributionCase("Auth fail", HealthStep.AUTH),
        AttributionCase("AUTH FAIL for methods 'publickey,password'", HealthStep.AUTH),
        AttributionCase("Auth cancel", HealthStep.AUTH), // 用户取消认证 (原映射落 SSH, 本轮修复)
        AttributionCase("Authentication failed", HealthStep.AUTH),
        AttributionCase("USERAUTH fail", HealthStep.AUTH),
        // AUTH: "permission denied" 需要认证上下文词
        AttributionCase("Permission denied (publickey,password).", HealthStep.AUTH),
        AttributionCase("ssh: Permission denied", HealthStep.AUTH),
        AttributionCase("Permission denied", HealthStep.SSH), // 无上下文: 与文件/系统权限错误同形
        AttributionCase("java.lang.SecurityException: Permission denied", HealthStep.SSH),
        // 路径里的 "sshinjector" 不是 "ssh" 词边界 → 不构成认证上下文 (文件权限错误仍归 SSH)
        AttributionCase(
            "java.io.FileNotFoundException: /data/user/0/cn.srv0.sshinjector/files/known_hosts" +
                " (Permission denied)",
            HealthStep.SSH,
        ),
        // TUNNEL 必须排在 TUN 之前: "tunnel" 自身含 "tun"
        AttributionCase("Tunnel handshake failed", HealthStep.TUNNEL), // 原映射落 TUN, 本轮修复
        AttributionCase("Tunnel connection failed: timeout", HealthStep.TUNNEL),
        AttributionCase("tunnel interface: SSH channel open failed", HealthStep.TUNNEL),
        // TUN: establish / interface / tun 任一命中
        AttributionCase("Failed to establish VPN interface", HealthStep.TUN), // VpnInterfaceFactory 的真实抛错
        AttributionCase("Cannot bind to the TUN interface", HealthStep.TUN),
        AttributionCase("timeout: socket is not established", HealthStep.TUN), // JSch 超时含 "establish" (见报告遗留)
        // PROXY: proxy / socks / in use, 或回环地址上的 connection refused
        AttributionCase("Address already in use", HealthStep.PROXY), // 本地代理端口被占用 (BindException)
        AttributionCase("SOCKS5 proxy failed to start", HealthStep.PROXY),
        AttributionCase("127.0.0.1:1080: Connection refused", HealthStep.PROXY), // 本地代理没起来
        AttributionCase("java.net.ConnectException: Connection refused: localhost", HealthStep.PROXY),
        // DNS
        AttributionCase("DNS resolution failed", HealthStep.DNS),
        AttributionCase("dns: SERVFAIL", HealthStep.DNS),
        // SSH 兜底: 通用/未知异常, 以及没有本地线索的远端拒绝
        AttributionCase("java.net.ConnectException: Connection refused", HealthStep.SSH), // 远端端口拒绝
        AttributionCase("java.net.UnknownHostException: example.invalid", HealthStep.SSH),
        AttributionCase("javax.net.ssl.SSLHandshakeException: PKIX path building failed", HealthStep.SSH),
        AttributionCase("java.io.IOException: Broken pipe", HealthStep.SSH),
        AttributionCase("java.lang.IllegalStateException: unexpected state", HealthStep.SSH),
        AttributionCase("Remote host closed connection", HealthStep.SSH), // REMOTE 不可达, 落 SSH
        AttributionCase("无法访问私钥", HealthStep.SSH), // 私钥文件访问失败: 证据是文件权限, 故意不改
        // 优先级: 同一消息命中多组关键字时按代码顺序取第一个
        AttributionCase("Auth fail: tun interface not established", HealthStep.AUTH),
        AttributionCase("tun interface: dns proxy error", HealthStep.TUN),
        AttributionCase("proxy: dns lookup failed", HealthStep.PROXY),
        AttributionCase("Tunnel: dns proxy error", HealthStep.TUNNEL),
    )
