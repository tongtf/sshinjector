package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * 组包面: SYN-ACK / 纯 ACK / 回程数据段 / 关闭包的 TCP+IP 头构造, 以及所有包共用的
 * ack 号 (browserAckNumber)、SYN 选项解析 (Window Scale) 与 u32 序号比较 (RFC 1982)。
 *
 * 全部是 TcpStateMachine 的同包扩展: 只读连接快照字段 (srcIpBytes/dstIpBytes/serverSeq/
 * clientFinSeen/...), 不持锁、不改状态; 唯一的写是 buildTcpResponsePacket/buildSynAckPacket
 * 对 serverSeq/synAckSeq 的既有推进 (与拆分前逐字节一致)。
 */
private const val ADVERTISED_WINDOW = 65535

/**
 * 本端在 SYN-ACK 中通告的窗口缩放因子 (客户端据此放大我们回的 window 字段)。
 *
 * shift=0 时上行发送窗口被 65535 封顶 —— 单流吞吐 ≈ 64KB / ACK 往返,
 * 本机进程内 ACK 往返约 0.5~2ms, 即 0.3~1.0Gbps, 2.5G 局域网下是硬瓶颈。
 * 3 → 65535<<3 ≈ 512KB, 2ms 往返仍可跑 2Gbps, 且不需要我们真的缓存半 MB
 * (上行写不进 loopback 就不 ACK, 由客户端重传, 见 forwardToSocks)。
 * 客户端 SYN 未带 WS 选项时无法缩放, 仍是 64KB —— 这是协议限制。
 */
private const val ADVERTISED_WSCALE_SHIFT = 3
private const val MAX_WINDOW_SCALE = 14 // RFC 7323 上限, 防畸形 SYN 溢出
private val IS_DEBUG = Log.isLoggable("PacketProcessor", Log.DEBUG)

private const val TAG = TcpStateMachine.TAG

/**
 * 写 SYN-ACK 并按写入结果发布 [TcpConnection.synAckWritten] (F3)。
 *
 * 旧实现无条件置位: `TunSink.write` 是**非阻塞**的 (队列满即丢), 写失败时客户端仍在
 * SYN_SENT, 而回程闸门以为它已收到 —— 随后的回程数据直写 TUN 被客户端丢弃, `serverSeq`
 * 却已推进, 本栈没有重传 → 该段永久丢失, 连接卡到 300s 陈旧清理。
 *
 * 写失败时不置位: 回程继续留在 `pendingReturn`, 由客户端 SYN 重传触发的补发放行。
 *
 * @return true = 已写入 TUN
 */
internal fun TcpStateMachine.writeSynAck(
    conn: TcpConnection,
    packet: ByteArray,
): Boolean {
    val ok = tunWriterProvider()?.write(packet) ?: false
    if (ok) conn.synAckWritten = true
    return ok
}

/**
 * 解析 SYN 选项区中的 Window Scale (kind=3, RFC 7323), 返回 shift count (clamp 0..14)。
 * 未提供或畸形返回 null。
 *
 * 严格限界: option len < 2 或越界立即终止 —— 解析跑在 packetLoop 单线程上,
 * 死循环 = 整个 VPN 断流, 任何畸形输入都必须有界退出。
 */
internal fun TcpStateMachine.parseSynWindowScale(
    buffer: ByteBuffer,
    start: Int,
    end: Int,
): Int? {
    var p = start
    var scale: Int? = null
    while (p < end) {
        val kind = buffer.get(p).toInt() and 0xFF
        if (kind == 0) return null // EOL
        if (kind == 1) {
            p += 1 // NOP 单字节
        } else {
            if (p + 1 >= end) return null
            val len = buffer.get(p + 1).toInt() and 0xFF
            if (len < 2 || p + len > end) return null // 畸形: 越界/零长
            if (kind == 3 && len == 3) {
                scale = (buffer.get(p + 2).toInt() and 0xFF).coerceIn(0, MAX_WINDOW_SCALE)
                return scale
            }
            p += len
        }
    }
    return scale
}

private fun TcpStateMachine.windowShift(): Int = resource?.limits?.limits?.windowScale ?: ADVERTISED_WSCALE_SHIFT

/**
 * 本端回包的 ack 号 = 客户端下一个**未被确认**的序号。
 * = ISN +1(占用 SYN) + forwardedBytes(已转发载荷) + clientFinSeen(客户端 FIN 占用的那一个)。
 *
 * 三个组包函数 (数据 / 纯 ACK / 关闭) 必须共用它, 否则会出现"数据包 ack 覆盖了 FIN、
 * 关闭包又退回去"的矛盾确认, 客户端据此重传。见 [TcpConnection.clientFinSeen]。
 */
