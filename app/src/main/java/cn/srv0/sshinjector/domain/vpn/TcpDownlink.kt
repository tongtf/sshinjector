package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import kotlinx.coroutines.launch
import java.io.IOException
import java.nio.ByteBuffer

/*
 * 回程面 (隧道 -> 客户端): 按 MTU 切片组包并写 TUN、客户端窗口闸门 (awaitFlowCapacity)、
 * pendingReturn 的入队/flush、批量交接失败收尾、丢弃上报, 以及回调注册失败时的
 * socket 中继兜底 (startRelayFromSocks)。
 *
 * 全部是 TcpStateMachine 的同包扩展。锁纪律 (见 AGENTS「回程缓存三条纪律」):
 * pendingReturn* 只在 TcpConnection.pendingReturnLock 内访问; 闸门谓词 + wait 在
 * flowLock 内, TUN 写严禁在锁内; 组包序号分配与 TUN 写在 downlinkLock 内。
 */
private const val RELAY_BUFFER_SIZE = 65535
private const val RELAY_IDLE_SLEEP_MIN_MS = 1L // 回程空闲退避起点 (非阻塞 read 返回 0 时)

// 回程空闲退避上限。8ms 时一条空闲连接每秒唤醒 ~125 次, 而中继线程固定占着
// SshIoDispatcher 的一条线程 (上限 128): 空闲连接 × 125 次/秒是纯 CPU 浪费。
// 50ms 仍有 20 次/秒的响应粒度, 且**有数据即复位到 MIN** —— 活跃路径零额外延迟。
private const val RELAY_IDLE_SLEEP_MAX_MS = 50L
private const val FLOW_WAIT_TIMEOUT_MS = 1000L // 窗口等待重查间隔 (漏通知兜底, 不可移除)
private const val MAX_INFLIGHT_SANITY = 1L shl 31 // 在途超过该值视为 ack/seq 状态异常 (放开闸门)
private const val MAX_PENDING_RETURN_BYTES = 512 * 1024 // 回程排队上限 (SYN-ACK 前/flush 期间)
private const val NANOS_PER_MILLI = 1_000_000L // System.nanoTime → ms
private val IS_DEBUG = Log.isLoggable("PacketProcessor", Log.DEBUG)

private const val TAG = TcpStateMachine.TAG

/**
 * 异步排空缓存的回程 (F3: SYN-ACK 补发成功后才调用)。
 *
 * 两条"不能用"的原因必须一起看:
 * - **不能同步**: [flushPendingReturn] 会等客户端窗口并阻塞在 TUN 写队列上, 而调用点
 *   ([processTcpPacket]) 是 packetLoop 单线程 —— 一次就能把全部连接拖死;
 * - **不能走 `SshIoDispatcher`**: 主池满时它把关键循环线程上的任务转交**有界**溢出执行器
 *   (2 线程 + 队列 64), 溢出也满就拒绝 (计数 + 节流 WARNING + 向提交方抛 RejectedExecutionException)
 *   —— 这段排空被拒时, 缓存里的回程数据原样留在 pendingReturn 队列里, 等下一次触发再发;
 *   而且它只服务阻塞且不可挂起的 JSch 读写, 不该被这段可延后的排空占用配额。
 *
 * 按 key 在执行时重新取连接: 期间同五元组可能已被关闭/重建, 取到的新连接 flush 自己的
 * 队列是无害的, 而拿着旧对象既可能已 Closed 也可能已不在 map 里。
 */
internal fun TcpStateMachine.flushPendingReturnAsync(connKey: Long) {
    scope.launch {
        val conn = tcpConnections[connKey] ?: return@launch
        if (conn.state == TcpConnection.TcpState.Closed) return@launch
        flushPendingReturn(conn)
    }
}

