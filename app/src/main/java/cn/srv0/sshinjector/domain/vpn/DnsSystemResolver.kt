package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ThreadLocalRandom

/**
 * SYSTEM 模式：使用受保护的 DatagramSocket 绕过 VPN 发送 DNS 查询
 * 使用 VpnService.protect() 让 socket 走物理网卡
 */
internal fun DnsInterceptor.sendDnsOverProtectedSocket(
    queryData: ByteArray,
    queryId: Int,
) {
    // execute(ProbeTask) 而不是 submit: submit 会把 lambda 包进 FutureTask, 拒绝处理器
    // 认不出被拒的 queryId, 只能整体结算全部在途查询 (见 DnsInterceptor.onProbeTaskRejected)。
    executor.execute(
        DnsInterceptor.ProbeTask(queryId) task@{
            val pending = pendingQueries[queryId]
            if (pending == null) {
                Log.w(DnsInterceptor.TAG, "[$queryId] No pending query found")
                return@task
            }

            // 获取系统真实 DNS 服务器 (pending.dstIp 是 VPN 网关 10.0.0.2，不是真实 DNS)
            val dnsServer =
                systemDnsServers.firstOrNull()
                    ?: pending.dstIp?.hostAddress?.takeIf { it != VpnNetwork.TUN_IP }
                    ?: "8.8.8.8"

            try {
                Log.d(DnsInterceptor.TAG, "[$queryId] >>> SYSTEM 模式: 准备查询 $dnsServer:53")

                // protectSocket 未注入 (未连接 / 平台拒绝) 时, 未保护的 socket 会把查询送回本 VPN
                // 的 TUN (自环) 或被物理网络黑洞 —— 两者都只是白等一个超时。必须**终止该查询**
                // (pending 已在表里, abortPendingQuery 回 SERVFAIL 让客户端快速失败), 不能只警告一条
                // 然后照发: 白名单模式下发出的查询会绕回本栈自己的 TUN。
                val protect = protectSocket
                if (protect == null) {
                    Log.e(DnsInterceptor.TAG, "[$queryId] protectSocket 为 null！VPN 保护函数未设置")
                    VpnController.appLogThrottled(
                        "DNS 保护函数未设置 · 查询已放弃 (未保护的 socket 会绕回 VPN)",
                        level = LogLevel.WARNING,
                        throttleKey = "DNS 保护函数未设置",
                    )
                    abortPendingQuery(queryId, "protectSocket 未设置")
                    return@task
                }

                val socket = DatagramSocket()
                try {
                    // 关键：使用 VpnService.protect() 让此 socket 绕过 VPN。
                    // 返回 false = socket 仍挂在 VPN 上, 发出去只会打到本机 TUN (自环) 或
                    // 物理网卡上不存在的上游 → 静默超时, 因此不发送。
                    if (!protect(socket)) {
                        Log.w(DnsInterceptor.TAG, "[$queryId] VpnService.protect() 返回 false，socket 仍走 VPN")
                        VpnController.appLogThrottled(
                            "DNS protect 失败 · $dnsServer — 查询已放弃 (未保护的 socket 会绕回 VPN)",
                            level = LogLevel.WARNING,
                            throttleKey = "DNS protect 失败",
                        )
                        abortPendingQuery(queryId, "protect 失败")
                        return@task
                    }

                    socket.soTimeout = DnsInterceptor.CONNECT_TIMEOUT
                    val dstAddr = java.net.InetAddress.getByName(dnsServer)
                    val packet = java.net.DatagramPacket(queryData, queryData.size, dstAddr, 53)
                    socket.send(packet)

                    val responseBuf = ByteArray(4096)
                    val responsePacket = java.net.DatagramPacket(responseBuf, responseBuf.size)
                    socket.receive(responsePacket)
                    val responseData = responseBuf.copyOfRange(0, responsePacket.length)
                    onDnsResponse(queryId, responseData)
                } finally {
                    socket.close()
                }
            } catch (e: Exception) {
                Log.e(DnsInterceptor.TAG, "[$queryId] SYSTEM 模式 DNS 查询失败: ${e.message}", e)
                VpnController.appLogThrottled(
                    "系统 DNS 查询失败 · $dnsServer — ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "系统 DNS 查询失败",
                )
                abortPendingQuery(queryId, "受保护查询失败")
            }
        },
    )
}

