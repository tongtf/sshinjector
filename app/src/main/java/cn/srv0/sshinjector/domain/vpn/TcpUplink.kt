package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import java.io.IOException
import java.nio.ByteBuffer

/*
 * 上行面 (客户端 -> 隧道): forwardToSocks 的直写 + 队列优先闸门、通道未就绪时的
 * pendingUpstream 缓存与单轮排空 (UplinkDrain), 以及写不动时的可见化日志。
 *
 * 全部是 TcpStateMachine 的同包扩展 (UplinkDrain 是独立 object)。三条不变量见 UplinkDrain
 * KDoc: 写只在 uplinkWriteLock 内、排空期间另一条路径让路、任何失败都结束本轮。
 */
private const val MAX_PENDING_UPSTREAM_BYTES = 512 * 1024L // 通道就绪前可缓存的上行数据上限 (≥ 通告窗口)
private const val UPSTREAM_WAIT_LOG_THROTTLE_MS = 3_000L // "上行等待通道" 告警节流 (需比 10s 更密才可见)
private val IS_DEBUG = Log.isLoggable("PacketProcessor", Log.DEBUG)

private const val TAG = TcpStateMachine.TAG

/** 上行缓存入队; 返回 false = 队列满, 调用方需按丢弃处理 (靠客户端重传兜底)。 */
private fun TcpStateMachine.bufferPendingUpstream(
    conn: TcpConnection,
    buffer: ByteBuffer,
    payloadStart: Int,
    payloadLength: Int,
): Boolean =
    synchronized(conn.pendingUpstreamLock) {
        if (conn.pendingUpstreamBytes >= maxPendingUpstreamBytes()) return false
        conn.pendingUpstream.addLast(buffer.array().copyOfRange(payloadStart, payloadStart + payloadLength))
        conn.pendingUpstreamBytes += payloadLength.toLong()
        true
    }

/**
 * 通道就绪后按序下发缓存的上行数据并补 ACK (P1-8: 队列优先 + **单轮不重试**)。
 *
 * 旧实现在写 0 / IOException 之后把数据放回队首**继续 `while(true)`**: loopback 缓冲满时
 * 写 0 会持续一整轮背压, 同一条连接把 packetLoop/建连协程钉死; 通道坏掉时更是
 * "放回队首 → 再写 → 再抛"的无限循环。现在两条路径都**结束本轮**:
 * - 写不动 → 未写部分留在队首, 由客户端 RTO 重传 (重传包会再走
 *   `forwardToSocks` 的队列优先闸门) 或下一条新数据触发;
 * - 通道坏 → 关连接 (数据已无法交付, 让客户端重连, 而不是留在队列里自旋)。
 *
 * 队列顺序与记账 (forwardedBytes) 都在 [UplinkDrain] 里, 本函数只补 ACK / 日志 / 关闭。
 *
 * @return true = 队列已排空 (此后新数据可以直接写, 不会越过旧数据);
 *   false = 写不动 (未写部分已放回队首) / 另一条路径正在排空 / 通道坏掉 (连接已关闭)。
 */
internal fun TcpStateMachine.flushPendingUpstream(conn: TcpConnection): Boolean {
    val channel = conn.socksChannel ?: return false
    // write 必须是最后一个形参 (既有测试按位置绑定 drain(conn, write)), 计数放它后面
    val result = UplinkDrain.drain(conn, { buf -> channel.write(buf) }, lockWaits)
    if (result.written > 0) {
        // 只按**真实写入**的字节补 ACK: 未写部分没有推进 forwardedBytes, 客户端会重传
        sendAckToBrowser(conn)
        val partialNote = if (result.drained) "" else " (部分)"
        VpnController.appLogThrottled(
            "上行缓存已补发 · ${target(conn)} — ${result.written}B$partialNote",
            level = LogLevel.INFO,
            throttleKey = "上行缓存已补发",
        )
    }
    return when {
        result.failed -> {
            val detail = result.error?.let { "${it::class.simpleName}:${it.message}" } ?: "通道已坏"
            Log.w(TAG, "flushPendingUpstream write failed for conn ${conn.id}: $detail")
            VpnController.appLogThrottled(
                "上行转发失败 · ${target(conn)} — $detail (关闭连接等客户端重连)",
                level = LogLevel.WARNING,
                throttleKey = "上行转发失败",
            )
            closeTcpConnection(conn.key, conn)
            false
        }
        // 另一条路径正在排空: 本轮不写、不 ACK。并发排空会打乱字节序 (见 uplinkFlushing)
        result.busy -> false
        result.drained -> true
        else -> {
            // 滞留必须可见: 队列里有数据但通道写不动时, packetLoop 会一直返回 0 (不 ACK),
            // 现场只剩"客户端反复重传 + 下行 0B", 与"远端不回话"完全同形。
            logUpstreamStall(conn)
            false
        }
    }
}