/**
 * 将隧道/代理读到的数据按 MTU 安全切片后逐个构造 TCP 段写回 TUN。
 * 支持 (payload, offset, length) 零拷贝视图: 切片不复制, 由 buildTcpResponsePacket
 * 直接 put(payload, offset, length), 每段仅 1 次拷贝进包 buffer。
 *
 * 每段发送前经 [awaitFlowCapacity] 按客户端通告窗口限流 (RFC 793 流控):
 * 窗口耗尽则阻塞本回程线程 (SSH 背压随之传导到远端发送方), 防止超窗注入被
 * 本机内核丢弃后无法重造 —— 本假 TCP 栈没有重传, 丢一包 = 连接永久卡死。
 * 每段上限 = 会话 MTU - IP/TCP 头 (默认 IPv4 1460 / IPv6 1440), 避免超 MTU 注入。
 */
internal fun TcpStateMachine.writeTcpPayloadToTun(
    conn: TcpConnection,
    payload: ByteArray,
    offset: Int,
    length: Int,
    fromFlush: Boolean = false,
) {
    val sink = tunWriterProvider() ?: return
    val end = offset + length
    // 入队判定必须在 pendingReturnLock 内一次性完成 (SYN-ACK 未真正写进 TUN / 队列非空 /
    // flushing 中, 任一成立都要入队)。旧实现在锁外读 pendingReturn.isNotEmpty():
    // flusher 弹出最后一块后中继会看到"空"而直接写 TUN, 抢在 flusher 手里那块更旧的数据
    // 前面 → 回程乱序。fromFlush = flushPendingReturn 自己取出的块: 必须直写,
    // 否则会被自己重新入队 → 死循环。
    // 判据是 synAckWritten 而非 synAckSeq: 后者在组包时就置位 (重传要复用 ISN),
    // 组包→写 TUN 之间仍有一段窗口, 期间直写会抢到 SYN-ACK 前面。
    val queued =
        if (fromFlush) {
            false
        } else {
            val lockStartNs = System.nanoTime()
            synchronized(conn.pendingReturnLock) {
                lockWaits.recordPendingReturn(lockStartNs)
                if (!conn.synAckWritten || conn.pendingReturnBytes > 0 || conn.pendingReturnFlushing) {
                    if (conn.pendingReturnBytes < maxPendingReturnBytes()) {
                        conn.pendingReturn.addLast(payload.copyOfRange(offset, end))
                        conn.pendingReturnBytes += length.toLong()
                        lockWaits.notePendingReturnDepth(conn.pendingReturnBytes)
                    } else {
                        // 队列满: 静默丢会让客户端无限重传且各计数器全为 0 —— 必须显式上报
                        droppedReturnQueueBytes.addAndGet(length.toLong())
                        reportReturnQueueOverflow(conn, length)
                    }
                    true
                } else {
                    false
                }
            }
        }
    // SYN-ACK 还没真正写进 TUN 时客户端仍在 SYN_SENT, 任何回程数据都会被它静默丢弃,
    // 且 serverSeq 若已推进则该段永久丢失 (TcpCloseBannerTest 的 F8 场景: 服务端 banner
    // 早于 CONNECT 应答)。SOCKS 路径下 relay 在 CONNECT 前就启动了, 所以这里必须缓存。
    if (queued) return
    var pos = offset
    val maxSegment = maxTcpSegment(conn.dstIpBytes.size == 16)
    val batch = ArrayList<ByteArray>(TcpStateMachine.RETURN_BATCH_PACKETS)
    while (pos < end) {
        // 先写掉手里的包再进窗口等待: 这些段的 serverSeq 已推进、客户端却还没收到,
        // 留到等待里就成了"等一个永远不会到来的 ACK"(每秒空转一次重查, 吞吐塌掉)。
        // 这里在 downlinkLock **之外**, 失败可直接关连接 (F4)。
        if (!flushReturnBatch(sink, conn, batch)) {
            closeAfterFailedBatch(conn)
            return
        }
        val capacity = awaitFlowCapacity(conn)
        if (capacity <= 0) {
            // 静默丢弃是重大盲点: 曾导致"代理从 SSH 读到 3.4MB、TUN 只收到 0.4MB"
            // 而日志无任何异常 (客户端零窗口/连接关闭时回程数据整段消失)。
            droppedDownstreamBytes.addAndGet((end - pos).toLong())
            reportDownstreamDrop(conn, end - pos)
            return
        }
        // 用本次拿到的窗口额度连续组包, 把 N 次"入队 + park/unpark"合成一次批量交接
        // (逐段交接实测只有 ~325k pps, 组包本身 4.2M pps —— 交接是单核瓶颈)。
        var budget = capacity
        // seq 分配 + TUN 写与关闭包共用 downlinkLock: 否则 FIN/RST 可能抢在
        // 已分配更早序号的数据段前面写出 (客户端先看到 FIN 再收到数据)。
        val downlinkLockStartNs = System.nanoTime()
        val batchOk =
            synchronized(conn.downlinkLock) {
                lockWaits.recordDownlink(downlinkLockStartNs)
                while (budget > 0 && batch.size < TcpStateMachine.RETURN_BATCH_PACKETS) {
                    if (pos >= end || conn.state == TcpConnection.TcpState.Closed) break
                    val chunkLen = minOf(maxSegment, end - pos, budget)
                    val segmentStart = pos
                    val responsePacket = buildTcpResponsePacket(conn, payload, segmentStart, chunkLen)
                    pos += chunkLen
                    budget -= chunkLen
                    if (responsePacket != null) {
                        // 组包时 serverSeq 已推进; 写失败时由 flushReturnBatch 回退记账
                        batch.add(responsePacket)
                        conn.downstreamBytes += chunkLen.toLong()
                    } else {
                        droppedDownstreamBytes.addAndGet(chunkLen.toLong())
                        reportDownstreamDrop(conn, chunkLen)
                    }
                }
                // 必须在锁内交接: 关闭包不能插在"已分配序号"和"写 TUN"之间
                flushReturnBatch(sink, conn, batch)
            }
        // 锁外关连接 (R6): closeTcpConnection 自己会取 downlinkLock 写关闭包,
        // 持锁调用会把"等 TUN 写队列"的阻塞时间也算进锁内。
        if (!batchOk) {
            closeAfterFailedBatch(conn)
            return
        }
    }
    val tailLockStartNs = System.nanoTime()
    val tailOk =
        synchronized(conn.downlinkLock) {
            lockWaits.recordDownlink(tailLockStartNs)
            flushReturnBatch(sink, conn, batch)
        }
    if (!tailOk) closeAfterFailedBatch(conn)
}

