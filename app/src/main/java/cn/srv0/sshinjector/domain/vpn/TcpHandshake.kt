package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.SocketChannel

/*
 * 握手/建连编排: SYN 到达后的分流 (bypass/出口选择/隧道), 本地 SOCKS5 建连全流程
 * (forwardThroughLocalSocks), 出口选择 (selectExit) 与快速失败重试 (§9.5),
 * 以及会话代际闸门 (TcpSessionScope: reset 与 SYN 启动互斥, 并发评审 3.1)。
 *
 * 全部是 TcpStateMachine 的同包扩展。底层的非阻塞读写原语在 TcpSocksHandshake.kt。
 * 纪律: forwardSynToTunnel 留在 Dispatchers.IO (可挂起, 不占 SshIoDispatcher);
 * 三个阶段各自独立预算 (SOCKS_LOCAL / CONNECT_REPLY / bypass)。
 */
private const val TUN_CONNECT_TIMEOUT_MS = 5000

/**
 * loopback 连接 + SOCKS 协商的预算。纯本地操作, 正常是µs 级 —— 2s 只用来兜死。
 *
 * 三个阶段必须**各自独立**预算: 曾用同一个 5s deadline 覆盖全程, 结果日志里
 * 成功建连耗时 4186ms/2839ms (大头是 SSH direct-tcpip 建通道) 会把预算耗尽,
 * 后面读 CONNECT 应答时立刻判超时 → 把"慢"变成"硬失败" (现场:
 * `本地代理无响应 · SOCKS CONNECT 读取失败` + `存活 5s`)。
 */
private const val SOCKS_LOCAL_TIMEOUT_MS = 2000

/**
 * CONNECT 请求→应答的预算。这一步的耗时**就是** SSH 通道建立时间
 * (`Socks5ProxyServer.connectToTarget` 同步等 SSH), 天然比协商慢一个量级,
 * 远端 SSH 握手慢时能到数秒。给足余量, 否则误杀正常慢连接。
 */
private const val SOCKS_CONNECT_REPLY_TIMEOUT_MS = 15000

/** 旁路直连的 finishConnect 轮询间隔, 与改造前的 `Thread.sleep(10)` 一致。 */
private const val BYPASS_CONNECT_POLL_MS = 10L
private const val SOCKS_FAIL_LOG_THROTTLE_MS = 10_000L // CONNECT 拒绝的应用内日志节流窗口
private const val SLOW_HANDSHAKE_WARN_MS = 1500L // 建连耗时告警阈值 (SYN-ACK 延迟发送的代价)

/**
 * loopback (本栈 ↔ 本地 SOCKS5) 的 socket 收发缓冲, 与 [ADVERTISED_WSCALE_SHIFT]
 * 配套: 通告窗口 512KB 时, 上游一次性灌进来的数据要有地方待着, 否则
 * `forwardToSocks` 的 write()==0 会造成成片的丢段+重传 (本栈无乱序缓存)。
 */
private const val LOOPBACK_SOCKET_BUFFER_BYTES = 512 * 1024
private val IS_DEBUG = Log.isLoggable("PacketProcessor", Log.DEBUG)

private const val TAG = TcpStateMachine.TAG

/**
 * 会话代际闸门 (并发评审 3.1): 把"reset 换会话"与"SYN 启动握手"变成一刀。
 *
 * 缝在哪: reset 先取连接快照再取消子协程, 而 packetLoop 可能还在处理一批包。reset 落在
 * "连接入表"与"启动握手协程"之间时: 弱一致的快照看不到这条连接 → 不被关闭, 只被 clear()
 * 摘掉; 随后的 launch 落在仍活跃的根 Job 上 → 握手活进**下一个会话**, 用新会话的 TUN 出口
 * 给旧客户端发 SYN-ACK/关闭包。
 *
 * 协议 ([lock] 守护 [generation] 与 [currentJob]): SYN 路径在**建连接之前** [capture] 一份代际;
 * 启动走 [launch], 锁内比较代际, 不符返回 null 由调用方收尾; [rotate] 在同一
 * 临界区推进代际、换新 Job、取消旧 Job → 检查之后不可能再插进一次 rotate, 反之旧 Job 已取消,
 * 落到已取消父任务上的协程体永远不执行。[rootJob] 永不取消, reset 之后仍能开新会话。
 */
