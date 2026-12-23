package cn.srv0.sshinjector.domain.usecase

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.CidrRoute
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.IpPacketParser
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import cn.srv0.sshinjector.domain.vpn.StageCounters
import cn.srv0.sshinjector.domain.vpn.VpnNetwork
import cn.srv0.sshinjector.domain.vpn.dnsSessionGeneration
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * TUN 包的**旁路判定**与 **SYSTEM 模式 DNS 绕过转发** (从 `VpnController` 拆出)。
 *
 * 两块内容:
 * 1. 纯函数 (无状态、可单测): 目的地址/协议/目的端口提取、SYSTEM 模式 DNS 判定、
 *    排除路由的**零分配**前缀匹配 —— 语义与 `VpnController.computeShouldBypassTcp` 的
 *    同一分支一致 (同一 [CidrRoute] 算法), 差别只是数据来源是报文缓冲区而非 `InetAddress`;
 *    由 `CidrRouteTest` 的等价性矩阵锁定。
 * 2. [VpnPacketRouting]: SYSTEM 模式下把 UDP:53 查询经**受保护 socket** 直接发到物理
 *    网卡 (包已进 TUN, 用户态无法塞回物理网卡, 回注 = ip_forward 黑洞或读写死循环, 见 F1)。
 *
 * 纪律 (改前先读): 载荷必须跳过 IP 头 **+ 8 字节 UDP 头**, 且用 `IpPacketParser` 而不是硬编码
 * 20 字节 (IPv4 带选项时 IHL > 20); 响应必须校验 DNS 事务 ID; 会话代际不符的应答直接丢弃;
 * 回程经**带标签**的写出口 (出口身份), 既有代际复核保留为第一道闸 (见 [deliverBypassResponse])。
 */

private const val IPPROTO_UDP = 17
private const val DNS_PORT = 53
private const val SOCKET_TIMEOUT_MS = 5000

/** 取 IPv4/IPv6 目的地址 (只有真正要转发时才构造 `InetAddress`)。 */
internal fun extractDstIp(
    buffer: ByteBuffer,
    version: Int,
): InetAddress? =
    try {
        buffer.mark()
        buffer.position(buffer.position() + (if (version == 4) 16 else 24)) // Skip to dst IP
        if (version == 4) {
            val bytes = ByteArray(4)
            buffer.get(bytes)
            InetAddress.getByAddress(bytes)
        } else {
            val bytes = ByteArray(16)
            buffer.get(bytes)
            InetAddress.getByAddress(bytes)
        }
    } catch (_: Exception) {
        null
    } finally {
        buffer.reset()
    }

/**
 * SYSTEM 模式下的 DNS 查询 (UDP:53) —— 只有它能走 protected socket 直接转发 (F1)。
 * 单独拆出来是因为合并进调用点会让条件数超过 detekt 的 ComplexCondition 阈值。
 */
internal fun isSystemDnsQuery(
    buffer: ByteBuffer,
    version: Int,
    transportMode: DnsInterceptor.DnsTransport,
): Boolean =
    transportMode == DnsInterceptor.DnsTransport.SYSTEM &&
        extractProtocol(buffer, version) == IPPROTO_UDP &&
        extractDstPort(buffer, version) == DNS_PORT

internal fun extractProtocol(
    buffer: ByteBuffer,
    version: Int,
): Int =
    try {
        buffer.mark()
        val protoOffset = if (version == 4) 9 else 6
        val proto = buffer.get(buffer.position() + protoOffset).toInt() and 0xFF
        buffer.reset()
        proto
    } catch (_: Exception) {
        -1
    }

internal fun extractDstPort(
    buffer: ByteBuffer,
    version: Int,
): Int =
    try {
        buffer.mark()
        val ipHeaderLen =
            if (version == 4) {
                (buffer.get(buffer.position()).toInt() and 0x0F) * 4
            } else {
                40
            }
        val portOffset = buffer.position() + ipHeaderLen + 2
        val port =
            ((buffer.get(portOffset).toInt() and 0xFF) shl 8) or
                (buffer.get(portOffset + 1).toInt() and 0xFF)
        buffer.reset()
        port
    } catch (_: Exception) {
        -1
    }