/**
 * 回程批量写失败后的收尾 (F4)。必须在**不持有** [TcpConnection.downlinkLock] 时调用。
 *
 * 为什么必须关连接而不是只回退计数: 组包时 `serverSeq` 已经推进, 而本栈没有重传 ——
 * 失败这段及其后的段在客户端看来都是"乱序/重复", 下行永久停在 0, 只能挂到 300s 陈旧清理。
 * 关连接 (RST) 让客户端立刻重连, 比静默等 5 分钟好得多。
 */
private fun TcpStateMachine.closeAfterFailedBatch(conn: TcpConnection) {
    closeTcpConnection(conn.key, conn, notifyBrowser = true)
}

/**
 * 批量交接回程包。连接已关闭时直接丢弃 —— 关闭包可能已由 [closeTcpConnection] 先入队,
 * 再补写数据会变成"FIN/RST 之后还有数据段"(客户端按非法序号丢弃)。
 *
 * @return true = 已写出 (或批次为空); false = 写失败/连接已关 —— 调用方必须关连接 (F4)
 */
private fun TcpStateMachine.flushReturnBatch(
    sink: TunSink,
    conn: TcpConnection,
    batch: MutableList<ByteArray>,
): Boolean {
    if (batch.isEmpty()) return true
    lockWaits.noteBatchSize(batch.size)
    val bytes = batch.sumOf { it.size }
    // TUN 队列阻塞时长 (流 9): 与 flowBlockedMillis (窗口等待) 是两个不同的阻塞源, 不重复计
    val writeStartNs = System.nanoTime()
    val ok = conn.state != TcpConnection.TcpState.Closed && sink.writeBlockingBatch(batch)
    lockWaits.recordTunBatch(writeStartNs)
    if (!ok && bytes > 0) {
        // 组包时已计 downstreamBytes; 失败/关闭必须回退, 否则"下行字节"虚高,
        // 还会把真实的零回程上报抑制掉 (reportTunnelBlackHole 只看 downstreamBytes > 0)。
        synchronized(conn) { conn.downstreamBytes -= bytes.toLong() }
        droppedDownstreamBytes.addAndGet(bytes.toLong())
        reportDownstreamDrop(conn, bytes)
    }
    batch.clear()
    return ok
}