internal class TcpSessionScope {
    /** 测试缝: 只影响之后 [rotate] 新建的 scope; 生产恒为 [Dispatchers.IO]。 */
    @Volatile internal var dispatcher = Dispatchers.IO

    private val lock = Any()
    private val rootJob = SupervisorJob()
    private var generation = 0L
    private var currentJob: Job = SupervisorJob(rootJob)

    @Volatile private var currentScope: CoroutineScope = CoroutineScope(dispatcher + currentJob)

    /** 当前会话的 scope; reset 之后的旧引用属于已取消的会话 (在其上 launch 是 no-op)。 */
    val scope: CoroutineScope get() = currentScope

    /** 锁内取一份会话代际; SYN 路径必须在连接入表**之前**调用。 */
    fun capture(): Long = synchronized(lock) { generation }

    /**
     * 把 [block] 启动到 [generation] 代表的会话里。
     * @return 启动出的 Job; null = 该会话已被 [rotate] 换掉, **什么也没有启动**。
     */
    fun launch(
        generation: Long,
        block: suspend CoroutineScope.() -> Unit,
    ): Job? =
        synchronized(lock) {
            // 入参遮蔽了字段: 比较的就是"捕获时的代际"与"此刻的代际" (两者只在锁内一起换)。
            if (generation != this.generation || !currentJob.isActive) {
                null
            } else {
                currentScope.launch(block = block)
            }
        }

    /** 会话边界: 推进代际 + 安装新 Job + 取消旧 Job, 同一临界区完成。 */
    fun rotate() {
        synchronized(lock) {
            generation++
            val previous = currentJob
            currentJob = SupervisorJob(rootJob)
            currentScope = CoroutineScope(dispatcher + currentJob)
            previous.cancel()
        }
    }
}

/**
 * 将 TCP SYN 转发到隧道插件建立连接
 * SOCKS5 优先：先回 SYN-ACK 再异步建 SSH 隧道，避免客户端超时
 *
 * **T-22 (已结案)**: 轮询 (SOCKS 握手 / finishConnect) 已从 `Thread.sleep` 改为 `delay` (真挂起,
 * 等待期间不持线程), 所以它**继续留在 `Dispatchers.IO`**: `SshIoDispatcher` 只服务"阻塞且不可
 * 挂起"的 JSch 读写。别把本函数搬过去 (会把可挂起的代码塞进专用池), 也别把轮询改回自旋。
 */