/**
 * 排除路由直连判定 (**零分配**): 直接在报文缓冲区里对每条路由做前缀匹配。
 *
 * 旧写法 `excludedRoutes.any { CidrRoute.matches(dstIp, it) }` 需要先为每个包构造 dstIp
 * (另一次 InetAddress 分配), 再对每条路由克隆 `InetAddress.address`。
 * 语义与 `VpnController.computeShouldBypassTcp` 里的同一分支一致 (同一 [CidrRoute] 算法),
 * 差别只是数据来源是报文缓冲区而非 InetAddress; 由 `CidrRouteTest` 的等价性矩阵锁定。
 *
 * @param buffer 当前包缓冲区 (position 已指向包起点)
 * @param version 4 / 6
 * @param routes 当前会话的排除路由快照
 */
internal fun shouldBypassVpnRaw(
    buffer: ByteBuffer,
    version: Int,
    routes: List<CidrRoute>,
): Boolean {
    if (routes.isEmpty()) return false
    val isV4 = version == 4
    val dstOffset = buffer.position() + if (isV4) 16 else 24
    val ipSize = if (isV4) 4 else 16
    for (i in routes.indices) {
        if (CidrRoute.matchesRaw(buffer, dstOffset, ipSize, routes[i])) {
            Log.d("VpnController", "shouldBypassVpn: TRUE (excludedRoutes=${routes.size})")
            return true
        }
    }
    return false
}

/**
 * SYSTEM 模式 DNS 绕过: 通过受保护 socket 转发 DNS 查询到物理网卡。
 *
 * 线程池与转发逻辑都收在这里, 与 TUN 读循环解耦: 一次 DNS 查询要等 5s 上游应答,
 * 放在 packetLoop 上会卡住整条隧道。
 *
 * @param writeToTun 无标签的 TUN 写出口 ([forward] 未显式传带标签出口时的默认值;
 *   `TunWriter.writeBlocking` 语义: 返回 true = 真写出去)
 * @param currentGeneration 当前 TUN 代际 —— 断连/重建后旧会话的应答不得写进新 TUN
 * @param protectDatagramChannel `VpnService.protect` 的注入值 (SYSTEM 模式绕过 VPN 必需)
 * @param log 应用内日志出口 (实例级, 与 `VpnController.addLog` 同一出口)
 */