/** 回程排队溢出上报: pendingReturn 满 → 该段既没进队列也没写 TUN, 客户端会一直重传。 */
private fun TcpStateMachine.reportReturnQueueOverflow(
    conn: TcpConnection,
    dropped: Int,
) {
    conn.droppedDownstreamBytes += dropped.toLong()
    Log.w(TAG, "pendingReturn overflow conn=${conn.id} dropped=${dropped}B")
    VpnController.appLogThrottled(
        "回程缓存溢出丢弃 · ${target(conn)} — ${dropped}B " +
            "(pendingReturn 已满 ${maxPendingReturnBytes()}B, 累计丢弃 " +
            "${droppedReturnQueueBytes.get()}B; 客户端会重传该段, 隧道吞吐受损)",
        level = LogLevel.WARNING,
        throttleKey = "回程缓存溢出丢弃",
    )
}

/** 回程丢弃上报: 零窗口/连接关闭/组包失败导致的数据未能送达客户端。 */
private fun TcpStateMachine.reportDownstreamDrop(
    conn: TcpConnection,
    dropped: Int,
) {
    conn.droppedDownstreamBytes += dropped.toLong()
    VpnController.appLogThrottled(
        "回程数据丢弃 · ${target(conn)} — ${dropped}B " +
            "(state=${conn.state}, 累计连接级 ${conn.droppedDownstreamBytes}B, " +
            "全局 ${droppedDownstreamBytes.get()}B)",
        level = LogLevel.WARNING,
        throttleKey = "回程数据丢弃",
    )
}

/**
 * SYN-ACK 发出后按序下发缓存的回程数据。
 * 必须在 buildSynAckPacket 写 TUN **之后**调用, 保证 "SYN-ACK 先于所有回程数据"。
 */
internal fun TcpStateMachine.flushPendingReturn(conn: TcpConnection) {
    // 单 flusher 约束: 两个并发 flusher 各自从队首取块时, 后取的块可能先写出
    // (本栈无乱序缓存 → 永久错位)。F3 之后 SYN 重传也会触发 flush, 所以入口必须
    // 用 pendingReturnFlushing 抢一次; 抢不到 = 另一个 flusher 正在跑, 它会一直排到队列空。
    val enterLockStartNs = System.nanoTime()
    synchronized(conn.pendingReturnLock) {
        lockWaits.recordPendingReturn(enterLockStartNs)
        if (conn.pendingReturnFlushing) return
        if (conn.pendingReturn.isEmpty()) return
        conn.pendingReturnFlushing = true
    }
    while (true) {
        val chunk: ByteArray
        val lockStartNs = System.nanoTime()
        synchronized(conn.pendingReturnLock) {
            lockWaits.recordPendingReturn(lockStartNs)
            val head = conn.pendingReturn.removeFirstOrNull()
            if (head == null) {
                // 队列空 = 已无更旧的数据待发。此刻才允许中继线程直接写 TUN;
                // 在锁内清标志, 保证"发完最后一块"严格先于"允许直写"。
                conn.pendingReturnFlushing = false
                return
            }
            chunk = head
            conn.pendingReturnBytes -= chunk.size.toLong()
        }
        writeTcpPayloadToTun(conn, chunk, 0, chunk.size, fromFlush = true)
        if (IS_DEBUG) {
            Log.d(TAG, "flushed buffered return data ${chunk.size}B for conn ${conn.id}")
        }
    }
}

