package cn.srv0.sshinjector.data.remote.config

import cn.srv0.sshinjector.data.remote.ssh.ExecResult
import cn.srv0.sshinjector.data.remote.ssh.RemoteCommandExecutor
import cn.srv0.sshinjector.domain.model.LoginCredential
import cn.srv0.sshinjector.domain.model.ServerProvisioning
import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import org.mockito.invocation.InvocationOnMock
import org.mockito.kotlin.mock
import org.mockito.stubbing.Answer
import java.io.File

/**
 * ServerProvisioner 编排逻辑单元测试。
 *
 * 注意：mockito-kotlin 对带默认参数的 suspend 函数 + any() 匹配存在已知问题，
 * 因此这里用 defaultAnswer 按命令字符串路由，而非 whenever(...).thenReturn。
 */
class ServerProvisionerTest {
    private lateinit var provisioner: ServerProvisioner

    private val login = LoginCredential(host = "example.com", port = 22, username = "root", password = "secret")
    private val validPubKey =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIG2K1rQwC0kQhVtBzQyXb3b1b3b1b3b1b3b1b3b1b3b1b3b1b comment"

    private val scriptContent: String by lazy {
        val candidates =
            listOf(
                File("src/main/assets/ssh_setup_script.sh"),
                File("app/src/main/assets/ssh_setup_script.sh"),
            )
        candidates.firstOrNull { it.exists() }?.readText(Charsets.UTF_8) ?: ""
    }

    /** 构造一个按命令字符串返回结果的 mock（defaultAnswer 方式，规避 suspend+any() 坑） */
    private fun mockExecutor(handler: (command: String, stdin: ByteArray?) -> ExecResult): RemoteCommandExecutor {
        val answer: Answer<Any> =
            Answer { invocation: InvocationOnMock ->
                val cmd = invocation.getArgument<String>(2)
                val stdin = invocation.getArgument<ByteArray?>(1)
                handler(cmd, stdin)
            }
        return mock(defaultAnswer = answer)
    }

    /** root 权限下走完整成功路径的 mock，并记录收到的每条命令（用于 T-01 路径一致性断言） */
    private fun capturingRootExecutor(seenCommands: MutableList<String>): RemoteCommandExecutor =
        mockExecutor { cmd, _ ->
            seenCommands += cmd
            when {
                cmd == "id -u" -> ExecResult(0, "0\n", "")
                cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                    ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_hash.sh\n", "")
                cmd.startsWith("sh /tmp/sshinjector_setup_") && cmd.endsWith(".pub") ->
                    ExecResult(0, "complete\n", "")
                cmd.contains("id sshproxy") || cmd.contains("Match User") -> ExecResult(0, "1\n", "")
                cmd.startsWith("cat > /tmp/sshinjector_pubkey") -> ExecResult(0, "", "")
                cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                else -> ExecResult(0, "", "")
            }
        }

