package cn.srv0.sshinjector.domain.usecase

import android.util.Log
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.IpPacketParser
import cn.srv0.sshinjector.domain.vpn.StageCounters
import cn.srv0.sshinjector.domain.vpn.TunWriter
import cn.srv0.sshinjector.domain.vpn.acceptForDelivery
import cn.srv0.sshinjector.domain.vpn.dnsSessionGeneration
import cn.srv0.sshinjector.domain.vpn.pollResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException
import java.nio.ByteBuffer

/**
 * TUN 读写与数据包循环 (从 [VpnController] 拆出的同包协作者)。
 *
 * 只做 I/O 与逐包处理: 读 TUN → 多包定界 → 分发到 [cn.srv0.sshinjector.domain.vpn.PacketProcessor]
 * (或 [VpnPacketRouting]); 以及单写者 [TunWriter] 的建立/关闭、DNS 应答投递与连接清理。
 * 会话生命周期 (connect/disconnect/重建) 仍在 [VpnController]。
 *
 * 全部是 [VpnController] 的扩展函数: 状态仍由控制器独占 (单一真相源), 这里只搬逻辑,
 * 不改锁序/计数口径/日志文案。为此跨文件访问的成员放宽为 `internal`。
 */

private const val TAG = "VpnController"

/** 最小合法 IP 包长度 (IPv4 头 20 / IPv6 头 40); 小于此视为无法解析的残留字节。 */
private const val MIN_IP_PACKET_BYTES = 20
private const val CONNECTION_CLEANUP_INTERVAL_MS = 60000L
private const val STALE_CONNECTION_TIMEOUT_MS = 300000L

/**
 * 数据包处理主循环
 * @param generation 接口代次, 用于检测接口重建后旧循环退出
 */
internal fun VpnController.packetLoop(generation: Long) {
    Log.d("VpnController", "packetLoop started gen=$generation")
    while (isRunning && inputStream != null && generation == tunGeneration) {
        try {
            // T-A05: 帧边界。下面的 read 会整块覆盖 readBuffer, 惰性地址必须在本次迭代内读完
            // (越帧读取会被 IpPacketParser.staleAddressReads 计数, 见 ParsedPacket 的类 KDoc)。
            IpPacketParser.newFrame()
            val bytesRead = inputStream!!.read(readBuffer.array())
            // EOF 不忙循环: 转异常走 catch 的连续失败计数 + backoff
            if (bytesRead < 0) throw IOException("TUN read EOF")
            // 空读不 continue — detekt LoopWithTooManyJumpStatements: loop 内只留 catch 的 break
            if (bytesRead > 0) {
                consecutiveReadFailures = 0
                bytesUpCounter.addAndGet(bytesRead.toLong())

                readBuffer.limit(bytesRead)
                readBuffer.position(0)

                // 一次 TUN read 常常包含**多个粘连的 IP 包** (内核批量投递)。
                // 旧实现只处理第一个就 clear, 其余全部静默丢弃 —— 客户端因此不断重传,
                // 现场表现为"上行 5.6MB 而隧道只收到 166KB, 各丢弃计数全为 0"。
                // 按**实际解析出的包数**计: 原来是"每次 read 计 1 个", 定界失败时会虚高。
                val received = drainPackets(readBuffer)
                if (received > 0) packetsReceivedCounter.addAndGet(received.toLong())

                readBuffer.clear()
            }
        } catch (e: java.io.InterruptedIOException) {
            // 接口重建/断开时我们会主动关 fd 并 cancel 循环, 阻塞 read 抛
            // InterruptedIOException("read interrupted") —— 这是预期收尾, 不是 TUN 故障。
            // 旧实现计一次 WARNING, 于是**每次网络切换**都会在日志里留下一条假的
            // "TUN 读取失败 · InterruptedIOException", 把真正的 TUN 故障淹掉。
            if (generation != tunGeneration || !isRunning) {
                Log.d("VpnController", "packetLoop interrupted by teardown (gen=$generation)")
                return
            }
            // 非收尾的中断仍按普通失败处理 (计数/上报/退避口径必须与下面完全一致)
            if (handlePacketLoopFailure(e)) return
        } catch (e: Exception) {
            // 连续失败已达阈值 → 直接退出循环 (用 return 而不是 break:
            // detekt LoopWithTooManyJumpStatements 只允许一个跳出点)
            if (handlePacketLoopFailure(e)) return
        }
    }
    Log.d("VpnController", "packetLoop ended")
}

