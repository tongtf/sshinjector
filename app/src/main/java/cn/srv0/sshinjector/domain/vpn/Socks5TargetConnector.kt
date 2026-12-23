package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import kotlinx.coroutines.launch

/*
 * 建连面: 假 IP → 域名的反查、饱和拒绝、通道工厂调用与失败分类, 以及通道就绪后的
 * "翻 Relaying + 放开本地读 + 发成功应答 + 起回程/上行协程"那一步。
 *
 * 全部是 [Socks5Connection] 的同包扩展函数, 顺序与拆分前逐行一致 —— 尤其
 * [Socks5Connection.onTargetConnected] 的"先翻状态放开读、再发应答"不能调换。
 */

/** 是否 DnsInterceptor 分配的假 IP 主机 — 判据单源在 [VpnNetwork.isFakeHost], 必须先映射回域名才能连接。 */
private fun isFakeTunnelHost(host: String): Boolean = VpnNetwork.isFakeHost(host)

/**
 * 通过 SSH 隧道连接目标服务器
 * 使用 SshChannelFactory 创建 TunnelChannel (ChannelDirectTCPIP)
 */
internal fun Socks5Connection.connectToTarget() {
    val conn = this
    val factory = sshChannelFactory
    var host = remoteHost
    val port = remotePort

    if (IS_DEBUG_SOCKS5) Log.d("Socks5Proxy", "connectToTarget: $host:$port, factory=${factory != null}")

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

    if (resolvedHost != host && IS_DEBUG_SOCKS5) {
        Log.d("Socks5Proxy", "Resolved fake IP $host to domain $resolvedHost")
    }

    // 提取 CONNECT 请求后预读的剩余数据 (当前在 eventLoop 线程, buffer 独占)。
    extractPendingConnectData()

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

            if (IS_DEBUG_SOCKS5) Log.d("Socks5Proxy", "connectToTarget success: $host:$port")
            // close() 可能在这 5s 的阻塞 connect() 里整个跑完: scope.cancel() 打不断非挂起点,
            // 而此刻 targetTunnel 还是 null, close() 的 targetTunnel?.disconnect() 会空过 ——
            // 这条通道从此无人 disconnect, 挂在 JSch 静态 Channel.pool 里泄漏, 且它会持续
            // 灌 1MB 输入管道把整条 SSH 会话的读线程冻结 (见 MAX_INPUT_BUFFER_SIZE 注释)。
            // 与 close() 同持连接锁登记: 抢在它前面写入, close() 就能看到并负责断开;
            // 它先跑完则这里必读到 Closed, 自己断开。两条路都有人收尾。
            val closedWhileConnecting =
                synchronized(conn) {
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

internal fun Socks5Connection.onTargetConnected() {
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