/** 上行缓存写不动 (背压) 的可见化: 与「上行背压丢段」同一类现场, 但数据还在队列里。 */
private fun TcpStateMachine.logUpstreamStall(conn: TcpConnection) {
    VpnController.appLogThrottled(
        "上行缓存滞留 · ${target(conn)} — 队列 ${conn.pendingUpstreamBytes}B 写不动, " +
            "不 ACK, 等客户端重传 (通道背压)",
        level = LogLevel.WARNING,
        throttleKey = "上行缓存滞留",
    )
}

/**
 * 将 TCP 数据转发到 SOCKS5/隧道通道。
 * @return 实际写入字节数 (0 = 未写入, 调用方不推进 forwardedBytes/不 ACK, 浏览器整段重传;
 *   0 < return < payloadLength = 部分写, 只推进已写处)。
 */
@Suppress("ReturnCount") // 背压/降级路径各自早退, 调用方按返回值分派
internal fun TcpStateMachine.forwardToSocks(
    conn: TcpConnection,
    buffer: ByteBuffer,
    payloadStart: Int,
    payloadLength: Int,
    payloadSeq: Long,
): Int {
    // F7: 没有通道时拒绝
    if (conn.state != TcpConnection.TcpState.Established || conn.socksChannel == null) {
        Log.w(
            TAG,
            "forwardToSocks: conn ${conn.id} not established or no channel (state=${conn.state}), " +
                "dropping ${payloadLength}B",
        )
        // 缓存而不是丢弃: 丢弃 + 不 ACK 会让客户端按 RTO 无限重传 (实测 1 分钟 5MB 上行 /
        // 147KB 实际送出, 表现为 Play 点下载完全无反应)。队列满才真丢。
        val buffered = bufferPendingUpstream(conn, buffer, payloadStart, payloadLength)
        upstreamBufferedBytes.addAndGet(if (buffered) payloadLength.toLong() else 0L)
        VpnController.appLogThrottled(
            "上行等待通道 · ${target(conn)} — " +
                "(state=${conn.state}, 队列 ${conn.pendingUpstreamBytes}B) ${payloadLength}B" +
                if (buffered) " 已缓存" else " 队列满·丢弃等重传",
            windowMs = UPSTREAM_WAIT_LOG_THROTTLE_MS,
            level = LogLevel.INFO,
            throttleKey = "上行等待通道",
        )
        return 0
    }

    val socksChannel = conn.socksChannel ?: return 0
    // **队列优先闸门 (P1-8)**: 建连期间缓存的上行数据必须先送出。`markEstablished` 早于
    // flush 置 Established, packetLoop 的新数据一旦走下面这段直写, 旧队列就被**越过** ——
    // 隧道侧字节序错乱 (本栈没有重排, 也没有隧道级重传), 这条连接从此永久坏掉。
    //
    // 排空失败 (写不动 / 另一条路径正在排空) 时本轮**不写、不 ACK、不推进 forwardedBytes**:
    // 客户端按 RTO 重传这一段, 重传包就是天然的重试触发点, 不需要额外定时器/协程。
    val queuedOrFlushing =
        synchronized(conn.pendingUpstreamLock) {
            conn.pendingUpstreamBytes > 0 || conn.uplinkFlushing
        }
    if (queuedOrFlushing && !flushPendingUpstream(conn)) return 0

    val uplinkLockStartNs = System.nanoTime()
    synchronized(conn.uplinkWriteLock) {
        lockWaits.recordUplink(uplinkLockStartNs)
        // 排空可能刚刚推进了 forwardedBytes (本轮自己, 或建连协程的并发 flush): 此时手里的包
        // 就是被排空并 ACK 覆盖的那段重传, 再写一遍会在隧道侧产生重复字节。丢给 ACK/重传即可。
        val expectedNow = (conn.browserSeq + 1 + conn.forwardedBytes) and TcpStateMachine.UINT32_MASK
        if (payloadSeq and TcpStateMachine.UINT32_MASK != expectedNow) return 0
        if (conn.state == TcpConnection.TcpState.Closed) return 0

        try {
            buffer.position(payloadStart)
            buffer.limit(payloadStart + payloadLength)
            // 非阻塞写: loopback 缓冲满 (SSH 背压) 时返回已写字节数,
            // 调用方只 ACK 到已写处, 浏览器重传剩余部分 —— packetLoop 不被单连接拖死。
            while (buffer.hasRemaining()) {
                val written = socksChannel.write(buffer)
                if (written == 0) {
                    // 关键监控点: 丢段只靠客户端重传, 是"上行暴涨/下载卡死"的唯一早期信号。
                    val dropped = buffer.remaining()
                    val total = droppedByBackpressure.addAndGet(dropped.toLong())
                    VpnController.appLogThrottled(
                        "上行背压丢段 · ${conn.dstIp.hostAddress}:${conn.dstPort} — 本次 ${dropped}B " +
                            "等待客户端重传 (累计 ${total}B)",
                        level = LogLevel.WARNING,
                        throttleKey = "上行背压丢段",
                    )
                    if (IS_DEBUG) {
                        Log.d(
                            TAG,
                            "forwardToSocks: backpressure, wrote ${payloadLength - buffer.remaining()}" +
                                "/${payloadLength}B for conn ${conn.id}",
                        )
                    }
                    break
                }
            }
            return payloadLength - buffer.remaining()
        } catch (e: IOException) {
            Log.e(TAG, "forwardToSocks failed", e)
            VpnController.appLogThrottled(
                "上行转发失败 · ${conn.dstIp.hostAddress}:${conn.dstPort} — ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "上行转发失败",
            )
            stats.addError()
            closeTcpConnection(conn.key, conn)
            return 0
        }
    }
}