/**
 * packetLoop 单次读取失败的**唯一**收尾口径 (两个 catch 共用, 避免复制后漂移)。
 *
 * 旧实现把这段内联在 catch (Exception) 里, 新增 InterruptedIOException 分支时只复制了
 * 前半段 → 那条分支永远不会因连续失败升级成 Failed, 也没有 100ms 退避 (OCR 2026-12-09)。
 *
 * @return true = 连续失败已达阈值, 调用方必须 `break` 退出循环
 */
private fun VpnController.handlePacketLoopFailure(e: Exception): Boolean {
    if (!isRunning) return false
    consecutiveReadFailures++
    Log.e("VpnController", "packetLoop error ($consecutiveReadFailures): ${e.message}")
    // 计数不进文案: appLogThrottled 以整条 message 为节流 key,
    // "#$N" 每次唯一会让节流彻底失效 (>=20 那条 ERROR 才带计数)
    VpnController.appLogThrottled(
        "TUN 读取失败 · ${e::class.simpleName}: ${e.message}",
        level = LogLevel.WARNING,
        throttleKey = "TUN 读取失败",
    )
    if (consecutiveReadFailures >= 20) {
        // F12-i 兜底: 连续失败说明 TUN 已死 (如断开竞态), 停止忙循环并上报 Failed,
        // 由 SshVpnService 观察到后执行完整清理 (保留 lastServerId 供重连)。
        // 不在此置 isRunning=false — 否则 disconnect 的资源清理链在
        // isVpnRunning() 检查处短路, SSH tunnel 会泄漏
        Log.e("VpnController", "packetLoop failing continuously, stopping")
        VpnController.appLog(
            "TUN 连续读取失败 $consecutiveReadFailures 次 · 数据循环已停止 (接口已死)",
            LogLevel.ERROR,
        )
        updateState {
            it.copy(
                status = VpnState.VpnStatus.Failed,
                error = e.message,
                failedStep = HealthStep.TUN,
            )
        }
        return true
    }
    updateState { it.copy(error = e.message) }
    Thread.sleep(100)
    return false
}

/**
 * 处理一次读取内的所有粘连 IP 包。
 *
 * 一次 TUN read 常包含多个包 (内核批量投递); 旧实现只处理第一个就 clear, 其余静默
 * 丢弃 —— 客户端因此不断重传, 现场表现为"上行 5.6MB 而隧道只收到 166KB,
 * 各类丢弃计数全为 0"。返回本次解析出的包数。
 */
internal fun VpnController.drainPackets(buffer: ByteBuffer): Int {
    var count = 0
    var progressed = true
    while (progressed && buffer.remaining() >= MIN_IP_PACKET_BYTES) {
        if (processPacket(buffer) <= 0) break
        count++
        progressed = buffer.remaining() >= MIN_IP_PACKET_BYTES
    }
    if (buffer.remaining() > 0) trailingBytesDropped.addAndGet(buffer.remaining().toLong())
    return count
}

/**
 * 处理一个 IP 包 (进入时 `buffer.position()` 即包起点)。
 *
 * @return 本次消费的字节数; 0 = 未能识别/未定界 (调用方丢弃剩余避免死循环)。
 */
