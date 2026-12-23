package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 远端解析的**机制守卫** (设计 §7.2 / AGENTS「远端解析」)。
 *
 * 远端腿必须是"池内会话开 `direct-tcpip` 到公共 DNS (53/TCP) 自己组报文":
 * 加固过的服务器 (`ChrootDirectory` + `nologin` / `ForceCommand /bin/false`) 对 `exec` 恒给空输出,
 * 退回 `execSingleShot` + `getent ahosts` 时行为会静默变差 (页面只剩 `exec 不可用`), 而且每次点解析
 * 新开会话 (明令否决的形态)。行为测试很难在 JVM 里覆盖 (要真 JSch 会话), 因此用源码守卫锁死机制。
 */
class RemoteResolveMechanismGuardTest {
    private fun sourceText(): String {
        // 远端解析实现于 2026-12-22 拆到 RemoteCommandRunner.kt (JschSshClient 只留 override 门面)
        val file = File("src/main/java/cn/srv0/sshinjector/data/remote/ssh/RemoteCommandRunner.kt")
        assertTrue("缺少 RemoteCommandRunner.kt: ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    private fun regionBetween(
        text: String,
        startMarker: String,
        endMarker: String,
    ): String {
        val start = text.indexOf(startMarker)
        assertTrue("缺少起点标记: $startMarker", start >= 0)
        val end = text.indexOf(endMarker, start + startMarker.length)
        assertTrue("缺少终点标记: $endMarker", end > start)
        return text.substring(start, end)
    }

    @Test
    fun `remote resolve opens direct-tcpip and builds its own DNS wire`() {
        val text = sourceText()
        // 只取实现区 (签名之后), 避免把函数上方的 KDoc 也算进来
        val region =
            regionBetween(
                text,
                startMarker = "internal suspend fun JschSshClient.runRemoteResolve(",
                endMarker = "private suspend fun readFramed(",
            )

        assertTrue(
            "远端解析必须覆盖接口实现",
            region.contains("internal suspend fun JschSshClient.runRemoteResolve("),
        )
        assertTrue(
            "必须用池内会话开 direct-tcpip 通道",
            region.contains("openChannel(\"direct-tcpip\")"),
        )
        assertTrue(
            "必须自己组 DNS 查询报文 (不是依赖远端命令输出)",
            region.contains("RemoteLookup.queryWire"),
        )
        assertTrue("必须自己解析 DNS 应答", region.contains("RemoteLookup.parseAnswers"))
    }

    @Test
    fun `remote resolve never falls back to exec or getent`() {
        val text = sourceText()
        val region =
            regionBetween(
                text,
                startMarker = "internal suspend fun JschSshClient.runRemoteResolve(",
                endMarker = "private suspend fun readFramed(",
            )

        assertFalse(
            "禁回 execSingleShot: 每次点解析新开会话, 且加固服务器对 exec 恒给空输出",
            region.contains("execSingleShot"),
        )
        assertFalse(
            "禁回 getent ahosts: 同上, 远端 exec 被禁时永远拿不到结果",
            region.contains("getent"),
        )
    }
}
