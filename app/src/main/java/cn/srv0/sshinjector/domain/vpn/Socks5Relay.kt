package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.channels.CancelledKeyException
import java.nio.channels.SelectionKey

/*
 * 中继与背压面: 回程 (SSH → 客户端) 的读取与写回、上行 (客户端 → SSH) 的出向闸入队、
 * pendingWrites 排空、OP_READ 的暂停/恢复, 以及"零回程/空转通道"两条诊断。
 *
 * 全部是 [Socks5Connection] 的同包扩展函数。锁纪律与拆分前完全一致:
 * - interestOps 的 RMW 一律自取 backpressureLock (可重入, 闸内回调调用也安全);
 * - pendingWrites 的 add/poll/write 在锁外, 只有"判空 + 清 OP_WRITE"进临界区;
 * - 上行写入只走 outgoingGate (Channel + 连接级单槽), 数据不丢、不重排。
 */

/** 回程写入 TUN 超过此时长就告警: 它会把 JSch 读线程拖住 (管道 32KB→1MB 后仍是会话级风险)。 */
private const val SLOW_TUN_WRITE_WARN_MS = 300L

/** 已写 SSH 但读回 0B 持续这么久 → 打「隧道无回程」, 每条连接只打一次。 */
private const val ZERO_RETURN_WARN_MS = 5000L

internal fun Socks5Connection.handleWrite(key: SelectionKey) {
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
    } catch (e: CancelledKeyException) {
        close()
    }
}

/**
 * 启动反向中继: 从 SSH 隧道读取数据写回 SOCKS5 客户端。
 * 跑在 sshIoDispatcher (动态池), 每个活跃连接占 1 个专用线程而非共享 Dispatchers.IO;
 * 连接级 64KB buffer 全程复用, 回调以 (data, offset, len) 零拷贝传递。
 */