internal fun VpnController.processPacket(buffer: ByteBuffer): Int {
    val outerLimit = buffer.limit()
    try {
        // 解析 IP 版本
        val firstByte = buffer.get(buffer.position()).toInt() and 0xFF
        val version = firstByte shr 4
        // 用启动时缓存的 IS_DEBUG: Log.isLoggable 是 JNI 调用, 每包一次在
        // 200k pps 下就是实打实的开销。
        if (IS_DEBUG) {
            Log.d(
                TAG,
                "processPacket: firstByte=0x${"%02x".format(firstByte)} " +
                    "version=$version remaining=${buffer.remaining()}",
            )

            // Debug: dump first 16 bytes
            val debugBytes = ByteArray(16)
            val origPos = buffer.position()
            buffer.get(debugBytes)
            buffer.position(origPos)
            Log.d(
                TAG,
                "raw bytes: ${debugBytes.joinToString("") { "%02x".format(it) }}",
            )
        }

        val fd = vpnInterface
        if (fd == null) {
            droppedNoTun.incrementAndGet()
            Log.w("VpnController", "VPN interface is null, skipping packet")
            VpnController.appLogThrottled(
                "TUN 接口为空 · 数据包被丢弃 (计数进快照)",
                level = LogLevel.WARNING,
                throttleKey = "TUN 接口为空",
            )
            return 0
        }

        // 某些 Android 设备返回的包带前缀 (tun_pi flags+proto 或 PacketInfo)，版本字段为 0
        // 逐字节扫描寻找有效 IP 版本 (4 或 6)。**只算偏移, 不动 position/limit** ——
        // 定界 (clamp limit) 必须等 packetStart 确定后一次完成, 提前 slice 会让
        // `parseIpv4Header` 的 payloadLength 又变回"到 buffer 末尾"。
        var packetStart = buffer.position()
        var workVersion = version
        if (version == 0 && buffer.remaining() >= 5) {
            val maxSkip = minOf(buffer.remaining() - 1, 8) // 最多跳 8 字节
            var found = false
            for (skip in 1..maxSkip) {
                val probeVersion = (buffer.get(packetStart + skip).toInt() shr 4) and 0x0F
                if (probeVersion == 4 || probeVersion == 6) {
                    packetStart += skip
                    workVersion = probeVersion
                    found = true
                    Log.d(
                        "VpnController",
                        "skipped $skip bytes prefix, version=$probeVersion",
                    )
                    break
                }
            }
            if (!found) {
                val dump = ByteArray(minOf(16, buffer.remaining())) { buffer.get(packetStart + it) }
                Log.d(
                    "VpnController",
                    "unrecognized packet prefix, first bytes: ${dump.joinToString("") { "%02x".format(it) }}",
                )
                return 0
            }
        }

        // 定界: 用 IP 头自带的长度字段, 而不是 buffer.remaining() —— 一次 TUN read 里
        // 粘连的后续包必须排除在本包之外, 否则会被算进本包 payload 转发进隧道
        // (字节流被污染 + 本包 ACK 推过了头), 而后续包又被丢弃。
        // 版本未知 (ipPacketTotalLength 返回 -1) 与截断/字段非法走同一个出口:
        // 无法确定下一个包起点, 丢弃剩余避免死循环。
        val totalLen = IpPacketParser.ipPacketTotalLength(buffer, packetStart)
        if (totalLen < MIN_IP_PACKET_BYTES || packetStart + totalLen > outerLimit) {
            if (workVersion != 4 && workVersion != 6) {
                addLog(">>> [VpnController] 未知 IP 版本: $workVersion，丢弃", LogLevel.DEBUG)
            }
            return 0
        }

        buffer.position(packetStart)
        buffer.limit(packetStart + totalLen)
        try {
            // 排除路由/域名分流: 不再 writeToTun 回注 —— 包已进 TUN, 用户态无法塞回物理网卡,
            // 回注 = ip_forward 黑洞或 0/0 路由读写死循环 (F1)。
            // 仅 SYSTEM 模式 DNS(UDP:53) 走 protected socket 直接转发 (对 UDP 有效, 非回注);
            // TCP 落入 PacketProcessor → forwardSynToTunnel → shouldBypassTcp → 用户态直连;
            // UDP 非 53 由 UdpRelay 丢弃计数。
            // 旁路判定改为**直接在报文缓冲区里做前缀匹配** (T-A04): 旧路径为每个包构造 dstIp
            // 并对每条排除路由克隆一次地址字节 (N 条规则 = N+1 次分配/包)。dstIp 只在真正要
            // 转发 (SYSTEM 模式 DNS:53) 时才构造。
            val bypassVpn =
                excludedRoutes.isNotEmpty() && shouldBypassVpnRaw(buffer, workVersion, excludedRoutes)
            val dstIp =
                if (bypassVpn && isSystemDnsQuery(buffer, workVersion, transportMode)) {
                    extractDstIp(buffer, workVersion)
                } else {
                    null
                }
            if (dstIp != null) {
                // 回程经带标签的写出口: 标签 = 进入旁路时的 DNS 会话代际 (在 forward 内捕获),
                // 出口身份不可变 → 复核之后换出口只会被拒绝, 不会写进新会话的 TUN。
                dnsBypassForwarder.forward(buffer, dstIp, workVersion) { data, tag ->
                    writeBypassDnsResponseTagged(data, tag)
                }
            } else {
                when (workVersion) {
                    // F12-e: false = 未处理 → 丢弃计数已在 PacketProcessor 内完成;
                    // 不 writeToTun 回注 —— 包已进 TUN, 回注是黑洞或读写死循环 (F1 同类)
                    4 -> packetProcessor.processIpv4Packet(buffer)
                    6 -> packetProcessor.processIpv6Packet(buffer)
                }
            }
        } finally {
            // limit 必须还原, 否则 drainPackets 后续所有包都按错位的边界解析
            buffer.limit(outerLimit)
        }
        buffer.position(packetStart + totalLen)
        return totalLen
    } catch (e: Exception) {
        // 异常路径同样要还原 limit (正常路径由内层 finally 负责)
        try {
            buffer.limit(outerLimit)
        } catch (_: Exception) {
        }
        Log.e("VpnController", "processPacket error: ${e.message}")
        VpnController.appLogThrottled(
            "数据包处理异常 · ${e::class.simpleName}: ${e.message}",
            level = LogLevel.WARNING,
            throttleKey = "数据包处理异常",
        )
        return 0
    }
}

