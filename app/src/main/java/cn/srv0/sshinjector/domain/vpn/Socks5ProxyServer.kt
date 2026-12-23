package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal val IS_DEBUG_SOCKS5 = Log.isLoggable("Socks5Proxy", Log.DEBUG)

/** 并发连接上限: 超限的新连接立即关闭 (防同设备恶意 app 灌连接的本地 DoS)。 */
private const val MAX_CONNECTIONS = ConnectionBudget.DEFAULT_LIMIT

/** 连接数超限的节流日志键。 */
private const val THROTTLE_KEY_CONN_LIMIT = "本地代理连接数超限"

/** 全出口共享预算耗尽的节流日志键。 */
private const val THROTTLE_KEY_CONN_BUDGET = "本地代理连接预算已满"

/** onClosed 清理步骤失败的节流日志键 (静态前缀, 不随异常细节变化)。 */
private const val THROTTLE_KEY_CONN_CLOSE_FAILURE = "本地代理连接关闭异常"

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
 *
 * 本文件只负责**监听与生命周期**: start/stop/selector 事件环/accept、两个回调注册表
 * (TUN 写回 / 远端结束)、以及对外快照。单条连接的状态在 [Socks5Connection], 协议解析在
 * `Socks5Handshake.kt`, 中继/背压在 `Socks5Relay.kt`, 建连在 `Socks5TargetConnector.kt`。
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
                        handleConnectionClosed(
                            connectionId = connectionId.toInt(),
                            budgetHeld = budgetHeld,
                            upBytes = upBytes,
                            downBytes = downBytes,
                            removeSteps =
                                listOf(
                                    { connections.remove(connectionId.toInt()) },
                                    { removeTunCallback(clientPort) },
                                    { removeTargetEofCallback(clientPort) },
                                ),
                        )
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

        /**
         * `onClosed` 的执行体: 每个清理步骤独立执行, **预算归还永远执行**,
         * 失败汇总成一条节流 WARNING。
         *
         * 为什么不能顺序直写: [Socks5Connection.close] 只保证 `onClosed` 被调用,
         * 不保证它内部某一步抛异常后还会继续。连接表/回调表摘除任一步失败,
         * 后面的 `budget.release()` 就会被跳过, 全出口共享预算随之永久少一格,
         * 直到会话结束。
         * 口径与 [Socks5Connection.close] 的 `runStep` 一致: 非取消异常只记录,
         * 全部步骤 (含归还) 跑完后汇总一行; `CancellationException` 记录第一个,
         * 其余步骤照跑, 最后**原样重抛** (取消不是清理失败, 绝不能被吞掉)。
         *
         * 预算**恰好**归还一次: `close()` 有 `state == Closed` 占位, `onClosed` 只会跑一次;
         * `budgetHeld` 的 CAS 兜住"没 acquire 就关闭"的路径 (预算拒绝) 与重复调用,
         * 否则会凭空放大容量。
         *
         * [removeSteps] 是连接级摘除动作 (连接表 + 两个回调表), 注入点只为单测能确定性地
         * 让某一步抛异常; 生产调用点见 [handleAccept]。
         */
        internal fun handleConnectionClosed(
            connectionId: Int,
            budgetHeld: AtomicBoolean,
            upBytes: Long,
            downBytes: Long,
            removeSteps: List<() -> Unit>,
        ) {
            var firstCancellation: CancellationException? = null
            val failures = mutableListOf<Throwable>()

            fun runStep(step: () -> Unit) {
                try {
                    step()
                } catch (e: CancellationException) {
                    if (firstCancellation == null) firstCancellation = e
                } catch (e: Exception) {
                    failures.add(e)
                }
            }

            removeSteps.forEach { runStep(it) }

            // 预算是全出口共享资源: 归还放在所有摘除之后且自身也受 runStep 保护,
            // 前面任何一步失败都不会跳过它; CAS 保证重复调用不再递减。
            runStep { if (budgetHeld.compareAndSet(true, false)) budget?.release() }
            runStep { totalUpCounter.addAndGet(upBytes) }
            runStep { totalDownCounter.addAndGet(downBytes) }

            if (failures.isNotEmpty()) {
                try {
                    VpnController.appLogThrottled(
                        "$THROTTLE_KEY_CONN_CLOSE_FAILURE · conn=$connectionId — " +
                            "${failures.size} 个清理步骤失败 (其余步骤与预算归还已执行): " +
                            failures.joinToString("; ") { "${it::class.simpleName}: ${it.message}" },
                        level = LogLevel.WARNING,
                        throttleKey = THROTTLE_KEY_CONN_CLOSE_FAILURE,
                    )
                } catch (_: Exception) {
                    // 日志本身失败不能挡住下面取消的重抛
                }
            }
            firstCancellation?.let { throw it }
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
