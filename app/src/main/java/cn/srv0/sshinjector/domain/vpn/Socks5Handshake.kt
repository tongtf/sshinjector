package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.security.MessageDigest

/*
 * SOCKS5 协议面: 方法协商 (RFC 1928) / 用户名口令认证 (RFC 1929) / CONNECT 请求解析,
 * 以及应答与拒绝应答的构造与写出 (排队写 pendingWrites 或 writeLock 直写)。
 *
 * 全部是 [Socks5Connection] 的同包扩展函数 —— 与拆分前是同一份代码, 只是可见性从 private
 * 提到 internal。锁纪律不变: 应答排队与 OP_WRITE 置位同持 backpressureLock, 直写走 writeLock。
 */

/** @return true 可继续处理; false = 半包待续传或已关闭。整条记录齐备前不消费任何字节。 */
internal fun Socks5Connection.processHandshake(): Boolean {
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
internal fun Socks5Connection.processAuthMethods(): Boolean {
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
    if (IS_DEBUG_SOCKS5) {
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
internal fun Socks5Connection.processRequest(): Boolean {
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

private fun Socks5Connection.parseIpv4(): Pair<String, Int> {
    val bytes = ByteArray(4)
    buffer.get(bytes)
    val port = readPort()
    return java.net.InetAddress
        .getByAddress(bytes)
        .hostAddress!! to port
}

private fun Socks5Connection.parseIpv6(): Pair<String, Int> {
    val bytes = ByteArray(16)
    buffer.get(bytes)
    val port = readPort()
    return java.net.InetAddress
        .getByAddress(bytes)
        .hostAddress!! to port
}

private fun Socks5Connection.parseDomain(): Pair<String, Int> {
    val len = buffer.get().toInt() and 0xFF
    val bytes = ByteArray(len)
    buffer.get(bytes)
    val port = readPort()
    return String(bytes) to port
}

private fun Socks5Connection.readPort(): Int {
    val b1 = buffer.get().toInt() and 0xFF
    val b2 = buffer.get().toInt() and 0xFF
    return (b1 shl 8) or b2
}

/**
 * 提取 CONNECT 请求后预读的剩余数据 (当前在 eventLoop 线程, buffer 独占)。
 * onTargetConnected 在 sshIoDispatcher 线程只读此字段, 避免共享 buffer 跨线程并发。
 */
internal fun Socks5Connection.extractPendingConnectData() {
    if (buffer.hasRemaining()) {
        val remaining = buffer.remaining()
        val data = ByteArray(remaining)
        buffer.get(data)
        // get() 已把 pos 推到 limit (全消费), 由 handleRead 尾部统一 clear 重置;
        // 这里再 clear() 会把状态置为 (0, capacity), 尾部 compact 将毒化 buffer。
        pendingConnectData = data
    }
}

internal fun Socks5Connection.buildSuccessReply(): ByteArray {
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
internal fun Socks5Connection.sendErrorReplyAndClose(rep: Int) {
    val reply = byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
    sendReplyAndClose(reply)
}

/**
 * 建连前就被拒绝 (例如全出口连接预算已满): 同步回拒绝码后关闭。
 *
 * 与 [sendErrorReplyAndClose] 同一条写路径 (writeLock 直写), 客户端能立刻拿到 0x01 放弃,
 * 而不是对着半开的 socket 等到自己的超时。
 */
internal fun Socks5Connection.rejectAndClose(rep: Int) {
    sendErrorReplyAndClose(rep)
}

internal fun Socks5Connection.sendReply(reply: ByteArray) {
    sendReply(reply, 0, reply.size)
}

/**
 * 最终拒绝回复 + 关闭: 必须同步写出 — 走 sendReply 排队的话, 紧接着的 close() 会
 * cancel selectionKey, pendingWrites 被丢弃, 客户端只看到 EOF 收不到拒绝码。
 * writeLock 与 eventLoop 的 handleWrite 直写串行化, 因此 connectToTarget 的
 * sshIoDispatcher 失败路径也可安全调用; 回复 ≤10B, loopback 上单次 write 基本写完,
 * 循环只兜底极小概率的部分写。
 */
private fun Socks5Connection.sendReplyAndClose(reply: ByteArray) {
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

internal fun Socks5Connection.sendReply(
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
 * 超时收尾: 握手/认证阶段回与 processHandshake/processAuthMethods 一致的拒绝码再关闭,
 * 别让客户端只看到一个按不上号的 EOF; 其余阶段保持原有 close() 语义。
 */
internal fun Socks5Connection.closeOnTimeout() {
    when (state) {
        SocksState.Handshake -> sendReplyAndClose(byteArrayOf(0x05, 0xFF.toByte()))
        SocksState.AuthMethods -> sendReplyAndClose(byteArrayOf(0x01, 0x01))
        SocksState.Request -> sendErrorReplyAndClose(0x05)
        else -> close()
    }
}