private fun VpnController.writeDnsResponse(response: DnsInterceptor.DnsResponse) {
    try {
        // F10: 源 IP 跟随响应本身 (查询的目标 DNS), 不再硬编码 TUN_IP
        val packet =
            packetProcessor.buildUdpResponsePacket(
                srcIp = response.srcIp.address,
                dstIp = response.dstIp.address,
                srcPort = 53,
                dstPort = response.dstPort,
                payload = response.data,
            )
        // 出口身份 = 会话代际: 这条应答只允许进入"创建时同代际"的写出口。acceptForDelivery
        // 与真正入队之间仍可能插进一次 reset + 换出口, 而标签比对的是不可变的出口身份本身,
        // 所以那个窗口里旧应答只会被丢弃, 不可能写进新会话的 TUN (INV-D)。
        // 若改用不带标签的 writePacketToTun, 它会重读 tunWriter 字段, 上面的复核形同虚设。
        // 只有真写进 TUN 才算一次"DNS 应答已投递": writeToTun 吞异常返回 false 时
        // 无脑计成功会让分阶段健康把"应答根本没出去"当成健康窗口
        if (writePacketToTunTagged(packet, response.generation)) {
            StageCounters.onDnsDelivered()
        }
    } catch (e: Exception) {
        Log.e("VpnController", "writeDnsResponse failed: ${e.message}", e)
        // src/dst 不进文案 (每条 DNS 应答都不同 → 节流 key 唯一, TUN 持续故障时
        // 会刷穿 replay=500 缓存把真正要看的日志挤掉); 详情只进 logcat
        VpnController.appLogThrottled(
            "DNS 响应写入 TUN 失败 · ${e::class.simpleName}: ${e.message}",
            level = LogLevel.WARNING,
            throttleKey = "DNS 响应写入 TUN 失败",
        )
    }
}