internal fun TcpStateMachine.browserAckNumber(conn: TcpConnection): Long =
    (conn.browserSeq + 1 + conn.forwardedBytes + if (conn.clientFinSeen) 1L else 0L) and TcpStateMachine.UINT32_MASK

/**
 * 构建反向 IP/TCP 响应包: src ↔ dst 互换 (支持 IPv4/IPv6)。
 * 每段 1 分配 (ByteBuffer) + 1 拷贝 (payload), 返回的数组即 buffer 本身, 无二次拷贝。
 */
internal fun TcpStateMachine.buildTcpResponsePacket(
    conn: TcpConnection,
    payload: ByteArray,
    payloadOffset: Int,
    payloadLength: Int,
): ByteArray? {
    try {
        val srcPort = conn.dstPort
        val dstPort = conn.srcPort
        val srcIp = conn.dstIpBytes
        val dstIp = conn.srcIpBytes
        val isIPv6 = srcIp.size == 16

        val seqNum = conn.serverSeq
        val ackNum = browserAckNumber(conn)

        conn.serverSeq = (seqNum + payloadLength) and TcpStateMachine.UINT32_MASK

        val tcpHeaderLen = 20
        val ipHeaderLen = if (isIPv6) 40 else 20
        val totalLen = ipHeaderLen + tcpHeaderLen + payloadLength

        val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

        PacketWriter.writeIpHeader(
            packet,
            srcIp,
            dstIp,
            totalLen,
            l4Len = tcpHeaderLen + payloadLength,
            protocol = 6,
            ipv4Flags = 0,
        )
        PacketWriter.writeTcpHeader(
            packet,
            srcPort,
            dstPort,
            seqNum,
            ackNum,
            flagsWord = 0x5018,
            window = ADVERTISED_WINDOW,
        )

        packet.put(payload, payloadOffset, payloadLength)

        if (!isIPv6) {
            PacketWriter.writeIpv4HeaderChecksum(packet, ipHeaderLen)
        }
        PacketWriter.writeTcpChecksum(packet, ipHeaderLen, payloadLength + tcpHeaderLen, srcIp, dstIp)

        if (!isIPv6) {
            if (IS_DEBUG) Log.d(TAG, "TCP resp (${totalLen}B) conn=${conn.id}")
        }

        return packet.array()
    } catch (e: Exception) {
        Log.e(
            TAG,
            "buildTcpResponsePacket failed: ${e::class.simpleName}: conn.srcIp.size=${conn.srcIp.address.size} " +
                "payload.size=$payloadLength",
            e,
        )
        VpnController.appLogThrottled(
            "组包失败 · TCP 回程响应 — ${e::class.simpleName}: ${e.message} (数据被丢弃)",
            level = LogLevel.ERROR,
            throttleKey = "组包失败",
        )
        return null
    }
}

/**
 * 构建 SYN-ACK 包 (支持 IPv4/IPv6)
 */
internal fun TcpStateMachine.buildSynAckPacket(conn: TcpConnection): ByteArray? {
    try {
        val srcPort = conn.dstPort
        val dstPort = conn.srcPort
        val srcIp = conn.dstIpBytes
        val dstIp = conn.srcIpBytes
        val isIPv6 = srcIp.size == 16

        val seqNum = conn.serverSeq
        val ackNum = conn.browserSeq + 1

        if (conn.synAckSeq >= 0) {
            // 重传: 复用原 ISN, 绝不再次推进 serverSeq (客户端会丢弃 seq 变化的 SYN-ACK)
            return buildSynAckWithSeq(conn, conn.synAckSeq, ackNum)
        }
        conn.synAckSeq = seqNum
        conn.serverSeq = (seqNum + 1) and TcpStateMachine.UINT32_MASK

        return buildSynAckWithSeq(conn, seqNum, ackNum)
    } catch (e: Exception) {
        Log.e(TAG, "buildSynAckPacket failed: ${e::class.simpleName}: ${e.message}", e)
        VpnController.appLogThrottled(
            "组包失败 · SYN-ACK — ${e::class.simpleName}: ${e.message}",
            level = LogLevel.ERROR,
            throttleKey = "组包失败",
        )
        return null
    }
}