/**
 * 本地视角解析 (受保护 socket, 不经隧道): 供域名统计的"解析真实 IP"用。
 *
 * **阻塞**调用, 必须在 IO 线程或挂起上下文中使用 (单查询 `timeoutMs` × 2 的最坏同步等待)。
 * 返回 A/AAAA 记录的字面量 (去重、保序); 失败 / 未连接返回空表。
 *
 * 纯旁路查询: 不写 [onDnsResponse]、不进 `dnsCache`、不动 `realIpToDomain`、不改 `transportMode`,
 * 因此对隧道数据面没有任何副作用。失败/不可用时返回空表, 并以 **INFO** 落一条应用内日志
 * (上游 + 失败原因) —— 无 adb 时这是唯一能看清"为什么解析不到"的通道; 用 INFO 而非 WARNING
 * 是因为"故障归因"只数 WARNING/ERROR, 用户在设置页点一次解析不该凭空多一类故障。
 */
internal fun DnsInterceptor.resolveLocally(
    host: String,
    timeoutMs: Int = DnsInterceptor.LOCAL_RESOLVE_TIMEOUT_MS,
): List<String> {
    val name = host.trim().trimEnd('.')
    if (name.isEmpty()) return emptyList()
    // 未设置 = 未连接 (protectSocket 由 VpnService 连接时注入)
    if (protectSocket == null) {
        VpnController.appLog(
            "本地解析不可用 · $name — 未连接 (protectSocket 未注入)",
            level = LogLevel.INFO,
        )
        return emptyList()
    }
    // 上游必须**排除 VPN 自己的 DNS** (`VpnNetwork.TUN_IP`): 白名单模式下 App 自己也在隧道里,
    // `activeNetwork` 就是本 VPN, 它的 DNS 恒为 10.0.0.2 (`addDnsServer`); 受保护 socket 会把
    // 查询发到**物理链路**上的 10.0.0.2 —— 无人应答 → 静默超时 (2026-10-19 真机"解析不到 IP"
    // 的根因)。VpnController.getSystemDnsServers() 已按网络过滤过, 这里是第二道闸。
    val server = systemDnsServers.firstOrNull { it != VpnNetwork.TUN_IP }
    if (server == null) {
        VpnController.appLog(
            "本地解析不可用 · $name — 无可用上游 DNS (当前 $systemDnsServers)",
            level = LogLevel.INFO,
        )
        return emptyList()
    }

    // 每个类型一个独立 socket: 任一失败不影响另一个, 部分结果照常返回;
    // LinkedHashSet 去重保序 (A 在前)。姿势照抄 sendDnsOverProtectedSocket。
    val out = LinkedHashSet<String>()
    var protectFailed = false
    for (type in DnsInterceptor.LOCAL_RESOLVE_TYPES) {
        val socket = DatagramSocket()
        try {
            socket.soTimeout = timeoutMs
            // protect=false 的 socket 仍走 VPN: 查询会送回本机 TUN 上游 (白名单模式下
            // 就是自环), 一个报文都收不到。必须直接放弃 —— 旧实现忽略返回值, 用户看到
            // 的是"解析不到 IP", 日志里却没有可归因的细节。
            if (protectSocket?.invoke(socket) != true) {
                protectFailed = true
                VpnController.appLog(
                    "本地解析不可用 · $name — protect 失败 (查询未发出, 未保护的 socket 会绕回 VPN)" +
                        " · 上游 $server:$DnsInterceptor.DNS_QUERY_PORT",
                    level = LogLevel.INFO,
                )
                break
            }

            // Message() + 随机 id + RD (递归请求) —— 与既有查询组包方式一致
            val message = Message()
            message.header.setID(ThreadLocalRandom.current().nextInt(1, DnsInterceptor.DNS_QUERY_ID_EXCLUSIVE_BOUND))
            message.header.setFlag(Flags.RD.toInt())
            message.addRecord(Record.newRecord(DnsInterceptor.absoluteName(name), type, DClass.IN), Section.QUESTION)

            val query = message.toWire()
            socket.send(DatagramPacket(query, query.size, InetAddress.getByName(server), DnsInterceptor.DNS_QUERY_PORT))

            val buffer = ByteArray(DnsInterceptor.DNS_ANSWER_BUFFER_SIZE)
            val responsePacket = DatagramPacket(buffer, buffer.size)
            socket.receive(responsePacket)
            val answers = Message(buffer.copyOfRange(0, responsePacket.length)).getSection(Section.ANSWER)
            for (record in answers) {
                when (record) {
                    is ARecord -> record.address.hostAddress?.let { out.add(it) }
                    is AAAARecord -> record.address.hostAddress?.let { out.add(it) }
                }
            }
        } catch (e: Exception) {
            // INFO 级 (不是 WARNING/ERROR): 用户按需触发的一次失败, 必须能出现在默认导出的日志里
            // (无 adb), 但绝不能进"故障归因" —— 那条口径只数 WARNING/ERROR。
            VpnController.appLog(
                "本地解析查询失败 · $name (type=$type) — " +
                    "${e.javaClass.simpleName}: ${e.message} · 上游 $server:$DnsInterceptor.DNS_QUERY_PORT",
                level = LogLevel.INFO,
            )
            Log.d(DnsInterceptor.TAG, "本地解析失败 · $name (type=$type) — ${e.message}")
        } finally {
            socket.close()
        }
    }
    if (out.isEmpty()) {
        // protect 失败时上面已给出成因 (INFO), 不能再补一条"无应答"误导成超时
        if (!protectFailed) {
            VpnController.appLog(
                "本地解析无结果 · $name — 上游 $server 无应答 (超时 ${timeoutMs}ms × ${DnsInterceptor.LOCAL_RESOLVE_TYPES.size})",
                level = LogLevel.INFO,
            )
        }
    } else {
        VpnController.appLog("本地解析完成 · $name — ${out.joinToString()}", level = LogLevel.DEBUG)
    }
    return out.toList()
}

