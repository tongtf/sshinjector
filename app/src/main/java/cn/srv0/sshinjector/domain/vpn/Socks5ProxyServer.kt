package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private val IS_DEBUG = Log.isLoggable("Socks5Proxy", Log.DEBUG)
private const val TIMEOUT_CHECK_INTERVAL_MS = 5000L

/** 并发连接上限: 超限的新连接立即关闭 (防同设备恶意 app 灌连接的本地 DoS)。 */
private const val MAX_CONNECTIONS = ConnectionBudget.DEFAULT_LIMIT

/** 握手期 (未进 Relaying) 空闲超时: 未认证连接 3s 即回收, 不给 10s 的资源占用窗口。 */
private const val UNAUTHENTICATED_TIMEOUT_MS = 3000L

/**
 * 握手总时长绝对上限 (从连接建立起算, 独立于 [Socks5Connection] 的 activity)。
 *
 * 只靠 activity 超时会有一个洞: 本地任意应用可以每 <3s 滴 1 字节不断刷新 lastActivity,
 * 让未认证连接无限占住一个 MAX_CONNECTIONS 名额 (本地 DoS)。这里给"握手/认证/请求"三个阶段
 * 一个与活动无关的死线; 到期回明确的 SOCKS 拒绝码再关闭。
 *
 * 不含 Connecting: 该阶段本地读已被按下 (不会再有 drip), 且 SSH direct-tcpip 建连实测可达
 * 4s+, 由 connectionTimeoutMs 的 stall 预算单独覆盖, 不能被这里提前砍掉。
 */
private const val HANDSHAKE_ABSOLUTE_TIMEOUT_MS = 10_000L

/** 连接数超限的节流日志键。 */
private const val THROTTLE_KEY_CONN_LIMIT = "本地代理连接数超限"

/** 全出口共享预算耗尽的节流日志键。 */
private const val THROTTLE_KEY_CONN_BUDGET = "本地代理连接预算已满"

/** 回程写入 TUN 超过此时长就告警: 它会把 JSch 读线程拖住 (管道 32KB→1MB 后仍是会话级风险)。 */
private const val SLOW_TUN_WRITE_WARN_MS = 300L

/** 已写 SSH 但读回 0B 持续这么久 → 打「隧道无回程」, 每条连接只打一次。 */
private const val ZERO_RETURN_WARN_MS = 5000L

/** 是否 DnsInterceptor 分配的假 IP 主机 — 判据单源在 [VpnNetwork.isFakeHost], 必须先映射回域名才能连接。 */
private fun isFakeTunnelHost(host: String): Boolean = VpnNetwork.isFakeHost(host)

/**
 * 测试观测计数器 (只读观测, 不参与任何行为决策)。
 *
 * 两个数各锁一条真实不变量:
 * - [connectingBytesRead] 必须恒为 0 —— Connecting 期间 OP_READ 已被按下, 客户端上行应留在
 *   内核接收缓冲由 TCP 反向背压, 一旦被读进连接 buffer 就再也等不到下一次读事件 (旧 bug);
 * - [relayingReads] 证明"每段上行各落在一次独立 read 上", 让分段写入的用例不再靠 sleep 赌时序。
 *
 * 不带 reset 会跨连接累计 (Socks5ProxyServer 一个实例一条会话), 用例按需清零。
 */
internal class RelayTrafficStats {
    val connectingBytesRead = AtomicLong(0)
    val relayingReads = AtomicLong(0)

    fun reset() {
        connectingBytesRead.set(0)
        relayingReads.set(0)
    }
}

// L4: 出向队列 64×32KB=2MB/连接。**实测过小**: 下行卡住时 SSH 写协程随之阻塞, 队列一满就
// 只能"丢段靠客户端重传", 表现为上行重传风暴 (实测 1 分钟 16MB 上行 / 0.4MB 下行)。128 段留足突发吸收。
private const val SSH_SEND_QUEUE_CAPACITY = 128

/**
 * loopback 接收缓冲 (本栈上行 → 本地 SOCKS)。与 TcpStateMachine 的 512KB 通告窗口配套:
 * TcpStateMachine 侧还设了同样大小的发送缓冲, 两侧一起避免 512KB 突发灌进来时成片丢段。
 */
private const val LOOPBACK_RECEIVE_BUFFER_BYTES = 512 * 1024

/**
 * 本地 SOCKS5 代理服务器 (RFC 1928)
 *
 * 接受来自 VPNService 的连接，通过 SSH 隧道转发到远程服务器
 * 支持: 仅 TCP CONNECT (processRequest 对其它命令一律拒绝; IPv4/IPv6/域名寻址)
 * 认证: 必须用户名/口令 (每次会话随机 token, 无凭据 fail-closed 拒绝)
 */