internal fun TcpStateMachine.forwardSynToTunnel(
    conn: TcpConnection,
    generation: Long = session.capture(),
) {
    // 代际不符 (reset 先到) → launch 返回 null, 幂等收尾; 已受理但取消在启动之前的由完成回调兜底。
    val job =
        session.launch(generation) {
            // 重试预算从这里起算 (含出口选择/uid 等待): 慢失败本来就不该换出口重试
            val attemptStartedAt = System.currentTimeMillis()
            try {
                // F1: 排除路由/域名分流未命中 → 用户态直连 (包已进 TUN, 回注是黑洞, 只能本地直连)
                // 分流决策每连接一条 (非每包): 0% 下载失败排查时用于确认下载主机是否绕过隧道
                val bypass = bypassPredicate?.invoke(conn.dstIp, conn.dstPort) == true
                if (IS_DEBUG) {
                    Log.d(TAG, "SYN conn=${conn.id} dst=${conn.dstIp.hostAddress}:${conn.dstPort} bypass=$bypass")
                }
                if (bypass) {
                    forwardThroughBypass(conn)
                    return@launch
                }

                // 多出口: 先按路由快照选出口 (关闭/未命中 → 主出口, 与改造前完全一致)。
                // **必须在 bypass 之后**: 直连连接不该为 uid 等 50ms。
                val choice = selectExit(conn)
                if (choice == ExitChoice.Reject) {
                    // failover 关闭 + 命中的出口不可用: 按用户设置直接断开 (客户端自行重试)
                    VpnController.appLogThrottled(
                        "出口不可用 · 已按设置直接断开 (failover 关闭) ${conn.dstIp.hostAddress}:${conn.dstPort}",
                        level = LogLevel.WARNING,
                        throttleKey = "出口不可用",
                    )
                    closeTcpConnection(conn.key, conn, graceful = false)
                    return@launch
                }
                val plugin =
                    if (choice is ExitChoice.Selected) {
                        choice.plugin
                    } else {
                        tunnelManager.getActiveOrFallback()
                    }
                if (plugin == null) {
                    // 插件由工厂按出口创建, 不再有"未连接实例"兜底; 正常只在隧道未就绪时出现
                    Log.e(TAG, "No active tunnel plugin for conn ${conn.id} (tunnel not ready?)")
                    VpnController.appLogThrottled(
                        "隧道插件异常 · 无活动插件 (隧道未就绪?)",
                        level = LogLevel.ERROR,
                        throttleKey = "隧道插件异常",
                    )
                    closeTcpConnection(conn.key, conn)
                    return@launch
                }
                val socksPort = plugin.localSocksPort
                if (socksPort > 0) {
                    val outcome = forwardThroughLocalSocks(conn, plugin, socksPort)
                    if (outcome != ForwardOutcome.ESTABLISHED) {
                        // 出口侧在握手阶段就死了: SYN-ACK 还没发, 客户端仍在 SYN_SENT —— 天然的
                        // 重试安全区, 换 default 再试一次 (只一次, 且仅限 EXIT_UNAVAILABLE)。
                        val retried =
                            outcome == ForwardOutcome.EXIT_UNAVAILABLE &&
                                retryOnPrimaryIfAllowed(conn, attemptStartedAt)
                        if (!retried) closeTcpConnection(conn.key, conn)
                        return@launch
                    }
                } else {
                    // 唯一插件 socks5 连接成功后 boundPort>0 恒成立; 走到这里 = 隧道未就绪/已拆除
                    Log.e(TAG, "Plugin ${plugin.id} has no local SOCKS port (tunnel not ready?)")
                    VpnController.appLogThrottled(
                        "隧道插件异常 · ${plugin.id} 无本地 SOCKS 端口 (隧道未就绪?)",
                        level = LogLevel.ERROR,
                        throttleKey = "隧道插件异常",
                    )
                    val connKey = conn.key
                    // F6: 收敛到 closeTcpConnection (内部发 RST + 移除条目, 允许同五元组重建)
                    closeTcpConnection(connKey, conn)
                }
            } catch (e: CancellationException) {
                // 会话 reset 会取消本协程: 取消不是转发失败, 不能记 ERROR / 累加错误计数。
                // 但也不能假设 reset 已关过连接 (并发评审 3.4: 它的快照是弱一致的) —— 幂等收尾再上抛。
                closeTcpConnection(conn.key, conn, notifyBrowser = false)
                throw e
            } catch (e: Exception) {
                // 常开: 该异常 = 连接被 RST 秒断, 是"0% 下载失败"排查的关键现场
                Log.e(TAG, "forwardSynToTunnel failed conn=${conn.id} dst=${conn.dstIp.hostAddress}:${conn.dstPort}", e)
                VpnController.appLogThrottled(
                    "隧道转发失败 · ${conn.dstIp.hostAddress}:${conn.dstPort} — ${e.message}",
                    level = LogLevel.ERROR,
                    throttleKey = "隧道转发失败",
                )
                stats.addError()
                closeTcpConnection(
                    conn.key,
                    conn,
                )
            }
        }
    // launch 返回 Job 只代表已受理 (取消在启动之前则协程体不执行, catch 也跑不到); `?:` 只接 launch 的 null。
    job?.invokeOnCompletion { cause ->
        if (cause is CancellationException) closeTcpConnection(conn.key, conn, notifyBrowser = false)
    } ?: closeTcpConnection(conn.key, conn, notifyBrowser = false)
}

/**
 * F1: 用户态直连 —— 受 VpnService.protect 保护的 SocketChannel 直接 connect 目标,
 * 复用现有上行 forwardToSocks (conn.socksChannel) 与下行 startRelayFromSocks 路径。
 * 与 forwardThroughDirectChannel 同构, 只是本地 socket 直连、不经 Socks5ProxyServer/SSH。
 */