private fun TcpStateMachine.maxPendingUpstreamBytes(): Long =
    (resource?.limits?.limits?.pendingUpstreamBytes ?: MAX_PENDING_UPSTREAM_BYTES.toInt()).toLong()

/** [UplinkDrain.drain] 的单轮结果。 */
internal data class UplinkDrainResult(
    /** 队列是否已排空 (true = 之后的新数据可以直接写, 不会越过旧数据)。 */
    val drained: Boolean,
    /** 本轮真正写进通道的字节数 (调用方据此补一次累积 ACK)。 */
    val written: Int,
    /** 另一条路径正在排空: 本轮什么都没写, 调用方**不得**越过队列。 */
    val busy: Boolean = false,
    /** 写通道抛了 IOException: 调用方必须关闭连接 (数据已无法交付)。 */
    val failed: Boolean = false,
    val error: IOException? = null,
)

/**
 * 上行排队数据的**单轮**下发策略 (P1-8)。
 *
 * 为什么单独抽出来: "写 0 之后怎么走"和"通道坏掉怎么走"这两条路径在旧实现里都是
 * `while (true)` 自旋 —— 写 0 把数据放回队首后**立刻**再写同一段 (loopback 缓冲满时写 0
 * 会持续一整轮背压, packetLoop 被一条连接钉住); 通道坏掉时则是"放回队首 → 再写 → 再抛"
 * 的无限循环。两者都只能靠真机复现, 所以策略与 SocketChannel 解耦: 这里只做
 * "取队首 → 非阻塞写 → 记账", 生产由 [TcpStateMachine.flushPendingUpstream] 补 ACK / 日志 /
 * 关闭, 单测直接注入脚本化的 write (返回 0 / 抛 ClosedChannelException)。
 *
 * 三条不变量 (违反任何一条 = 不可恢复的字节序错乱或无限自旋):
 * 1. 所有写都在 [TcpConnection.uplinkWriteLock] 内 —— 建连协程与 packetLoop
 *    两条线程都写同一个通道, 不串行化就会交错;
 * 2. 排空期间 [TcpConnection.uplinkFlushing] 置位, 另一条路径**让路**
 *    (返回 [UplinkDrainResult.busy], 不写) —— 队首取出后计数已归零, 只靠计数判空会漏掉
 *    "正在写的那一块";
 * 3. 任何失败都**结束本轮**: 未写部分放回队首 / 由调用方关连接, 绝不在原地重试。
 */