class Socks5ProxyServer
    constructor(
        private val sshChannelFactory: SshChannelFactory,
        private val dnsInterceptor: DnsInterceptor,
        private val sshIoDispatcher: SshIoDispatcher,
        /**
         * 全出口共享连接预算 (设计 §10 I-8)。null = 不限额 (测试/旧路径), 行为与改造前一致。
         * 由插件从 [ConnectionBudgetHolder] 取**当前会话**的那一个传进来 —— 每会话新建,
         * 不跨会话复用 (复用会让泄漏的 permit 永久吃掉新会话容量)。
         */
        private val budget: ConnectionBudget? = null,
        /** 资源档位 (P0): 发送队列/回程读缓冲按档位取; null = 测试/未接线, 回退原常量。 */
        private val resourceLimits: ResourceLimits? = null,
    ) {
        private var serverChannel: ServerSocketChannel? = null
        private var selector: Selector? = null
        private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private val connections = ConcurrentHashMap<Int, Socks5Connection>()
        private val connectionIdCounter = AtomicLong(0)

        /** 测试观测计数器 (见 [RelayTrafficStats]): 只观测, 不改变任何行为。 */
        internal val relayTrafficStats = RelayTrafficStats()

        // 会话累计 (多出口快照 §12.1): 关闭时把该连接的上/下行字节累加进来。
        // 用"关闭时累加"而不是"实时求和": 后者每次快照都要遍历连接, 而且长连接关闭后
        // 从快照里消失, 看不到"哪个出口干了多少活"。
        private val totalUpCounter = AtomicLong(0)
        private val totalDownCounter = AtomicLong(0)

        /** 本会话累计上行字节 (客户端 → 隧道)。 */
        val totalUpBytes: Long get() = totalUpCounter.get()

        /** 本会话累计下行字节 (隧道 → 客户端)。 */
        val totalDownBytes: Long get() = totalDownCounter.get()

        /** 当前活跃连接数 (瞬时值)。多出口软上限的唯一真相源, 不另记一份计数 (I-19)。 */
        val activeConnections: Int get() = connections.size

        /** 本会话累计接受的连接数 (含已关闭)。 */
        val totalConnections: Long get() = connectionIdCounter.get()

        /**
         * 隧道数据面诊断快照 (周期日志): 上行/下行累计字节对比可立即判断卡在哪一侧,
         * 队列峰值贴近容量 = 持续背压 (丢段重传的直接原因)。
         */
        fun diagnostics(): String {
            val list = connections.values
            return "代理 活跃 ${list.size} 连接 · 上行累计 ${list.sumOf { it.toTunnelTotal.get() }}B · " +
                "下行累计 ${list.sumOf { it.fromTunnelTotal.get() }}B · " +
                "背压触发 ${list.sumOf { it.backpressureCount.get() }} 次"
        }

        /** RFC 1929 期望凭据；由插件在 start() 前设置。null = 拒绝一切认证（fail-closed，不降级无认证）。 */
        @Volatile private var expectedAuth: Pair<String, String>? = null

        /** 测试钩子: 清零观测计数器 (见 [RelayTrafficStats]); 只观测, 不影响行为。 */
        internal fun resetRelayTrafficStats() = relayTrafficStats.reset()

        fun setExpectedAuth(
            user: String,
            password: String,
        ) {
            expectedAuth = user to password
        }

        val serverState = MutableStateFlow<ServerState>(ServerState(ServerState.Status.Stopped))
        val boundPort = MutableStateFlow<Int?>(null)

        data class ServerState(
            val status: Status = Status.Stopped,
            val port: Int? = null,
            val error: String? = null,
        ) {
            enum class Status { Stopped, Starting, Running, Stopping, Error }
        }

        /**
         * 启动 SOCKS5 服务器
         */
        suspend fun start(
            port: Int = 1080,
            bindAddress: String = "127.0.0.1",
        ): Result<Int> {
            if (serverState.value.status == ServerState.Status.Running) {
                return Result.success(boundPort.value ?: port)
            }

            serverState.value = ServerState(ServerState.Status.Starting)

            return try {
                serverChannel =
                    ServerSocketChannel.open().apply {
                        configureBlocking(false)
                        socket().reuseAddress = true
                        bind(InetSocketAddress(bindAddress, port))
                    }

                selector = Selector.open()
                serverChannel!!.register(selector!!, SelectionKey.OP_ACCEPT)

                val actualPort = serverChannel!!.socket().localPort
                boundPort.value = actualPort

                // 启动事件循环
                scope.launch { eventLoop() }

                serverState.value = ServerState(ServerState.Status.Running, actualPort)
                Result.success(actualPort)
            } catch (e: IOException) {
                serverState.value = ServerState(ServerState.Status.Error, error = e.message)
                VpnController.appLogThrottled(
                    "本地代理启动失败 · bind $bindAddress:$port — ${e.message} (端口被占用?)",
                    level = LogLevel.ERROR,
                    throttleKey = "本地代理启动失败",
                )
                stop()
                Result.failure(e)
            }
        }

        /**
         * 停止服务器
         */
        suspend fun stop() {
            serverState.value = ServerState(ServerState.Status.Stopping)

            scope.cancel()

            connections.values.forEach { it.close() }
            connections.clear()

            try {
                selector?.close()
            } catch (_: Exception) {
            }
            try {
                serverChannel?.close()
            } catch (_: Exception) {
            }

            selector = null
            serverChannel = null
            boundPort.value = null

            scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

            serverState.value = ServerState(ServerState.Status.Stopped)
        }

        private fun eventLoop() {
            var stopped = false
            while (!stopped && !Thread.interrupted() && selector?.isOpen == true) {
                try {
                    if (selector?.select(1000) != 0) {
                        val selectedKeys = selector?.selectedKeys() ?: continue
                        if (selectedKeys.isNotEmpty()) {
                            val keysCopy = selectedKeys.toTypedArray()
                            selectedKeys.clear()

                            for (key in keysCopy) {
                                if (key.isValid) {
                                    try {
                                        when {
                                            key.isAcceptable -> handleAccept(key)
                                            key.isReadable -> handleRead(key)
                                            key.isWritable -> handleWrite(key)
                                        }
                                    } catch (e: java.nio.channels.CancelledKeyException) {
                                        // 连接关闭与选中键处理的正常竞态 (key 在 select 后、处理前被 cancel)
                                        Log.d("Socks5Proxy", "cancelled key (benign)", e)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: IOException) {
                    if (selector?.isOpen == true) {
                        Log.w("Socks5Proxy", "eventLoop IO error", e)
                        VpnController.appLogThrottled(
                            "本地代理事件循环 IO 错误 — ${e.message}",
                            throttleKey = "本地代理事件循环 IO 错误",
                        )
                    } else {
                        stopped = true
                    }
                } catch (e: Exception) {
                    Log.e("Socks5Proxy", "eventLoop unexpected error", e)
                    // 单次迭代异常 (非 IO): 循环继续; 带异常类名 — message 可能为 null
                    VpnController.appLogThrottled(
                        "本地代理事件循环单次异常 — $e (循环继续)",
                        level = LogLevel.WARNING,
                        throttleKey = "本地代理事件循环单次异常",
                    )
                }
            }
        }

        // TUN 写回回调: connectionId → callback(data)
        private val pendingTunCallbacks = ConcurrentHashMap<Int, (ByteArray, Int, Int) -> Unit>()

        /**
         * 注册 TUN 写回回调，在 SYN 建立连接 (forwardSynToTunnel → 直连通道) 时调用
         */
        fun registerTunCallback(
            connectionId: Int,
            callback: (ByteArray, Int, Int) -> Unit,
        ) {
            pendingTunCallbacks[connectionId] = callback
        }

        fun removeTunCallback(connectionId: Int) {
            pendingTunCallbacks.remove(connectionId)
        }

        // 远端结束通知: connectionId → 回调, 形参 = 关闭归因 (FIN / RST / 会话掉线单独归类)。
        // 与 pendingTunCallbacks 同键 (tunCallbackKey = clientPort)。
        private val pendingTargetEofCallbacks = ConcurrentHashMap<Int, (TargetEof) -> Unit>()

        fun registerTargetEofCallback(
            connectionId: Int,
            callback: (TargetEof) -> Unit,
        ) {
            pendingTargetEofCallbacks[connectionId] = callback
        }

        fun removeTargetEofCallback(connectionId: Int) {
            pendingTargetEofCallbacks.remove(connectionId)
        }

        private fun handleAccept(key: SelectionKey) {
            val serverChannel = key.channel() as ServerSocketChannel
            // 连接上限: 监听虽在 127.0.0.1, 但 Android 各应用共享 loopback 网络命名空间,
            // 同设备任意应用都能连本端口 (认证是随机 256bit token, 暴力不可行, 但连接本身
            // 每条要 32KB buffer + selector key + 超时协程)。超限立即关闭, 防本地 DoS。
            if (connections.size >= MAX_CONNECTIONS) {
                val rejected =
                    try {
                        serverChannel.accept()
                    } catch (_: Exception) {
                        null
                    } ?: return
                try {
                    rejected.close()
                } catch (_: Exception) {
                }
                VpnController.appLogThrottled(
                    "本地代理连接数超限 · 已拒绝新连接 (上限 $MAX_CONNECTIONS)",
                    level = LogLevel.WARNING,
                    throttleKey = THROTTLE_KEY_CONN_LIMIT,
                )
                return
            }
            val clientChannel = serverChannel.accept() ?: return

            // 防御注释: 认证前连接来自任意同设备应用 (loopback 非隔离域), expectedAuth 的
            // 随机 token 是唯一防线 — 未认证连接由握手超时 (UNAUTHENTICATED_TIMEOUT_MS) 快速回收
            clientChannel.configureBlocking(false)
            // 与 TcpStateMachine 的 512KB 通告窗口配套 (见 LOOPBACK_RECEIVE_BUFFER_BYTES)。
            runCatching { clientChannel.socket().receiveBufferSize = LOOPBACK_RECEIVE_BUFFER_BYTES }
            val connectionId = connectionIdCounter.incrementAndGet()

            val clientPort =
                clientChannel.socket().remoteSocketAddress?.let {
                    (it as? java.net.InetSocketAddress)?.port
                } ?: 0

            val budgetHeld = AtomicBoolean(false)
            val connection =
                Socks5Connection(
                    id = connectionId,
                    channel = clientChannel,
                    sshChannelFactory = sshChannelFactory,
                    sshIoDispatcher = sshIoDispatcher,
                    onClosed = { upBytes, downBytes ->
                        connections.remove(connectionId.toInt())
                        removeTunCallback(clientPort)
                        removeTargetEofCallback(clientPort)
                        // 预算**恰好**在这里归还一次: close() 有 state==Closed 占位, onClosed 只会跑一次。
                        // budgetHeld 兜住"没 acquire 就关闭"的路径 (预算拒绝), 否则会凭空放大容量。
                        if (budgetHeld.compareAndSet(true, false)) budget?.release()
                        totalUpCounter.addAndGet(upBytes)
                        totalDownCounter.addAndGet(downBytes)
                    },
                    ipToDomainLookup = { dnsInterceptor.lookupDomain(it) },
                    expectedAuth = expectedAuth,
                    bufferBytes = resourceLimits?.limits?.relayBufferBytes ?: 32_768,
                    sendQueueCapacity = resourceLimits?.limits?.sshSendQueue ?: SSH_SEND_QUEUE_CAPACITY,
                    readBufferBytes = resourceLimits?.limits?.relayBufferBytes ?: 65_535,
                    relayTrafficStats = relayTrafficStats,
                )

            // 延迟查找回调: relayFromTarget 首次使用前从 pendingTunCallbacks 获取
            connection.tunCallbackKey = clientPort
            connection.pendingTunCallbacksRef = pendingTunCallbacks
            connection.pendingTargetEofCallbacksRef = pendingTargetEofCallbacks

            // I-18: acquire 必须在**构造之后** (构造异常不漏 permit)、注册/超时协程**之前**
            // (晚于 start 时连接可能已关闭, 永远不 release → 预算耗尽后全拒)。
            if (budget != null && !budget.tryAcquire()) {
                // 回明确拒绝码 0x01 (通用失败) 而不是静默 EOF: 客户端能立刻放弃而不是等超时
                connection.rejectAndClose(0x01)
                VpnController.appLogThrottled(
                    "本地代理连接预算已满 · 已拒绝新连接 (全出口共享上限 ${budget.limit})",
                    level = LogLevel.WARNING,
                    throttleKey = THROTTLE_KEY_CONN_BUDGET,
                )
                return
            }
            budgetHeld.set(true)

            try {
                connections[connectionId.toInt()] = connection

                connection.startTimeoutChecker()

                val selectionKey = clientChannel.register(selector!!, SelectionKey.OP_READ, connection)
                connection.selectionKey = selectionKey
            } catch (e: Exception) {
                // 注册失败 (对端已关掉 channel): 必须走 close() 让 onClosed 归还 permit,
                // 否则连接表与预算双泄漏, 后续新连接会被预算全拒
                Log.w("Socks5Proxy", "register connection $connectionId failed: ${e.message}")
                connection.close()
            }
        }

        private fun handleRead(key: SelectionKey) {
            if (!key.isValid) return
            val connection = key.attachment() as Socks5Connection?
            if (connection != null) {
                connection.handleRead(key)
            }
        }

        private fun handleWrite(key: SelectionKey) {
            if (!key.isValid) return
            val connection = key.attachment() as Socks5Connection?
            if (connection != null) {
                connection.handleWrite(key)
            }
        }
    }

/**
 * 单个 SOCKS5 连接处理 (状态机)
 * 通过 SSH 隧道 (TunnelChannel) 转发流量到目标服务器
 */
@Suppress("LongParameterList") // 连接级回调+工厂汇聚成一个对象, 拆分需引入 config 包装类
private class Socks5Connection(
    val id: Long,
    val channel: SocketChannel,
    private val sshChannelFactory: SshChannelFactory?,
    private val sshIoDispatcher: SshIoDispatcher,
    private val onClosed: (upBytes: Long, downBytes: Long) -> Unit,
    private val ipToDomainLookup: ((String) -> String?)? = null,
    private val expectedAuth: Pair<String, String>? = null,
    // 资源档位 (P0) 的连接级取值: 构造时定死, 会话中改档位只影响新连接
    private val bufferBytes: Int = 32_768,
    private val sendQueueCapacity: Int = SSH_SEND_QUEUE_CAPACITY,
    private val readBufferBytes: Int = 65_535,
    /** 测试观测计数器 (见 [RelayTrafficStats]): 只读, 不参与任何决策。 */
    private val relayTrafficStats: RelayTrafficStats = RelayTrafficStats(),
) {
    private val buffer = ByteBuffer.allocateDirect(bufferBytes)

    @Volatile private var state = SocksState.Handshake
    private var targetTunnel: TunnelChannel? = null
    private var remoteHost: String? = null
    private var remotePort: Int = 0
    private val pendingWrites = java.util.concurrent.ConcurrentLinkedDeque<ByteBuffer>()

    /**
     * 远端 clean EOF 后**等回程写队列排空再关** (直连 SOCKS / 本地代理路径)。
     *
     * 回程在 `callback == null` 时走 [sendReply] → [pendingWrites] 异步写; 旧实现在 EOF
     * 处直接 `close()`, 事件环还没把最后一段写出去就 cancel 了 selectionKey —— 客户端
     * 只收到半截响应。现场形态: 无 Content-Length 的响应 (读到 EOF 为止) 偶发整段丢失,
     * 有 Content-Length 时通常已写出所以更难复现 (CI 上 `ConnectivityProberTest` 偶发)。
     *
     * 客户端上行 EOF ([handleRead] 的 `read == -1`) 也走这里: 同一份队列, 同一条纪律。
     */
    @Volatile
    private var closeAfterFlush = false

    /**
     * 客户端已 EOF ([handleRead] 读到 -1), 此后不会再有上行。
     *
     * 置位后 [resumeLocalReadOps] 不再恢复 OP_READ: 对端 FIN 之后该 key 会**一直**可读
     * (EOF 是电平触发的), 任何一次恢复都会让事件环反复回调、每次读回 -1 空转, 直到连接关闭。
     */
    @Volatile
    private var clientReadEnded = false

    // 直写 channel 的互斥: eventLoop handleWrite 与 sshIoDispatcher 的 sendReplyAndClose
    // (connectToTarget 失败路径) 并发直写同一 SocketChannel 时串行化, 避免字节交错
    private val writeLock = Any()

    // eventLoop (handleAccept) 写入, sshIoDispatcher / 回程 / 超时线程读取, close() 还会置 null:
    // 必须是 @Volatile, 否则跨线程可能读到陈旧的 null/失效 key, 静默跳过 OP_READ 的暂停/恢复
    // (连接此后再也不会被读) 或漏置 OP_WRITE。使用点一律先取本地快照, 避免检查后又被 close() 清空。
    @Volatile
    internal var selectionKey: SelectionKey? = null
    internal var tunCallbackKey: Int = 0
    internal var pendingTunCallbacksRef: ConcurrentHashMap<Int, (ByteArray, Int, Int) -> Unit>? = null

    /** 远端 clean EOF 回调 (同 tunCallbackKey 键), 由 handleAccept 注入; 见 companion 的注册函数。 */
    internal var pendingTargetEofCallbacksRef: ConcurrentHashMap<Int, (TargetEof) -> Unit>? = null

    // 连接级流量计数: 故障日志里必须能回答"这个 conn 是谁、搬了多少字节" ——
    // 早期只有 conn=NN 无法定位目标与数据量 (排障时反复猜测的唯一原因)。
    private val bytesToTunnel = AtomicLong()
    private val bytesFromTunnel = AtomicLong()
    private val openedAt = System.currentTimeMillis()

    /**
     * 真正传给 `createDirectChannel` 的主机 (假 IP 已反查成域名)。
     * 故障日志一律用它而非 [remoteHost]: 后者对本栈来说几乎总是 198.18.x.x,
     * 只打假 IP 等于没说哪个域名在失败。
     */
    @Volatile
    private var resolvedRemoteHost: String? = null

    /** 已写 SSH 的时刻 (0 = 还没写过); 「隧道无回程」看门狗的起算点。 */
    @Volatile
    private var firstSshWriteAt = 0L

    /** 看门狗每条连接最多告警一次, 避免 5s 一刷。 */
    @Volatile
    private var zeroReturnWarned = false

    /** SSH 写协程累计写入字节 (客户端 → 隧道)。与 fromTunnelTotal 对比可判断"上行堵"还是"下行堵"。 */
    internal val toTunnelTotal = AtomicLong()

    /** relay 从隧道累计读回字节 (隧道 → 客户端)。 */
    internal val fromTunnelTotal = AtomicLong()

    /**
     * 背压触发次数 (出向 Channel 满 + 单槽挂起): 持续增长 = 写 SSH 的速度跟不上客户端上行,
     * 本地读已被暂停。数据未丢 (单槽 + Channel 承接), 但它是上行被卡的唯一可见证据。
     */
    internal val backpressureCount = AtomicLong()

    // 背压状态锁: 保护 interestOps 的 RMW (OP_READ 暂停/恢复可能来自写协程,
    // OP_WRITE 增删来自 eventLoop/sshIoDispatcher) —— 拆成多把锁会丢位。
    // BackpressureGate 的单槽状态与回调也跑在它下面 (竞态纪律见 BackpressureGate KDoc)。
    private val backpressureLock = Any()

    // 出向(本地 SOCKS → SSH)背压闸: eventLoop/sshIo 入队, 写协程挂起接收;
    // 满时挂连接级单槽(不丢)并经回调暂停 OP_READ, 写协程腾出空间后回填。
    private val outgoingGate =
        BackpressureGate(
            capacity = sendQueueCapacity,
            lock = backpressureLock,
            onBlocked = {
                // 必须计数: diagnostics() 的「背压触发 N 次」是上行重传风暴的唯一可见证据,
                // 不自增就永远打 0 —— 正是历史上"各丢弃计数全 0 但数据真丢了"的形态
                backpressureCount.incrementAndGet()
                suspendLocalRead()
            },
            onResumed = { resumeLocalReadOps() },
        )

    // CONNECT 请求后剩余于 buffer 的预读数据: eventLoop 在 connectToTarget 时提取,
    // onTargetConnected (sshIoDispatcher) 只读此字段, 避免 buffer 跨线程并发访问。
    @Volatile private var pendingConnectData: ByteArray? = null

    // 超时配置
    @Volatile private var lastActivity = System.currentTimeMillis()
    private val connectionTimeoutMs = 10000L // 连接建立超时 10s
    private val idleTimeoutMs = 300000L // 空闲超时 5 分钟
    private var timeoutCheckJob: kotlinx.coroutines.Job? = null

    private val scope =
        kotlinx.coroutines.CoroutineScope(
            sshIoDispatcher.dispatcher + kotlinx.coroutines.SupervisorJob(),
        )

    private enum class SocksState {
        Handshake, // 等待客户端握手
        AuthMethods, // 认证方法协商
        Request, // 等待连接请求
        Connecting, // 正在连接目标
        Relaying, // 数据中转
        Closed,
    }

    fun handleRead(ignoredKey: SelectionKey) {
        if (state == SocksState.Closed) return
        try {
            // 检查超时
            if (checkTimeout()) {
                Log.w("Socks5Proxy", "[conn=$id] handleRead: timeout, closing")
                closeOnTimeout()
                return
            }

            // 不 clear: 上次未消费的半包留在 buffer 开头, 本次 read 追加其后
            val read = channel.read(buffer)
            if (read > 0) {
                // 观测 (不改行为): 哪个状态下读到了客户端上行。Connecting 期读到 = 旧 bug 的
                // 入口 (这批字节会留在 buffer 里等一次不会到来的 OP_READ); Relaying 期次数
                // 让"分段写入各落在一次独立 read"可断言。
                when (state) {
                    SocksState.Connecting -> relayTrafficStats.connectingBytesRead.addAndGet(read.toLong())
                    SocksState.Relaying -> relayTrafficStats.relayingReads.incrementAndGet()
                    else -> Unit
                }
            }

            if (read == -1) {
                if (IS_DEBUG) Log.d("Socks5Proxy", "[conn=$id] handleRead: EOF (state=$state)")
                // 客户端不再发上行 (FIN 半关闭或整条 socket 已关)。Relaying 期不能直接 close():
                // 回程在 callback == null 时走 pendingWrites 异步写, close() 会 cancel selectionKey,
                // 把队列里还没写出的响应丢给事件环 —— 与远端 clean EOF 是同一个坑, 这里必须同样
                // 先排空再关 (队列为空时 closeWhenReturnFlushed() 等价于立即 close, 所以生产客户端
                // TcpStateMachine 整条关闭 loopback socket 的那条路行为不变)。
                // 注意: 本栈不等待"目标之后才产生的回程" —— 生产客户端 EOF 时浏览器侧连接已被
                // TcpStateMachine 拆掉, 再等只会白占一条 sshIoDispatcher 线程 + SSH 通道到空闲超时。
                if (state == SocksState.Relaying) {
                    clientReadEnded = true
                    // EOF 是电平触发的: 先摘掉 OP_READ, 否则事件环会立刻再次报告可读并反复空转
                    suspendLocalRead()
                    closeWhenReturnFlushed()
                } else {
                    close()
                }
                return
            }

            buffer.flip()
            lastActivity = System.currentTimeMillis()

            // 循环处理 buffer 中所有可用数据; 各 process 返回 false = 半包等待续传/已关闭, 停止空转
            var keepProcessing = true
            while (keepProcessing && buffer.hasRemaining() && state != SocksState.Closed) {
                if (IS_DEBUG) {
                    Log.d(
                        "Socks5Proxy",
                        "[conn=$id] loop state=$state remaining=${buffer.remaining()}",
                    )
                }
                when (state) {
                    SocksState.Handshake -> keepProcessing = processHandshake()
                    SocksState.AuthMethods -> keepProcessing = processAuthMethods()
                    SocksState.Request -> keepProcessing = processRequest()
                    SocksState.Connecting -> keepProcessing = false
                    SocksState.Relaying -> {
                        enqueueToSsh()
                        keepProcessing = false
                    }
                    SocksState.Closed -> keepProcessing = false
                }
            }
            // 半包保留: 未消费字节移到 buffer 开头等待下次 read;全消费 (pos==limit) 则整体重置。
            // 禁止在 enqueueToSsh/connectToTarget 的 get()/clear() 之后无脑 compact:
            // clear() 后是 (pos=0, limit=capacity), compact 会把 pos 推到 capacity → 下次 read
            // 零容量返回 0, flip() 暴露整段陈旧字节 → 事件循环空转 + 把垃圾灌进远端隧道。
            if (state != SocksState.Closed) {
                if (buffer.position() == buffer.limit()) buffer.clear() else buffer.compact()
            }
        } catch (e: Exception) {
            Log.e("Socks5Proxy", "[conn=$id] handleRead exception: ${e.message}", e)
            val up = bytesToTunnel.get()
            val down = bytesFromTunnel.get()
            val ageSec = (System.currentTimeMillis() - openedAt) / 1000
            VpnController.appLogThrottled(
                "本地代理读取异常 · conn=$id → ${remoteHost ?: "-"}:$remotePort — ${e.message} " +
                    "(上行 ${up}B / 下行 ${down}B / ${ageSec}s)",
                level = LogLevel.DEBUG,
                throttleKey = "本地代理读取异常",
            )
            close()
        }
    }

    fun handleWrite(key: SelectionKey) {
        var buf = pendingWrites.peek()
        while (buf != null) {
            if (buf.hasRemaining()) {
                try {
                    val written = synchronized(writeLock) { channel.write(buf) }
                    bytesFromTunnel.addAndGet(written.toLong())
                    lastActivity = System.currentTimeMillis()
                    if (buf.hasRemaining()) {
                        // Buffer partially written, re-add to front (keeps order)
                        pendingWrites.poll()
                        pendingWrites.addFirst(buf)
                    } else {
                        pendingWrites.poll()
                    }
                    // 写满一个 buffer 后继续尝试下一个, 直到 write 返回 0 或队列空
                    if (written == 0) {
                        break
                    }
                } catch (e: Exception) {
                    close()
                    return
                }
            } else {
                // 丢弃队列里残留的空 buffer, 继续处理下一个
                pendingWrites.poll()
            }
            buf = pendingWrites.peek()
        }
        // 远端 clean EOF 的延迟关闭: 队列已排空才真正 close(), 否则最后一段回程会被丢弃。
        // 判空与关闭都在事件环线程, 与 closeWhenReturnFlushed 的"置标志后判空"互为兜底。
        if (closeAfterFlush && pendingWrites.isEmpty()) {
            close()
            return
        }

        // If queue is empty, remove OP_WRITE
        //
        // P1-9: 判空与清位必须在**同一临界区**。sendReply (sshIo/回程线程) 是"先 add 再置位",
        // 若这里在锁外读到空、随后 sendReply 完成 add+置位, 紧接着的清位就把它的 OP_WRITE 抹掉 ——
        // 那条应答永远躺在 pendingWrites 里没人写, 客户端只会看到连接悬挂 (最容易误判成
        // "远端不回话"的一类)。锁内再判空即可: 队列此刻为空 = 之后所有 add 的置位都在释放锁之后。
        // 注意 add/poll/write 仍在锁外 (锁内不做 IO, 也不拉长临界区)。
        try {
            synchronized(backpressureLock) {
                if (pendingWrites.isEmpty() && key.isValid) {
                    // 与 sendReply 的置位共用 backpressureLock, 避免 RMW 丢失 interestOps 位
                    key.interestOps(key.interestOps() and SelectionKey.OP_WRITE.inv())
                }
            }
        } catch (e: java.nio.channels.CancelledKeyException) {
            close()
        }
    }

    /** @return true 可继续处理; false = 半包待续传或已关闭。整条记录齐备前不消费任何字节。 */
    private fun processHandshake(): Boolean {
        // SOCKS5 握手: VER(1) NMETHODS(1) METHODS(*)
        if (buffer.remaining() < 2) return false

        val pos = buffer.position()
        val ver = buffer.get(pos).toInt() and 0xFF
        if (ver != 0x05) {
            close()
            return false
        }
        val nMethods = buffer.get(pos + 1).toInt() and 0xFF
        if (buffer.remaining() < 2 + nMethods) return false

        val methods = ByteArray(nMethods)
        buffer.position(pos + 2)
        buffer.get(methods)

        // 仅接受用户名/密码认证 (RFC 1929, 0x02); 无凭据或客户端不支持一律拒绝, 不留无认证口子
        val auth = expectedAuth
        if (auth == null || methods.none { (it.toInt() and 0xFF) == 0x02 }) {
            sendReplyAndClose(byteArrayOf(0x05, 0xFF.toByte()))
            return false
        }

        sendReply(byteArrayOf(0x05, 0x02))
        state = SocksState.AuthMethods
        return true
    }

    /** @return true 可继续处理; false = 半包待续传或已关闭。 */
    private fun processAuthMethods(): Boolean {
        // RFC 1929: VER(1) ULEN(1) USER(ULEN) PLEN(1) PASS(PLEN)
        if (buffer.remaining() < 2) return false

        val pos = buffer.position()
        val ver = buffer.get(pos).toInt() and 0xFF
        val userLen = buffer.get(pos + 1).toInt() and 0xFF
        if (ver != 0x01 || userLen == 0) {
            sendReplyAndClose(byteArrayOf(0x01, 0x01))
            return false
        }
        // RFC 1929 报文 = VER + ULEN + USER + PLEN + PASS = 3 + userLen + passLen
        if (buffer.remaining() < 3 + userLen) return false
        val passLen = buffer.get(pos + 2 + userLen).toInt() and 0xFF
        if (buffer.remaining() < 3 + userLen + passLen) return false

        buffer.position(pos + 2)
        val user = ByteArray(userLen)
        buffer.get(user)
        buffer.get() // PLEN
        val pass = ByteArray(passLen)
        buffer.get(pass)

        val auth = expectedAuth
        val ok =
            auth != null &&
                MessageDigest.isEqual(auth.first.toByteArray(Charsets.UTF_8), user) &&
                MessageDigest.isEqual(auth.second.toByteArray(Charsets.UTF_8), pass)
        if (IS_DEBUG) {
            // 不打印期望凭据的任何部分 (含用户名 token) — debug 门也挡不住现场截屏/日志外流
            Log.d(
                "Socks5Proxy",
                "[conn=$id] auth: userLen=$userLen passLen=$passLen ok=$ok",
            )
        }
        if (!ok) {
            sendReplyAndClose(byteArrayOf(0x01, 0x01))
            return false
        }

        sendReply(byteArrayOf(0x01, 0x00))
        state = SocksState.Request
        return true
    }

    /** @return true 可继续处理; false = 半包待续传或已关闭。 */
    private fun processRequest(): Boolean {
        // SOCKS5 请求: VER(1) CMD(1) RSV(1) ATYP(1) DST.ADDR(*) DST.PORT(2) — 齐备前不消费
        if (buffer.remaining() < 4) return false

        val pos = buffer.position()
        val cmd = buffer.get(pos + 1).toInt() and 0xFF
        val atyp = buffer.get(pos + 3).toInt() and 0xFF

        if (cmd != 0x01) {
            // 仅支持 CONNECT; UDP ASSOCIATE 与其他命令立即拒绝 (本地代理仅转发 TCP)
            sendReplyAndClose(byteArrayOf(0x05, 0x07, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
            return false
        }

        // 按 ATYP 计算地址+端口段最小长度
        val addrLen =
            when (atyp) {
                0x01 -> 6 // IPv4 + Port
                0x04 -> 18 // IPv6 + Port
                0x03 -> {
                    if (buffer.remaining() < 5) return false // 差 1 字节拿不到域名长度
                    3 + (buffer.get(pos + 4).toInt() and 0xFF) // len 字节 + 域名 + Port
                }
                else -> {
                    sendReplyAndClose(byteArrayOf(0x05, 0x08, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
                    return false
                }
            }
        if (buffer.remaining() < 4 + addrLen) return false
        buffer.position(pos + 4) // 头部已齐, 交给 parse* 消费地址段

        val (host, port) =
            when (atyp) {
                0x01 -> parseIpv4()
                0x03 -> parseDomain()
                else -> parseIpv6()
            }
        remoteHost = host
        remotePort = port

        // 异步连接目标 (通过 SSH 隧道)
        state = SocksState.Connecting
        // Connecting 期间必须把本地 OP_READ 按下, 让客户端的上行留在内核接收缓冲里
        // (由 TCP 反向背压), 而不是读进 buffer: handleRead 的 Connecting 分支不消费数据,
        // 读进来只能躺在 buffer 里等**下一次** OP_READ 事件, 而内核缓冲已被读空时不会有
        // 下一次 → 单请求场景 (HTTP 探测 / 一次性 GET / 发完 ClientHello 就等的客户端)
        // 永久卡到超时 (老实现: 偶发 4s 超时的探测失败 / 回程拿不到)。
        // 状态翻 Relaying 时由 onTargetConnected 放开。
        suspendLocalRead()
        connectToTarget()
        return true
    }

    private fun parseIpv4(): Pair<String, Int> {
        val bytes = ByteArray(4)
        buffer.get(bytes)
        val port = readPort()
        return java.net.InetAddress
            .getByAddress(bytes)
            .hostAddress!! to port
    }

    private fun parseIpv6(): Pair<String, Int> {
        val bytes = ByteArray(16)
        buffer.get(bytes)
        val port = readPort()
        return java.net.InetAddress
            .getByAddress(bytes)
            .hostAddress!! to port
    }

    private fun parseDomain(): Pair<String, Int> {
        val len = buffer.get().toInt() and 0xFF
        val bytes = ByteArray(len)
        buffer.get(bytes)
        val port = readPort()
        return String(bytes) to port
    }

    private fun readPort(): Int {
        val b1 = buffer.get().toInt() and 0xFF
        val b2 = buffer.get().toInt() and 0xFF
        return (b1 shl 8) or b2
    }

    /**
     * 通过 SSH 隧道连接目标服务器
     * 使用 SshChannelFactory 创建 TunnelChannel (ChannelDirectTCPIP)
     */
    private fun connectToTarget() {
        val factory = sshChannelFactory
        var host = remoteHost
        val port = remotePort

        if (IS_DEBUG) Log.d("Socks5Proxy", "connectToTarget: $host:$port, factory=${factory != null}")

        if (factory == null || host == null) {
            Log.e("Socks5Proxy", "connectToTarget failed: factory=$factory host=$host")
            VpnController.appLogThrottled(
                "本地代理配置错误 · 无 SSH 通道工厂 (host=$host)",
                level = LogLevel.WARNING,
                throttleKey = "本地代理配置错误",
            )
            sendErrorReplyAndClose(0x05)
            return
        }

        // 线程池满载时直接拒绝: 避免 CallerRunsPolicy 将阻塞的 SSH 连接操作
        // 回执到 eventLoop 线程, 冻结整个 SOCKS5 代理 (128+ 并发时可能触发)
        if (sshIoDispatcher.isSaturated()) {
            Log.w("Socks5Proxy", "connectToTarget rejected: ssh-io pool saturated ($host:$port)")
            VpnController.appLogThrottled(
                "连接被拒 · SSH IO 线程池已饱和 ($host:$port)",
                level = LogLevel.WARNING,
                throttleKey = "连接被拒 · SSH IO 线程池已饱和",
            )
            sendErrorReplyAndClose(0x05)
            return
        }

        // 解析假 IP 为真实域名 (198.18.0.0/15 或 fd00::/8)
        val resolvedHost: String
        if (isFakeTunnelHost(host)) {
            val mapped = ipToDomainLookup?.invoke(host)
            if (mapped == null || mapped == host) {
                // 假 IP 无映射 (映射被逐出/VPN 进程重启): 把 198.18.x.x 当真实主机发给远端
                // 会黑洞超时再重试, 永远"连接中" — 秒拒让客户端立刻重查 DNS 拿新映射
                Log.w(
                    "Socks5Proxy",
                    "connectToTarget: fake IP has no domain mapping, reject fast: $host:$port",
                )
                VpnController.appLogThrottled(
                    "假 IP 映射失效 · $host:$port 无域名映射, 已秒拒 (请重试让 DNS 重新分配)",
                    level = LogLevel.WARNING,
                    throttleKey = "假 IP 映射失效",
                )
                sendErrorReplyAndClose(0x03)
                return
            }
            resolvedHost = mapped
        } else {
            resolvedHost = host
        }
        resolvedRemoteHost = resolvedHost

        if (resolvedHost != host && IS_DEBUG) {
            Log.d("Socks5Proxy", "Resolved fake IP $host to domain $resolvedHost")
        }

        // 提取 CONNECT 请求后预读的剩余数据 (当前在 eventLoop 线程, buffer 独占)。
        // onTargetConnected 在 sshIoDispatcher 线程只读此字段, 避免共享 buffer 跨线程并发。
        if (buffer.hasRemaining()) {
            val remaining = buffer.remaining()
            val data = ByteArray(remaining)
            buffer.get(data)
            // get() 已把 pos 推到 limit (全消费), 由 handleRead 尾部统一 clear 重置;
            // 这里再 clear() 会把状态置为 (0, capacity), 尾部 compact 将毒化 buffer。
            pendingConnectData = data
        }

        scope.launch {
            // 通道必须提到 try 外: createDirectChannel 成功但 connect/登记抛异常时, targetTunnel
            // 还是 null, close() 收不到它 —— 泄漏在 JSch 静态 Channel.pool 里并冻结会话读线程。
            var openedTunnel: TunnelChannel? = null
            try {
                val tunnel = factory.createDirectChannel(resolvedHost, port)
                openedTunnel = tunnel
                if (tunnel == null) {
                    // 只留 logcat: `createDirectChannel` 自己已经打了**信息更全**的那条
                    // (ERROR「SSH 通道打开失败 · … 试了 N/N · 末次耗时 · 在途通道 · pool 快照」
                    // 或 INFO「远端不解析该目标」)。这里再打一条等于把同一个失败算两类故障,
                    // 还会在假 IP 模式下把 NXDOMAIN 噪声翻倍。
                    Log.d("Socks5Proxy", "connectToTarget: createDirectChannel returned null for $host:$port")
                    sendErrorReplyAndClose(0x05)
                    return@launch
                }

                val connected = tunnel.connect(5000)
                if (!connected) {
                    Log.e(
                        "Socks5Proxy",
                        "connectToTarget failed: tunnel.connect returned false for $host:$port",
                    )
                    VpnController.appLogThrottled(
                        "SSH 通道连接失败 · $resolvedHost:$port — connect 超时/返回 false",
                        level = LogLevel.ERROR,
                        throttleKey = "SSH 通道连接失败",
                    )
                    tunnel.disconnect()
                    sendErrorReplyAndClose(0x05)
                    return@launch
                }

                if (IS_DEBUG) Log.d("Socks5Proxy", "connectToTarget success: $host:$port")
                // close() 可能在这 5s 的阻塞 connect() 里整个跑完: scope.cancel() 打不断非挂起点,
                // 而此刻 targetTunnel 还是 null, close() 的 targetTunnel?.disconnect() 会空过 ——
                // 这条通道从此无人 disconnect, 挂在 JSch 静态 Channel.pool 里泄漏, 且它会持续
                // 灌 1MB 输入管道把整条 SSH 会话的读线程冻结 (见 MAX_INPUT_BUFFER_SIZE 注释)。
                // 与 close() 同持连接锁登记: 抢在它前面写入, close() 就能看到并负责断开;
                // 它先跑完则这里必读到 Closed, 自己断开。两条路都有人收尾。
                val closedWhileConnecting =
                    synchronized(this@Socks5Connection) {
                        if (state == SocksState.Closed) {
                            true
                        } else {
                            targetTunnel = tunnel
                            false
                        }
                    }
                if (closedWhileConnecting) {
                    Log.w(
                        "Socks5Proxy",
                        "connectToTarget: connection closed during tunnel.connect, discarding channel $host:$port",
                    )
                    tunnel.disconnect()
                    return@launch
                }
                onTargetConnected()
            } catch (e: Exception) {
                Log.e("Socks5Proxy", "connectToTarget exception: $host:$port", e)
                VpnController.appLogThrottled(
                    "SSH 通道连接异常 · $host:$port — ${e.message}",
                    level = LogLevel.ERROR,
                    throttleKey = "SSH 通道连接异常",
                )
                // 异常路径释放已建通道; 已登记给 targetTunnel 的由 close() 负责 (disconnect 非幂等,
                // 不能重复触发 onClose 的 activeChannels 递减)
                runCatching {
                    if (targetTunnel !== openedTunnel) openedTunnel?.disconnect()
                }
                sendErrorReplyAndClose(0x05)
            }
        }
    }

    private fun onTargetConnected() {
        // 顺序要紧: 先把状态推过 Connecting 并放开本地读, 再发成功应答。
        // 应答一写出客户端就立刻发上行数据; 若那一刻 eventLoop 看到的 state 还是 Connecting,
        // 数据只会被留在 buffer 里等下一次 OP_READ 事件 —— 而内核缓冲已空就不会再有事件,
        // 这批数据永远发不出去 (单请求场景 = 永久卡死; 老实现 sendReply 在前, 正好把这个
        // 窗口敞开, 实测在 CI 慢 runner 上偶发探测/一次性请求 4s 超时)。
        state = SocksState.Relaying
        lastActivity = System.currentTimeMillis()
        // 放开 Connecting 期间按下的 OP_READ; 此刻闸必然为空 (Connecting 期间没有任何
        // 入队路径可达 outgoingGate), 所以无条件放开是安全的。
        resumeLocalReadOps()

        // 发送成功响应
        val reply = buildSuccessReply()
        sendReply(reply)

        // 启动反向中继线程: SSH Tunnel → SOCKS5 Client
        startRelayFromTarget()

        // 启动出向写协程: Channel → SSH
        startSshWriteLoop()

        // 启动超时检查
        startTimeoutChecker()

        // 继续处理 CONNECT 请求后预读的剩余数据 (来自 eventLoop 提取的 pendingConnectData,
        // 不直接访问共享 buffer, 避免与 handleRead 并发)
        val pending = pendingConnectData
        if (pending != null) {
            pendingConnectData = null
            enqueuePreconnectedData(pending)
        }
    }

    /**
     * 启动反向中继: 从 SSH 隧道读取数据写回 SOCKS5 客户端。
     * 跑在 sshIoDispatcher (动态池), 每个活跃连接占 1 个专用线程而非共享 Dispatchers.IO;
     * 连接级 64KB buffer 全程复用, 回调以 (data, offset, len) 零拷贝传递。
     */
    private fun startRelayFromTarget() {
        val tunnel = targetTunnel ?: return
        val input = tunnel.inputStream ?: return

        scope.launch(sshIoDispatcher.dispatcher) {
            val readBuffer = ByteBuffer.allocate(readBufferBytes)
            // 延迟查找回调: pendingTunCallbacks 由 TcpStateMachine.registerTunCallback 预先登记,
            // 连接对象先于回调创建 (SYN 处理阶段), 因此不能在构造时解析
            val callback = pendingTunCallbacksRef?.get(tunCallbackKey)
            if (IS_DEBUG) {
                Log.d(
                    "Socks5Proxy",
                    "[conn=$id] relayFromTarget started, callbackKey=$tunCallbackKey " +
                        "callback=${if (callback != null) "set" else "MISSING"}",
                )
            }
            try {
                while (tunnel.isConnected && state == SocksState.Relaying) {
                    readBuffer.clear()
                    val readStart = System.nanoTime()
                    val read = input.read(readBuffer.array())
                    val readWaitMs = (System.nanoTime() - readStart) / 1000000
                    if (read == -1) {
                        Log.w("Socks5Proxy", "[conn=$id] relayFromTarget: EOF from tunnel")
                        reportEmptyChannelCloseIfNeeded(tunnel)
                        // remove-and-invoke: 与 close() 的 remove 竞争时也只触发一次
                        // (CHM.remove 原子, 谁拿到非 null 谁负责上报)。
                        // 必须先于 close(): close() 走 onClosed 会清掉这条回调。
                        //
                        // 归因 (不要折叠成布尔值):
                        // - 已不是 Relaying → close() 先置了 Closed 并断开管道把我们唤醒 → 本栈主动关闭;
                        // - 会话已断 (`transportAlive=false`) → EOF 是会话掉线造成的, 不是远端收尾;
                        // - 其余 → 真·远端 clean EOF (只有这一种发 FIN)。
                        // 误报 REMOTE_CLEAN 会把截断的下载伪装成正常结束, 误报 SESSION_LOST 只是多一个
                        // RST + 计数 (客户端本来也收不到数据了), 所以判定顺序先取保守侧。
                        val eof =
                            when {
                                state != SocksState.Relaying -> TargetEof.LOCAL_ABORT
                                !tunnel.transportAlive -> TargetEof.SESSION_LOST
                                else -> TargetEof.REMOTE_CLEAN
                            }
                        pendingTargetEofCallbacksRef?.remove(tunCallbackKey)?.invoke(eof)
                        // 直连 SOCKS 路径的回程是 pendingWrites 异步写: 远端 clean EOF 后
                        // 必须等队列排空再 close(), 否则最后一段会被事件环 cancel 丢掉。
                        // TUN 直通回调路径不经过队列 (队列空), 这里等价于立即关闭。
                        this@Socks5Connection.closeWhenReturnFlushed()
                        break
                    }
                    if (read > 0) {
                        lastActivity = System.currentTimeMillis()
                        // 必须在 callback **之前**计数: callback 走 writeTcpPayloadToTun →
                        // TunSink.writeBlocking (队列满时会阻塞); 之后再计数会把"SSH 其实读到了"
                        // 的字节藏起来, 零回程诊断就把"回程堵在 TUN 写"误判成"远端没回话"。
                        fromTunnelTotal.addAndGet(read.toLong())
                        if (IS_DEBUG) {
                            Log.d(
                                "Socks5Proxy",
                                "[conn=$id] relayFromTarget: received ${read}B wait=${readWaitMs}ms " +
                                    "callback=${callback != null}",
                            )
                        }
                        val cbStartNs = System.nanoTime()
                        callback?.invoke(readBuffer.array(), 0, read)
                        val cbMs = (System.nanoTime() - cbStartNs) / 1_000_000
                        if (cbMs >= SLOW_TUN_WRITE_WARN_MS) {
                            // 这一步卡住 = 本连接停止排空 JSch 管道 = 该 SSH 会话读线程被拖住
                            // = 同会话所有通道一起收不到数据 (见 MAX_INPUT_BUFFER_SIZE 注释)
                            VpnController.appLogThrottled(
                                "回程写入 TUN 阻塞 · ${targetForLog()}:$remotePort — ${read}B 耗时 $cbMs ms " +
                                    "(会话 ${tunnel.sessionId}) 回程协程停摆会拖死 JSch 读线程, 同会话其它通道一起断流",
                                level = LogLevel.WARNING,
                                throttleKey = "回程写入 TUN 阻塞",
                            )
                        }
                        if (callback == null) {
                            // 快照后入队: wrap 是共享 readBuffer.array() 的视图, 异步写出前下轮 read 会覆写它
                            sendReply(readBuffer.array().copyOf(read))
                        }
                    }
                }
                // 会话在两次迭代之间掉线时 while 条件直接为 false 退出 —— 既没有 read==-1
                // 也没有异常, 若不管这条连接会一直挂到 300s 超时 (且不发 FIN/RST)。
                // remove-and-invoke 保证与 EOF/close 路径恰好一次。
                if (state == SocksState.Relaying) {
                    reportEmptyChannelCloseIfNeeded(tunnel)
                    val eof = if (tunnel.transportAlive) TargetEof.LOCAL_ABORT else TargetEof.SESSION_LOST
                    pendingTargetEofCallbacksRef?.remove(tunCallbackKey)?.invoke(eof)
                    this@Socks5Connection.closeWhenReturnFlushed()
                }
            } catch (e: Exception) {
                Log.e("Socks5Connection", "[conn=$id] relayFromTarget error: ${e.message}", e)
                VpnController.appLogThrottled(
                    "回程读取异常 · SSH → 浏览器 $remoteHost:$remotePort — ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "回程读取异常",
                )
                // 回程异常 = 隧道已坏, 不关闭则客户端永远等不到 EOF;
                // 必须上报 (不报的话 directRelay 主路径下 TcpStateMachine 完全收不到通知,
                // 纯下行连接会挂到 300s 陈旧清理才被 RST)。会话已断 → 归 SESSION_LOST,
                // 否则是本通道级异常 (LOCAL_ABORT), 两者都发 RST。
                val eof = if (tunnel.transportAlive) TargetEof.LOCAL_ABORT else TargetEof.SESSION_LOST
                pendingTargetEofCallbacksRef?.remove(tunCallbackKey)?.invoke(eof)
                this@Socks5Connection.close()
            } finally {
                if (IS_DEBUG) Log.d("Socks5Connection", "[conn=$id] relayFromTarget coroutine exiting")
            }
        }
    }

    private fun buildSuccessReply(): ByteArray {
        // 简化: 返回 0.0.0.0:0 作为绑定地址
        return byteArrayOf(
            // VER REP RSV ATYP(IPv4)
            0x05,
            0x00,
            0x00,
            0x01,
            // BND.ADDR (0.0.0.0)
            0x00,
            0x00,
            0x00,
            0x00,
            // BND.PORT (0)
            0x00,
            0x00,
        )
    }

    /**
     * 最终拒绝回复 + 关闭: 必须同步写出 — 走 sendReply 排队再紧跟 close(), pendingWrites
     * 会被丢弃, 客户端只看到 EOF 而收不到明确拒绝码 (0x03 假 IP 无映射等诊断依赖该码)。
     */
    private fun sendErrorReplyAndClose(rep: Int) {
        val reply = byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        sendReplyAndClose(reply)
    }

    /**
     * 建连前就被拒绝 (例如全出口连接预算已满): 同步回拒绝码后关闭。
     *
     * 与 [sendErrorReplyAndClose] 同一条写路径 (writeLock 直写), 客户端能立刻拿到 0x01 放弃,
     * 而不是对着半开的 socket 等到自己的超时。
     */
    internal fun rejectAndClose(rep: Int) {
        sendErrorReplyAndClose(rep)
    }

    private fun sendReply(reply: ByteArray) {
        sendReply(reply, 0, reply.size)
    }

    /**
     * 最终拒绝回复 + 关闭: 必须同步写出 — 走 sendReply 排队的话, 紧接着的 close() 会
     * cancel selectionKey, pendingWrites 被丢弃, 客户端只看到 EOF 收不到拒绝码。
     * writeLock 与 eventLoop 的 handleWrite 直写串行化, 因此 connectToTarget 的
     * sshIoDispatcher 失败路径也可安全调用; 回复 ≤10B, loopback 上单次 write 基本写完,
     * 循环只兜底极小概率的部分写。
     */
    private fun sendReplyAndClose(reply: ByteArray) {
        val buf = ByteBuffer.wrap(reply)
        try {
            synchronized(writeLock) {
                var attempts = 0
                while (buf.hasRemaining() && attempts < 16) {
                    if (channel.write(buf) <= 0) break
                    attempts++
                }
            }
        } catch (e: Exception) {
            // 静默 close 会让客户端只看到连接被重置却无从归因 —— 应答写失败必须留痕
            VpnController.appLogThrottled(
                "本地代理应答写失败 · ${targetForLog()}:$remotePort — ${e.message} (客户端看到连接被重置)",
                level = LogLevel.WARNING,
                throttleKey = "本地代理应答写失败",
            )
        }
        close()
    }

    private fun sendReply(
        data: ByteArray,
        offset: Int,
        length: Int,
    ) {
        // 本地快照: selectionKey 可能被 close() 并发置 null, 反复读字段会在 check 与 use
        // 之间变化 (stale/null → 静默走直写分支, 错过 OP_WRITE 置位 = 应答永远不写出)。
        val sk = selectionKey
        try {
            if (sk != null && sk.isValid) {
                // Queue the reply for writing
                pendingWrites.add(ByteBuffer.wrap(data, offset, length))
                // 与 handleWrite (eventLoop) 并发修改 interestOps, 加锁避免 RMW 丢失位
                synchronized(backpressureLock) {
                    sk.interestOps(sk.interestOps() or SelectionKey.OP_WRITE)
                }
                // 唤醒阻塞中的 selector, 避免跨线程 interestOps 修改后写入延迟
                try {
                    sk.selector().wakeup()
                } catch (e: Exception) {
                    VpnController.appLogThrottled(
                        "本地代理唤醒失败 · ${targetForLog()} — ${e.message}",
                        level = LogLevel.WARNING,
                        throttleKey = "本地代理唤醒失败",
                    )
                }
            } else {
                synchronized(writeLock) {
                    channel.write(ByteBuffer.wrap(data, offset, length))
                }
            }
        } catch (e: Exception) {
            VpnController.appLogThrottled(
                "本地代理应答写失败 · ${targetForLog()}:$remotePort — ${e.message} (客户端看到连接被重置)",
                level = LogLevel.WARNING,
                throttleKey = "本地代理应答写失败",
            )
            close()
        }
    }

    /**
     * 请求关闭, 但先把 [pendingWrites] 里的回程写完。
     *
     * 两个调用点: 远端 clean EOF (`relayFromTarget` 读到 -1) 与客户端上行 EOF
     * ([handleRead] 读到 -1) —— 两者都可能在队列里还压着写给客户端的字节。
     *
     * 调用序: 置 [closeAfterFlush] **先于**判空 —— 这样事件环只有两种收尾方式:
     * ① 它先排空并看到标志 (关), ② 我们看到空队列 (关); 两者交叉也只会关一次
     * ([close] 幂等)。判空若在置标志之前, 事件环可能"排空 → 读标志 false → 清 OP_WRITE"
     * 之后我们再置标志并读到空, 仍然会由我们关, 所以其实也安全 —— 但先置标志让
     * "事件环排空即关"这条路径覆盖更长, 减少一次线程切换。
     */
    private fun closeWhenReturnFlushed() {
        closeAfterFlush = true
        if (pendingWrites.isEmpty()) {
            close()
        } else {
            // sendReply 已置 OP_WRITE; 再 wakeup 一次防止它刚好在 selector 阻塞前被清位
            try {
                selectionKey?.selector()?.wakeup()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 转发数据到 SSH 隧道 (SOCKS5 Client → SSH Tunnel)
     * 仅在 eventLoop 线程调用 (handleRead 的 Relaying 分支)。
     */
    private fun enqueueToSsh() {
        // 本函数只从 handleRead 的 Relaying 分支进来, 所以这里只可能是 close() 把状态推成了
        // Closed。保持"不消费"让 handleRead 尾部 compact 把字节留在 buffer 里, 而不是静默
        // 丢弃 —— 静默丢正是"各丢弃计数全 0 但数据真丢了"的形态。
        if (state != SocksState.Relaying) return
        if (!buffer.hasRemaining()) {
            return
        }
        val remaining = buffer.remaining()
        val data = ByteArray(remaining)
        buffer.get(data)
        // get() 已全消费 (pos==limit); 不 clear(), 由 handleRead 尾部按 (pos==limit) 统一重置。
        enqueueData(data)
    }

    /**
     * 将预读数据写入出向 Channel, 不触碰共享 buffer。
     * 仅在 sshIoDispatcher 线程调用 (onTargetConnected)。
     */
    private fun enqueuePreconnectedData(data: ByteArray) {
        if (state != SocksState.Relaying) return
        enqueueData(data)
    }

    /**
     * 出向入队统一入口: 入闸 (双检 trySend, 满则锁内挂单槽 + 暂停 OP_READ),
     * 成功/挂槽都算"已接受"。
     */
    private fun enqueueData(data: ByteArray) {
        outgoingGate.enqueue(data)
        lastActivity = System.currentTimeMillis()
        bytesToTunnel.addAndGet(data.size.toLong())
    }

    /**
     * 出向写协程: 挂起接收 Channel 数据并写 SSH。
     * for 循环在无数据时挂起(不占线程), 阻塞 IO 跑在 Dispatchers.IO。
     */
    private fun startSshWriteLoop() {
        val tunnel = targetTunnel ?: return
        val output = tunnel.outputStream ?: return

        scope.launch {
            for (data in outgoingGate.outgoing) {
                try {
                    output.write(data)
                    // JSch SSH channel 需要 flush 才能真正发送数据包
                    output.flush()
                    toTunnelTotal.addAndGet(data.size.toLong())
                    if (firstSshWriteAt == 0L) firstSshWriteAt = System.currentTimeMillis()
                    outgoingGate.resumeIfSpace()
                } catch (e: Exception) {
                    if (state != SocksState.Closed) {
                        Log.e("Socks5Proxy", "[conn=$id] ssh write error: ${e.message}", e)
                        VpnController.appLogThrottled(
                            "SSH 写入失败 · 浏览器 → SSH $remoteHost:$remotePort — ${e.message}",
                            level = LogLevel.ERROR,
                            throttleKey = "SSH 写入失败",
                        )
                        close()
                    }
                    break
                }
            }
        }
    }

    /**
     * 解除背压: 恢复本地 OP_READ。由 BackpressureGate 在锁内回填单槽成功后回调,
     * 也由 onTargetConnected 在通道就绪时调用 (放开 Connecting 期间按下的读)。
     * 不直接持有任何闸状态。
     *
     * interestOps 的 RMW 自取 [backpressureLock] (可重入, 闸内回调调用也安全):
     * 它与 sendReply(加 OP_WRITE) / handleWrite(去 OP_WRITE) 并发, 丢一次 OP_READ 位
     * 就是连接此后再也不会被读 —— 永久卡死。
     */
    private fun resumeLocalReadOps() {
        val sk = selectionKey
        if (sk == null || !sk.isValid) return
        try {
            synchronized(backpressureLock) {
                // 客户端已 EOF: 永远不该再恢复读 —— 读到的一定是又一次 -1, 恢复即事件环空转。
                // 必须在锁内复查: 与 suspendLocalRead 的 RMW 串行, 否则"读到 flag=false →
                // 这里 set OP_READ"可以插在 EOF 分支"置 flag → 摘 OP_READ"之间, 把位又装回去。
                if (clientReadEnded) return
                sk.interestOps(sk.interestOps() or SelectionKey.OP_READ)
            }
            sk.selector().wakeup()
        } catch (e: Exception) {
            VpnController.appLogThrottled(
                "本地代理恢复读失败 · ${targetForLog()} — ${e.message} (连接可能卡在背压)",
                level = LogLevel.WARNING,
                throttleKey = "本地代理恢复读失败",
            )
        }
    }

    /**
     * Channel 已满, 暂停本地 OP_READ 以向上游背压; 也用于 Connecting 期间让上行
     * 留在内核接收缓冲 (见 onTargetConnected 的说明)。可由任何线程调用:
     * interestOps 的 RMW 自取 [backpressureLock] (可重入)。
     */
    private fun suspendLocalRead() {
        val sk = selectionKey
        if (sk == null || !sk.isValid) return
        try {
            synchronized(backpressureLock) {
                sk.interestOps(sk.interestOps() and SelectionKey.OP_READ.inv())
            }
        } catch (e: Exception) {
            VpnController.appLogThrottled(
                "本地代理暂停读失败 · ${targetForLog()} — ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "本地代理暂停读失败",
            )
        }
    }

    /** 故障日志用域名 (假 IP 已反查); 拿不到就退回 remoteHost。 */
    private fun targetForLog(): String = resolvedRemoteHost ?: remoteHost ?: "?"

    /**
     * 「已写未读」看门狗: 写进 SSH 但一直读不回, 是最难排的一类故障 ——
     * `隧道通道就绪` 正常、所有丢弃计数为 0、SSH 侧也无异常, 只能等到 30s 客户端
     * 放弃时才从 `隧道零回程` 里看到结果。这里 5s 就报, 并带上 `sessionId`:
     * **同会话多个通道一起无回程 = JSch 读线程被某通道的管道拖死 (会话级冻结)**;
     * 只有本连接无回程 = 远端对这个主机不应答 —— 两者排障方向完全相反。
     */
    private fun reportZeroReturnIfNeeded() {
        if (zeroReturnWarned || state != SocksState.Relaying) return
        val written = toTunnelTotal.get()
        if (written == 0L || fromTunnelTotal.get() > 0L) return
        val startedAt = firstSshWriteAt
        if (startedAt == 0L) return
        val waited = System.currentTimeMillis() - startedAt
        if (waited < ZERO_RETURN_WARN_MS) return
        zeroReturnWarned = true
        VpnController.appLogThrottled(
            "隧道无回程 · ${targetForLog()}:$remotePort — SSH 已写 $written B / 读回 0B · $waited ms " +
                "(会话 ${targetTunnel?.sessionId ?: "?"}; 同会话其它通道也没回程=会话读线程被管道拖死, " +
                "只有本连接=远端不应答)",
            level = LogLevel.WARNING,
            throttleKey = "隧道无回程",
        )
    }

    /**
     * 「通道开了但一个字节都没走」的现场: SSH 通道**先于本栈**关闭 (state 仍 Relaying), 且
     * 上行/下行都是 0B。这是 [close] 里 `隧道侧零回程` 的盲区 —— 那条要求 `toTunnelTotal > 0`,
     * 0B/0B 时一句话都不打, 于是「网络探测失败 · tunnel closed with 0B before status line」
     * 在现场无处归因 (2026-10-19 真机 4 次/会话, 服务器侧端点 IPv4/IPv6 各 12/12 正常,
     * 却判不出是本栈没写出还是远端秒关)。
     *
     * `客户端已交 N` = [bytesToTunnel] (已进本栈出向闸的字节):
     * - N > 0 = 客户端请求已被本栈读走, 却没写进 SSH 通道就 EOF → 通道打开即被远端/sshd 关;
     * - N == 0 = 客户端压根没发东西, sshd 关了一条静默通道。
     * 只在**远端先关**时记录: 本栈自己 close() 会先把 state 置 Closed, 走不到这里。
     */
    private fun reportEmptyChannelCloseIfNeeded(tunnel: TunnelChannel) {
        if (state != SocksState.Relaying) return
        if (toTunnelTotal.get() != 0L || fromTunnelTotal.get() != 0L) return
        val handed = bytesToTunnel.get()
        // 0 与 >0 是两种完全不同的成因, 旧文案对 0B 也印">0 = ..." 会把判读带偏
        val detail =
            if (handed > 0) {
                "请求已进本栈但没写进通道, 通道被远端关闭"
            } else {
                "客户端未发送数据 (通道打开即被远端关闭)"
            }
        VpnController.appLogThrottled(
            "隧道通道空转关闭 · ${targetForLog()}:$remotePort — SSH 0B 写出 / 0B 读回 · " +
                "客户端已交 ${handed}B · 存活 ${System.currentTimeMillis() - openedAt}ms " +
                "(会话 ${tunnel.sessionId}; $detail)",
            level = LogLevel.WARNING,
            throttleKey = "隧道通道空转关闭",
        )
    }

    /**
     * 检查连接超时
     *
     * activity 超时判"卡住不动"(lastActivity 每读/写都刷新); 握手阶段额外叠加一条
     * [HANDSHAKE_ABSOLUTE_TIMEOUT_MS] 绝对死线 —— 否则 drip 式客户端 (每 <3s 1 字节)
     * 能靠续命 lastActivity 无限占用 MAX_CONNECTIONS 名额。
     *
     * @return true 表示已超时，应关闭连接
     */
    private fun checkTimeout(): Boolean {
        val now = System.currentTimeMillis()
        val elapsed = now - lastActivity
        // 绝对握手死线: 从连接建立起算, 与任何活动无关。
        val handshakeExpired = now - openedAt > HANDSHAKE_ABSOLUTE_TIMEOUT_MS

        return when (state) {
            SocksState.Handshake, SocksState.AuthMethods -> {
                // 认证前阶段: 连接可能来自任意同设备应用, 3s 未完成协商即回收,
                // 不给未认证连接 10s 的资源占用窗口 (每条 32KB buffer + 协程)
                elapsed > UNAUTHENTICATED_TIMEOUT_MS || handshakeExpired
            }
            SocksState.Request -> {
                // 认证后、CONNECT 请求未齐: 同样受绝对死线约束 (drip 可续命 activity)
                elapsed > connectionTimeoutMs || handshakeExpired
            }
            SocksState.Connecting -> {
                // 已在等 SSH direct-tcpip 通道 (实测可达 4s+), 只按 stall 判; 此时本地读
                // 已按下, 不存在 drip 占位, 绝对死线不参与 (否则会砍掉合法的慢建连)
                elapsed > connectionTimeoutMs
            }
            SocksState.Relaying -> {
                // 数据传输阶段：使用空闲超时
                elapsed > idleTimeoutMs
            }
            else -> false
        }
    }

    /**
     * 超时收尾: 握手/认证阶段回与 processHandshake/processAuthMethods 一致的拒绝码再关闭,
     * 别让客户端只看到一个按不上号的 EOF; 其余阶段保持原有 close() 语义。
     */
    private fun closeOnTimeout() {
        when (state) {
            SocksState.Handshake -> sendReplyAndClose(byteArrayOf(0x05, 0xFF.toByte()))
            SocksState.AuthMethods -> sendReplyAndClose(byteArrayOf(0x01, 0x01))
            SocksState.Request -> sendErrorReplyAndClose(0x05)
            else -> close()
        }
    }

    /**
     * 启动超时检查定时任务
     */
    fun startTimeoutChecker() {
        // 幂等: handleAccept 与 onTargetConnected 各调用一次, 避免孤儿协程
        if (timeoutCheckJob != null) return
        timeoutCheckJob =
            scope.launch {
                while (state != SocksState.Closed) {
                    kotlinx.coroutines.delay(TIMEOUT_CHECK_INTERVAL_MS)
                    reportZeroReturnIfNeeded()
                    if (state != SocksState.Closed && checkTimeout()) {
                        Log.w("Socks5Proxy", "Connection $id timed out (state=$state)")
                        closeOnTimeout()
                        break
                    }
                }
            }
    }

    @Synchronized
    fun close() {
        if (state == SocksState.Closed) return
        state = SocksState.Closed

        // 隧道侧零回程 (TcpStateMachine.reportTunnelBlackHole 的镜像, 但带 SSH 真实写出量):
        // TcpStateMachine 的 forwardedBytes 只说明数据**交给了本地代理**, toTunnelTotal 才是
        // 真正写进 SSH 通道的字节。两者都 >0 而读回 0 → 数据确实出了本栈, 问题在远端/回程;
        // 若 toTunnelTotal 明显小于上行 → 上行堵在本栈 (Channel 满 / 写协程卡), 排障方向相反。
        val sshTarget = targetForLog()
        if (targetTunnel != null) {
            val sshSent = toTunnelTotal.get()
            if (sshSent > 0 && fromTunnelTotal.get() == 0L) {
                VpnController.appLogThrottled(
                    "隧道侧零回程 · $sshTarget:$remotePort — SSH 写出 $sshSent B / 读回 0B · " +
                        "存活 ${System.currentTimeMillis() - openedAt}ms (会话 ${targetTunnel?.sessionId ?: "?"})",
                    level = LogLevel.WARNING,
                    throttleKey = "隧道侧零回程",
                )
            }
        }

        timeoutCheckJob?.cancel()
        timeoutCheckJob = null
        scope.cancel()

        try {
            channel.close()
        } catch (_: Exception) {
        }
        try {
            val sk = selectionKey
            if (sk != null) {
                if (sk.isValid) {
                    sk.interestOps(0)
                    sk.cancel()
                }
                sk.attach(null)
            }
        } catch (_: Exception) {
        }
        selectionKey = null

        // 会话是否已断必须在 disconnect()/置 null 之前取样: disconnect 之后 targetTunnel 为 null,
        // 判定会恒落 LOCAL_ABORT。
        val transportAlive = targetTunnel?.transportAlive
        try {
            targetTunnel?.disconnect()
        } catch (_: Exception) {
        }
        targetTunnel = null

        // 本栈主动关闭 (空闲超时 / SSH 写失败 / 会话死亡 / 握手失败) —— 必须让
        // TcpStateMachine 发 RST 而不是干等它 300s 陈旧清理; 且必须在 onClosed() 的
        // remove **之前** invoke, 否则回调被摘走却没被调用, 纯下行连接就此悬挂。
        // 拿到 null = 对面 (relay EOF / TSM 自己) 已上报过, 幂等靠 CHM.remove 保证。
        // 会话已断时归 SESSION_LOST (单独归类), 否则 LOCAL_ABORT —— 两者都发 RST。
        pendingTargetEofCallbacksRef?.remove(tunCallbackKey)?.invoke(
            if (transportAlive == false) TargetEof.SESSION_LOST else TargetEof.LOCAL_ABORT,
        )

        // 交给服务端累加会话总量 (多出口快照的每出口 ↑↓)
        onClosed(toTunnelTotal.get(), fromTunnelTotal.get())
    }
}
