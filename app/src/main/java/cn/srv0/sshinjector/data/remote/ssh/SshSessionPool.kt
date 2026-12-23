package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "JschSshClient"

/** 每 N 次 keepAlive 做一次**往返**心跳 (约 N × 30s)。 */
private const val ROUND_TRIP_HEARTBEAT_EVERY = 6

/** 保活周期下限 (秒): 挡住 delay(0)/delay(sub-second) 自旋, 0 由 startSessionKeepAlive 视为关闭。 */
private const val MIN_KEEPALIVE_INTERVAL_SECONDS = 1L

/**
 * SSH session pool wrapper: one SSH session + its own keepalive + health tracking
 *
 * **身份 = [session] + [scope]**: 这两个主构造参数是 equals/hashCode/copy 的唯一输入。
 * 其余状态全是 body 属性, 会变化但永不参与身份判定 —— `pool.indexOf(pooled)` /
 * `pool.remove(pooled)` 靠 equals 定位条目, 一个会变化的构造参数会让 indexOf 返回 -1
 * (被 `coerceAtLeast(0)` 吞成 0) → 重建打到错误槽位。
 *
 * `copy()` 只复制身份: 副本与原件相等, 但全部可变状态独立 (stall 归 0、计数器新建、
 * healthy/suspect/keepAliveJob 回默认值)。需要保留迟滞状态时用 [copyPreservingStall]。
 *
 * `internal` (而非 file-private): 供单测构造假条目验证池排空语义 (见 JschSshClientLeakTest)。
 */
internal data class PooledSession(
    val session: Session,
    val scope: CoroutineScope,
) {
    @Volatile var keepAliveJob: kotlinx.coroutines.Job? = null

    @Volatile var healthy: Boolean = true

    /** 重建进行中标志: keepAlive 与通道创建失败可能同时触发同一 session 的重建, CAS 防重入 */
    @Volatile var reconnecting: Boolean = false

    /** 往返心跳失败标记: 静默黑洞 (单向心跳无感) 的会话级证据, 通道失败时据此判定会话层失效 */
    @Volatile var suspect: Boolean = false

    /**
     * 在途通道计数。
     *
     * 必须是 **body 属性而不是构造参数**: [AtomicInteger] 在 data class 的机械相等性里按
     * **引用**比较, 一个可变的计数容器不该参与身份判定 (`pool.indexOf(pooled)` /
     * `pool.remove(pooled)` 都靠 equals 定位条目); 作为构造参数时 `copy()` 还会**共享**同一
     * 实例, 副本里每关一个通道就把原条目的计数也减掉, 「在途通道」诊断随之失真。
     * 现在是每条条目各自新建的计数器, 永不跨条目共享。
     */
    var activeChannels: AtomicInteger = AtomicInteger(0)
        private set

    /**
     * 最近一次「开通道**超时**」的时刻 (毫秒, 0 = 从未发生)。
     *
     * 必须是 **body 属性而不是构造参数**: data class 的 equals 含全部构造参数, 而
     * `pool.indexOf(pooled)` 靠 equals 定位重建槽位 —— 一个会变化的构造参数会让 indexOf
     * 返回 -1 (被 `coerceAtLeast(0)` 吞成 0), 重建打到错误的槽位上。
     *
     * 用途见 [JschSshClient.createDirectChannel]: 开通道超时的会话 `activeChannels` 反而更低,
     * 只按活跃通道数排序会**每次都先挑它** (越坏越优先), 真机日志里表现为
     * 25s 内 3 次 3s 超时反复落在同一批候选上。
     */
    @Volatile var lastOpenStallAtMs: Long = 0L

    /**
     * 显式复制并保留 [lastOpenStallAtMs]。
     *
     * data class 的 `copy()` 只复制身份 ([session]/[scope]): 全部可变状态回到字段初始值
     * (stall 时间丢成 0, [activeChannels] 是全新计数器, healthy/suspect/keepAliveJob 回默认)。
     * 需要"带着迟滞状态"的副本时用这个, 不要用 `copy()`。
     */
    fun copyPreservingStall(): PooledSession = copy().also { it.lastOpenStallAtMs = lastOpenStallAtMs }

    /**
     * 兼容构造点 (旧形态: 可变状态当构造参数 / 注入计数器, 见 `JschSshClientLeakTest`、
     * `ChannelCandidateOrderingTest`): 参数只赋给 body 属性, **不参与 equals**。
     * 生产代码一律用主构造器。
     */
    constructor(
        session: Session,
        scope: CoroutineScope,
        keepAliveJob: kotlinx.coroutines.Job? = null,
        healthy: Boolean = true,
        reconnecting: Boolean = false,
        suspect: Boolean = false,
        activeChannels: AtomicInteger? = null,
    ) : this(session, scope) {
        this.keepAliveJob = keepAliveJob
        this.healthy = healthy
        this.reconnecting = reconnecting
        this.suspect = suspect
        if (activeChannels != null) this.activeChannels = activeChannels
    }
}

