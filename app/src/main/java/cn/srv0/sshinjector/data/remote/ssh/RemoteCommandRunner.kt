package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import androidx.annotation.VisibleForTesting
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import cn.srv0.sshinjector.domain.vpn.RemoteResolveOutcome
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.xbill.DNS.Type
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

private const val TAG = "JschSshClient"

/**
 * 远端解析的候选 DNS (53/TCP, **经隧道**到 VPS 出口去问): Cloudflare / Google 各一份 v4
 * 外加一份 v6 (纯 IPv6 出口的服务器上 v4 候选连不出去)。
 *
 * 为什么问公共 DNS 而不是"服务器自己的解析器": 读 `/etc/resolv.conf` 需要 exec, 而加固过的
 * 服务器 exec 恒被 `ForceCommand /bin/false` 吃掉 (见 [RemoteDomainResolver])。权威 DNS
 * 按**查询源 IP** 给就近答案, 所以从 VPS 出口问公共递归就等价于"VPS 会连哪个节点"。
 */
private val REMOTE_RESOLVE_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8", "2606:4700:4700::1111")

/** 单候选 (会话 × DNS) 尝试份额: 总预算 5s 内要能试完主要候选。 */
private const val REMOTE_RESOLVE_ATTEMPT_MS = 1500L

/** [JschPoolHealth.awaitOrCancel] 相对单候选预算的余量: 让执行体自己先到点并给出人话原因。 */
private const val REMOTE_RESOLVE_AWAIT_SLACK_MS = 500L

/** 远端 DNS 查询的读取轮询间隔 (可挂起函数里用 `delay`, 不占线程)。 */
private const val REMOTE_RESOLVE_POLL_MS = 20L

/** 远端 DNS 应答的读取块大小 (应答几百字节, 一次读基本就够)。 */
private const val REMOTE_RESOLVE_READ_CHUNK = 1024

/** DNS over TCP 端口。 */
private const val DNS_QUERY_PORT = 53

/** 远端解析要查的记录类型 (顺序即结果顺序): 先 A 后 AAAA。 */
private val REMOTE_RESOLVE_TYPES = intArrayOf(Type.A, Type.AAAA)

/**
 * JSch [HostKey] → 展示型 [HostKeyPresentation] 的纯映射 (便于单测, 不含任何 I/O)。
 *
 * [HostKeyPresentation] 按设计只含 host/port/type/fingerprint, **不含密钥材料**,
 * 所以能穿过 data → domain → ui 三层而不扩大敏感面。指纹公式是 OpenSSH 标准
 * ([computeFingerprint]: SHA-256 over raw key blob, base64 无填充), 与 `ssh-keygen -lf` 一致。
 *
 * @return hostKey 为 null (没协商结果) 时返回 null, 调用方按"未采集"处理。
 */
internal fun hostKeyPresentationOf(
    host: String,
    port: Int,
    hostKey: HostKey?,
): HostKeyPresentation? =
    hostKey?.let {
        HostKeyPresentation(
            host = host,
            port = port,
            keyType = it.type,
            fingerprintSha256 = computeFingerprint(it),
        )
    }

/**
 * 单次远程命令执行（用于服务器端配置助手）。
 *
 * 独立 Session，不占用 VPN 会话池；执行完立即断开。
 * 与 createSession 相同的安全算法白名单 + hostKey TOFU 校验。
 *
 * @param host 目标主机
 * @param port SSH 端口
 * @param username 登录账户
 * @param password 可选密码（仅内存，不落日志）
 * @param keyAlias 可选密钥别名（密码/密钥二选一）
 * @param stdinData 可选 stdin 数据（脚本/公钥/密码，避免 shell 参数拼接）
 * @param command 要执行的命令（由调用方构造，脚本内容固定）
 * @param timeoutMs 命令超时
 */