private suspend fun TcpStateMachine.forwardThroughBypass(conn: TcpConnection) {
    val connKey = conn.key
    val protect = protectSocketFn
    val sc = SocketChannel.open()
    // 通道归属 (L38 残留): 与 forwardThroughLocalSocks 同一套纪律 —— 交接前这条 SocketChannel
    // 只归本函数, 由 finally 兜底关闭 (包括 finishConnect 轮询期间的取消);
    // markEstablished 成功后它被登记为 conn.socksChannel, 此后由 closeTcpConnection 关闭。
    // 不关 = 取消后只剩 GC cleaner 兜底, fd 可能滞留很久; 无条件关 = 从正在中继的连接手里抢走通道。
    var handshakeOwnsChannel = true
    try {
        // protect 必须在 connect 之前: 未保护的套接字会路由进 VPN, 直连流量再次进 TUN 自环
        if (protect == null || !protect(sc.socket())) {
            Log.e(TAG, "bypass: protect function missing or VpnService.protect() failed for conn ${conn.id}")
            VpnController.appLogThrottled(
                "分流直连失败 · protect 未设置或 VpnService.protect() 失败 " +
                    "(${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "分流直连失败",
            )
            // 不在这里显式关闭: finally 是交接前唯一的 owner (与下面的异常路径共用, 不会双重关闭)。
            // F6: 收敛到 closeTcpConnection (发 RST + 移除条目)
            closeTcpConnection(connKey, conn)
            return
        }
        // 非阻塞 connect + finishConnect 轮询 (SocketChannel 无带超时的阻塞 connect)。
        // T-22: 轮询用 `delay` 而不是 `Thread.sleep` —— 本函数跑在协程里, delay 会**真挂起**
        // (不占线程), Thread.sleep 则把 Dispatchers.IO 的一条线程钉在自旋上 (128 条时新连接全拒)。
        sc.configureBlocking(false)
        val addr = InetSocketAddress(conn.dstIp, conn.dstPort)
        if (!sc.connect(addr)) {
            val deadline = System.currentTimeMillis() + TUN_CONNECT_TIMEOUT_MS
            while (!sc.finishConnect()) {
                if (System.currentTimeMillis() > deadline) {
                    throw java.net.SocketTimeoutException("bypass connect timeout")
                }
                delay(BYPASS_CONNECT_POLL_MS)
            }
        }
        // 上行 forwardToSocks 依赖非阻塞 write 的 write()==0 背压语义, 保持非阻塞。
        // 置 Established 走唯一入口 (内含与 closeTcpConnection 同锁的 Closed 复查):
        // 握手期间客户端 RST 时这里直接返回, 不会出现"已移除的连接继续跑 relay"或假 IP 计数泄漏。
        if (!markEstablished(conn, sc)) {
            // false = 已关闭 (含分类拒绝): markEstablished 已就地关闭通道, finally 不重复关;
            // 幂等关闭保证条目/配额都被回收
            handshakeOwnsChannel = false
            closeTcpConnection(connKey, conn)
            return
        }
        // 已转交 conn.socksChannel: 此后归连接所有, finally 绝不能再关。
        handshakeOwnsChannel = false
        val synAckPacket = buildSynAckPacket(conn)
        if (synAckPacket != null) writeSynAck(conn, synAckPacket)
        startRelayFromSocks(conn, connKey)
        if (IS_DEBUG) {
            Log.d(TAG, "TCP bypass direct to ${conn.dstIp}:${conn.dstPort} for conn ${conn.id}")
        }
    } catch (e: CancellationException) {
        // 会话 reset 取消本协程时不算直连失败: 不打 WARNING, 也不按故障收尾。
        // 通道由 finally 关闭 (取消期间仍要真正执行); 连接同样幂等收尾 (并发评审 3.4)。
        closeTcpConnection(connKey, conn, notifyBrowser = false)
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "bypass connect failed for conn ${conn.id}: ${e.message}")
        VpnController.appLogThrottled(
            "分流直连失败 · ${conn.dstIp.hostAddress}:${conn.dstPort} — ${e.message}",
            level = LogLevel.WARNING,
            throttleKey = "分流直连失败",
        )
        // 通道由 finally 关闭 (交接前唯一 owner); 这里只收尾连接。
        closeTcpConnection(connKey, conn)
    } finally {
        if (handshakeOwnsChannel && conn.socksChannel !== sc) {
            // 取消时 finally 仍运行在已取消的上下文里: NonCancellable 保证 close 不被同一个取消打断。
            // 关闭失败不改变返回值 (与既有"尽力关闭"口径一致)。
            withContext(NonCancellable) { runCatching { sc.close() } }
        }
    }
}

/**
 * 通过本地 SOCKS5 代理转发 (保持原有 SOCKS5 握手流程)
 */