internal object UplinkDrain {
    /**
     * 两参重载: 既有调用 `drain(conn, write)` 与 `drain(conn) { … }` 两种形态都必须继续成立
     * (write 既是第 2 个位置参数, 又是尾 lambda 的目标), 加不了第三个带默认值的形参 —— 见 [drain]。
     */
    fun drain(
        conn: TcpConnection,
        write: (ByteBuffer) -> Int,
    ): UplinkDrainResult = drain(conn, write, null)

    @Suppress("ReturnCount") // 排空 / 让路 / 写不动 / 通道坏各有明确出口, 合并反而绕
    fun drain(
        conn: TcpConnection,
        write: (ByteBuffer) -> Int,
        // 锁等待计数 (流 9): null = 不计数 (单测直接注入脚本化 write 时不需要状态机)
        lockWaits: LockWaits?,
    ): UplinkDrainResult {
        synchronized(conn.pendingUpstreamLock) {
            if (conn.uplinkFlushing) return UplinkDrainResult(drained = false, written = 0, busy = true)
            if (conn.pendingUpstreamBytes <= 0) return UplinkDrainResult(drained = true, written = 0)
            conn.uplinkFlushing = true
        }
        var total = 0
        try {
            while (true) {
                val data: ByteArray
                synchronized(conn.pendingUpstreamLock) {
                    data = conn.pendingUpstream.removeFirstOrNull()
                        ?: return UplinkDrainResult(drained = true, written = total)
                    conn.pendingUpstreamBytes -= data.size.toLong()
                }
                var chunkWritten = 0
                var failure: IOException? = null
                // 写 + 记账同锁: 与 forwardToSocks 的 seq 复核互斥, 避免"检查后被并发排空插队"
                val lockStartNs = System.nanoTime()
                synchronized(conn.uplinkWriteLock) {
                    lockWaits?.recordUplink(lockStartNs)
                    try {
                        val buf = ByteBuffer.wrap(data)
                        while (buf.hasRemaining()) {
                            val n = write(buf)
                            if (n <= 0) break
                            chunkWritten += n
                        }
                    } catch (e: IOException) {
                        failure = e
                    }
                    if (chunkWritten > 0) {
                        synchronized(conn) { conn.forwardedBytes += chunkWritten.toLong() }
                    }
                }
                total += chunkWritten
                if (failure != null) {
                    // 通道已坏: 未写部分放回队首 (语义上仍属未交付), 由调用方关闭连接。
                    restore(conn, data, chunkWritten)
                    return UplinkDrainResult(
                        drained = false,
                        written = total,
                        failed = true,
                        error = failure,
                    )
                }
                if (chunkWritten < data.size) {
                    // 写 0 / 部分写: 未写部分放回队首并**结束本轮**。下一轮由客户端 RTO 重传
                    // (重传包会再走 forwardToSocks 的队列优先闸门) 拉起, 不需要自旋。
                    restore(conn, data, chunkWritten)
                    return UplinkDrainResult(drained = false, written = total)
                }
            }
        } finally {
            synchronized(conn.pendingUpstreamLock) { conn.uplinkFlushing = false }
        }
    }

    /** 未写部分放回队首 (整块未写时不复制 —— 背压路径每轮一条, 不值得多一次分配)。 */
    private fun restore(
        conn: TcpConnection,
        data: ByteArray,
        alreadyWritten: Int,
    ) {
        if (alreadyWritten >= data.size) return
        val rest = if (alreadyWritten == 0) data else data.copyOfRange(alreadyWritten, data.size)
        synchronized(conn.pendingUpstreamLock) {
            conn.pendingUpstream.addFirst(rest)
            conn.pendingUpstreamBytes += rest.size.toLong()
        }
    }
}