/**
 * "已建成但还未交给池"的会话登记表 (P1-14, 纯逻辑, 单测 `SessionCleanupRegistryTest`)。
 *
 * 并行建连时 `createSession` 一返回, 会话就已经拥有 socket + 线程; 而 `awaitAll()` 抛
 * `CancellationException` 时那个局部结果再没人接得住 —— 泄漏到进程结束。登记表把
 * "谁负责关它"写清楚:
 * - [track]: 会话建成, 暂时由本表负责;
 * - [commit]: 所有权转移给会话池 (此后 `releaseUncommitted` 不再碰它);
 * - [releaseUncommitted]: 取消/失败/`finally` 里兜底回收, **幂等** (多处调用是正常形态)。
 *
 * 提交按**身份** (`===`) 判定: 所有权属于"这一条实例", 不是"值相等的某一条" ——
 * `PooledSession` 的 equals 只认 session+scope, 两条不同条目可能相等; 用 equals 摘除会漏掉真正该回收的那条。
 */
internal class SessionCleanupRegistry<T>(
    private val release: (T) -> Unit,
) {
    private val lock = Any()
    private val pending = ArrayList<T>()

    fun track(item: T) {
        synchronized(lock) { pending.add(item) }
    }

    /** @return true = 本条确实尚未提交并被标记为已提交 (所有权已转移)。 */
    fun commit(item: T): Boolean =
        synchronized(lock) {
            val idx = pending.indexOfFirst { it === item }
            if (idx < 0) {
                false
            } else {
                pending.removeAt(idx)
                true
            }
        }

    /** 释放所有仍未被 [commit] 的条目; 重复调用不会再释放同一条 (表已清空)。 */
    fun releaseUncommitted() {
        val doomed =
            synchronized(lock) {
                if (pending.isEmpty()) {
                    return
                }
                val copy = ArrayList<T>(pending)
                pending.clear()
                copy
            }
        doomed.forEach {
            // 一条失败的会话不能让后面的会话漏掉 (回收路径优先保证"都尝试过")
            runCatching { release(it) }
        }
    }
}

/** JSch.setLogger 是全局静态, 只设置一次。 */
@Volatile private var loggerSet = false

/** 安装 JSch 日志桥 (只生效一次; 原样搬自 `JschSshClient.createSession` 的 synchronized 块)。 */
private fun installJschLoggerOnce() {
    synchronized(JSch::class.java) {
        if (loggerSet) return
        JSch.setLogger(
            object : com.jcraft.jsch.Logger {
                private val levels =
                    mapOf(
                        com.jcraft.jsch.Logger.DEBUG to "DEBUG",
                        com.jcraft.jsch.Logger.INFO to "INFO",
                        com.jcraft.jsch.Logger.WARN to "WARN",
                        com.jcraft.jsch.Logger.ERROR to "ERROR",
                        com.jcraft.jsch.Logger.FATAL to "FATAL",
                    )

                override fun isEnabled(level: Int) = level >= com.jcraft.jsch.Logger.WARN

                override fun log(
                    level: Int,
                    message: String,
                ) {
                    if (level >= com.jcraft.jsch.Logger.WARN) {
                        Log.w(TAG, "[${levels[level] ?: level}] $message")
                    }
                }
            },
        )
        loggerSet = true
    }
}

/**
 * 建一条 SSH 会话 (阻塞: 由 `connect` 在 `Dispatchers.IO` 上并行调用)。
 *
 * 成功时把 [PooledSession] 登记进 [created] (P1-14: 从这一刻起它的存活由 connect 的收尾负责),
 * keepAlive 由 `connect` 在**入池之后**启动。失败返回 null; 取消原样上抛。
 */