internal class VpnPacketRouting(
    private val packetProcessor: PacketProcessor,
    private val writeToTun: (ByteArray) -> Boolean,
    private val currentGeneration: () -> Long,
    private val protectDatagramChannel: () -> ((DatagramSocket) -> Boolean)?,
    private val log: (String, LogLevel) -> Unit,
) {
    /**
     * dns-bypass 线程池的拒绝计数 (测试/诊断; 进程级实例上只增不减)。
     *
     * 只由 [onDnsBypassRejected] 递增, 经 [rejectedDnsBypassCount] 读取。
     */
    private val rejectedDnsBypassTasks = AtomicLong(0L)

    // SYSTEM 模式 DNS 转发的有界线程池。
    // 旧实现是 newCachedThreadPool: 无上限, 上游不应答时每条查询各占一条默认栈线程直到
    // 5s socket 超时, 突发查询能瞬间拉起几十条线程。这里有界: 上行 (packetLoop) 只做入队,
    // 绝不因 DNS 饱和阻塞; 池 + 队列全满时由 rejectionHandler 计数 + 节流告警, 本次查询
    // 不转发 (无回程 → 客户端按自身退避重试), 不静默丢、也不在调用方线程上跑任务。
    // daemon 线程 + 空闲回收: 进程退出不被挂住, 空闲 60s 后线程退场 (与旧 cached pool 一致)。
    private val executor: ThreadPoolExecutor =
        ThreadPoolExecutor(
            DNS_BYPASS_THREADS,
            DNS_BYPASS_THREADS,
            DNS_BYPASS_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(DNS_BYPASS_QUEUE_CAPACITY),
            { r -> Thread(r, "dns-bypass").apply { isDaemon = true } },
            RejectedExecutionHandler { _, _ -> onDnsBypassRejected() },
        ).apply { allowCoreThreadTimeOut(true) }

    /**
     * 池与队列都已满时的拒绝策略: 计数 + 一条节流 WARNING。
     *
     * 不抛、不重试、不在调用方线程上执行任务: 调用方是 packetLoop,
     * 任何等待都会拖住整条隧道。
     * 本次查询没有回程应答 (等价的失败终态), 客户端会按自己的重试退避再来一次。
     */
    private fun onDnsBypassRejected() {
        val total = rejectedDnsBypassTasks.incrementAndGet()
        // 静态节流 key: 累计计数是动态内容, 拼进 key 会让节流完全失效 (见 AppLogHub 的 KDoc)
        VpnController.appLogThrottled(
            "DNS 绕过任务被拒 · $DNS_BYPASS_THREADS 线程 + $DNS_BYPASS_QUEUE_CAPACITY 队列已满" +
                " (累计 $total 次) — 本次查询不转发, 客户端将按自身重试退避",
            level = LogLevel.WARNING,
            throttleKey = "DNS 绕过任务被拒",
        )
    }

    /** 被拒绝的 DNS 绕过任务数 (测试/诊断)。 */
    internal fun rejectedDnsBypassCount(): Long = rejectedDnsBypassTasks.get()

    /**
     * 单测入口: 与 [forward] 共用同一个有界 executor 与同一套拒绝策略。
     *
     * 不暴露 executor 本身: 测试若绕过拒绝策略或改池参数, 测的就不是生产形态。
     */
    internal fun submitDnsBypassTask(task: Runnable) {
        executor.execute(task)
    }

    /**
     * SYSTEM 模式 DNS 绕过: 通过受保护 socket 转发 DNS 查询到物理网卡
     *
     * 任务在池里可能排队很久: 真正开 socket 之前会再比对一次出口标签, 代际已变 (单调递增)
     * 就直接放弃 —— 旧会话的应答已作废, 不该再占一条线程等满 5s。
     *
     * @param writeTaggedToTun 回程应答的带标签写出口 (与 DNS 应答共用
     *   [VpnController.writeBypassDnsResponseTagged] → `writePacketToTunTagged` →
     *   `TunWriter.writeBlockingTagged`)。标签 = 进入本函数时的 DNS 会话代际; 出口创建时绑定
     *   同一个代际, 标签不符的包在**入队前**被拒绝。默认退回无标签的 [writeToTun]
     *   (只服务不关心会话身份的测试/非会话用途)。
     */
    fun forward(
        buffer: ByteBuffer,
        dstIp: InetAddress,
        version: Int,
        writeTaggedToTun: (ByteArray, Long) -> Boolean = { data, _ -> writeToTun(data) },
    ) {
        // 复制必要的数据到新数组，避免与主线程共享 buffer
        val packetData = ByteArray(buffer.remaining())
        buffer.duplicate().get(packetData)
        // 会话代际: 断连/重建后旧会话的 DNS 应答不得写进新 TUN (旧 5-tuple 会错投)
        val sessionGen = currentGeneration()
        // 出口身份标签: 与 startTunWriter 取样的是同一个进程级代际。必须在**进入旁路时**取值 ——
        // 回程在 dns-bypass 线程上异步完成, 那时再读可能已是新会话的代际 (旧包会被误放行)。
        val deliveryTag = dnsSessionGeneration.get()

        executor.submit {
            var socket: DatagramSocket? = null
            try {
                // 排队期间会话已切换: 代际单调递增, 旧代际的应答已作废 (resetSessionState 的语义),
                // 出口通常也已换新标签 → 投递只会被拒绝。提前返回省掉 socket、查询与最长 5s 等待,
                // 也避免那条误导性的代际不符 WARNING (真正的闸仍在 deliverBypassResponse/TunWriter)。
                if (deliveryTag != dnsSessionGeneration.get()) {
                    log(
                        "DNS 绕过转发 · 跳过旧会话任务 dstIp=$dstIp (标签 $deliveryTag 已过期)",
                        LogLevel.DEBUG,
                    )
                    return@submit
                }
                if (IS_DEBUG) {
                    log(
                        "DNS 绕过转发 · 发起 dstIp=$dstIp version=$version size=${packetData.size}",
                        LogLevel.DEBUG,
                    )
                }
                val datagramSocket = DatagramSocket()
                socket = datagramSocket
                val protected = protectDatagramChannel()?.invoke(datagramSocket) ?: false
                if (IS_DEBUG) {
                    log(
                        "DNS 绕过转发 · protect()=$protected",
                        LogLevel.DEBUG,
                    )
                }
                if (!protected) {
                    VpnController.appLogThrottled(
                        "DNS 绕过保护失败 · protect() 返回 false — 查询可能被 VPN 回环",
                        level = LogLevel.WARNING,
                        throttleKey = "DNS 绕过保护失败",
                    )
                }
                datagramSocket.soTimeout = SOCKET_TIMEOUT_MS

                val parsed = dnsPayload(packetData, version) ?: return@submit
                val payload = parsed.payload
                val queryId = parsed.queryId
                val ipHeaderLen = parsed.ipHeaderLen

                val dnsServer = dstIp.hostAddress
                val packet =
                    java.net.DatagramPacket(
                        payload,
                        payload.size,
                        java.net.InetAddress.getByName(dnsServer),
                        53,
                    )
                if (IS_DEBUG) {
                    log(
                        "DNS 绕过转发 · 发送查询到 $dnsServer:53 payload=${payload.size}B",
                        LogLevel.DEBUG,
                    )
                }
                datagramSocket.send(packet)

                // 接收响应 (F8: 512 → 4096, 与受保护 socket 的一致 —— 512 会截断带 EDNS/多条
                // 记录/TXT 的应答, 截断后的报文解析必失败, 而客户端只看到"解析不到")
                val responseBuf = ByteArray(4096)
                val responsePacket = java.net.DatagramPacket(responseBuf, responseBuf.size)
                datagramSocket.receive(responsePacket)
                val responseData = responseBuf.copyOfRange(0, responsePacket.length)
                if (IS_DEBUG) {
                    log(
                        "DNS 绕过转发 · 收到响应 ${responsePacket.address}:${responsePacket.port} " +
                            "(${responseData.size}B)",
                        LogLevel.DEBUG,
                    )
                }
                // F8: 事务 ID 校验 (writeToTun 之前)。queryId < 0 = 请求报文过短/非法, 无从校验, 放行。
                val responseId = IpPacketParser.readU16(responseData, 0)
                if (queryId >= 0 && responseId != queryId) {
                    val actual = if (responseId >= 0) "0x%04x".format(responseId) else "报文过短"
                    VpnController.appLogThrottled(
                        "DNS 旁路响应丢弃 · 响应ID不匹配 — 期望 0x${"%04x".format(queryId)}" +
                            " / 实际 $actual ($dnsServer)",
                        level = LogLevel.WARNING,
                        throttleKey = "DNS 旁路响应ID不匹配",
                    )
                    return@submit
                }

                // 从复制的原始包提取源 IP 和源端口
                var srcIp: InetAddress
                var srcPort: Int
                try {
                    val srcIpBytes =
                        if (version == 4) {
                            packetData.copyOfRange(12, 16)
                        } else {
                            packetData.copyOfRange(8, 24)
                        }
                    srcIp = InetAddress.getByAddress(srcIpBytes)
                    // 源端口 = IP 头之后的 UDP 头前 2 字节。用 ipHeaderLen 而非硬编码 20:
                    // IPv4 带选项时 IHL > 20, 硬编码会读到选项字节 → 应答发错端口。
                    srcPort = IpPacketParser.readU16(packetData, ipHeaderLen)
                    if (IS_DEBUG) {
                        log(
                            "DNS 绕过转发 · 解析源地址 srcIp=$srcIp srcPort=$srcPort",
                            LogLevel.DEBUG,
                        )
                    }
                } catch (e: Exception) {
                    VpnController.appLogThrottled(
                        "DNS 绕过转发失败 · 解析源 IP/端口异常 — ${e.message}",
                        level = LogLevel.ERROR,
                        throttleKey = "DNS 绕过转发失败",
                    )
                    srcIp = InetAddress.getByName(VpnNetwork.TUN_GATEWAY)
                    srcPort = 53
                }

                // F10: 源 IP = 被查询的 DNS 服务器 (入参 dstIp), 非 TUN_IP
                val responsePkt =
                    packetProcessor.buildUdpResponsePacket(
                        srcIp = dstIp.address,
                        dstIp = srcIp.address,
                        srcPort = 53,
                        dstPort = srcPort,
                        payload = responseData,
                    )
                if (IS_DEBUG) {
                    log(
                        "DNS 绕过转发 · 构造响应包 dstPort=$srcPort size=${responsePkt.size}",
                        LogLevel.DEBUG,
                    )
                }
                // 两道闸都在 deliverBypassResponse 里: 既有的全局代际复核 (原文案) + 出口身份标签。
                // 必须认返回值: 否则 DNS 绕过路径的写失败既不计 onDnsDelivered 也不计
                // onTunWrite(false), 分阶段健康对它是全盲的。
                if (deliverBypassResponse(responsePkt, sessionGen, deliveryTag, writeTaggedToTun)) {
                    StageCounters.onDnsDelivered()
                }
            } catch (e: java.net.SocketTimeoutException) {
                VpnController.appLogThrottled(
                    "DNS 绕过响应超时 · 服务器 $dstIp — 客户端将按自身重试退避",
                    level = LogLevel.WARNING,
                    throttleKey = "DNS 绕过响应超时",
                )
            } catch (e: Exception) {
                VpnController.appLogThrottled(
                    "DNS 绕过转发失败 · ${e::class.simpleName}: ${e.message}",
                    level = LogLevel.ERROR,
                    throttleKey = "DNS 绕过转发失败",
                )
                Log.e("VpnController", "forwardDnsBypassPacket exception", e)
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    /** [forward] 从 TUN 包里切出的 DNS 载荷、事务 ID 与 IP 头长度。 */
    private class DnsPayload(
        val payload: ByteArray,
        val queryId: Int,
        val ipHeaderLen: Int,
    )

    /**
     * 从 TUN 的 DNS 包中切出 DNS 载荷、事务 ID 与 IP 头长度。
     *
     * DNS 消息 = IP 载荷 − IP 头 − **8 字节 UDP 头**: 少减 8 会把 UDP 头一起当 DNS 发出去
     * (dstPort=0x0035 被对端当成 QDCOUNT → 丢包 → 5s 超时), 而日志只报 "DNS 响应超时",
     * 排障方向被完全带偏。
     *
     * @return null = UDP 载荷偏移非法 (已记节流 WARNING), 调用方直接放弃本包。
     */
    private fun dnsPayload(
        packetData: ByteArray,
        version: Int,
    ): DnsPayload? {
        val ipHeaderLen = IpPacketParser.ipHeaderLength(packetData, version)
        val payloadStart = IpPacketParser.udpPayloadOffset(packetData, version)
        if (payloadStart < 0) {
            VpnController.appLogThrottled(
                "DNS 绕过转发失败 · UDP 载荷偏移非法 (ipHeaderLen=$ipHeaderLen)",
                level = LogLevel.WARNING,
                throttleKey = "DNS 绕过转发失败",
            )
            return null
        }
        val payload = packetData.copyOfRange(payloadStart, packetData.size)
        // F8: 请求的 DNS 事务 ID (DNS 报文前 2 字节)。响应必须回同一个 ID ——
        // 受保护 socket 上可能收到上一次查询的迟到应答/串包, 不校验就会把**别的查询的
        // 答案**当成这次的结果写回 TUN (客户端看到解析结果错乱且毫无线索)。
        return DnsPayload(payload, IpPacketParser.readU16(payload, 0), ipHeaderLen)
    }

    /**
     * 旁路回程的最终投递 (从 [forward] 抽出: 单测的直接入口, 不碰 socket)。
     *
     * 两道闸, 各管一段:
     * 1. [precheckGeneration] vs [currentGeneration]: 既有防线 (进入旁路时取样)。它比对的是
     *    **可变的全局代际**, 而复核与真正入队之间没有挂起点 (取消兜不住), 期间可能插进一次
     *    reset + 换出口;
     * 2. [deliveryTag]: 交给 [writeTaggedToTun], 最终在 `TunWriter.writeBlockingTagged` 里与
     *    **写入对象自身**的不可变 `sessionTag` 比对。所以 1 通过之后换了出口, 旧包也只会被新
     *    出口拒绝 (不入队、计 `tagRejected`), 结构上不可能写进新会话的 TUN。
     *
     * @return true = 应答真的写进了 TUN (调用方据此计一次 DNS 投递)
     */
    fun deliverBypassResponse(
        responsePkt: ByteArray,
        precheckGeneration: Long,
        deliveryTag: Long,
        writeTaggedToTun: (ByteArray, Long) -> Boolean,
    ): Boolean {
        if (precheckGeneration != currentGeneration()) {
            log("DNS 绕过响应丢弃 · 会话已切换", LogLevel.DEBUG)
            return false
        }
        return writeTaggedToTun(responsePkt, deliveryTag)
    }

    internal companion object {
        /**
         * dns-bypass 工作线程数。
         *
         * 每个任务最多占一条线程到 5s socket 超时; 2 条足够覆盖正常并行查询突发,
         * 又让上游不应答时的线程数有硬上限。
         */
        internal const val DNS_BYPASS_THREADS = 2

        /** 线程全忙时还能排队的查询数 (有界: 上游持续不应答时不会无限堆积)。 */
        internal const val DNS_BYPASS_QUEUE_CAPACITY = 16

        /** 空闲线程回收时间 (与旧 cached pool 的 60s idle reap 对齐)。 */
        internal const val DNS_BYPASS_KEEP_ALIVE_SECONDS = 60L
    }
}