/**
 * 组装 SYN-ACK 包 (seq/ack 由调用方给定, 重传时复用原 ISN, 见 [buildSynAckPacket])。
 * TCP 选项: MSS 恒有; Window Scale 仅当客户端 SYN 提供时回显 (RFC 7323 协商)。
 *
 * 回显的 shift 是**本端**的通告窗口缩放 (客户端据此放大我们发给它的 window 字段):
 * 用 [ADVERTISED_WSCALE_SHIFT] 而不是 0 —— 0 时上行发送窗口被 65535 封顶,
 * 单流吞吐 = 64KB / ACK 往返 (本机进程间 ~0.5ms → 约 1Gbps), 是 2.5G 场景的硬瓶颈。
 * 放大后本端并不额外缓存数据: 段仍逐段转给 loopback, 写不进去就不 ACK 让客户端重传
 * (见 forwardToSocks), loopback 缓冲与 [ADVERTISED_WINDOW] 是配套的 —— 见
 * [LOOPBACK_SOCKET_BUFFER_BYTES]。SACK 不回显 (从不发送 SACK 块)。
 */
internal fun TcpStateMachine.buildSynAckWithSeq(
    conn: TcpConnection,
    seqNum: Long,
    ackNum: Long,
): ByteArray? {
    try {
        val srcPort = conn.dstPort
        val dstPort = conn.srcPort
        val srcIp = conn.dstIpBytes
        val dstIp = conn.srcIpBytes
        val isIPv6 = srcIp.size == 16
        val wscale = conn.clientWscaleOffered
        val tcpHeaderLen = if (wscale != null) 28 else 24
        val ipHeaderLen = if (isIPv6) 40 else 20
        val totalLen = ipHeaderLen + tcpHeaderLen

        val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

        PacketWriter.writeIpHeader(
            packet,
            srcIp,
            dstIp,
            totalLen,
            l4Len = tcpHeaderLen,
            protocol = 6,
            ipv4Flags = 0,
        )
        // TCP Header: SYN+ACK (dataOffset = tcpHeaderLen/4)
        PacketWriter.writeTcpHeader(
            packet,
            srcPort,
            dstPort,
            seqNum,
            ackNum,
            flagsWord = ((tcpHeaderLen / 4) shl 12) or 0x12,
            window = ADVERTISED_WINDOW,
        )
        // 选项: [MSS] (+ [NOP WScale shift=ADVERTISED_WSCALE_SHIFT] 当客户端提供 WS)
        val mss = maxTcpSegment(isIPv6)
        packet.put(0x02)
        packet.put(0x04)
        packet.putShort(mss.toShort())
        if (wscale != null) {
            packet.put(0x01) // NOP (对齐惯例)
            packet.put(0x03)
            packet.put(0x03)
            packet.put(windowShift().toByte()) // 本端通告窗口的缩放因子 (上行 64KB 封顶的解法)
        }

        if (!isIPv6) {
            PacketWriter.writeIpv4HeaderChecksum(packet, ipHeaderLen)
        }
        PacketWriter.writeTcpChecksum(packet, ipHeaderLen, tcpHeaderLen, srcIp, dstIp)

        if (!isIPv6) {
            if (IS_DEBUG) {
                val hex = packet.array().copyOfRange(0, totalLen).joinToString("") { "%02x".format(it) }
                Log.d(TAG, "SYN-ACK packet (${totalLen}B): $hex")
            }
        }

        return packet.array()
    } catch (e: Exception) {
        Log.e(TAG, "buildSynAckWithSeq failed: ${e::class.simpleName}: ${e.message}", e)
        VpnController.appLogThrottled(
            "组包失败 · SYN-ACK — ${e::class.simpleName}: ${e.message}",
            level = LogLevel.ERROR,
            throttleKey = "组包失败",
        )
        return null
    }
}

/**
 * 构建纯 ACK 包 (无 payload), 确认浏览器已发送的数据
 */
internal fun TcpStateMachine.buildAckPacket(conn: TcpConnection): ByteArray? {
    try {
        val srcPort = conn.dstPort
        val dstPort = conn.srcPort
        val srcIp = conn.dstIpBytes
        val dstIp = conn.srcIpBytes
        val isIPv6 = srcIp.size == 16

        val seqNum = conn.serverSeq
        val ackNum = browserAckNumber(conn)
        val tcpHeaderLen = 20
        val ipHeaderLen = if (isIPv6) 40 else 20
        val totalLen = ipHeaderLen + tcpHeaderLen

        val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

        PacketWriter.writeIpHeader(
            packet,
            srcIp,
            dstIp,
            totalLen,
            l4Len = tcpHeaderLen,
            protocol = 6,
            ipv4Flags = 0,
        )
        // TCP Header: ACK (无 payload, 不消耗 seq)
        PacketWriter.writeTcpHeader(
            packet,
            srcPort,
            dstPort,
            seqNum,
            ackNum,
            flagsWord = 0x5010,
            window = ADVERTISED_WINDOW,
        )

        if (!isIPv6) {
            PacketWriter.writeIpv4HeaderChecksum(packet, ipHeaderLen)
        }
        PacketWriter.writeTcpChecksum(packet, ipHeaderLen, tcpHeaderLen, srcIp, dstIp)

        if (IS_DEBUG) Log.d(TAG, "ACK packet (${totalLen}B) conn=${conn.id} ack=$ackNum")
        return packet.array()
    } catch (e: Exception) {
        Log.e(TAG, "buildAckPacket failed: ${e::class.simpleName}: ${e.message}", e)
        VpnController.appLogThrottled(
            "组包失败 · ACK — ${e::class.simpleName}: ${e.message}",
            level = LogLevel.ERROR,
            throttleKey = "组包失败",
        )
        return null
    }
}