/**
 * 提交一条已通过报文/QUESTION 校验、且已从 [DnsInterceptor.pendingQueries] 取出的真实应答
 * (即 [onDnsResponse] 的写阶段)。
 *
 * 代际复查、缓存/映射写入与入队经 [commitDnsResponseAtomically] 在同一个
 * [DnsInterceptor.sessionLock] 临界区内完成: 先复查 [DnsInterceptor.DnsPendingQuery.generation],
 * 再写 [DnsInterceptor.dnsCache] 与 [DnsInterceptor.realIpToDomain], 最后入队。
 * [takePendingQueryOrNull] 的代际校验与这里之间存在窗口 (take 之后才 resetSessionState),
 * 不复查就会把旧会话的应答写进新会话的缓存与真实 IP 映射; 写入与入队也必须与 reset 互斥,
 * 否则 reset 刚清理完又被"随后写回"的旧数据覆盖。
 *
 * 锁外只准备本地对象: 恢复客户端原始查询 ID 并序列化出报文。`setID`/`toWire` 不碰任何会话
 * 状态, 留在锁里只会拉长 [DnsInterceptor.resetSessionState] (断开/重连路径) 要等的临界区;
 * 即使随后因跨会话被拒绝, 被改的也只是这条随即丢弃的本地报文。
 *
 * @return true = 未跨会话 (已尝试入队; 队列满仍按旧语义算 true, 只计入 droppedDnsResponses);
 *   false = 会话已切换, 什么都没写 (已计入 staleDnsResponses)。
 */