internal fun JschSshClient.createSession(
    config: ServerConfig,
    index: Int,
    created: SessionCleanupRegistry<PooledSession>,
): PooledSession? {
    var session: Session? = null
    return try {
        val jsch = JSch()
        installJschLoggerOnce()
        val keyAdded = keyManager.createJSchIdentity(jsch, config.keyAlias)
        if (!keyAdded) {
            throw Exception("无法访问私钥")
        }

        val s = jsch.getSession(config.username, config.host, config.port)
        session = s
        if (!config.password.isNullOrEmpty()) {
            val passwordBytes = config.password.toByteArray(Charsets.UTF_8)
            try {
                // JSch setPassword(byte[]) 内部会 clone，之后本地字节数组可安全清零
                s.setPassword(passwordBytes)
            } finally {
                java.util.Arrays.fill(passwordBytes, 0)
            }
        }
        // 主机密钥校验在 KEX 内完成（认证前拦截）；已有固定记录（DB/文件）强校验，
        // 完全未知时经确认闸门显式信任后才落盘（拒绝/超时零写入）
        s.setHostKeyRepository(
            KnownHostsHostKeyRepository(
                knownHostsManager,
                config.host,
                config.port,
                config.hostKeyFingerprint,
                hostKeyTrust = hostKeyTrust,
            ) { fp ->
                persistFingerprint(config, fp)
            },
        )
        s.setConfig("StrictHostKeyChecking", "yes")
        s.setConfig("TCPNoDelay", "yes") // 禁用 Nagle, 降低 SSH 小包 (ACK/交互) 的 RTT
        // 必须在任何 getInputStream() 之前: 该配置在建流时读取 (见 MAX_INPUT_BUFFER_SIZE 注释)
        s.setConfig("max_input_buffer_size", pipedBufferSize())
        s.setConfig("PreferredAuthentications", "publickey,password")
        s.setConfig("PubkeyAuthentication", "yes")
        s.setConfig("PasswordAuthentication", "yes")
        // KEX/主机密钥/Cipher/MAC 白名单 (移除 group1-sha1/ssh-dss/CBC/hmac-sha1)
        // 主机密钥按已存类型排序: 换了类型就会让已固定指纹失配 (CHANGED → 中止连接)
        JschSshClient.applyAlgorithmWhitelist(
            s,
            pinnedHostKeyType = JschSshClient.storedHostKeyType(knownHostsManager, config.host, config.port),
            hasPinnedFingerprint = !config.hostKeyFingerprint.isNullOrEmpty(),
        )
        s.setTimeout(config.connectTimeout)
        // 大 socket 缓冲 + 建连超时: JSch 走自定义 factory 时不再用内置
        // Util.createSocket(host, port, connect_timeout), 超时只能由这里给。
        s.setSocketFactory(TunedSocketFactory(config.connectTimeout))
        // 注意: 绝不要用 mwiede JSch 的 setServerAliveInterval/setServerAliveCountMax ——
        // 0.2.17 里这两个字段只写不读 (功能未实现), 而 setServerAliveInterval 内部会顺手
        // setTimeout(同值): 传 30 (秒) 会把 socket 超时改成 30ms, 握手必失败
        // ("timeout: socket is not established")。往返探活由自建的 exec 心跳实现, 见 startSessionKeepAlive。

        connectionState.value = JschSshClient.ConnectionState.Authenticating
        s.connect()
        // 算法升级 (2026-12) 的唯一运行时证据: 无 bcprov 时 JSch 会**静默过滤**
        // PQ/curve25519/ssh-ed25519, 协商结果悄悄退回 gex256/ecdsa-p256 且不报错。
        // 每条会话一次 INFO (不是节流失败行), 现场导出日志即可判读白名单是否真的生效。
        VpnController.appLog(
            "SSH 协商 · ${config.host}:${config.port} — " +
                "KEX=${s.getKexAlgorithm()} · 主机密钥=${s.getHostKey()?.getType()} · " +
                "Cipher=${s.getCipherAlgorithmC2S()}",
            LogLevel.INFO,
        )

        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val pooled = PooledSession(session = s, scope = sessionScope)
        // 先登记再交出去 (P1-14): 从这一刻起它的存活由 connect 的收尾负责。
        // keepAlive 由 connect 在**入池之后**启动 —— 未入池的会话不该持有 heartbeat 协程。
        created.track(pooled)

        pooled
    } catch (e: CancellationException) {
        // 取消要原样抛给 connect 的 catch(CancellationException), 不能被下面的
        // "打成 ERROR + 返回 null" 吃掉 (那会变成"全池失败"而不是"用户取消了")
        try {
            session?.disconnect()
        } catch (_: Exception) {
        }
        throw e
    } catch (e: Exception) {
        // 校验/连接失败的 Session 必须断开，否则 socket + 线程泄漏
        try {
            session?.disconnect()
        } catch (_: Exception) {
        }
        // 带堆栈记录：暴露 JSch KEX/主机密钥/鉴权的真实异常链，便于区分握手阶段失败原因
        Log.e(TAG, "createSession[$index] failed: ${e.message}", e)
        VpnController.appLogThrottled(
            "SSH 会话创建失败 · pool-$index — ${e.message}",
            level = LogLevel.ERROR,
            throttleKey = "SSH 会话创建失败",
        )
        null
    }
}