/**
 * 关闭控制包 (RST+ACK / FIN+ACK): seq = 本端未用序号, ack = 浏览器已发全部数据+1,
 * 两者语义与 TCP 一致; 区别仅在标志位 — RST 让对端立刻 abort, FIN 是正常收尾。
 */
internal fun TcpStateMachine.buildClosePacket(
    conn: TcpConnection,
    flagsWord: Int,
): ByteArray? {
    try {
        val srcPort = conn.dstPort
        val dstPort = conn.srcPort
        val srcIp = conn.dstIpBytes
        val dstIp = conn.srcIpBytes
        val isIPv6 = srcIp.size == 16

        val seqNum = conn.serverSeq
        val ackNum = browserAckNumber(conn)
        val tcpHeaderLen = 20
        val ipHeaderLen = if (isIPv6) 40 else 20
        val totalLen = ipHeaderLen + tcpHeaderLen

        val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

        PacketWriter.writeIpHeader(
            packet,
            srcIp,
            dstIp,
            totalLen,
            l4Len = tcpHeaderLen,
            protocol = 6,
            ipv4Flags = 0,
        )
        // 关闭包窗口通告 0 (与原实现一致): 对端不会再发数据, 无需开放窗口
        PacketWriter.writeTcpHeader(packet, srcPort, dstPort, seqNum, ackNum, flagsWord, window = 0)

        if (!isIPv6) {
            PacketWriter.writeIpv4HeaderChecksum(packet, ipHeaderLen)
        }
        PacketWriter.writeTcpChecksum(packet, ipHeaderLen, tcpHeaderLen, srcIp, dstIp)

        if (IS_DEBUG) {
            Log.d(
                TAG,
                "close packet flags=0x${flagsWord.toString(16)} ${totalLen}B " +
                    "for conn ${conn.id} ${conn.srcIp.hostAddress}:${conn.srcPort}",
            )
        }
        return packet.array()
    } catch (e: Exception) {
        Log.e(TAG, "buildClosePacket failed: ${e::class.simpleName}: ${e.message}", e)
        VpnController.appLogThrottled(
            "组包失败 · 关闭包 — ${e::class.simpleName}: ${e.message}",
            level = LogLevel.ERROR,
            throttleKey = "组包失败",
        )
        return null
    }
}

internal fun TcpStateMachine.sendAckToBrowser(conn: TcpConnection) {
    val sink = tunWriterProvider() ?: return
    val ackPacket = buildAckPacket(conn) ?: return
    try {
        // 纯 ACK 走**非阻塞**写入: 队列满时丢弃即可 (客户端会重传, 我们也会再补 ACK),
        // 绝不能为此阻塞 packetLoop —— 那正是旧实现跨连接 head-of-line 的来源。
        sink.write(ackPacket)
    } catch (e: Exception) {
        Log.e(TAG, "sendAckToBrowser failed: ${e::class.simpleName}: ${e.message}", e)
        VpnController.appLogThrottled(
            "回程 ACK 写入 TUN 失败 — ${e::class.simpleName}: ${e.message}",
            level = LogLevel.WARNING,
            throttleKey = "回程 ACK 写入 TUN 失败",
        )
    }
}

/**
 * 判断 `seq` 是否比 `expected` 更旧 (u32 序列号空间, RFC 1982 序列号算术)。
 *
 * 不能用 `<` 直接比较: 两个值都已掩码到 [0, 2^32), 一旦回绕
 * (expected=100, seq=4294967200) 用 `<` 会判成"更新的乱序段"而丢掉真正的重传段,
 * 客户端窗口不再被 ACK 推进 → 卡到超时。
 */
internal fun TcpStateMachine.seqIsOlder(
    seq: Long,
    expected: Long,
): Boolean {
    val diff = (seq - expected) and TcpStateMachine.UINT32_MASK
    // 落在窗口后半段 = 更旧 (含 diff == 0, 精确匹配已在调用方先处理)
    return diff >= (1L shl 31)
}