@Suppress("ReturnCount", "LongMethod") // 每条错误路径 fail-fast 早退; 握手→认证→CONNECT 单链路, 拆分需传递全部局部上下文
internal suspend fun TcpStateMachine.forwardThroughLocalSocks(
    conn: TcpConnection,
    plugin: TunnelPlugin,
    socksPort: Int,
): ForwardOutcome {
    // 分阶段健康: 进入隧道转发路径计数 (成功 = 本地 SOCKS 握手/认证通过, 见下方)。
    // 刻意**不**用 CONNECT 应答判定: 那一步等的是远端目标, 被墙/NXDOMAIN 会把
    // "目标不可达"误报成"数据转发故障" (真机连北京节点访问 Google 即触发)。
    StageCounters.onForwardAttempt()
    val connKey = conn.key
    val sock = SocketChannel.open()
    // 通道归属 (L18 残留 #1): 建立前这条 SocketChannel 只归本函数, 由下面的 finally 兜底关闭;
    // markEstablished 成功后它被登记为 conn.socksChannel, 此后由 closeTcpConnection 关闭。
    // 不关 = 取消后只剩 GC cleaner 兜底, fd 可能滞留很久; 无条件关 = 从正在中继的连接手里
    // 抢走通道。所以用"握手是否仍持有"标志 + 身份复查双重守卫。
    var handshakeOwnsChannel = true
    try {
        // 与 ADVERTISED_WSCALE_SHIFT 配套: 512KB 窗口灌进来时, 不能因为 loopback
        // 发送缓冲太小就在 write()==0 处成片丢段 (丢段 = 客户端重传, 本栈无乱序缓存)。
        // TCP_NODELAY 顺手关掉 Nagle: loopback 上小段 (SOCKS 握手 / 短 ACK) 不再凑包。
        // 设置失败不影响功能 (回退内核默认值)。
        runCatching {
            sock.socket().sendBufferSize = LOOPBACK_SOCKET_BUFFER_BYTES
            sock.socket().tcpNoDelay = true
        }
        // 握手期非阻塞: readFully/writeFully 靠各阶段自己的 deadline 兜底 (见其 KDoc)。
        // 握手完成后 forwardToSocks/回程中继同样依赖非阻塞 write 的 write()==0 背压语义。
        sock.configureBlocking(false)
        // 连接被拒 (端口已关/监听未起) 会抛 ConnectException 而不是返回 false —— 必须在这里
        // 收敛成"出口不可用", 否则它会冒到 forwardSynToTunnel 的通用 catch, 既打错日志
        // (`隧道转发失败`) 也让 §9.5 的快速重试失去判据。
        val connected =
            try {
                awaitLoopbackConnect(sock, socksPort, System.currentTimeMillis() + SOCKS_LOCAL_TIMEOUT_MS)
            } catch (e: IOException) {
                Log.w(TAG, "loopback connect failed for socks port $socksPort: ${e.message}")
                false
            }
        if (!connected) {
            VpnController.appLogThrottled(
                "本地代理无响应 · 连接本地 SOCKS 端口超时 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理无响应",
            )
            return ForwardOutcome.EXIT_UNAVAILABLE
        }

        // SYN-ACK **必须等到通道就绪后再发** (1.0.6 的行为, 后被 early-SYN-ACK 改错):
        // 提前发会让客户端立刻发首批数据, 而此时 socksChannel 还没建立,
        // forwardToSocks 的"通道未就绪"检查会把它们全部丢弃 + 不 ACK, 客户端重传到超时放弃 ——
        // 表现为"Play 点安装无反应"且隧道日志一切正常。通道就绪前客户端只会重传 SYN, 不发应用数据。
        // 服务端 banner 不受影响: tunCallback 已提前注册, 且 Socks5ProxyServer 会把 CONNECT 前预读到的
        // banner 存入 pendingConnectData, 握手成功后随首批数据一起下发。
        val handshakeStartedAt = System.currentTimeMillis()

        // 回向直通: 远端数据经插件回调直接写 TUN, 跳过本地 SOCKS socket 往返。
        // 注册必须在 CONNECT 请求前完成——Socks5ProxyServer 收到 CONNECT 后才启动
        // relay 协程, 因此此时注册可保证协程查询 callback 时必然命中。
        val localPort = (sock.socket().localSocketAddress as? InetSocketAddress)?.port ?: 0
        conn.socksLocalPort = localPort
        var directRelay = false
        if (localPort > 0) {
            try {
                plugin.registerTunCallback(localPort) { data, offset, length ->
                    writeTcpPayloadToTun(conn, data, offset, length)
                }
                // 远端结束 → 按归因决定关闭包: 只有"远端 clean EOF"发 FIN+ACK;
                // 会话掉线 / 本栈主动关闭都发 RST (会话掉线还会单独计数, 不再伪装成远端收尾)。
                // 两条都必须接到: 主路径 directRelay=true 时不跑 startRelayFromSocks,
                // 少了这根线远端 EOF 无处上报, 对端正常收尾却收到 RST、或挂到 300s 陈旧清理。
                plugin.registerTargetEofCallback(localPort) { eof ->
                    when (eof) {
                        TargetEof.REMOTE_CLEAN -> closeTcpConnection(connKey, conn, graceful = true)
                        TargetEof.SESSION_LOST -> {
                            sessionLostCloses.incrementAndGet()
                            closeTcpConnection(
                                connKey,
                                conn,
                                graceful = false,
                                reason = SESSION_LOST_REASON,
                            )
                        }
                        TargetEof.LOCAL_ABORT -> closeTcpConnection(connKey, conn, graceful = false)
                    }
                }
                conn.tunnelPlugin = plugin
                directRelay = true
            } catch (e: Exception) {
                Log.w(TAG, "registerTunCallback failed for conn ${conn.id}, falling back to socket relay")
                VpnController.appLogThrottled(
                    "回程回调注册失败 · 降级为 socket 中继 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                    level = LogLevel.WARNING,
                    throttleKey = "回程回调注册失败",
                )
            }
        }

        // SOCKS5 握手: 仅提供用户名/密码认证 (RFC 1929, 0x02); 服务端 fail-closed, 无凭据必失败
        val creds = plugin.socksAuth
        if (creds == null) {
            Log.e(TAG, "SOCKS5 auth credentials missing, refusing connection to ${conn.dstIp}:${conn.dstPort}")
            VpnController.appLogThrottled(
                "本地代理配置错误 · SOCKS 认证凭据缺失 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理配置错误",
            )
            return ForwardOutcome.FAILED
        }
        // 握手 + 认证合成一步: 方法协商 (RFC 1928) 与用户名/密码 (RFC 1929) 失败都是
        // "本地代理不可用", 拆出去让 forwardThroughLocalSocks 回到可读的长度。
        if (!socksNegotiate(sock, creds, conn, deadline = System.currentTimeMillis() + SOCKS_LOCAL_TIMEOUT_MS)) {
            return ForwardOutcome.EXIT_UNAVAILABLE
        }
        // 本地转发腿可用 (代理应答 + 认证通过) 即计成功。CONNECT 之后的结果取决于远端
        // 目标 (sshd 解析/被墙/拒绝), 由端到端探测归因, 不能算作 FORWARD 段故障。
        StageCounters.onForwardEstablished()

        // SOCKS5 CONNECT 请求
        val dstHost = conn.dstIp.hostAddress
        val domain = dstHost?.let { dnsInterceptor?.lookupDomain(it) }
        if (domain == null && dstHost != null && VpnController.isFakeIp(conn.dstIp)) {
            // fake IP 无映射: 本地 SOCKS 会秒拒 (Socks5ProxyServer 诊断日志同步可见), 客户端重查 DNS 后恢复
            Log.w(
                TAG,
                "fake IP has no domain mapping, CONNECT falls back to raw IP " +
                    "conn=${conn.id} dst=$dstHost:${conn.dstPort}",
            )
        }
        val connectReq = buildSocks5ConnectRequest(conn.dstIp, conn.dstPort, domain)
        if (!writeSocksFully(sock, connectReq, System.currentTimeMillis() + SOCKS_LOCAL_TIMEOUT_MS)) {
            Log.e(TAG, "SOCKS5 CONNECT write failed for conn=${conn.id}")
            VpnController.appLogThrottled(
                "本地代理无响应 · SOCKS CONNECT 写入失败 (${conn.dstIp.hostAddress}:${conn.dstPort})",
                level = LogLevel.WARNING,
                throttleKey = "本地代理无响应",
            )
            return ForwardOutcome.FAILED
        }

        // 服务端 CONNECT 响应为定长 (VER REP RSV ATYP BND.ADDR BND.PORT)，IPv4/错误均为 10 字节；
        // 只处理前 10 字节，跳过按 atyp 计算的剩余段(仅移动 position，不再 .get())。用 allocate(10)
        // 配合 readFully 既避免分片 BufferUnderflow，又不会像原 allocate(32) 那样死等不满。
        val connectResp = ByteBuffer.allocate(10)
        // 这一步等的是 **SSH direct-tcpip 通道建立** (Socks5ProxyServer.connectToTarget 同步等),
        // 耗时天然以秒计, 用独立的 15s 预算而不是复用协商阶段的 2s/5s。
        val connectSentAt = System.currentTimeMillis()
        if (!readSocksFully(sock, connectResp, connectSentAt + SOCKS_CONNECT_REPLY_TIMEOUT_MS)) {
            val waitedMs = System.currentTimeMillis() - connectSentAt
            Log.e(TAG, "SOCKS5 CONNECT read failed (partial/EOF) after ${waitedMs}ms")
            VpnController.appLogThrottled(
                "SSH 通道建立超时 · ${target(conn)} — 等 CONNECT 应答 ${waitedMs}ms 无响应 " +
                    "(预算 ${SOCKS_CONNECT_REPLY_TIMEOUT_MS}ms; SSH 池饱和/远端握手慢)",
                level = LogLevel.WARNING,
                throttleKey = "SSH 通道建立超时",
            )
            return ForwardOutcome.FAILED
        }
        connectResp.flip()
        val repVer2 = connectResp.get().toInt() and 0xFF
        val rep = connectResp.get().toInt() and 0xFF
        connectResp.get() // RSV
        val atyp = connectResp.get().toInt() and 0xFF
        if (repVer2 != 0x05 || rep != 0x00) {
            Log.e(TAG, "SOCKS5 CONNECT failed: rep=$rep")
            // 应用内可见: rep=3 是"假 IP 映射失效"的经典现场 (下载卡 0%), 节流防 Play 重试刷屏
            val detail =
                when (rep) {
                    0x03 -> "目标映射失效(0x03), DNS 映射可能已被 LRU 回收"
                    0x05 -> "rep=5 (远端拒绝该目标 — 域名在远端可能不存在, 或目标不可达)"
                    else -> "rep=$rep"
                }
            VpnController.appLogThrottled(
                "SOCKS 连接被拒 · ${target(conn)} — $detail",
                SOCKS_FAIL_LOG_THROTTLE_MS,
                level = LogLevel.WARNING,
                throttleKey = "SOCKS 连接被拒",
            )
            return ForwardOutcome.FAILED
        }

        // 跳过 BND.ADDR + BND.PORT
        when (atyp) {
            0x01 -> connectResp.position(connectResp.position() + 4 + 2)
            0x04 -> connectResp.position(connectResp.position() + 16 + 2)
            0x03 -> {
                val domainLen = connectResp.get().toInt() and 0xFF
                connectResp.position(connectResp.position() + domainLen + 2)
            }
        }

        // 置 Established + acquire 假 IP 走唯一入口 [markEstablished] (内含与 closeTcpConnection
        // 同锁的 Closed 复查 + 就地关通道): 握手期间客户端 RST 时这里直接返回, 不会出现
        // "已移除的连接继续跑 relay"或"计数只增不减 → 假 IP 池打满 → 后续 CONNECT 全 0x03"。
        if (!markEstablished(conn, sock)) {
            // 拒绝时 markEstablished 已就地关闭通道 (连接已 Closed / 分类配额满), finally 不重复关。
            handshakeOwnsChannel = false
            return ForwardOutcome.FAILED
        }
        // 已转交 conn.socksChannel: 此后归连接所有, finally 绝不能再关。
        handshakeOwnsChannel = false
        // 握手耗时告警: SYN-ACK 是等到这里才发的, 客户端全程在 SYN_SENT 里干等。
        // 分页一次开 6-10 条连接时, 建连耗时直接叠加成"点安装无反应"。
        val handshakeMs = System.currentTimeMillis() - handshakeStartedAt
        handshakeCount.incrementAndGet()
        if (handshakeMs >= SLOW_HANDSHAKE_WARN_MS) {
            slowHandshakeCount.incrementAndGet()
            reportSlowHandshakeRate(conn)
            VpnController.appLogThrottled(
                "SOCKS 建连偏慢 · ${target(conn)} — ${handshakeMs}ms " +
                    "(SYN-ACK 延迟发送, 客户端在 SYN_SENT 等待; SSH 池饱和/远端握手慢)",
                level = LogLevel.WARNING,
                throttleKey = "SOCKS 建连偏慢",
            )
        }
        // 通道就绪 = 现在才能安全发 SYN-ACK (客户端此前只重传 SYN, 不会发应用数据)
        val synAckPacket = buildSynAckPacket(conn)
        // F3: 写失败 (TUN 队列满) 时 synAckWritten 保持 false —— 缓存的回程继续排队,
        // 由 SYN 重传补发并排空 (见 packetLoop 的 SYN 重传分支)。写失败绝不能 flush。
        if (synAckPacket != null && writeSynAck(conn, synAckPacket)) {
            // 握手期间缓存的回程数据 (banner/早到响应) 现在按序下发
            flushPendingReturn(conn)
        }
        // 握手期间缓存的上行数据 (客户端提前发来的请求) 现在送出并补 ACK
        flushPendingUpstream(conn)
        VpnController.appLogThrottled(
            "隧道通道就绪 · ${target(conn)} — " +
                "SSH+SOCKS 建连耗时 ${System.currentTimeMillis() - handshakeStartedAt}ms",
            level = LogLevel.INFO,
        )
        try {
            // 握手完成后切非阻塞: 转发失败时丢弃段 + 不回 ACK, 由浏览器 TCP 重传兜底,
            // 避免慢连接阻塞 packetLoop 全局数据通路
            sock.configureBlocking(false)
        } catch (e: ClosedChannelException) {
            // 这一支是**常态竞态**: 握手刚完成、客户端就 RST/FIN 了, socket 已被关闭 →
            // `SocketChannel.configureBlocking` 的 `ensureOpen()` 抛 `ClosedChannelException`
            // (它的 message 是 **null**, 曾经直接打成 "SOCKS 非阻塞切换失败 · host — null")。
            // 不是故障: 曾在"故障归因"里和真故障并列占地 (真机会话 1 里 4 类故障之一就是它)。
            // socket 已关闭时留在阻塞模式无害 —— 后续读写立刻抛 ClosedChannelException。
            Log.d(TAG, "configureBlocking(false) skipped for conn ${conn.id}: socket already closed")
            VpnController.appLogThrottled(
                "SOCKS 非阻塞切换跳过 · ${target(conn)} — socket 已关闭 (客户端提前断开)",
                level = LogLevel.DEBUG,
                throttleKey = "SOCKS 非阻塞切换失败",
            )
        } catch (e: IOException) {
            // 其它成因要保留 WARNING: 失败的 socket 会**留在阻塞模式**, 转发写会阻塞 packetLoop。
            Log.w(TAG, "configureBlocking(false) failed for conn ${conn.id}", e)
            VpnController.appLogThrottled(
                "SOCKS 非阻塞切换失败 · ${target(conn)} — ${e.message ?: e::class.simpleName}",
                level = LogLevel.WARNING,
                throttleKey = "SOCKS 非阻塞切换失败",
            )
        }

        if (!directRelay) {
            startRelayFromSocks(conn, connKey)
        }
        if (IS_DEBUG) Log.d(TAG, "TCP established via SOCKS5 to ${conn.dstIp}:${conn.dstPort}")
        return ForwardOutcome.ESTABLISHED
    } finally {
        if (handshakeOwnsChannel && conn.socksChannel !== sock) {
            // 取消时 finally 仍运行在已取消的上下文里: NonCancellable 保证 close 不被同一个取消打断。
            // 关闭失败不改变返回值 (与既有"尽力关闭"口径一致)。
            withContext(NonCancellable) { runCatching { sock.close() } }
        }
    }
}

/** SOCKS 建连结果: 区分"出口不可用 (可重试)" 与"目标/其它失败 (不重试)" (设计 §9.5)。 */
internal enum class ForwardOutcome {
    ESTABLISHED,

    /** 本地 SOCKS 不可用 / 协商 / 认证失败 —— 出口侧问题, SYN-ACK 未发时可换 default 重试一次。 */
    EXIT_UNAVAILABLE,

    /** CONNECT 阶段失败或其它错误 —— **不重试** (用 rep 判"出口坏了"会让 NXDOMAIN 也换出口)。 */
    FAILED,
}