internal suspend fun JschSshClient.runRemoteCommand(
    target: SshConnectionTarget,
    stdinData: ByteArray?,
    command: String,
    timeoutMs: Int,
): ExecResult {
    val config =
        ServerConfig(
            name = "provision",
            host = target.host,
            port = target.port,
            username = target.username,
            keyAlias = target.keyAlias ?: "",
            password = target.password,
            connectTimeout = 15000,
        )
    val client = this
    return withContext(Dispatchers.IO) {
        var session: Session? = null
        var channel: ChannelExec? = null
        try {
            val jsch = JSch()
            if (!target.keyAlias.isNullOrEmpty()) {
                client.keyManager.createJSchIdentity(jsch, target.keyAlias)
            }
            val s = jsch.getSession(target.username, target.host, target.port)
            // 尽早赋值：connect/后续任何一步抛异常都由 finally 兜底 disconnect（修 Session 泄漏）
            session = s
            if (!target.password.isNullOrEmpty()) {
                val passwordBytes = target.password.toByteArray(Charsets.UTF_8)
                try {
                    s.setPassword(passwordBytes)
                } finally {
                    java.util.Arrays.fill(passwordBytes, 0)
                }
            }
            s.setHostKeyRepository(
                KnownHostsHostKeyRepository(
                    client.knownHostsManager,
                    config.host,
                    config.port,
                    config.hostKeyFingerprint,
                    hostKeyTrust = client.hostKeyTrust,
                ) { fp ->
                    client.persistFingerprint(config, fp)
                },
            )
            s.setConfig("StrictHostKeyChecking", "yes")
            s.setConfig("PreferredAuthentications", "publickey,password")
            s.setConfig("PubkeyAuthentication", "yes")
            s.setConfig("PasswordAuthentication", "yes")
            s.setConfig("max_input_buffer_size", client.pipedBufferSize())
            JschSshClient.applyAlgorithmWhitelist(
                s,
                pinnedHostKeyType = JschSshClient.storedHostKeyType(client.knownHostsManager, config.host, config.port),
                hasPinnedFingerprint = !config.hostKeyFingerprint.isNullOrEmpty(),
            )
            s.setTimeout(config.connectTimeout)

            s.connect()

            // 本次 KEX 实际接受的主机密钥 (向导用它预置指纹; 只含展示字段, 无密钥材料)。
            // 必须在 connect 成功之后读: 失败会话没有协商结果, 由 catch 返回默认 null。
            val hostKey = hostKeyPresentationOf(target.host, target.port, s.getHostKey())

            val exec = s.openChannel("exec") as ChannelExec
            channel = exec
            exec.setCommand(command)
            if (stdinData != null) {
                exec.setInputStream(ByteArrayInputStream(stdinData))
            } else {
                exec.setInputStream(java.io.ByteArrayInputStream(ByteArray(0)))
            }
            // JSch 的 getErrStream() 返回的是**远端 stderr 的输入流**（读端），
            // 不是 setErrStream 写入的 sink；必须自己保留 sink 引用再读它。
            // 旧代码把 exec.errStream 强转 ByteArrayOutputStream，永远为 null →
            // execSingleShot 的 stderr 恒为空（服务端错误详情全部丢失）。
            val stderrSink = ByteArrayOutputStream()
            exec.setErrStream(stderrSink)
            exec.connect(timeoutMs)

            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val outStream = exec.getInputStream()
            val buf = ByteArray(8192)
            val deadline = System.currentTimeMillis() + timeoutMs
            var timedOut = false
            var interrupted = false
            while (!exec.isClosed && !timedOut && !interrupted) {
                if (System.currentTimeMillis() > deadline) {
                    timedOut = true
                    break
                }
                if (outStream.available() > 0) {
                    val n = outStream.read(buf)
                    if (n > 0) stdout.write(buf, 0, n)
                }
                val errData = stderrSink.toByteArray()
                if (errData.isNotEmpty()) {
                    stderr.write(errData)
                    stderrSink.reset()
                }
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            // 通道关闭前可能残留未读数据: 必须循环读到空 (单次 8192B 会把
            // "脚本在关闭瞬间集中输出"的 >8KB 结果截断, 却仍返回成功 exitCode)
            if (exec.isClosed) {
                while (outStream.available() > 0) {
                    val n = outStream.read(buf)
                    if (n <= 0) break
                    stdout.write(buf, 0, n)
                }
                // 通道关闭瞬间可能还有 stderr 没被轮询取走
                stderr.write(stderrSink.toByteArray())
            }
            if (timedOut) {
                exec.disconnect()
                return@withContext ExecResult(-1, stdout.toString(Charsets.UTF_8.name()), "timeout", hostKey)
            }
            val exitCode = exec.exitStatus
            ExecResult(
                exitCode,
                stdout.toString(Charsets.UTF_8.name()),
                stderr.toString(Charsets.UTF_8.name()),
                hostKey,
            )
        } catch (e: CancellationException) {
            // withContext(Dispatchers.IO) 的取消不能被折成 ExecResult(-1, …, "exec failed")
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "execSingleShot failed: ${e.message}")
            ExecResult(-1, "", e.message ?: "exec failed")
        } finally {
            try {
                channel?.disconnect()
            } catch (_: Exception) {
            }
            try {
                session?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * 远端解析 (域名统计「使用远端解析」开关): 复用**池内已有会话**开一条 `direct-tcpip` 通道到
 * 一台公共 DNS (53/TCP), 自己组 DNS 报文去问 —— 拿到的就是"从这台 VPS 出去的解析视角"。
 *
 * **为什么不是 exec `getent ahosts`** (上一版实现): 加固过的服务器 (`ChrootDirectory` +
 * `nologin` shell, 或更直接的 `ForceCommand /bin/false`) 对 exec **永远返回空输出** ——
 * 真机日志形态是池健康 3/3、耗时 <1s 就回退, 只有 `远端解析不可用 · … (exec 不可用)`。
 * 详细取证见 [RemoteDomainResolver] 类注释。
 *
 * 用池内会话、不新建 (`execSingleShot` 每次 `getSession()+connect()` 会堆积服务器会话),
 * 也不在 `SshIoDispatcher` 上跑 (那个专用池只服务数据面阻塞读写)。
 *
 * 预算两层 (与 `createDirectChannel` 同构): 总预算 [timeoutMs] (代理 10s 关连接前必须收尾)
 * **加**单候选份额 [REMOTE_RESOLVE_ATTEMPT_MS] —— 只留总预算会让首个候选把 5s 全吃掉,
 * 只留份额则首个失败就直接放弃。候选 = 会话 × DNS 服务器。
 *
 * 三态 (见 [RemoteResolveOutcome]): 通道打不开 / 出网 53 被禁 / 无记录 = Unavailable
 * (带人话成因, 换会话或换台 DNS 再试); 通道开着却一个字节不回 = 黑洞 → 立刻 Failed
 * (不拿别的候选陪跑)。**任何异常都不外抛**, 调用方一律回退本地视角且不报错。
 *
 * 纯观测动作: 不做隧道决策、不进 DNS 缓存、不改统计之外的任何状态。
 */
internal suspend fun JschSshClient.runRemoteResolve(
    domain: String,
    timeoutMs: Long,
): RemoteResolveOutcome {
    // 域名来自 DNS 应答 (也就是网络, 不可信): 不合法就跳过, 连一次往返都不花
    if (!RemoteLookup.isValidHost(domain)) {
        Log.w(TAG, "resolveIps: rejected unsafe host")
        return RemoteResolveOutcome.Unavailable("域名不合法 (拒绝查询)")
    }
    if (pool.isEmpty()) return RemoteResolveOutcome.Unavailable("会话池为空")
    val now = System.currentTimeMillis()
    // 与 createDirectChannel 共用同一份过滤/排序 (超时会话后置, 负载轻的优先),
    // 避免两条路径各写一遍后漂移: 塞给坏会话同样是在烧预算。
    val candidates = ChannelCandidateOrdering.filterAndOrder(pool.toList(), now)
    if (candidates.isEmpty()) {
        return RemoteResolveOutcome.Unavailable("无健康会话 (池 ${pool.size} 个)")
    }
    return probeCandidates(candidates, domain, timeoutMs)
}

/**
 * 逐候选 (会话 × DNS 服务器) 尝试, 返回第一个成功答案或全部失败时的归因。
 *
 * 单独拆出来只为一个不变量: **总预算与单候选份额必须两层** —— 只留总预算会让首个候选把
 * 整个预算烧光, 只留份额则首个候选失败就直接放弃 (见 `createDirectChannel` 同类教训)。
 * 每条分支都是"要么继续换候选, 要么带着人话原因收工", 所以用 `return` 而不是 `break`。
 */
private suspend fun probeCandidates(
    candidates: List<PooledSession>,
    domain: String,
    timeoutMs: Long,
): RemoteResolveOutcome =
    // 遍历/预算/归因全在纯逻辑 RemoteResolvePlanner (有 JVM 单测); 这里只做真实 I/O。
    RemoteResolvePlanner.resolve(
        candidateCount = candidates.size,
        dnsServers = REMOTE_RESOLVE_DNS_SERVERS,
        totalTimeoutMs = timeoutMs,
        attemptTimeoutMs = REMOTE_RESOLVE_ATTEMPT_MS,
    ) { index, server, attemptMs ->
        val pooled = candidates[index]
        val probe =
            pooled.scope.async(Dispatchers.IO) {
                runDnsLookup(pooled, server, domain, attemptMs)
            }
        // 给执行体一点余量, 让它自己先到点并给出人话原因 (撑满 = 真黑洞)
        JschPoolHealth.awaitOrCancel(probe, attemptMs + REMOTE_RESOLVE_AWAIT_SLACK_MS)
    }

/**
 * 一次 DNS over TCP 查询 (**阻塞**: 只允许在 `Dispatchers.IO` 上跑, 与 [JschPoolHealth.verifyRoundTrip] 一致)。
 *
 * 通道姿势照抄数据面 `createDirectChannel`: `setInputStream(null)` + `setOutputStream(null)`
 * 之后用 `getInputStream()/getOutputStream()`。**不能** `setOutputStream(BAOS)` —— 那是 exec
 * 通道的读法; direct-tcpip 的数据是 JSch 会话读线程灌进通道 `getInputStream()` 的 32KB 管道,
 * 我们读得快 (应答几百字节) 才安全 (见 `max_input_buffer_size` 那段)。
 *
 * 同一列表里 A 再 AAAA 各问一次 (共用一条通道): 任一失败不影响另一条, 部分结果照常返回。
 */
private suspend fun runDnsLookup(
    pooled: PooledSession,
    server: String,
    domain: String,
    budgetMs: Long,
): RemoteResolveOutcome {
    var channel: com.jcraft.jsch.ChannelDirectTCPIP? = null
    var counted = false
    val startedAt = System.currentTimeMillis()
    val deadlineAt = startedAt + budgetMs
    return try {
        channel = pooled.session.openChannel("direct-tcpip") as com.jcraft.jsch.ChannelDirectTCPIP
        channel.setHost(server)
        channel.setPort(DNS_QUERY_PORT)
        channel.setInputStream(null)
        channel.setOutputStream(null)
        val input = channel.getInputStream()
        val output = channel.getOutputStream()
        pooled.activeChannels.incrementAndGet()
        counted = true
        channel.connect(budgetMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())

        val out = LinkedHashSet<String>()
        var failure = "应答里没有 A/AAAA 记录 ($server)"

        // 一问 = 写 2 字节长度前缀 + 报文 (RFC 1035 §4.2.2) 再读回一帧; null = 成功, 否则人话原因。
        // 局部函数只为捕获 input/output/out —— 语义内聚, 也让参数表不超 detekt 上限。
        suspend fun askOnce(
            type: Int,
            budgetLeftMs: Long,
        ): String? {
            val queryId = RemoteLookup.nextQueryId()
            output.write(RemoteLookup.queryWire(domain, type, queryId))
            output.flush()
            val wire = readFramed(input, budgetLeftMs) ?: return "无应答或应答被截断 ($server:$DNS_QUERY_PORT)"
            out.addAll(
                RemoteLookup.parseAnswers(
                    wire,
                    expectedId = queryId,
                    expectedName = domain,
                    expectedType = type,
                ),
            )
            return null
        }

        for (type in REMOTE_RESOLVE_TYPES) {
            val left = deadlineAt - System.currentTimeMillis()
            val reason =
                if (left <= 0) {
                    "查询超时 (${budgetMs}ms, $server)"
                } else {
                    askOnce(type, left)
                }
            if (reason != null) {
                failure = reason
                break
            }
        }
        val elapsedMs = System.currentTimeMillis() - startedAt
        if (out.isEmpty()) {
            // 空结果 = 服务器出网 53 被禁 / DNS 无记录 —— 都算"远端给不出答案", 回退本地视角
            Log.i(TAG, "remote resolve empty: $failure elapsed=${elapsedMs}ms")
            RemoteResolveOutcome.Unavailable(failure)
        } else {
            RemoteResolveOutcome.Ok(
                ips = out.toList(),
                elapsedMs = elapsedMs,
                sessionId = "S" + Integer.toHexString(System.identityHashCode(pooled.session)),
                dnsServer = server,
            )
        }
    } catch (e: CancellationException) {
        // 取消必须原样上抛: awaitOrCancel 到点会 cancel 这个探测, 而 wait 点在 readFramed
        // 的 delay 上 + 阻塞 I/O 的取消信号都表现为 CancellationException。被下面的
        // catch(Exception) 折叠会打一条假 WARNING 并把"已取消"伪装成一次真实失败归因。
        throw e
    } catch (e: Exception) {
        // 与往返探活同一判据: 撑到慢失败阈值 = 服务器没回应 (黑洞); 秒级被拒 = 目标/端口不可达
        val elapsedMs = System.currentTimeMillis() - startedAt
        val stalled = elapsedMs >= ROUND_TRIP_SLOW_FAIL_MS
        Log.w(TAG, "remote resolve failed (stalled=$stalled): ${e.message}")
        val detail = "${e.javaClass.simpleName}: ${e.message} ($server · ${elapsedMs}ms)"
        if (stalled) RemoteResolveOutcome.Failed(detail) else RemoteResolveOutcome.Unavailable(detail)
    } finally {
        // 成功/异常都必须断开: 通道残留在 JSch 静态 Channel.pool 里 = 泄漏 + 持续灌管道
        runCatching { channel?.disconnect() }
        if (counted) pooled.activeChannels.decrementAndGet()
    }
}

/**
 * 从通道读一条 TCP 长度前缀帧 (2 字节大端长度 + 报文)。
 *
 * **有界**: 到 deadline 还没读齐返回 null (= 这个候选给不出答案, 换下一个)。
 * 只读 [`available()`](通道管道里的可读字节) 之后才 `read`, 所以读不会阻塞; 等待用 `delay`
 * (真挂起, 不占线程 —— 这是可挂起函数, 不是回程中继那种刻意 `Thread.sleep` 的阻塞循环)。
 */
private suspend fun readFramed(
    input: java.io.InputStream,
    budgetMs: Long,
): ByteArray? {
    val deadlineAt = System.currentTimeMillis() + budgetMs
    val buffered = ByteArrayOutputStream()
    val chunk = ByteArray(REMOTE_RESOLVE_READ_CHUNK)
    var expected = -1
    while (true) {
        if (expected > 0 && buffered.size() >= expected) {
            return RemoteLookup.unframe(buffered.toByteArray())
        }
        val left = deadlineAt - System.currentTimeMillis()
        if (left <= 0) return null
        if (input.available() <= 0) {
            delay(minOf(REMOTE_RESOLVE_POLL_MS, left))
        } else {
            val want = if (expected > 0) minOf(chunk.size, expected - buffered.size()) else chunk.size
            val n = input.read(chunk, 0, want)
            if (n < 0) return null
            if (n > 0) {
                buffered.write(chunk, 0, n)
                if (expected < 0 && buffered.size() >= RemoteLookup.FRAME_HEADER_BYTES) {
                    val head = buffered.toByteArray()
                    val declared = ((head[0].toInt() and 0xFF) shl 8) or (head[1].toInt() and 0xFF)
                    expected = declared + RemoteLookup.FRAME_HEADER_BYTES
                }
            }
        }
    }
}

/**
 * 仅供单测: 直接调用 [readFramed]。
 *
 * [readFramed] 的读帧行为 (长度前缀收口、部分读、有界轮询) 只有内存流能确定性覆盖, 而它本身
 * 保持 `private` (调用点仅 [runDnsLookup]); 单测经这个窄缝进入, 不再靠文件门面类反射。
 */
@VisibleForTesting
internal suspend fun readFramedForTest(
    input: java.io.InputStream,
    budgetMs: Long,
): ByteArray? = readFramed(input, budgetMs)
