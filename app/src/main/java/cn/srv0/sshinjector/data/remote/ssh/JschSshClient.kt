package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import cn.srv0.sshinjector.data.local.dao.ServerDao
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import cn.srv0.sshinjector.domain.vpn.RemoteDomainResolver
import cn.srv0.sshinjector.domain.vpn.RemoteResolveOutcome
import cn.srv0.sshinjector.domain.vpn.ResourceLimits
import cn.srv0.sshinjector.domain.vpn.SshChannelFactory
import cn.srv0.sshinjector.domain.vpn.TunnelChannel
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 单次远程命令执行结果。
 *
 * [hostKey] = 本次 SSH 会话在 KEX 里**实际接受**的主机密钥 (展示型值, 不含密钥材料);
 * null = 没连上 / 取不到。向导用它给新服务器行预置指纹, 其它调用方忽略即可。
 */
data class ExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val hostKey: HostKeyPresentation? = null,
)

/**
 * SSH 客户端门面: 会话池生命周期 + 通道打开编排 + 对外 API。
 *
 * 同包协作者 (每个文件一个职责):
 * - `SshSessionPool.kt`: [PooledSession] / 建连 / keepAlive / 单会话重建 / 池排空;
 * - `JschPoolHealth.kt`: 池失败判定、往返探活、有界等待;
 * - `RemoteCommandRunner.kt`: 一次性 exec 与远端 DNS 解析;
 * - `JschChannelFactory.kt` + `JschTunnelChannel.kt`: 单条 `direct-tcpip` 通道的打开与读写桥接。
 */