internal fun Socks5Connection.startRelayFromTarget() {
    val tunnel = targetTunnel ?: return
    val input = tunnel.inputStream ?: return
    val conn = this

    // L16: 经 helper 派发。溢出也满时不会再有协程体可跑, finally 里的收尾永远不会执行,
    // 所以拒绝路径必须自己关闭连接 (恰好一次), 否则连接挂到 300s 陈旧清理。
    sshIoDispatcher.launchSshTask(
        scope,
        onDispatchRejected = { conn.close() },
    ) {
        val readBuffer = ByteBuffer.allocate(readBufferBytes)
        // 延迟查找回调: pendingTunCallbacks 由 TcpStateMachine.registerTunCallback 预先登记,
        // 连接对象先于回调创建 (SYN 处理阶段), 因此不能在构造时解析
        val callback = pendingTunCallbacksRef?.get(tunCallbackKey)
        if (IS_DEBUG_SOCKS5) {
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
                    val eof = classifyTargetEof(tunnel.transportAlive, remoteEof = true)
                    pendingTargetEofCallbacksRef?.remove(tunCallbackKey)?.invoke(eof)
                    // 直连 SOCKS 路径的回程是 pendingWrites 异步写: 远端 clean EOF 后
                    // 必须等队列排空再 close(), 否则最后一段会被事件环 cancel 丢掉。
                    // TUN 直通回调路径不经过队列 (队列空), 这里等价于立即关闭。
                    conn.closeWhenReturnFlushed()
                    break
                }
                if (read > 0) {
                    lastActivity = System.currentTimeMillis()
                    // 必须在 callback **之前**计数: callback 走 writeTcpPayloadToTun →
                    // TunSink.writeBlocking (队列满时会阻塞); 之后再计数会把"SSH 其实读到了"
                    // 的字节藏起来, 零回程诊断就把"回程堵在 TUN 写"误判成"远端没回话"。
                    fromTunnelTotal.addAndGet(read.toLong())
                    if (IS_DEBUG_SOCKS5) {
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
                val eof = classifyTargetEof(tunnel.transportAlive, remoteEof = false)
                pendingTargetEofCallbacksRef?.remove(tunCallbackKey)?.invoke(eof)
                conn.closeWhenReturnFlushed()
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
            val eof = classifyTargetEof(tunnel.transportAlive, remoteEof = false)
            pendingTargetEofCallbacksRef?.remove(tunCallbackKey)?.invoke(eof)
            conn.close()
        } finally {
            if (IS_DEBUG_SOCKS5) Log.d("Socks5Connection", "[conn=$id] relayFromTarget coroutine exiting")
        }
    }
}

/**
 * 出向写协程: 挂起接收 Channel 数据并写 SSH。
 * for 循环在无数据时挂起(不占线程), 阻塞 IO 跑在 Dispatchers.IO。
 */
internal fun Socks5Connection.startSshWriteLoop() {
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
 * 转发数据到 SSH 隧道 (SOCKS5 Client → SSH Tunnel)
 * 仅在 eventLoop 线程调用 (handleRead 的 Relaying 分支)。
 */
internal fun Socks5Connection.enqueueToSsh() {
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
internal fun Socks5Connection.enqueuePreconnectedData(data: ByteArray) {
    if (state != SocksState.Relaying) return
    enqueueData(data)
}

/**
 * 出向入队统一入口: 入闸 (双检 trySend, 满则锁内挂单槽 + 暂停 OP_READ),
 * 成功/挂槽都算"已接受"。
 */
private fun Socks5Connection.enqueueData(data: ByteArray) {
    outgoingGate.enqueue(data)
    lastActivity = System.currentTimeMillis()
    bytesToTunnel.addAndGet(data.size.toLong())
}

/**
 * 请求关闭, 但先把 [Socks5Connection.pendingWrites] 里的回程写完。
 *
 * 两个调用点: 远端 clean EOF (`relayFromTarget` 读到 -1) 与客户端上行 EOF
 * ([Socks5Connection.handleRead] 读到 -1) —— 两者都可能在队列里还压着写给客户端的字节。
 *
 * 调用序: 置 [Socks5Connection.closeAfterFlush] **先于**判空 —— 这样事件环只有两种收尾方式:
 * ① 它先排空并看到标志 (关), ② 我们看到空队列 (关); 两者交叉也只会关一次
 * ([Socks5Connection.close] 幂等)。判空若在置标志之前, 事件环可能"排空 → 读标志 false → 清 OP_WRITE"
 * 之后我们再置标志并读到空, 仍然会由我们关, 所以其实也安全 —— 但先置标志让
 * "事件环排空即关"这条路径覆盖更长, 减少一次线程切换。
 */
internal fun Socks5Connection.closeWhenReturnFlushed() {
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
 * 解除背压: 恢复本地 OP_READ。由 BackpressureGate 在锁内回填单槽成功后回调,
 * 也由 onTargetConnected 在通道就绪时调用 (放开 Connecting 期间按下的读)。
 * 不直接持有任何闸状态。
 *
 * interestOps 的 RMW 自取 [Socks5Connection.backpressureLock] (可重入, 闸内回调调用也安全):
 * 它与 sendReply(加 OP_WRITE) / handleWrite(去 OP_WRITE) 并发, 丢一次 OP_READ 位
 * 就是连接此后再也不会被读 —— 永久卡死。
 */
internal fun Socks5Connection.resumeLocalReadOps() {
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
 * interestOps 的 RMW 自取 [Socks5Connection.backpressureLock] (可重入)。
 */
internal fun Socks5Connection.suspendLocalRead() {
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
internal fun Socks5Connection.targetForLog(): String = resolvedRemoteHost ?: remoteHost ?: "?"

/**
 * 「已写未读」看门狗: 写进 SSH 但一直读不回, 是最难排的一类故障 ——
 * `隧道通道就绪` 正常、所有丢弃计数为 0、SSH 侧也无异常, 只能等到 30s 客户端
 * 放弃时才从 `隧道零回程` 里看到结果。这里 5s 就报, 并带上 `sessionId`:
 * **同会话多个通道一起无回程 = JSch 读线程被某通道的管道拖死 (会话级冻结)**;
 * 只有本连接无回程 = 远端对这个主机不应答 —— 两者排障方向完全相反。
 */
internal fun Socks5Connection.reportZeroReturnIfNeeded() {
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
 * 上行/下行都是 0B。这是 [Socks5Connection.close] 里 `隧道侧零回程` 的盲区 —— 那条要求
 * `toTunnelTotal > 0`, 0B/0B 时一句话都不打, 于是「网络探测失败 · tunnel closed with 0B
 * before status line」在现场无处归因 (2026-10-19 真机 4 次/会话, 服务器侧端点 IPv4/IPv6 各 12/12 正常,
 * 却判不出是本栈没写出还是远端秒关)。
 *
 * `客户端已交 N` = [Socks5Connection.bytesToTunnel] (已进本栈出向闸的字节):
 * - N > 0 = 客户端请求已被本栈读走, 却没写进 SSH 通道就 EOF → 通道打开即被远端/sshd 关;
 * - N == 0 = 客户端压根没发东西, sshd 关了一条静默通道。
 * 只在**远端先关**时记录: 本栈自己 close() 会先把 state 置 Closed, 走不到这里。
 */
private fun Socks5Connection.reportEmptyChannelCloseIfNeeded(tunnel: TunnelChannel) {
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
