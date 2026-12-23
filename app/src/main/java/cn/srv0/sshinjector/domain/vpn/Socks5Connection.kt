package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.tunnel.TargetEof
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicLong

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
internal const val SSH_SEND_QUEUE_CAPACITY = 128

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

/** 超时巡检周期。 */
private const val TIMEOUT_CHECK_INTERVAL_MS = 5000L

/** 单条 SOCKS5 连接的状态机 (见 [Socks5Connection.state])。 */
internal enum class SocksState {
    Handshake, // 等待客户端握手
    AuthMethods, // 认证方法协商
    Request, // 等待连接请求
    Connecting, // 正在连接目标
    Relaying, // 数据中转
    Closed,
}

/**
 * 单个 SOCKS5 连接处理 (状态机)
 * 通过 SSH 隧道 (TunnelChannel) 转发流量到目标服务器
 *
 * 职责边界: 本文件只持有**状态与生命周期** (字段/buffer/出向闸/超时/close)。协议解析在
 * `Socks5Handshake.kt`, 中继与背压在 `Socks5Relay.kt`, 建连在 `Socks5TargetConnector.kt` ——
 * 三处都是本类的同包扩展函数, 与拆分前是同一条代码路径 (仅可见性从 private 提到 internal)。
 */
@Suppress("LongParameterList") // 连接级回调+工厂汇聚成一个对象, 拆分需引入 config 包装类
internal class Socks5Connection(
    val id: Long,
    val channel: SocketChannel,
    internal val sshChannelFactory: SshChannelFactory?,
    internal val sshIoDispatcher: SshIoDispatcher,
    private val onClosed: (upBytes: Long, downBytes: Long) -> Unit,
    internal val ipToDomainLookup: ((String) -> String?)? = null,
    internal val expectedAuth: Pair<String, String>? = null,
    // 资源档位 (P0) 的连接级取值: 构造时定死, 会话中改档位只影响新连接
    private val bufferBytes: Int = 32_768,
    private val sendQueueCapacity: Int = SSH_SEND_QUEUE_CAPACITY,
    internal val readBufferBytes: Int = 65_535,
    /** 测试观测计数器 (见 [RelayTrafficStats]): 只读, 不参与任何决策。 */
    private val relayTrafficStats: RelayTrafficStats = RelayTrafficStats(),
) {
    internal val buffer = ByteBuffer.allocateDirect(bufferBytes)

    @Volatile internal var state = SocksState.Handshake
    internal var targetTunnel: TunnelChannel? = null
    internal var remoteHost: String? = null
    internal var remotePort: Int = 0
    internal val pendingWrites = ConcurrentLinkedDeque<ByteBuffer>()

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
    internal var closeAfterFlush = false

    /**
     * 客户端已 EOF ([handleRead] 读到 -1), 此后不会再有上行。
     *
     * 置位后 [resumeLocalReadOps] 不再恢复 OP_READ: 对端 FIN 之后该 key 会**一直**可读
     * (EOF 是电平触发的), 任何一次恢复都会让事件环反复回调、每次读回 -1 空转, 直到连接关闭。
     */
    @Volatile
    internal var clientReadEnded = false

    // 直写 channel 的互斥: eventLoop handleWrite 与 sshIoDispatcher 的 sendReplyAndClose
    // (connectToTarget 失败路径) 并发直写同一 SocketChannel 时串行化, 避免字节交错
    internal val writeLock = Any()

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
    internal val bytesToTunnel = AtomicLong()
    internal val bytesFromTunnel = AtomicLong()
    internal val openedAt = System.currentTimeMillis()

    /**
     * 真正传给 `createDirectChannel` 的主机 (假 IP 已反查成域名)。
     * 故障日志一律用它而非 [remoteHost]: 后者对本栈来说几乎总是 198.18.x.x,
     * 只打假 IP 等于没说哪个域名在失败。
     */
    @Volatile
    internal var resolvedRemoteHost: String? = null

    /** 已写 SSH 的时刻 (0 = 还没写过); 「隧道无回程」看门狗的起算点。 */
    @Volatile
    internal var firstSshWriteAt = 0L

    /** 看门狗每条连接最多告警一次, 避免 5s 一刷。 */
    @Volatile
    internal var zeroReturnWarned = false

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
    internal val backpressureLock = Any()

    // 出向(本地 SOCKS → SSH)背压闸: eventLoop/sshIo 入队, 写协程挂起接收;
    // 满时挂连接级单槽(不丢)并经回调暂停 OP_READ, 写协程腾出空间后回填。
    internal val outgoingGate =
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
    @Volatile internal var pendingConnectData: ByteArray? = null

    // 超时配置
    @Volatile internal var lastActivity = System.currentTimeMillis()
    private val connectionTimeoutMs = 10000L // 连接建立超时 10s
    private val idleTimeoutMs = 300000L // 空闲超时 5 分钟
    private var timeoutCheckJob: kotlinx.coroutines.Job? = null

    // L16: scope 由 dispatcher 的 sshScope 建 (SupervisorJob + 派发拒绝收束): 任一派发
    // 被拒绝时先 close() 本连接, 而不是把异常丢给 eventLoop 线程的 uncaught handler
    // (旧行为: 线程被杀/崩溃, 且协程体从未运行 → 连接挂到 300s 陈旧清理)。
    internal val scope = sshIoDispatcher.sshScope { close() }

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
                if (IS_DEBUG_SOCKS5) Log.d("Socks5Proxy", "[conn=$id] handleRead: EOF (state=$state)")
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
                if (IS_DEBUG_SOCKS5) {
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
     * 启动超时检查定时任务
     */
    fun startTimeoutChecker() {
        // 幂等: handleAccept 与 onTargetConnected 各调用一次, 避免孤儿协程
        if (timeoutCheckJob != null) return
        timeoutCheckJob =
            scope.launch {
                while (state != SocksState.Closed) {
                    delay(TIMEOUT_CHECK_INTERVAL_MS)
                    reportZeroReturnIfNeeded()
                    if (state != SocksState.Closed && checkTimeout()) {
                        Log.w("Socks5Proxy", "Connection $id timed out (state=$state)")
                        closeOnTimeout()
                        break
                    }
                }
            }
    }

    /**
     * 关闭连接 (幂等: 已 [SocksState.Closed] 时直接返回)。
     *
     * **失败语义 (并发评审 2.4)**: 清理链上的每一步都独立执行, 任一步抛异常都不会跳过后续步骤。
     * 旧实现在 `scope.cancel()` 处直接让异常冒出 (SSH 池与溢出都满时, 取消子协程的恢复派发会被拒),
     * 通道关闭 / selectionKey / 隧道断开 / EOF 回调 / [onClosed] 全部丢失 → 连接表条目与连接预算
     * permit 泄漏到进程结束。
     * - [CancellationException]: 这是**调用方协程被取消**, 不是清理失败。记录第一个, 其余步骤
     *   照常执行, 最后原样重抛 (与 `SessionTeardown` 同一口径, 取消绝不能被吞掉)。
     * - 其它 [Exception]: 汇总成**一条**节流 WARNING (`本地代理关闭异常`), 不再外抛 —— close 的
     *   调用点分布在事件环 / 超时协程 / 派发拒绝收尾里, 没有任何一处能处理它, 而 [onClosed]
     *   (含预算归还) 必须被执行。
     * - [Error] 不捕获 (同样与 `SessionTeardown` 一致)。
     *
     * 正常路径的步骤顺序与日志与拆分前逐字一致。
     */
    @Synchronized
    fun close() {
        if (state == SocksState.Closed) return
        state = SocksState.Closed

        var firstCancellation: CancellationException? = null
        val failures = mutableListOf<Throwable>()

        // 单步执行器: 只记录, 绝不让一步的异常跳过后续清理 (顺序由调用点决定)。
        fun runStep(block: () -> Unit) {
            try {
                block()
            } catch (e: CancellationException) {
                if (firstCancellation == null) firstCancellation = e
            } catch (e: Exception) {
                failures.add(e)
            }
        }

        runStep {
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
        }

        runStep {
            // cancel 抛异常也必须把引用置空 (后面的步骤不再需要它, 留着一个已死的 Job 只会误导诊断)
            try {
                timeoutCheckJob?.cancel()
            } finally {
                timeoutCheckJob = null
            }
        }

        // SSH 池与溢出都满时, 取消挂起子协程的恢复派发会被拒 (见 SshIoDispatcher.onRejected
        // 抛出的 SshIoDispatchRejectedException) —— 旧实现在这一行直接冒出, 后面的清理全部跳过。
        runStep { scope.cancel() }

        runStep { channel.close() }

        val sk = selectionKey
        if (sk != null) {
            // 三段各自独立: 旧实现一段失败会连带跳过 cancel/attach, key 与 attachment 就此残留
            runStep { if (sk.isValid) sk.interestOps(0) }
            runStep { if (sk.isValid) sk.cancel() }
            runStep { sk.attach(null) }
        }
        selectionKey = null

        var transportAlive: Boolean? = null
        // 会话是否已断必须在 disconnect()/置 null 之前取样: disconnect 之后 targetTunnel 为 null,
        // 判定会恒落 LOCAL_ABORT。取样失败按"存活"处理 (与 targetTunnel 为 null 时同一兜底)。
        runStep { transportAlive = targetTunnel?.transportAlive }
        runStep { targetTunnel?.disconnect() }
        targetTunnel = null

        runStep {
            // 本栈主动关闭 (空闲超时 / SSH 写失败 / 会话死亡 / 握手失败) —— 必须让
            // TcpStateMachine 发 RST 而不是干等它 300s 陈旧清理; 且必须在 onClosed() 的
            // remove **之前** invoke, 否则回调被摘走却没被调用, 纯下行连接就此悬挂。
            // 拿到 null = 对面 (relay EOF / TSM 自己) 已上报过, 幂等靠 CHM.remove 保证。
            // 会话已断时归 SESSION_LOST (单独归类), 否则 LOCAL_ABORT —— 两者都发 RST。
            // targetTunnel 为 null (无可比对的会话) 时按存活处理, 与旧判定一致。
            pendingTargetEofCallbacksRef?.remove(tunCallbackKey)?.invoke(
                classifyTargetEof(transportAlive = transportAlive != false, remoteEof = false),
            )
        }

        runStep {
            // 交给服务端累加会话总量 (多出口快照的每出口 ↑↓); 连接预算 permit 也在这里归还,
            // 所以它是清理链里**必须**执行到最后的一步。
            onClosed(toTunnelTotal.get(), fromTunnelTotal.get())
        }

        if (failures.isNotEmpty()) {
            try {
                VpnController.appLogThrottled(
                    "本地代理关闭异常 · conn=$id → ${remoteHost ?: "-"}:$remotePort — " +
                        "${failures.size} 个清理步骤失败 (其余步骤已执行): " +
                        failures.joinToString("; ") { "${it::class.simpleName}: ${it.message}" },
                    level = LogLevel.WARNING,
                    throttleKey = "本地代理关闭异常",
                )
            } catch (_: Exception) {
                // 日志本身失败不能挡住下面取消的重抛
            }
        }
        firstCancellation?.let { throw it }
    }
}

/**
 * 回程结束归因的唯一实现。
 * [remoteEof] = 本次结束是否由远端读回 -1 触发 (close/catch/循环退出为 false)。
 * 顺序不可交换: 已不是 Relaying 时, 即使会话已断也算本栈主动关闭;
 * 只有真正在 Relaying 中读到 EOF 且会话仍活, 才是 REMOTE_CLEAN。
 */
internal fun Socks5Connection.classifyTargetEof(
    transportAlive: Boolean,
    remoteEof: Boolean,
): TargetEof =
    when {
        remoteEof && state != SocksState.Relaying -> TargetEof.LOCAL_ABORT
        !transportAlive -> TargetEof.SESSION_LOST
        remoteEof -> TargetEof.REMOTE_CLEAN
        else -> TargetEof.LOCAL_ABORT
    }