internal fun DnsInterceptor.commitDnsResponse(
    pending: DnsInterceptor.DnsPendingQuery,
    response: Message,
    records: List<Record>,
): Boolean {
    // 锁外: 只碰本地 Message, 不读写任何会话状态 (见 KDoc)。
    response.header.setID(pending.originalQueryId)
    val wire = response.toWire()

    // offerDnsResponse 在队列满时返回 false, 但本函数的契约是"未跨会话即 true"
    // (队列满只计入 droppedDnsResponses) —— sessionMatched 保留这个口径,
    // 不把入队结果当成会话判定。
    var sessionMatched = false
    commitDnsResponseAtomically(pending.generation) {
        sessionMatched = true

        // 缓存结果 (真实 IP 应答固定直连标签)
        val cacheKey =
            cacheEntryKey(
                dnsCacheKey(pending.question.name, pending.question.type),
                DnsInterceptor.CACHE_TAG_DIRECT,
            )
        // 只缓存成功且有答案的响应: NXDOMAIN/SERVFAIL/空 ANSWER 若按 300s 缓存,
        // 上游一次抖动会让域名在 5 分钟内一直"解析不到"。
        if (response.header.rcode == Rcode.NOERROR && records.isNotEmpty()) {
            val minTtl = records.map { it.ttl }.minOrNull() ?: 300
            cacheDns(
                cacheKey,
                DnsInterceptor.CacheEntry(
                    records = records.toList(),
                    expireAt = System.currentTimeMillis() + minTtl * 1000,
                ),
            )
        }

        // 建立 IP → 域名映射 (A/AAAA 记录)。
        // 本函数只由 sendDnsOverProtectedSocket 调用 (SYSTEM / DOMAIN_SPLIT 未命中),
        // 回包里的**都是真实 IP** —— 必须进 realIpToDomain 而不是假 IP 表,
        // 否则真实 IP 的巨大基数会把 16384 条假 IP 映射逐出 (策略同 rebuildFakeIpMappings)。
        val qname = pending.question.name.toString(true)
        for (record in records) {
            val addr =
                when (record) {
                    is org.xbill.DNS.ARecord -> record.address.hostAddress
                    is org.xbill.DNS.AAAARecord -> record.address.hostAddress
                    else -> null
                }
            if (addr != null) realIpToDomain.put(addr, qname)
        }

        // 放入响应队列 (offerDnsResponse 在同一临界区内再比对一次代际, 不会放走旧会话)
        // pending.dstIp 是 DNS 服务器 IP (对于 SYSTEM 模式是物理网卡的 DNS，对于 REMOTE 是 8.8.8.8 等)
        DnsInterceptor.DnsResponse(
            srcIp = pending.dstIp ?: InetAddress.getByName("8.8.8.8"),
            dstIp = pending.srcIp,
            dstPort = pending.srcPort,
            data = wire,
            // 用 pending 的代际而非当前值: take 之后 reset 的话当前值已是新会话,
            // 这条旧 TUN 的应答会被当成新会话的应答投递出去。
            generation = pending.generation,
        )
    }
    return sessionMatched
}

/**
 * 处理来自远程 DNS 的响应
 *
 * **必须先解析并校验报文头** (QR 已置位 + header.id == queryId) **并交叉校验 QUESTION 段**
 * (name 大小写不敏感、type、class 与本条在途查询一致) 再动任何状态:
 * 受保护 socket 上可能收到无关/伪造的应答, 只凭调用方传入的 queryId 就把它
 * 当成该 pending 查询的答案, 会污染 DNS 缓存与真实 IP 映射。校验失败直接丢弃,
 * 对应 pending 查询由 30s 超时清理兜底 (错配报文绝不消费它)。
 */