/** TOFU 首次保存后指纹落库（id=0 的临时 config 如 provisioning 跳过）。 */
internal fun JschSshClient.persistFingerprint(
    config: ServerConfig,
    fingerprint: String,
) {
    if (config.id <= 0) return
    try {
        serverDao.updateHostKeyFingerprint(config.id, fingerprint)
    } catch (e: Exception) {
        Log.w(TAG, "updateHostKeyFingerprint failed: ${e.message}")
        VpnController.appLogThrottled(
            "主机指纹保存失败 · ${e.message}",
            level = LogLevel.WARNING,
            throttleKey = "主机指纹保存失败",
        )
    }
}

/**
 * 启动单条会话的 keepAlive 协程。
 *
 * @param intervalSeconds keepAlive 周期, **单位秒** (ServerEntity/UI 均为秒)。
 * 历史 bug: 曾把秒值直接当毫秒 delay(30), 每 30ms 发一个 SSH 心跳 ×3 会话,
 * 持续高频小包约 20s 后被中间设备/服务器 RST, 表现为"连接建立后 ~20s 三个会话批量断"。
 */
internal fun JschSshClient.startSessionKeepAlive(
    pooled: PooledSession,
    intervalSeconds: Long,
    index: Int,
) {
    // 0 = 用户关闭保活 (UI 允许 0-3600 秒)。不加这道门会 delay(0) 忙循环:
    // 协程满速发 sendKeepAliveMsg, 3 条会话一起把 CPU 和 SSH 通道刷爆。
    if (intervalSeconds <= 0L) {
        Log.i(TAG, "Session pool-$index: keepAlive disabled (interval=$intervalSeconds)")
        // 文案不带 pool-$index: appLogThrottled 以整条 message 为节流 key, 动态段会让节流失效
        VpnController.appLogThrottled("SSH 保活已关闭 · 间隔 0 秒")
        pooled.keepAliveJob = null
        return
    }
    // 防御: 即便上游把 sub-second/0 传进来, 也绝不能进入 delay(0) 自旋
    val delayMs = intervalSeconds.coerceAtLeast(MIN_KEEPALIVE_INTERVAL_SECONDS) * 1000L
    val client = this
    pooled.keepAliveJob =
        pooled.scope.launch {
            var tick = 0
            while (isActive && client.isConnectedFlag.get()) {
                delay(delayMs)
                if (!isActive) break
                try {
                    if (pooled.session.isConnected) {
                        pooled.session.sendKeepAliveMsg()
                        // 不在此把 healthy 置回 true: 静默黑洞下 sendKeepAliveMsg 本地写恒成功,
                        // 置 true 会抵消通道失败路径的 unhealthy 标记, 让黑洞会话被持续优先选中。
                        // healthy 只由「重连成功」恢复; 会话真死时 isConnected=false → 走下方分支。
                        //
                        // 每 N 跳做一次**往返**心跳 (exec 'true' = POSIX 内置 no-op, 不 fork 进程):
                        // 单向心跳在静默黑洞下永远"成功", 只有真正收发一次才能发现黑洞。
                        // 失败只标记 suspect, 不直接重建 —— 服务器禁用 exec 时不误杀健康会话;
                        // 真正的重建由「通道失败 + suspect」判定触发 (见 createDirectChannel)。
                        tick++
                        if (tick % ROUND_TRIP_HEARTBEAT_EVERY == 0) {
                            when (client.verifySessionRoundTrip(pooled)) {
                                JschSshClient.ROUND_TRIP_OK -> {
                                    if (pooled.suspect) {
                                        VpnController.appLogThrottled(
                                            "SSH 会话往返恢复 · pool-$index",
                                            level = LogLevel.INFO,
                                            throttleKey = "SSH 会话往返恢复",
                                        )
                                        pooled.suspect = false
                                    }
                                }
                                JschSshClient.ROUND_TRIP_FAILED -> {
                                    pooled.suspect = true
                                    VpnController.appLogThrottled(
                                        "SSH 会话往返心跳超时 · pool-$index — 标记可疑(仅通道也失败才重建)",
                                        level = LogLevel.WARNING,
                                        throttleKey = "SSH 会话往返心跳超时",
                                    )
                                }
                                else -> {
                                    // ROUND_TRIP_UNAVAILABLE: 服务器禁用 exec, 秒内 channel-open-failure。
                                    // **不得**标 suspect —— 否则 exec 受限的服务器上 suspect 常驻为 true,
                                    // 任意一次正常的「远端连不上目标」都会被判成 sessionDead → 整池重建
                                    // → 「重建窗口内新连接全失败 → 再重建」雪崩, 下载全挂 (见 createDirectChannel)。
                                    Log.d(
                                        TAG,
                                        "Session pool-$index: exec probe unsupported",
                                    )
                                }
                            }
                        }
                    } else {
                        Log.w(TAG, "Session pool-$index: not connected, attempting reconnect")
                        VpnController.appLogThrottled(
                            "SSH 会话 pool-$index 未连接, 尝试重连",
                            // 网络切换窗口内这是必然结果 (报告在切换后 20s 内), 降 INFO 避免污染故障归因
                            level =
                                if (VpnController.isNetworkSwitchWindow()) LogLevel.INFO else LogLevel.WARNING,
                            throttleKey = "SSH 会话未连接",
                        )
                        pooled.healthy = false
                        client.tryReconnectSession(pooled, index)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // 协程被 cancel (断开/重建) 是正常退出, 不能当 keepAlive 故障去触发重连:
                    // 否则用户正常断开时会打出 ERROR「已耗尽所有重试」、污染 statReconnectFail,
                    // checkPoolHealth() 还可能把 Failed 盖到 Disconnected 上。
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Session pool-$index: keepAlive failed, attempting reconnect", e)
                    VpnController.appLogThrottled(
                        "SSH 会话 pool-$index keepAlive 失败, 尝试重连",
                        level = LogLevel.WARNING,
                        throttleKey = "SSH keepAlive 失败",
                    )
                    pooled.healthy = false
                    client.tryReconnectSession(pooled, index)
                }
            }
        }
}

/**
 * 把除 [except] 外的全部会话标记 unhealthy 并并行触发重建。
 * 用于会话层失效 (channel is not opened / session is down) — 静默黑洞是路径级的,
 * 逐个会话独立重建会让新连接在重建窗口内反复撞上黑洞会话。
 */
internal fun JschSshClient.markWholePoolUnhealthy(except: PooledSession) {
    var affected = 0
    val client = this
    for (other in pool) {
        if (other === except || !other.healthy) continue
        other.healthy = false
        if (!other.reconnecting) {
            val idx = pool.indexOf(other).coerceAtLeast(0)
            other.scope.launch { client.tryReconnectSession(other, idx) }
        }
        affected++
    }
    if (affected > 0) {
        VpnController.appLogThrottled(
            "SSH 会话池整池重建 · 会话层失效 ($affected 个会话)",
            level = LogLevel.WARNING,
            throttleKey = "SSH 整池重建",
        )
    }
}

/**
 * 尝试重连单个 session（不影响其他 session）。
 * 防重入: [PooledSession.reconnecting] CAS — keepAlive 周期与 createDirectChannel
 * 失败路径可能同时请求重建同一 session, 两个循环并发 pool.remove/add 会互相踩。
 */
internal suspend fun JschSshClient.tryReconnectSession(
    pooled: PooledSession,
    index: Int,
) {
    synchronized(pooled) {
        if (pooled.reconnecting) return
        pooled.reconnecting = true
    }
    try {
        reconnectSessionUnlocked(pooled, index)
    } finally {
        synchronized(pooled) {
            pooled.reconnecting = false
        }
    }
}

private suspend fun JschSshClient.reconnectSessionUnlocked(
    pooled: PooledSession,
    index: Int,
) {
    val config = currentConfig ?: return
    var retryCount = 0
    val maxRetries = 5

    while (retryCount < maxRetries && isConnectedFlag.get()) {
        retryCount++
        val backoffMs = minOf(1000L * retryCount, 10000L)
        Log.d(
            TAG,
            "Session pool-$index: reconnect attempt $retryCount/$maxRetries (backoff ${backoffMs}ms)",
        )
        delay(backoffMs)

        if (isConnectedFlag.get()) {
            try {
                pooled.session.disconnect()
            } catch (_: Exception) {
            }
        }

        try {
            val created =
                SessionCleanupRegistry<PooledSession> { p -> releasePooledSession(p) }
            try {
                val newPooled = createSession(config, index, created)
                if (newPooled != null) {
                    // createSession 是非挂起的阻塞调用: 期间 disconnect() 可能已排空池。
                    // 此时绝不能把新建的会话/读线程塞回已断开的池 (finally 会回收它)。
                    if (!isConnectedFlag.get()) {
                        Log.d(TAG, "Session pool-$index: discard reconnect result, client disconnected")
                        return
                    }
                    // 原子替换: 取出旧的, 放入新的
                    pool.remove(pooled)
                    pool.add(newPooled)
                    created.commit(newPooled)

                    JschChannelFactory.recordReconnectOk()
                    Log.d(TAG, "Session pool-$index: reconnected successfully")
                    // 取消旧 session 的 keepAlive 及其 scope (避免 CoroutineScope 泄漏)
                    pooled.keepAliveJob?.cancel()
                    pooled.scope.cancel()
                    startSessionKeepAlive(newPooled, config.keepAliveInterval.toLong(), index)
                    return
                }
            } finally {
                // 未入池的新会话 (取消/异常) 必须在离开本次尝试前回收
                created.releaseUncommitted()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Session pool-$index: reconnect failed: ${e.message}")
            VpnController.appLogThrottled(
                "SSH 会话重连失败 · pool-$index — ${e.message}",
                level = LogLevel.ERROR,
                throttleKey = "SSH 会话重连失败",
            )
        }
    }

    Log.e(TAG, "Session pool-$index: all reconnect attempts exhausted")
    JschChannelFactory.recordReconnectFailure()
    VpnController.appLog(
        "SSH 会话 pool-$index 重连失败 · 已耗尽所有重试",
        LogLevel.ERROR,
    )
    // 如果所有 session 都挂了，通知断开
    checkPoolHealth()
}

/**
 * 无条件排空会话池: 取消每条会话的 keepAlive 协程、断开 Session、取消其 scope。
 *
 * 必须是无条件可调用的独立函数 —— `checkPoolHealth()` 会在**不排空池**的情况下把
 * `isConnectedFlag` 置 false (池失败 → Failed), 若 `disconnect()` 仍以该 flag 早退,
 * 池失败重连时排空循环永不执行, 每轮重连滞留最多 3 条 Session/Scope (§8 LEAK-1)。
 */
internal fun JschSshClient.drainPool() {
    var drained = 0
    while (pool.isNotEmpty()) {
        val pooled = pool.poll() ?: break
        releasePooledSession(pooled)
        drained++
    }
    if (drained > 0) {
        Log.i(TAG, "Session pool drained: $drained session(s)")
    }
}

/**
 * 释放一条**不归池管**的会话 (取消/建连失败的收尾): 取消 keepAlive、断开 Session、取消 scope。
 *
 * 与 [drainPool] 共用同一口径 —— 两条回收路径各写一遍, 迟早漏掉其中一步
 * (早期 [PooledSession.scope] 就是漏的那个, 每条泄漏会话约等于一条常驻协程)。
 */
internal fun releasePooledSession(pooled: PooledSession) {
    pooled.keepAliveJob?.cancel()
    try {
        pooled.session.disconnect()
    } catch (_: Exception) {
    }
    pooled.scope.cancel()
}