/**
 * 等待客户端通告窗口内的可用容量, 返回可发送字节数 (>0), 连接关闭返回 0。
 *
 * 锁纪律 (改动前先读, 违反会死锁):
 * - 谓词计算与 wait 必须同持 [TcpConnection.flowLock], 否则 notify 与等待竞态漏唤醒;
 * - 1s 超时重查是漏通知兜底, 不可移除;
 * - TUN 写入 ([writeTcpPayloadToTun] 的 sink 调用) 严禁在锁内: 回程数据走
 *   `TunSink.writeBlocking` (单写者队列满时会阻塞), 而 packetLoop 发窗口更新 ACK 前要抢
 *   flowLock —— 持 flowLock 写 TUN 会与 packetLoop 形成锁序死锁 (TUN 满 → packetLoop 卡 → 更满)。
 */
@Suppress("ReturnCount") // closed/interrupted 各自早退, 合并单出口反而绕
private fun TcpStateMachine.awaitFlowCapacity(conn: TcpConnection): Int {
    synchronized(conn.flowLock) {
        if (conn.state == TcpConnection.TcpState.Closed) return 0
        var available = flowAvailable(conn)
        var logged = false
        while (available <= 0 && conn.state != TcpConnection.TcpState.Closed) {
            if (!logged) {
                logged = true
                // 常开: 窗口耗尽是大流量故障的第一现场, 0% 下载问题靠这条定位
                Log.w(
                    TAG,
                    "flow window exhausted conn=${conn.id} " +
                        "win=${conn.clientWindowRaw}<<${conn.clientWscaleOffered ?: 0} " +
                        "inflight=${conn.serverSeq - conn.clientAck} " +
                        "ack=${conn.clientAck} seq=${conn.serverSeq}",
                )
                VpnController.appLogThrottled(
                    "回程窗口耗尽 · ${conn.dstIp.hostAddress}:${conn.dstPort} — " +
                        "对端窗口 ${conn.clientWindowRaw}<<${conn.clientWscaleOffered ?: 0}," +
                        " 在途 ${conn.serverSeq - conn.clientAck}B (大流量下载停滞现场)",
                    level = LogLevel.WARNING,
                    throttleKey = "回程窗口耗尽",
                )
            }
            val waitStartNs = System.nanoTime()
            flowWaiters.incrementAndGet()
            try {
                conn.flowLock.wait(FLOW_WAIT_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return 0
            } finally {
                flowWaiters.decrementAndGet()
            }
            // 闸门阻塞时长累计: 持续增长 = 客户端 ACK 停止回补, 回程整体停摆
            // (与"上行背压丢段"互为因果, 两者一起出现在快照即隧道死锁)。
            // 记**真实**等待时长: 每个到达的 ACK 都会 notifyAll 提前唤醒, 无条件加
            // FLOW_WAIT_TIMEOUT_MS 会把几十毫秒记成 1s, 快照里的这个指标会虚高 ~20×。
            flowBlockedMillis.addAndGet((System.nanoTime() - waitStartNs) / NANOS_PER_MILLI)
            available = flowAvailable(conn)
        }
        // 窗口更新与 closeTcpConnection 几乎同时发生时, 上面的循环会以
        // "state==Closed 但 available>0" 退出 —— 对已关连接返回正容量会让调用方
        // 继续组包写 TUN 并推进 serverSeq (KDoc 承诺连接关闭返回 0)。
        return if (conn.state == TcpConnection.TcpState.Closed) 0 else available
    }
}

/**
 * 闸门可用容量 = 客户端通告窗口 (含 scale) - 在途字节 (serverSeq - clientAck, u32 回绕安全)。
 * 尚无 ACK 段 (clientAck=0, 握手未完成/banner 注入窗口) → 不限流, 与旧行为一致 (宁开勿卡)。
 * 在途 > 2^31 视为 ack/seq 状态异常 → 按已全确认处理 (闸门只防丢不防错)。
 * 结果 ≤ 65535<<14 ≈ 1.07GB, Int 安全。
 */
private fun TcpStateMachine.flowAvailable(conn: TcpConnection): Int {
    if (conn.clientAck == 0L) return Int.MAX_VALUE
    val inFlight = (conn.serverSeq - conn.clientAck) and TcpStateMachine.UINT32_MASK
    val sane = if (inFlight >= MAX_INFLIGHT_SANITY) 0L else inFlight
    val window = conn.clientWindowRaw.toLong() shl (conn.clientWscaleOffered ?: 0)
    return (window - sane).coerceAtLeast(0).toInt()
}

/**
 * 从 SOCKS5 代理读取数据并写回 TUN
 */
internal fun TcpStateMachine.startRelayFromSocks(
    conn: TcpConnection,
    connKey: Long,
) {
    val socksChannel = conn.socksChannel ?: return

    // L16: 经 helper 派发。拒绝时协程体与 finally 都不会运行, 由收尾路径立即关闭
    // TCP 连接 (RST + 移除条目 + 归还假 IP/配额), 不再挂到 300s 陈旧清理。
    sshIoDispatcher.launchSshTask(
        scope,
        onDispatchRejected = {
            closeTcpConnection(connKey, conn, graceful = false, reason = "SSH IO 派发被拒绝")
        },
    ) {
        val buffer = ByteBuffer.allocateDirect(relayBufferSize())
        var cleanEof = false
        // socksChannel 是非阻塞的: read 返回 0 = 暂无数据, 必须退避。否则空闲连接忙轮询
        // 烧满一核并占死一条 ssh-io 线程 (池饱和后新连接全被 0x05 拒)。
        // 1ms 起步、翻倍至 8ms 上限, 有数据即复位 —— 有流量时零额外延迟, 空闲时 CPU 近 0。
        var idleSleepMs = RELAY_IDLE_SLEEP_MIN_MS
        try {
            @Suppress("LoopWithTooManyJumpStatements") // EOF break + 中断 break 各自语义明确
            while (socksChannel.isOpen && conn.state == TcpConnection.TcpState.Established) {
                buffer.clear()
                val read = socksChannel.read(buffer)
                if (read == -1) {
                    cleanEof = true
                    break
                }
                if (read > 0) {
                    idleSleepMs = RELAY_IDLE_SLEEP_MIN_MS
                    buffer.flip()
                    val payload = ByteArray(read)
                    buffer.get(payload)
                    writeTcpPayloadToTun(conn, payload, 0, payload.size)
                } else {
                    try {
                        Thread.sleep(idleSleepMs)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    idleSleepMs = (idleSleepMs * 2).coerceAtMost(RELAY_IDLE_SLEEP_MAX_MS)
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "SOCKS5 relay read ended: ${e.message}")
            VpnController.appLogThrottled(
                "回程中继异常终止 · 本地代理 → 浏览器 (${conn.dstIp.hostAddress}:${conn.dstPort}) — ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "回程中继异常终止",
            )
        } finally {
            closeTcpConnection(connKey, conn, graceful = cleanEof, reason = "远端 EOF")
        }
    }
}

// —— 资源档位读点 (P0): 全部在**连接建立时**读一次, 新参数只对新连接生效 --------

@Suppress("ktlint:standard:function-signature") // 单行签名 + 多行链式表达式: 两规则互斥
private fun TcpStateMachine.maxPendingReturnBytes(): Int =
    resource?.limits?.limits?.pendingReturnBytes ?: MAX_PENDING_RETURN_BYTES

private fun TcpStateMachine.relayBufferSize(): Int = resource?.limits?.limits?.relayBufferBytes ?: RELAY_BUFFER_SIZE