/**
 * 独立 DNS 响应投递协程
 * 修复 REMOTE 模式下 DNS 死锁：DNS 响应不再依赖 processPacket 轮询，
 * 而是由独立协程持续投递到 TUN。
 */
internal suspend fun VpnController.dnsResponseDeliveryLoop() {
    while (isRunning) {
        try {
            val dnsResponse = dnsInterceptor.pollResponse()
            if (dnsResponse != null) {
                // 取出到写 TUN 之间可能插进一次 reset (断开/重连): 旧会话的应答不得投给新 TUN。
                // 代际复核在短锁内, TUN 写留在锁外 (writeBlocking 队列满时最长等 10s)。
                if (dnsInterceptor.acceptForDelivery(dnsResponse)) {
                    writeDnsResponse(dnsResponse)
                }
            } else {
                delay(10)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 协程一抛即死 = 之后所有 DNS 应答都投不出去 (解析全挂却无人知), 必须吞住继续
            VpnController.appLogThrottled(
                "DNS 响应投递协程异常 — ${e.message} (循环继续)",
                level = LogLevel.ERROR,
                throttleKey = "DNS 响应投递协程异常",
            )
            delay(100)
        }
    }
}

/**
 * 建 TUN 写出口 (单写者队列) 并接上 [cn.srv0.sshinjector.domain.vpn.PacketProcessor]。幂等。
 *
 * 旧实现是"谁产生包谁抢 `@Synchronized` 写" —— packetLoop 的 ACK、DNS 投递协程、每条 SSH
 * 回程线程共用一把 monitor, 一条慢连接就能把其它连接一起拖住。改成 [TunWriter] 后:
 * 控制包 (可丢) 与回程数据 (必须送达) 语义分开, packetLoop 永不阻塞。
 *
 * 因为**同一时刻只有一个线程**在写输出流, 写入本身不再需要互斥 —— 这与 T-20 遗留的
 * "`OutputStream.write(byte[])` 整包原子性未经真机验证"不冲突: 那条遗留针对的是**并发写**
 * 交错, 单写者结构下并发根本不存在 (不是"赌它原子", 而是"没有第二个写者")。
 */
internal fun VpnController.startTunWriter() {
    closeTunWriter()
    val stream =
        outputStream ?: run {
            addLog("TUN 写出口未建立: 输出流为空", LogLevel.WARNING)
            return
        }
    // O1: connect 先 resetSessionState() 发布代际, 之后才建出口; 同一会话内重建接口
    // (rebuildTunInterfaceInternal) 不推进代际, 新出口拿到同一个标签, 旧应答仍可投递。
    // 标签只在这里取样一次, 出口生命周期内不可变 (attach 也只能一次)。
    val sessionTag = dnsSessionGeneration.get()
    tunWriter =
        TunWriter(
            capacity = resource.limits.limits.tunQueueMax,
            sessionTag = sessionTag,
            onWritten = { size ->
                bytesDownCounter.addAndGet(size.toLong())
                packetsSentCounter.incrementAndGet()
                StageCounters.onTunWrite(success = true)
            },
            onWriteFailed = { cause ->
                StageCounters.onTunWrite(success = false)
                VpnController.appLogThrottled(
                    "TUN 写入失败 · " +
                        (cause?.let { "${it::class.simpleName}: ${it.message}" } ?: "输出流未就绪"),
                    level = LogLevel.WARNING,
                    throttleKey = "TUN 写入失败",
                )
            },
            onControlDropped = { size ->
                droppedTunControlBytes.addAndGet(size.toLong())
                droppedTunControlPackets.incrementAndGet()
                VpnController.appLogThrottled(
                    "TUN 写队列已满 · 丢弃控制包 ${size}B (客户端会重传; 回程数据不丢)",
                    level = LogLevel.WARNING,
                    throttleKey = "TUN 写队列已满",
                )
            },
        ).also { it.attach(stream) }
    packetProcessor.setTunSink(tunWriter)
}

/** 停 TUN 写出口: 先停写线程 (排空队列 + 释放等待者), 再由调用方关流。幂等。 */
internal fun VpnController.closeTunWriter() {
    tunWriter?.close()
    tunWriter = null
    packetProcessor.setTunSink(null)
}

/**
 * 写 TUN (回程数据 / DNS 应答语义)。
 *
 * **只有真正写成功才累计下行字节/包数** —— 早先计数在 try-catch 之外, 写失败
 * (流为 null / IOException) 也会被算进 "下行 7MB", 数据面快照据此报出根本没送到应用的
 * 流量, 把"隧道在搬数据"和"隧道全死"混成同一副样子。现在计数在 [TunWriter] 的写入线程
 * 回调里完成, 语义不变 (返回 true = 真的进了 TUN)。
 *
 * @return 是否已成功写入 TUN (调用方据此决定要不要计一次分阶段成功信号)
 */
internal fun VpnController.writePacketToTun(data: ByteArray): Boolean {
    val writer = tunWriter
    if (writer == null) {
        // 与旧行为一致: 没有出口就是一次失败 (分阶段健康的 TUN 段要能看到)
        StageCounters.onTunWrite(success = false)
        return false
    }
    return writer.writeBlocking(data)
}

/**
 * 带会话代际的 TUN 写 (DNS 应答专用, 与 [writePacketToTun] 并列)。
 *
 * 只投给"创建时同代际"的写出口: 出口的 `sessionTag` 在 [startTunWriter] 创建时取样且不可变,
 * 因此本函数不需要任何锁, 也不存在"检查完又被换出口"的窗口。代际不符时 [TunWriter] 直接拒绝
 * (不入队、不写 TUN、只计它自己的 tagRejected), 这里也**不**计 TUN 写失败 —— 那不是数据面故障。
 */
internal fun VpnController.writePacketToTunTagged(
    data: ByteArray,
    tag: Long,
): Boolean {
    val writer = tunWriter
    if (writer == null) {
        StageCounters.onTunWrite(success = false)
        return false
    }
    return writer.writeBlockingTagged(data, tag)
}

/**
 * DNS 旁路回程的写出口 (与 DNS 应答共用 [writePacketToTunTagged] 的同一条带标签路径)。
 *
 * 标签 = 进入旁路转发时捕获的 DNS 会话代际 ([dnsSessionGeneration])。出口的 `sessionTag` 在
 * [startTunWriter] 创建时从同一个进程级代际取样且不可变, 所以标签比对的是**写入对象自身的
 * 身份**: 即便 [VpnPacketRouting] 的既有代际复核通过之后、真正入队之前插进一次 reset + 换出口,
 * 旧包也只会被新出口拒绝 (不入队、计 `tagRejected`), 结构上不可能写进新会话的 TUN。
 */
internal fun VpnController.writeBypassDnsResponseTagged(
    data: ByteArray,
    tag: Long,
): Boolean = writePacketToTunTagged(data, tag)

/**
 * 连接清理循环 - 定期清理过期的 TCP/UDP 连接
 */
internal suspend fun VpnController.connectionCleanupLoop() {
    while (isRunning) {
        try {
            kotlinx.coroutines.delay(CONNECTION_CLEANUP_INTERVAL_MS)
            if (!isRunning) break
            packetProcessor.cleanupStaleConnections(STALE_CONNECTION_TIMEOUT_MS)
        } catch (e: CancellationException) {
            // delay 是挂起点: 取消必须退出循环, 否则被 cancel 的清理协程会继续跑
            throw e
        } catch (e: Exception) {
            if (isRunning) {
                Log.e("VpnController", "Connection cleanup error: ${e.message}")
            }
        }
    }
}