internal fun DnsInterceptor.onDnsResponse(
    queryId: Int,
    responseData: ByteArray,
) {
    val response =
        try {
            Message(responseData)
        } catch (e: Exception) {
            // 空/损坏应答仍是本查询的终态, 回 SERVFAIL。注意: protect 失败/超时
            // **不再**走这里 (见 abortPendingQuery) —— 给解析器喂空 ByteArray 会额外
            // 产生 "DNS 响应解析失败"/"DNS 应答错误" 两条 WARNING, 污染故障归因。
            takePendingQueryOrNull(queryId)?.let { pending ->
                Log.e(DnsInterceptor.TAG, ">>> [DnsInterceptor] [$queryId] onDnsResponse 解析失败: ${e.message}", e)
                VpnController.appLogThrottled(
                    "DNS 响应解析失败 — ${e.message}",
                    level = LogLevel.WARNING,
                    throttleKey = "DNS 响应解析失败",
                )
                // logAsFailure = false: 上面已按真实成因记过 "DNS 响应解析失败", 一次事件只留
                // 一条归因; SERVFAIL 照回 (客户端不能等到超时), DNS 错误段照常计数。
                sendErrorResponse(pending, Rcode.SERVFAIL, logAsFailure = false)
            }
            return
        }
    val isResponse = response.header.getFlag(Flags.QR.toInt())
    if (!isResponse || response.header.id != queryId) {
        Log.d(
            DnsInterceptor.TAG,
            ">>> [DnsInterceptor] [$queryId] 应答头部与在途查询不匹配 " +
                "(id=${response.header.id} qr=$isResponse), 已丢弃",
        )
        return
    }

    // QUESTION 交叉校验 (在 take 之前): ID 相同但问题段不同的报文是"别人的应答"
    // (上游串号或本机伪造), 不得写进本查询的缓存键与真实 IP 映射。不匹配只丢弃,
    // **保留 pending** 交给 30s 超时清理。QUESTION 缺失同样按不匹配处理,
    // "缺失即放行"等于给伪造报文开后门。
    val expected = pendingQueries[queryId]
    if (expected != null) {
        val echoed = response.question
        // Name.equals 大小写不敏感且区分绝对/相对名 (应答里的名字一定是绝对名)
        val sameQuestion =
            echoed != null &&
                echoed.name == expected.question.name &&
                echoed.type == expected.question.type &&
                echoed.getDClass() == expected.question.getDClass()
        if (!sameQuestion) {
            Log.d(
                DnsInterceptor.TAG,
                ">>> [DnsInterceptor] [$queryId] 应答 QUESTION 与在途查询不匹配 " +
                    "(应答 ${echoed?.name}/${echoed?.type}" +
                    ", 期望 ${expected.question.name}/${expected.question.type}), 已丢弃",
            )
            return
        }
    }

    val pending = takePendingQueryOrNull(queryId) ?: return

    try {
        val records = response.getSection(Section.ANSWER)
        // 代际复查 + 缓存/映射写入 + 入队是一个整体 (sessionLock): take 校验之后仍可能
        // 发生 resetSessionState, 那时旧会话的应答既不能写缓存/真实 IP 映射, 也不能入队。
        if (!commitDnsResponse(pending, response, records)) return
        queriesResolved.incrementAndGet()
    } catch (e: Exception) {
        Log.e(DnsInterceptor.TAG, ">>> [DnsInterceptor] [$queryId] onDnsResponse 解析失败: ${e.message}", e)
        VpnController.appLogThrottled(
            "DNS 响应解析失败 — ${e.message}",
            level = LogLevel.WARNING,
            throttleKey = "DNS 响应解析失败",
        )
        // 发送 SERVFAIL (同上: 解析失败已归因, 不再叠 "DNS 应答错误")
        sendErrorResponse(pending, Rcode.SERVFAIL, logAsFailure = false)
    }
}