@Singleton
class JschSshClient
    @Inject
    constructor(
        internal val keyManager: SshKeyManager,
        internal val knownHostsManager: KnownHostsManager,
        internal val serverDao: ServerDao,
        internal val resourceLimits: ResourceLimits = ResourceLimits(),
        /**
         * 首次信任确认入口 (KEX 内阻塞等待, 有界): null = 无确认界面, 未知主机 fail closed。
         * 默认值只服务单测; 生产由 `HostKeyTrustModule` 注入进程级单例。
         */
        internal val hostKeyTrust: HostKeyTrustCoordinator? = null,
    ) : SshChannelFactory,
        RemoteCommandExecutor,
        RemoteDomainResolver {
        /**
         * 出口标签 (C-5): `""` = 主出口 —— 池失败日志与今天**逐字一致** (ERROR, 声称整条连接断开);
         * 非空 = 附加出口 —— 同一个事件只影响该出口的新连接, 必须降 WARNING 并说清"新连接改走 default",
         * 否则附加出口抖动会让 `故障归因` 凭空多出一类假 ERROR (E-3 / 验收 S21)。
         *
         * 必须放 body 属性: 本类由 Hilt `@Inject` 构造, 加 `String` 构造参数会打断 Dagger 绑定。
         */
        @Volatile var exitLabel: String = ""

        /**
         * 通道输入管道上限 (P0): 档位值来自 [resourceLimits]。
         * **必须在 `getInputStream()` 之前设置** —— JSch 建流时读取该配置。
         */
        internal fun pipedBufferSize(): String = resourceLimits.limits.sshPipeBytes.toString()

        companion object {
            private const val TAG = "JschSshClient"
            private const val SESSION_POOL_SIZE = 3

            /**
             * 往返探活三态 (见 [JschPoolHealth.verifyRoundTrip])。
             * UNAVAILABLE 必须与 FAILED 分开: 前者是服务器禁用 exec, 会话是好的。
             * (internal 供单测断言三态语义。)
             */
            internal const val ROUND_TRIP_OK = 0
            internal const val ROUND_TRIP_UNAVAILABLE = 1
            internal const val ROUND_TRIP_FAILED = 2

            /**
             * `createDirectChannel` 全部候选**共享**的总预算。
             *
             * `Socks5ProxyServer` 在 Connecting 状态 10s 就关连接 (`connectionTimeoutMs`),
             * 而单候选也是 10s —— 3 候选 ×10s = 30s, 首个候选超时时代理早已关闭, 后续候选
             * 全是白跑 + 白占 `SshIoDispatcher` 线程, "逐个重试"实际不起作用。
             * 留 1s 余量给 loopback connect + SOCKS 协商, 保证在代理关连接前收尾。
             */
            private const val CHANNEL_BUDGET_MS = 9000L

            /**
             * 单候选的预算份额 = 总预算 / 会话数。
             *
             * 两个数缺一不可: 只有总预算 (9s) 时首个候选会把 9s 全吃掉, 后两个候选一点时间
             * 都拿不到; 只有份额 (3s) 时总预算变成 3s, 首候选超时后循环直接 `break` ——
             * 后者就是真机日志里"3 个健康会话, 却只试了 1 个"的成因
             * (见 [ChannelOpenBudget])。
             */
            private const val CHANNEL_BUDGET_PER_CANDIDATE_MS = CHANNEL_BUDGET_MS / SESSION_POOL_SIZE

            private const val CHANNEL_CONNECT_TIMEOUT_MS = 10000

            /**
             * 「开通道迟滞」判据 (毫秒): 单次候选尝试耗时超过它就记一次 stall, 该会话在
             * 后续选择中后置。取 1s —— 服务器直接回 `OPEN_FAILURE` (目标不可达) 是 RTT 级
             * (几十~几百 ms), 只有"等不到 `OPEN_CONFIRMATION`"才可能拖到秒级。
             */
            private const val OPEN_STALL_MIN_MS = 1000L

            // 算法白名单的单源在 JschSessionAlgorithms; 这里只保留 JschSshClient 门面别名,
            // 既有调用点与 JschAlgorithmWhitelistTest 的口径不变。
            internal val KEX_ALGORITHMS get() = JschSessionAlgorithms.KEX_ALGORITHMS
            internal val PUBKEY_ACCEPTED_ALGORITHMS get() = JschSessionAlgorithms.PUBKEY_ACCEPTED_ALGORITHMS
            internal val CIPHER_ALGORITHMS get() = JschSessionAlgorithms.CIPHER_ALGORITHMS
            internal val MAC_ALGORITHMS get() = JschSessionAlgorithms.MAC_ALGORITHMS

            internal fun hostKeyAlgorithms(
                pinnedType: String?,
                hasPinnedFingerprint: Boolean,
            ): String = JschSessionAlgorithms.hostKeyAlgorithms(pinnedType, hasPinnedFingerprint)

            internal fun applyAlgorithmWhitelist(
                s: Session,
                pinnedHostKeyType: String? = null,
                hasPinnedFingerprint: Boolean = false,
            ) {
                JschSessionAlgorithms.applyAlgorithmWhitelist(s, pinnedHostKeyType, hasPinnedFingerprint)
            }

            internal fun storedHostKeyType(
                manager: KnownHostsManager,
                host: String,
                port: Int,
            ): String? = JschSessionAlgorithms.storedHostKeyType(manager, host, port)
        }

        /** 会话池 (数据结构与重建逻辑见 `SshSessionPool.kt`)。 */
        internal val pool = ConcurrentLinkedQueue<PooledSession>()

        /** 候选轮询起点: 保证每条会话当首位的概率均等 (创建顺序不变成偏好)。 */
        private val sessionIndex = AtomicInteger(0)

        internal val isConnectedFlag = AtomicBoolean(false)

        /**
         * 当前会话配置: connect/disconnect 写, keepAlive/重连协程在 Dispatchers.IO 读。
         * 必须是 `@Volatile` —— 否则重连循环可能读到 null (放弃重建) 或上一条会话的
         * 旧配置 (拿着旧 host/keepAlive 去重建)。写点都发生在会话边界 (串行于 connectMutex),
         * 不需要更重的同步。
         */
        @Volatile internal var currentConfig: ServerConfig? = null

        val connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)

        enum class ConnectionState {
            Disconnected,
            Connecting,
            Authenticating,
            Connected,
            Disconnecting,
            Failed,
        }

        override suspend fun connect(config: ServerConfig): SshChannelFactory.ConnectionResult {
            if (isConnectedFlag.get()) {
                return SshChannelFactory.ConnectionResult(false, error = "Already connected")
            }

            // 兜底排空: checkPoolHealth() 会在不排空池的情况下把 isConnectedFlag 置 false
            // (池失败 → Failed 状态), 之后若走 connect 而非 disconnect, 旧 Session/Scope 会与新会话叠加。
            // connect 由 SshVpnService 的 connectMutex 串行, 此处再排空一次不引入新的并发风险。
            this.drainPool()

            connectionState.value = ConnectionState.Connecting
            currentConfig = config

            // P1-14: 并行建连里"已连上但还没入池"的会话必须有人负责关掉。
            // 取消 (用户断开/上游超时) 会让 `awaitAll()` 直接抛出, 那个局部结果再没人接得住 ——
            // socket + 读线程泄漏到进程结束。登记表在 catch/finally 里兜底回收。
            val created =
                SessionCleanupRegistry<PooledSession> { pooled ->
                    releasePooledSession(pooled)
                }

            return try {
                // 并行建连: 3 条 session 彼此无依赖, 串行会把 3 次 TCP+SSH 握手的 RTT
                // 全部串进连接耗时 (实测建连 1.6~4s 的主要来源之一)。失败容忍逻辑不变。
                val results =
                    coroutineScope {
                        (0 until SESSION_POOL_SIZE)
                            .map { i ->
                                async(Dispatchers.IO) { i to createSession(config, i, created) }
                            }.awaitAll()
                    }
                var successCount = 0
                for ((i, pooled) in results) {
                    if (pooled != null) {
                        pool.add(pooled)
                        // 入池即提交: 从此归 pool 管, 收尾逻辑不得再断它
                        created.commit(pooled)
                        successCount++
                        Log.d(TAG, "Session pool [$i/$SESSION_POOL_SIZE] connected")
                    } else {
                        Log.w(TAG, "Session pool [$i/$SESSION_POOL_SIZE] failed")
                    }
                }

                if (successCount == 0) {
                    throw Exception("All $SESSION_POOL_SIZE SSH sessions failed to connect")
                }
                if (successCount < SESSION_POOL_SIZE) {
                    // 部分失败不触发 handleError (状态仍 Connected), 但可用会话下降、
                    // 建连变慢 —— 只打 logcat 用户无从知晓, 必须进应用日志
                    VpnController.appLog(
                        "SSH 会话池部分失败 · $successCount/$SESSION_POOL_SIZE 条可用 — 建连可能变慢",
                        level = LogLevel.WARNING,
                    )
                }

                isConnectedFlag.set(true)
                connectionState.value = ConnectionState.Connected

                // keepAlive 必须**入池之后**才起 (P1-14): 不实现"入池即起"的话,
                // createSession 里起的 heartbeat 协程会挂在一个永远不会被 drainPool 看见的
                // 会话上。也不能再提前 —— 循环条件读 `isConnectedFlag`, 上面那行置位之前
                // 启动会立刻退出 (心跳到这里才真正开始)。
                for ((i, pooled) in results) {
                    if (pooled != null) {
                        startSessionKeepAlive(pooled, config.keepAliveInterval.toLong(), i)
                    }
                }

                Log.d(TAG, "Session pool ready: $successCount/$SESSION_POOL_SIZE sessions active")
                SshChannelFactory.ConnectionResult(true)
            } catch (e: CancellationException) {
                // **取消不是"连接失败"**: 折叠成 failure 会让发布层打 ERROR "连接失败",
                // 也让 VpnController/SshVpnService 的取消分支 (以及它们自己的清理) 永远进不去。
                connectionState.value = ConnectionState.Disconnected
                throw e
            } catch (e: JSchException) {
                handleError("SSH connection failed: ${e.message}")
                SshChannelFactory.ConnectionResult(false, error = e.message)
            } catch (e: Exception) {
                handleError("Unexpected error: ${e.message}")
                SshChannelFactory.ConnectionResult(false, error = e.message)
            } finally {
                // 幂等: 正常路径上已全部 commit (空操作); 取消/失败路径在这里回收未入池会话
                created.releaseUncommitted()
            }
        }

        override suspend fun disconnect(): Boolean {
            isConnectedFlag.set(false)

            connectionState.value = ConnectionState.Disconnecting
            this.drainPool()

            currentConfig = null
            connectionState.value = ConnectionState.Disconnected
            return true
        }

        fun isConnected(): Boolean = isConnectedFlag.get() && pool.any { it.session.isConnected }

        /**
         * 连接池中是否有 session 已被标记为不健康 (断线已被 keepAlive/重连检测到)。
         * 供外部 (解锁后自动重连) 判断是否需要恢复, 比 isConnected() 更敏感:
         * isConnected() 只对『全部 session 都断开』才返回 false, 而死 socket 可能仍 isConnected=true。
         */
        fun hasUnhealthySession(): Boolean = pool.any { !it.healthy }

        /**
         * 池里是否还有一条**可用**会话 (健康且 socket 仍连着)。
         *
         * 多出口用它回答"这个出口还能不能接新连接" —— 不做探活/重连, 只看当前状态;
         * 全池阵亡时返回 false, 调用方回退主出口而不是把连接导进死出口。
         */
        fun hasLiveSession(): Boolean = pool.any { it.healthy && it.session.isConnected }

        /**
         * SSH 会话池资源快照 (周期日志用): 连接数 / 健康数 / 在途通道总数。
         *
         * 在途通道总数(= 各会话 `activeChannels` 之和)**持续不下降** = 通道泄漏 (某条关闭路径漏了
         * `activeChannels.decrementAndGet`), 早晚把会话读线程拖死 → 新连接全拿 0x05。
         * 这个数在旧实现里完全不可见 (只能靠"连接数对不上"猜)。
         */
        fun poolDiagnostics(): String {
            val now = pool.toList()
            val connected = now.count { it.session.isConnected }
            val healthy = now.count { it.healthy }
            val channels = now.sumOf { it.activeChannels.get() }
            val suspect = now.count { it.suspect }
            return "SSH 会话 $connected/${now.size} (健康 $healthy, 可疑 $suspect, 在途通道 $channels)"
        }

        /** 仅供单测: 往池里种一条假会话, 用于锁死「无条件排空」语义。 */
        internal fun seedPooledSessionForTest(pooled: PooledSession) {
            pool.add(pooled)
        }

        /** 仅供单测: 当前池内会话数。 */
        internal fun poolSizeForTest(): Int = pool.size

        /** 门面入口 (实现见 `JschPoolHealth.kt`): 池失败判定, 单测直接调用。 */
        internal fun checkPoolHealth() = JschPoolHealth.check(this)

        /** 门面入口 (实现见 `JschPoolHealth.kt`): exec 往返心跳, 单测直接调用。 */
        internal suspend fun verifySessionRoundTrip(pooled: PooledSession): Int = JschPoolHealth.verifyRoundTrip(pooled)

        /** 门面入口 (实现见 `JschPoolHealth.kt`): 有界等待 + 超时取消, 单测直接调用。 */
        internal suspend fun awaitProbeOrCancel(
            probe: Deferred<Int>,
            timeoutMs: Long,
        ): Int = JschPoolHealth.awaitOrCancel(probe, timeoutMs) ?: ROUND_TRIP_FAILED

        /**
         * 创建直连通道 - 从 session 池中轮询选择健康的 session
         */
        override fun createDirectChannel(
            host: String,
            port: Int,
        ): TunnelChannel? {
            if (pool.isEmpty()) {
                Log.w(TAG, "createDirectChannel: session pool is empty")
                VpnController.appLogThrottled("SSH 会话池为空 · 无法打开通道", level = LogLevel.WARNING)
                return null
            }

            // 候选列表: 轮询起点保证公平, 按活跃 channel 数排序; **逐个尝试** —
            // 单个会话可能正处在断开瞬间 (JSch connected 标志是异步翻转的),
            // "channel is not opened"/"session is down" 换下一个健康会话即可透明吸收,
            // 不再像旧实现那样单次失败就把错误抛给客户端 (rep=5 → 下载失败)
            // 池在同一刻被清空 (重连/断开) 时 `snapshot` 可能是空的 —— 不留静默 return:
            // 直接落到下方 `candidates.isEmpty()` 分支, 保证"返回 null"永远有一条可见日志。
            val snapshot = pool.toList()
            val size = snapshot.size
            val start = sessionIndex.getAndIncrement()
            val now = System.currentTimeMillis()
            // 轮询起点保证公平, 过滤/排序与 resolveIps 共用 (超时会话后置, 负载轻的优先)
            val candidates =
                ChannelCandidateOrdering.filterAndOrder(
                    (0 until size).map { snapshot[Math.floorMod(start + it, size)] },
                    now,
                )

            if (candidates.isEmpty()) {
                Log.w(TAG, "createDirectChannel: all sessions failed for $host:$port")
                val poolState =
                    pool.joinToString(prefix = "[", postfix = "]") {
                        "conn=${it.session.isConnected}/healthy=${it.healthy}"
                    }
                val log = noSessionLog(exitLabel, host, port, poolState)
                VpnController.appLogThrottled(log.message, level = log.level, throttleKey = log.throttleKey)
                // 池里一个可用会话都没有 (全断 / 全被判 unhealthy) 时必须主动体检:
                // keepAlive=0 没有周期协程去发现 session.isConnected==false, 只返回 null 会让
                // 新连接一直拿 0x05 而状态仍显示"已连接"。checkPoolHealth 的条件是
                // `all { !healthy && !isConnected }` (严格), 池里还有活口时不会误触发重建。
                checkPoolHealth()
                return null
            }

            var lastError: Exception? = null
            // 预算/迟滞/秒拒的账本 (纯逻辑, 有 JVM 单测): attempted 只在真正开始一次尝试时 +1。
            val planner =
                ChannelOpenPlanner(
                    candidateCount = candidates.size,
                    totalBudgetMs = CHANNEL_BUDGET_MS,
                    shareMs = CHANNEL_BUDGET_PER_CANDIDATE_MS,
                    maxAttemptMs = CHANNEL_CONNECT_TIMEOUT_MS.toLong(),
                    stallThresholdMs = OPEN_STALL_MIN_MS,
                )
            for (pooled in candidates) {
                // 单候选超时 = min(候选份额, 剩余总预算, 硬上限): 份额保证首个候选吃满就换人,
                // 总预算保证所有候选加起来不超 CHANNEL_BUDGET_MS (代理 10s 关连接前必须收尾)。
                val attemptMs = planner.nextAttemptMs()
                if (attemptMs <= 0) break
                val candidateStartedAt = System.currentTimeMillis()
                try {
                    // 通道打开/窗口反射/在途计数/统计快照都在 JschChannelFactory (行为逐字一致)
                    return JschChannelFactory.openDirectChannel(pooled, host, port, attemptMs, pool.size)
                } catch (e: Exception) {
                    val elapsedMs = System.currentTimeMillis() - candidateStartedAt
                    // 拖到秒级 = 等不到 OPEN_CONFIRMATION (服务器还没把目标连上/会话读线程被堵),
                    // 与"服务器秒回 OPEN_FAILURE (目标不可达)"是两回事: 后者是目标问题, 不该怪会话。
                    // 这个区分只能靠耗时 —— JSch 对两种情况抛的是**同一条** "channel is not opened."
                    if (planner.onFailure(elapsedMs)) {
                        pooled.lastOpenStallAtMs = System.currentTimeMillis()
                    }
                    Log.w(TAG, "createDirectChannel failed: $host:$port", e)
                    lastError = e
                    // 区分「SSH 会话坏了」与「这一个 channel 打不开」:
                    // direct-tcpip 的 channel-open-failure 绝大多数来自**远端连不上目标**(目标层),
                    // 不是 session 死亡 —— 旧实现把两者都当 session 死亡并触发整池重建, 于是形成
                    // 「重建 → 重建窗口内新连接全失败 → 再重建」的雪崩, 下载反而全挂。
                    // 只在确认会话真的死了 (isConnected=false / session is down / 心跳写失败) 时才重建。
                    //
                    // `suspect` 只作为**静默黑洞**的旁证: 它只在往返探活撑到超时时才置位
                    // (服务器禁用 exec 时探活返回 ROUND_TRIP_UNAVAILABLE, 不置位) —— 否则
                    // exec 受限的服务器上 suspect 常驻, 一次正常的目标层失败就会凑成 sessionDead。
                    val sessionDead =
                        planner.classifyFailure(
                            sessionConnected = pooled.session.isConnected,
                            message = e.message,
                            suspect = pooled.suspect,
                            sessionWritable = JschPoolHealth.isSessionWritable(pooled),
                        ) == ChannelOpenFailureKind.SESSION_DEAD
                    if (sessionDead) {
                        JschChannelFactory.recordSessionFailure()
                        pooled.healthy = false
                        if (!pooled.reconnecting) {
                            val index = pool.indexOf(pooled).coerceAtLeast(0)
                            pooled.scope.launch { this@JschSshClient.tryReconnectSession(pooled, index) }
                        }
                        // 会话层失效通常是路径级问题 (静默黑洞): 一次把其余会话也标记并并行重建,
                        // 压缩整体不可用窗口
                        markWholePoolUnhealthy(pooled)
                    } else {
                        JschChannelFactory.recordTargetFailure()
                    }
                    Log.d(
                        TAG,
                        "channel open failed: $host:$port elapsed=${elapsedMs}ms " +
                            "sessionDead=$sessionDead msg=${e.message}",
                    )
                    // 否则: 只跳过这个候选, 继续试下一个 (可能是目标临时不可达/超并发)
                }
            }

            // 所有候选均失败: 附 pool 快照 (暴露"选择时 isConnected 与 connect 时状态脱节"的模式)。
            // 「末次耗时」是 timeout (≈候选份额) 与「服务器秒回 OPEN_FAILURE」(RTT 级) 的唯一区分手段
            // —— JSch 两种情况的 message 完全一样, 不带上这个数就只能猜。
            val poolState =
                pool.joinToString(prefix = "[", postfix = "]") {
                    "conn=${it.session.isConnected}/healthy=${it.healthy}"
                }
            val detail =
                "${lastError?.message} · 试了 ${planner.attempted}/${candidates.size} 个候选" +
                    " · 末次耗时 ${planner.lastAttemptMs}ms · 在途通道 ${pool.sumOf { it.activeChannels.get() }}" +
                    " (pool: $poolState)"
            if (planner.isFastRejectOnAllCandidates()) {
                // 每个候选都是 RTT 级被拒 = 服务器立刻回 CHANNEL_OPEN_FAILURE, 目标**在服务器上**
                // 连不上/解析不出来 —— 假 IP 模式下客户端拿到 198.18.x.x 照常建连, 而真实 DNS
                // 本该回 NXDOMAIN (真机: `update.kiwibrowser.com.unused`, 三个候选全 124ms 秒拒)。
                // 这是"目标不存在", 不是本栈故障 → INFO, 不进「故障归因」把真故障淹掉。
                // 系统性拒绝 (sshd 关掉 AllowTcpForwarding 之类) 仍能从 `SSH 通道统计` 的
                // 目标层失败计数与「所有域名一起失败」看出来。
                VpnController.appLogThrottled(
                    "远端不解析该目标 (域名可能不存在) · $host:$port — $detail",
                    level = LogLevel.INFO,
                    throttleKey = "远端不解析该目标",
                )
                return null
            }
            // 网络切换窗口内池正在重建: 此刻开通道必然失败 (pool 为空), 属于预期收尾,
            // 记 INFO 而不是 ERROR —— 否则每次切网都会在「故障归因」里多一类假故障
            // (真机 2026-12-09 18:03:44 `session is down · 试了 3/3 个候选 (pool: [])`)。
            val switching = VpnController.isNetworkSwitchWindow()
            VpnController.appLogThrottled(
                "SSH 通道打开失败 · $host:$port — $detail",
                level = if (switching) LogLevel.INFO else LogLevel.ERROR,
                // 切换窗口的 INFO 必须与真 ERROR 分键: appLogThrottled 只按 key 节流 10s,
                // 同键会让窗口内那条 INFO 把紧接着的真 ERROR 吞掉 (且 AppMetrics 不计入)
                throttleKey = if (switching) "SSH 通道打开失败(切换窗口)" else "SSH 通道打开失败",
            )
            return null
        }

        private fun handleError(message: String) {
            isConnectedFlag.set(false)
            connectionState.value = ConnectionState.Failed
            Log.w(TAG, "handleError: $message")

            this.drainPool()
        }

        /** 实现见 `RemoteCommandRunner.kt` 的 [runRemoteCommand] (独立会话、算法白名单与 TOFU 校验)。 */
        override suspend fun execSingleShot(
            target: SshConnectionTarget,
            stdinData: ByteArray?,
            command: String,
            timeoutMs: Int,
        ): ExecResult = this.runRemoteCommand(target, stdinData, command, timeoutMs)

        /** 实现见 `RemoteCommandRunner.kt` 的 [runRemoteResolve] (池内会话 + direct-tcpip, 不走 exec)。 */
        override suspend fun resolveIps(
            domain: String,
            timeoutMs: Long,
        ): RemoteResolveOutcome = this.runRemoteResolve(domain, timeoutMs)
    }