    @Before
    fun setUp() {
        // provisioner 在具体测试中通过 mockExecutor 注入
        // 主机指纹告警走进程级 AppLogHub: 每例重置, 否则前例的节流窗口/审计环会串到后例
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    @Test
    fun `full success path with root privilege`() =
        runBlocking {
            val executor =
                mockExecutor { cmd, stdin ->
                    when {
                        cmd == "id -u" -> ExecResult(0, "0\n", "")
                        cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                            ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_1.sh\n", "")
                        cmd.startsWith("sh /tmp/sshinjector_setup_") &&
                            cmd.endsWith(".pub") ->
                            ExecResult(0, "complete\n", "")
                        cmd.contains("id sshproxy") || cmd.contains("Match User") -> ExecResult(0, "1\n", "")
                        cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                        cmd.startsWith("cat > /tmp/sshinjector_pubkey") -> ExecResult(0, "", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val events = provisioner.provision(login, validPubKey).toList()
            val finished = events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last()
            assertTrue(
                "expected FullSuccess, got $finished",
                finished.outcome is ServerProvisioning.Outcome.FullSuccess,
            )
            assertEquals("sshproxy", (finished.outcome as ServerProvisioning.Outcome.FullSuccess).account)
        }

    @Test
    fun `full success path with dropbear backend verification`() =
        runBlocking {
            val executor =
                mockExecutor { cmd, _ ->
                    when {
                        cmd == "id -u" -> ExecResult(0, "0\n", "")
                        cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                            ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_1.sh\n", "")
                        cmd.startsWith("sh /tmp/sshinjector_setup_") &&
                            cmd.endsWith(".pub") ->
                            ExecResult(0, "complete\n", "")
                        cmd.contains("test -f /etc/dropbear/sshinjector.configured") ->
                            ExecResult(0, "1\n", "")
                        cmd.contains("Match User") -> ExecResult(1, "", "no Match block (dropbear)")
                        cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                        cmd.startsWith("cat > /tmp/sshinjector_pubkey") -> ExecResult(0, "", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val events = provisioner.provision(login, validPubKey).toList()
            val finished = events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last()
            assertTrue(
                "expected FullSuccess via dropbear marker, got $finished",
                finished.outcome is ServerProvisioning.Outcome.FullSuccess,
            )
        }

    @Test
    fun `script upload failure is not reported as tampering`() =
        runBlocking {
            val executor =
                mockExecutor { cmd, _ ->
                    when {
                        cmd == "id -u" -> ExecResult(0, "0\n", "")
                        cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                            ExecResult(-1, "", "connection lost")
                        cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val finished =
                provisioner
                    .provision(login, validPubKey)
                    .toList()
                    .filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>()
                    .last()
            val failed = finished.outcome as ServerProvisioning.Outcome.Failed
            assertEquals(ServerProvisioning.Step.UPLOAD_SCRIPT, failed.step)
        }

    @Test
    fun `public key upload failure is reported before executing the script`() =
        runBlocking {
            val executor =
                mockExecutor { cmd, _ ->
                    when {
                        cmd == "id -u" -> ExecResult(0, "0\n", "")
                        cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                            ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_hash.sh\n", "")
                        cmd.startsWith("cat > /tmp/sshinjector_pubkey") -> ExecResult(-1, "", "disk full")
                        cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val finished =
                provisioner
                    .provision(login, validPubKey)
                    .toList()
                    .filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>()
                    .last()
            val failed = finished.outcome as ServerProvisioning.Outcome.Failed
            assertEquals(ServerProvisioning.Step.UPLOAD_PUBKEY, failed.step)
        }

    @Test
    fun `tampered script detected remotely`() =
        runBlocking {
            val executor =
                mockExecutor { cmd, _ ->
                    when {
                        cmd == "id -u" -> ExecResult(0, "0\n", "")
                        cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                            ExecResult(0, "${"0".repeat(64)}  /tmp/sshinjector_setup_1.sh\n", "")
                        cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val events = provisioner.provision(login, validPubKey).toList()
            val finished = events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last()
            assertTrue(
                "expected TamperDetected, got $finished",
                finished.outcome is ServerProvisioning.Outcome.TamperDetected,
            )
        }

    @Test
    fun `no root or sudo leads to LocalOnly`() =
        runBlocking {
            val executor =
                mockExecutor { cmd, _ ->
                    when {
                        cmd == "id -u" -> ExecResult(1, "", "permission denied")
                        cmd == "sudo -n -p '' true" -> ExecResult(1, "", "no sudo")
                        cmd == "sudo -S -p '' true" -> ExecResult(1, "", "bad password")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val events = provisioner.provision(login, validPubKey).toList()
            val finished = events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last()
            assertTrue(
                "expected LocalOnly (no root/sudo), got $finished",
                finished.outcome is ServerProvisioning.Outcome.LocalOnly,
            )
        }

    @Test
    fun `invalid public key rejected before upload`() =
        runBlocking {
            val executor =
                mockExecutor { cmd, _ ->
                    when {
                        cmd == "id -u" -> ExecResult(0, "0\n", "")
                        cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                            ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_1.sh\n", "")
                        cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val events = provisioner.provision(login, "rm -rf / # injection").toList()
            val finished = events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last()
            assertTrue(
                "expected Failed(invalid pubkey), got $finished",
                finished.outcome is ServerProvisioning.Outcome.Failed,
            )
            assertEquals(
                ServerProvisioning.Step.UPLOAD_PUBKEY,
                (finished.outcome as ServerProvisioning.Outcome.Failed).step,
            )
        }

    @Test
    fun `verify failure reported`() =
        runBlocking {
            val executor =
                mockExecutor { cmd, _ ->
                    when {
                        cmd == "id -u" -> ExecResult(0, "0\n", "")
                        cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                            ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_1.sh\n", "")
                        cmd.startsWith("sh /tmp/sshinjector_setup_") &&
                            cmd.endsWith(".pub") ->
                            ExecResult(0, "complete\n", "")
                        cmd.contains("id sshproxy") -> ExecResult(1, "", "account missing")
                        cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                        cmd.startsWith("cat > /tmp/sshinjector_pubkey") -> ExecResult(0, "", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val events = provisioner.provision(login, validPubKey).toList()
            val finished = events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last()
            assertTrue(
                "expected Failed(verify), got $finished",
                finished.outcome is ServerProvisioning.Outcome.Failed,
            )
        }

    @Test
    fun `password never appears in command arguments`() =
        runBlocking {
            val seenCommands = mutableListOf<String>()
            val executor =
                mockExecutor { cmd, _ ->
                    seenCommands += cmd
                    when {
                        cmd == "id -u" -> ExecResult(0, "0\n", "")
                        cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                            ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_1.sh\n", "")
                        cmd.startsWith("sh /tmp/sshinjector_setup_") &&
                            cmd.endsWith(".pub") ->
                            ExecResult(0, "complete\n", "")
                        cmd.contains("id sshproxy") || cmd.contains("Match User") -> ExecResult(0, "1\n", "")
                        cmd.startsWith("rm -f") -> ExecResult(0, "", "")
                        cmd.startsWith("cat > /tmp/sshinjector_pubkey") -> ExecResult(0, "", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            provisioner.provision(login, validPubKey).toList()
            seenCommands.forEach { cmd ->
                assertTrue(
                    "password must never appear in command args: $cmd",
                    !cmd.contains("secret"),
                )
            }
        }

    // ---- T-01: 向导临时路径本地化 runId ----

    @Test
    fun `all exec commands in one run share the same temp paths`() =
        runBlocking {
            val seenCommands = mutableListOf<String>()
            provisioner =
                ServerProvisioner(
                    Mockito.mock(android.content.Context::class.java),
                    capturingRootExecutor(seenCommands),
                )
            provisioner.scriptLoader = { scriptContent }

            val events = provisioner.provision(login, validPubKey).toList()
            val finished = events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last()
            assertTrue(
                "expected FullSuccess, got $finished",
                finished.outcome is ServerProvisioning.Outcome.FullSuccess,
            )

            val setupPaths =
                seenCommands.flatMap { SETUP_PATH_REGEX.findAll(it) }.map { it.value }.toSet()
            val pubKeyPaths =
                seenCommands.flatMap { PUBKEY_PATH_REGEX.findAll(it) }.map { it.value }.toSet()
            assertEquals("exactly one setup script path per run: $setupPaths", 1, setupPaths.size)
            assertEquals("exactly one pubkey path per run: $pubKeyPaths", 1, pubKeyPaths.size)

            // sha256sum 校验的路径必须与后续 sh 执行用的是同一个
            val shaCmd = seenCommands.first { it.contains("sha256sum") }
            val shCmd = seenCommands.first { it.startsWith("sh /tmp/sshinjector_setup_") }
            val shaPath = SETUP_PATH_REGEX.find(shaCmd)?.value
            val shPath = SETUP_PATH_REGEX.find(shCmd)?.value
            assertTrue("sha256sum command must reference a setup path: $shaCmd", shaPath != null)
            assertEquals("sha256sum path must equal sh invocation path", shaPath, shPath)
        }

    @Test
    fun `temp paths contain no shell expansion tokens`() =
        runBlocking {
            val seenCommands = mutableListOf<String>()
            provisioner =
                ServerProvisioner(
                    Mockito.mock(android.content.Context::class.java),
                    capturingRootExecutor(seenCommands),
                )
            provisioner.scriptLoader = { scriptContent }

            provisioner.provision(login, validPubKey).toList()

            assertTrue("expected at least one command captured", seenCommands.isNotEmpty())
            // 不能只拿"非空"当循环守卫: 还要证明流程真的上传了脚本, 否则 forEach 可能
            // 扫的是一批无关命令 (如探测/预检), token 检查就成了假绿。
            assertTrue(
                "pipeline must actually upload the setup script: $seenCommands",
                seenCommands.any { SETUP_PATH_REGEX.containsMatchIn(it) },
            )
            seenCommands.forEach { cmd ->
                assertFalse("command must not contain \$\$: $cmd", cmd.contains(SHELL_PID_TOKEN))
                assertFalse("command must not contain \$RANDOM: $cmd", cmd.contains(SHELL_RANDOM_TOKEN))
                assertFalse("command must not contain mktemp: $cmd", cmd.contains("mktemp"))
            }
        }

    // ---- T-02: sudo 密码探测传对 sudoPrefix ----

    @Test
    fun `password sudo probe sends password on stdin`() =
        runBlocking {
            val seen = mutableListOf<Pair<String, ByteArray?>>()
            val executor =
                mockExecutor { cmd, stdin ->
                    // exec() 在 finally 里会擦除密码字节; 测试必须在调用时拷贝快照
                    seen += cmd to stdin?.copyOf()
                    when {
                        cmd == "id -u" -> ExecResult(1, "", "not root")
                        cmd == "sudo -n -p '' true" -> ExecResult(1, "", "password required")
                        cmd == "sudo -S -p '' true" -> ExecResult(0, "", "")
                        cmd.contains("sha256sum") ->
                            ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_hash.sh\n", "")
                        cmd.contains("id sshproxy") || cmd.contains("Match User") -> ExecResult(0, "1\n", "")
                        else -> ExecResult(0, "", "")
                    }
                }
            provisioner = ServerProvisioner(Mockito.mock(android.content.Context::class.java), executor)
            provisioner.scriptLoader = { scriptContent }

            val events = provisioner.provision(login, validPubKey).toList()
            val finished = events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last()
            assertTrue(
                "expected FullSuccess via password sudo, got $finished",
                finished.outcome is ServerProvisioning.Outcome.FullSuccess,
            )

            val probe = seen.first { it.first == "sudo -S -p '' true" }
            val probeStdin = probe.second
            assertTrue(
                "probe must carry the password on stdin (was ${probeStdin?.toString(Charsets.UTF_8)})",
                probeStdin != null && String(probeStdin, Charsets.UTF_8).startsWith("secret"),
            )

            seen.forEach { (cmd, _) ->
                assertFalse("must not build a double sudo prefix: $cmd", cmd.contains("sudo -S -p '' sudo"))
            }
        }

    // ---- 主机指纹采集: 跨会话折叠、透传与失败可见性 ----

    /** 完整成功路径的处理器, 每条 exec 都带同一把主机密钥 (null = 未采集)。 */
    private fun successHandler(hostKey: HostKeyPresentation?): (String, ByteArray?) -> ExecResult =
        { cmd, _ ->
            when {
                cmd == "id -u" -> ExecResult(0, "0\n", "", hostKey)
                cmd.contains("sha256sum") && cmd.contains("cat > /tmp/sshinjector_setup_") ->
                    ExecResult(0, "${sha256(scriptContent)}  /tmp/sshinjector_setup_hash.sh\n", "", hostKey)
                cmd.startsWith("sh /tmp/sshinjector_setup_") && cmd.endsWith(".pub") ->
                    ExecResult(0, "complete\n", "", hostKey)
                else -> ExecResult(0, "", "", hostKey)
            }
        }

    private fun finishedOutcome(events: List<ServerProvisioning.ProvisionEvent>): ServerProvisioning.Outcome =
        events.filterIsInstance<ServerProvisioning.ProvisionEvent.Finished>().last().outcome

    private fun provisionerWith(handler: (String, ByteArray?) -> ExecResult): ServerProvisioner =
        ServerProvisioner(Mockito.mock(android.content.Context::class.java), mockExecutor(handler)).also {
            it.scriptLoader = { scriptContent }
        }

    @Test
    fun `full success carries the host key accepted by every session`() =
        runBlocking {
            val hostKey = HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:pin")

            val outcome =
                finishedOutcome(provisionerWith(successHandler(hostKey)).provision(login, validPubKey).toList())

            assertEquals(hostKey, (outcome as ServerProvisioning.Outcome.FullSuccess).hostKey)
        }

    @Test
    fun `conflicting host keys across sessions are not pinned and are logged`() =
        runBlocking {
            val first = HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:one")
            val second = HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:two")
            var call = 0
            val alternating: (String, ByteArray?) -> ExecResult = { cmd, stdin ->
                successHandler(if (call++ % 2 == 0) first else second)(cmd, stdin)
            }

            val outcome = finishedOutcome(provisionerWith(alternating).provision(login, validPubKey).toList())

            assertNull((outcome as ServerProvisioning.Outcome.FullSuccess).hostKey)
            // 冲突必须可见: 应用日志 WARNING, 节流键固定 (动态 host 不进键)
            assertTrue(
                AppLogHub.auditSnapshot().any { it.message.contains("向导主机密钥不一致") },
            )
        }

    @Test
    fun `missing host key keeps the outcome successful but unpinned and logs a warning`() =
        runBlocking {
            val outcome = finishedOutcome(provisionerWith(successHandler(null)).provision(login, validPubKey).toList())

            assertTrue(outcome is ServerProvisioning.Outcome.FullSuccess)
            assertNull((outcome as ServerProvisioning.Outcome.FullSuccess).hostKey)
            assertTrue(
                AppLogHub.auditSnapshot().any { it.message.contains("向导未能记录主机指纹") },
            )
        }

    @Test
    fun `conflict and missing pin warnings have independent throttle windows`() =
        runBlocking {
            // 假时钟: 两次 provisioning 落在同一个 10s 节流窗口内, 不靠 sleep 赌时序
            var now = 1_000L
            AppLogHub.resetForTest { now }
            val first = HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:one")
            val second = HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:two")
            var call = 0
            val alternating: (String, ByteArray?) -> ExecResult = { cmd, stdin ->
                successHandler(if (call++ % 2 == 0) first else second)(cmd, stdin)
            }

            finishedOutcome(provisionerWith(alternating).provision(login, validPubKey).toList())
            assertEquals(
                "conflict warning must be emitted first",
                1,
                AppLogHub.auditSnapshot().count { it.message.contains("向导主机密钥不一致") },
            )

            // 同一窗口内另一类告警必须仍然可见: 共用节流键的话它会被上面的冲突告警压掉
            now += 1_000L
            finishedOutcome(provisionerWith(successHandler(null)).provision(login, validPubKey).toList())
            assertEquals(
                "missing-pin warning must not be throttled by the conflict warning",
                1,
                AppLogHub.auditSnapshot().count { it.message.contains("向导未能记录主机指纹") },
            )

            // 分键不等于取消节流: 同一类告警在窗口内仍只记一次
            now += 1_000L
            finishedOutcome(provisionerWith(alternating).provision(login, validPubKey).toList())
            assertEquals(
                "the same warning must still be throttled inside its window",
                1,
                AppLogHub.auditSnapshot().count { it.message.contains("向导主机密钥不一致") },
            )
        }

    @Test
    fun `collector keeps the first value when later sessions agree`() {
        val key = HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:pin")
        val collector = HostKeyCollector()

        collector.observe(key)
        collector.observe(key.copy())

        assertEquals(key, collector.pin)
        assertFalse(collector.conflict)
    }

    @Test
    fun `collector drops the pin and flags conflict on a different key`() {
        val collector = HostKeyCollector()

        collector.observe(HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:one"))
        collector.observe(HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:two"))

        assertNull(collector.pin)
        assertTrue(collector.conflict)
    }

    @Test
    fun `collector treats a different key type as conflict even with the same fingerprint`() {
        val collector = HostKeyCollector()

        collector.observe(HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:same"))
        collector.observe(HostKeyPresentation("example.com", 22, "rsa-sha2-512", "SHA256:same"))

        assertNull(collector.pin)
        assertTrue(collector.conflict)
    }

    @Test
    fun `collector ignores null observations and never recovers from conflict`() {
        val key = HostKeyPresentation("example.com", 22, "ssh-ed25519", "SHA256:pin")
        val collector = HostKeyCollector()

        collector.observe(null)
        assertNull(collector.pin)
        collector.observe(key)
        collector.observe(null)
        assertEquals(key, collector.pin)

        collector.observe(key.copy(fingerprintSha256 = "SHA256:other"))
        assertTrue(collector.conflict)
        // conflict 之后新的观测不得把 pin 翻回来 (无法区分哪把才是真的)
        collector.observe(key)
        assertNull(collector.pin)
        assertTrue(collector.conflict)
    }

    private fun sha256(data: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        val SETUP_PATH_REGEX = Regex("/tmp/sshinjector_setup_[A-Za-z0-9]+\\.sh")
        val PUBKEY_PATH_REGEX = Regex("/tmp/sshinjector_pubkey_[A-Za-z0-9]+\\.pub")
        const val SHELL_PID_TOKEN = "\$\$"
        const val SHELL_RANDOM_TOKEN = "\$RANDOM"
    }
}
