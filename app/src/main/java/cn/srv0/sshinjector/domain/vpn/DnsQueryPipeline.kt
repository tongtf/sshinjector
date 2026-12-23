package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Opcode
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Locale

/**
 * 分配下一个内部查询 ID, 值域 **1..65535** (F1)。
 *
 * DNS 头部 ID 只有 16 位: 旧实现 `incrementAndGet()` 会越过 65535 写到 65536..,
 * 写入头部时被 dnsjava 截断成低位 (65536 → 0), 之后每次自增都截断成 0 ——
 * 所有在途查询共用一个 ID, `pendingQueries` 互相覆盖、应答被投给错误的问题
 * (客户端拿到 ID 不符的应答直接丢弃 → 解析超时)。回绕到 1 后与在途查询重号的
 * 概率可忽略: 在途上限受 30s [PENDING_QUERY_TIMEOUT_MS] 清理约束, 远小于 65535。
 */
internal fun DnsInterceptor.nextQueryId(): Int =
    queryIdCounter.updateAndGet {
        if (it >= DnsInterceptor.MAX_DNS_QUERY_ID) 1 else it + 1
    }

/**
 * 代际原子的应答提交: 本文件所有应答出口
 * (广告拦截 / AAAA 关闭 / 缓存命中 / 假 IP / 错误应答) 共用。
 *
 * [generation] 必须在**任何缓存/映射写入之前**捕获 (调用方在分支入口取)。本函数在
 * [DnsInterceptor.sessionLock] 内复查它, 通过后才执行 [block] (写 dnsCache/假 IP 映射并组包)
 * 并 [DnsInterceptor.offerDnsResponse]: 与 [DnsInterceptor.resetSessionState] 互斥, 所以会话切换
 * 要么整体在前 (整段拒绝: 不写缓存/映射、不入队, 只记一次陈旧),
 * 要么整体在后 (写入与应答都属于同一会话, 随后被 reset 统一清理)。
 *
 * 旧实现是"先写 dnsCache/假 IP 映射, 再 offer": 两步之间插入一次 reset 时,
 * 应答会被 offer 拒绝, 但那次写入已经落进新会话的缓存/映射里 (应答丢了, 污染却留下)。
 *
 * @return [block] 返回 null 时 false (调用方放弃, 不入队); 否则入队结果
 *   (队列满仍是 false 并计入 [DnsInterceptor.droppedDnsResponses],
 *   与 [DnsInterceptor.offerDnsResponse] 一致)。
 */
internal inline fun DnsInterceptor.commitDnsResponseAtomically(
    generation: Long,
    block: () -> DnsInterceptor.DnsResponse?,
): Boolean =
    synchronized(sessionLock) {
        if (generation != sessionGeneration.get()) {
            rejectStaleDnsResponse()
            false
        } else {
            val resp = block()
            resp != null && offerDnsResponse(resp)
        }
    }

// 当前传输模式

/**
 * 处理 DNS 查询包
 * @return true 表示已拦截，false 表示丢弃（未拦截/解析失败；回注是黑洞，无透传语义）
 */
internal fun DnsInterceptor.processDnsQuery(
    buffer: java.nio.ByteBuffer,
    srcIp: InetAddress,
    dstIp: InetAddress,
    srcPort: Int,
    dstPort: Int,
): Boolean {
    try {
        val queryData = ByteArray(buffer.remaining())
        buffer.get(queryData)

        val message = Message(queryData)

        // 只处理标准查询
        if (message.header.opcode != Opcode.QUERY) {
            Log.d(
                DnsInterceptor.TAG,
                ">>> [DnsInterceptor] processDnsQuery: not QUERY opcode != QUERY, returning false",
            )
            return false
        }
        if (message.header.rcode != Rcode.NOERROR) {
            Log.d(DnsInterceptor.TAG, ">>> [DnsInterceptor] processDnsQuery: rcode != NOERROR, returning false")
            return false
        }

        val questions = message.getSection(Section.QUESTION)
        if (questions.isEmpty()) {
            Log.d(DnsInterceptor.TAG, ">>> [DnsInterceptor] processDnsQuery: no questions, returning false")
            return false
        }

        val question = questions[0]
        val originalQueryId = message.header.id
        queriesIntercepted.incrementAndGet()

        // 本次查询的会话代际: 下面每个应答提交 (缓存/映射写入 + 入队) 都复查它,
        // 中途 resetSessionState 则整段拒绝 (见 commitDnsResponseAtomically)。
        val queryGeneration = sessionGeneration.get()

        // ★ 广告过滤: 对所有 DNS 传输模式统一生效。
        //   在判定走隧道(假 IP)/系统 DNS、分配假 IP、真实解析之前拦截,
        //   命中即回 0.0.0.0(A) / 空答案(AAAA), 不进缓存、不消耗任何通道资源。
        val adQname = question.name.toString(true)
        // 捕获为局部 val, 避免 @Volatile var 上无法 smart cast
        val blocker = adBlocker
        val blockedAd =
            blocker != null &&
                blocker.isBlocked(adQname) == true &&
                (question.type == org.xbill.DNS.Type.A || question.type == org.xbill.DNS.Type.AAAA)
        if (blockedAd) {
            val blockedResponse =
                Message(originalQueryId).apply {
                    header.setFlag(Flags.QR.toInt())
                    header.setFlag(Flags.RD.toInt())
                    header.setFlag(Flags.RA.toInt())
                    header.setRcode(Rcode.NOERROR)
                }
            blockedResponse.addRecord(question, Section.QUESTION)
            if (question.type == org.xbill.DNS.Type.A) {
                // A 记录统一回 0.0.0.0 (黑洞); 客户端连该地址即失败, 达到拦截目的
                blockedResponse.addRecord(
                    org.xbill.DNS.ARecord(
                        question.name,
                        org.xbill.DNS.Type.A,
                        0,
                        InetAddress.getByName("0.0.0.0"),
                    ),
                    Section.ANSWER,
                )
            }
            // AAAA: 不回 IPv4 的 0.0.0.0, 回空答案集逼客户端回落 A 记录
            commitDnsResponseAtomically(queryGeneration) {
                DnsInterceptor.DnsResponse(
                    srcIp = dstIp,
                    dstIp = srcIp,
                    dstPort = srcPort,
                    data = blockedResponse.toWire(),
                    generation = queryGeneration,
                )
            }
            adBlockCount.incrementAndGet()
            Log.d(DnsInterceptor.TAG, "广告域名命中拦截: $adQname (type=${question.type})")
            return true
        }

        // S5: IPv6 关闭 → AAAA 一律回空应答 (不分配/不读缓存/不真实解析 fd00 假 IP)。
        // 应用回落 A 记录走 IPv4; 若超时式丢弃, getaddrinfo 会卡到解析超时
        if (question.type == org.xbill.DNS.Type.AAAA && !enableIPv6) {
            val response = Message(originalQueryId)
            response.header.setFlag(Flags.QR.toInt())
            response.header.setFlag(Flags.RD.toInt())
            response.header.setFlag(Flags.RA.toInt())
            response.header.setRcode(Rcode.NOERROR)
            response.addRecord(question, Section.QUESTION)
            commitDnsResponseAtomically(queryGeneration) {
                DnsInterceptor.DnsResponse(
                    srcIp = dstIp,
                    dstIp = srcIp,
                    dstPort = srcPort,
                    data = response.toWire(),
                    generation = queryGeneration,
                )
            }
            queriesResolved.incrementAndGet()
            return true
        }

        // 检查缓存 (键带策略标签, 见 cacheEntryKey — 策略一变即 miss)
        val dnsKey = dnsCacheKey(question.name, question.type)
        val cacheKey = cacheEntryKey(dnsKey, cachePolicyTag(question))
        val cached = dnsCache[cacheKey]
        if (cached != null && cached.expireAt > System.currentTimeMillis()) {
            cacheHits.incrementAndGet()
            // 应答带着入口处的代际: 重建映射与入队同处一个 sessionLock 临界区,
            // 中途 reset 则两者都不发生
            commitCachedDnsResponse(
                question,
                cached,
                dnsKey,
                // F10: 源 IP = 本次查询的目标 DNS 服务器, 目的 = 客户端
                DnsInterceptor.DnsResponse(
                    srcIp = dstIp,
                    dstIp = srcIp,
                    dstPort = srcPort,
                    data = sendCachedResponse(question, cached.records, originalQueryId).toWire(),
                    generation = queryGeneration,
                ),
            )
            return true
        }

        cacheMisses.incrementAndGet()

        // 判断本次查询走隧道(假 IP)还是系统 DNS(直连)
        val useSystemDns =
            when (transportMode) {
                DnsInterceptor.DnsTransport.SYSTEM -> true
                DnsInterceptor.DnsTransport.DOMAIN_SPLIT -> {
                    val qname = question.name.toString(true)
                    val toTunnel = domainRoutesToTunnel(qname)
                    Log.d(DnsInterceptor.TAG, "DOMAIN_SPLIT: $qname -> ${if (toTunnel) "tunnel" else "direct"}")
                    !toTunnel
                }
                else -> false
            }

        // 走隧道: 不做真实 DNS 解析, 分配假 IP, CONNECT 时用域名让 SSH 服务器解析
        if (!useSystemDns) {
            return handleRemoteDnsFakery(question, originalQueryId, srcIp, dstIp, srcPort, queryGeneration)
        }

        // 系统 DNS 模式: 正常 DNS 解析
        val queryId = nextQueryId()

        val pending =
            DnsInterceptor.DnsPendingQuery(
                queryId = queryId,
                originalQueryId = originalQueryId,
                srcIp = srcIp,
                srcPort = srcPort,
                dstIp = dstIp,
                dstPort = dstPort,
                question = question,
                // 与本次查询的其它应答路径同一个入口代际: 在这里重读当前值,
                // 会让"入口之后 reset"的查询带上新会话代际而绕过 take/commit 的比对。
                generation = queryGeneration,
            )

        pendingQueries[queryId] = pending

        // 修改查询 ID 为我们的内部 ID，通过隧道发送
        message.header.setID(queryId)

        // 异步发送到远程 DNS (根据传输模式)
        sendDnsQuery(message.toWire(), queryId)
        Log.d(DnsInterceptor.TAG, ">>> [DnsInterceptor] sendDnsQuery 调用完成，返回 true")

        return true
    } catch (e: Exception) {
        Log.e(DnsInterceptor.TAG, "processDnsQuery failed: ${e.message}", e)
        VpnController.appLogThrottled(
            "DNS 查询处理失败 — ${e.message}",
            level = LogLevel.ERROR,
            throttleKey = "DNS 查询处理失败",
        )
        return false
    }
}

/**
 * 根据传输模式发送 DNS 查询 (仅 SYSTEM 模式使用)
 */
internal fun DnsInterceptor.sendDnsQuery(
    queryData: ByteArray,
    queryId: Int,
) {
    // 仅 SYSTEM / DOMAIN_SPLIT(域名未命中列表) 到达此处, 均通过受保护 socket 直查; else(REMOTE) 不可达
    sendDnsOverProtectedSocket(queryData, queryId)
}

/**
 * 解析或分配假 IP (A: 198.18.0.0/15, AAAA: fd00::N)。
 *
 * 快路径 (已有映射) 无锁; 未命中则持 [fakeIpAllocLock] 双检后分配 —— "取号 + 写两张映射表"
 * 必须原子, 否则并发查询同一域名会各分配一张假 IP (见 [fakeIpAllocLock])。
 *
 * 池耗尽 (IPv4 `rawIp > FAKE_IP_MAX` / IPv6 `> FAKE_IPV6_MAX`) 时在全量重建
 * (见 [resetAllFakeIpsLocked]) 后**重试一次**; 仍失败才返回 null。
 */
internal fun DnsInterceptor.resolveOrAllocateFakeIp(
    dnsKey: String,
    qname: String,
    qtype: Int,
): DnsInterceptor.FakeIpAllocation? {
    domainToIp.get(dnsKey)?.let { return reuseFakeIp(it, qname) }
    synchronized(DnsInterceptor.fakeIpAllocLock) {
        // 双检: 并发同名查询时先持锁者已写入, 后来者必须复用, 不能各分配一张
        domainToIp.get(dnsKey)?.let { return reuseFakeIp(it, qname) }
        return allocateNewFakeIpLocked(dnsKey, qname, qtype)
    }
}

/** 复用已有假 IP 映射 (刷新两张表, 并撤销上一轮的待摘除登记)。 */
internal fun DnsInterceptor.reuseFakeIp(
    ip: String,
    qname: String,
): DnsInterceptor.FakeIpAllocation {
    val address = InetAddress.getByName(ip)
    val mappedIp = address.hostAddress ?: ip
    ipToDomain.put(mappedIp, qname)
    pendingFakeIpRelease.remove(mappedIp)
    return DnsInterceptor.FakeIpAllocation(ip, address)
}

/** 持 [fakeIpAllocLock] 分配一张新假 IP; 池耗尽时全量重建后重试一次。 */
internal fun DnsInterceptor.allocateNewFakeIpLocked(
    dnsKey: String,
    qname: String,
    qtype: Int,
): DnsInterceptor.FakeIpAllocation? {
    val isV4 = qtype == org.xbill.DNS.Type.A
    val limit = if (isV4) DnsInterceptor.FAKE_IP_MAX else DnsInterceptor.FAKE_IPV6_MAX
    var raw = if (isV4) fakeIpCounter.incrementAndGet() else fakeIpv6Counter.incrementAndGet()
    if (raw > limit) {
        // 池耗尽: 全量重建映射 (清两表 + 计数复位) 后重试一次 —— 绝不按值回收旧号码
        resetAllFakeIpsLocked()
        raw = if (isV4) fakeIpCounter.incrementAndGet() else fakeIpv6Counter.incrementAndGet()
        if (raw > limit) {
            Log.e(DnsInterceptor.TAG, "REMOTE 假IP: ${if (isV4) "IPv4" else "IPv6"} 池已耗尽 (重建后重试仍失败)")
            VpnController.appLogThrottled(
                "假 IP 池耗尽 (${if (isV4) "IPv4 198.18.0.0/15" else "IPv6 fd00::/8"}) · 重建后仍无法分配",
                level = LogLevel.ERROR,
                throttleKey = "假 IP 池耗尽仍失败",
            )
            return null
        }
    }
    val display =
        if (isV4) {
            "${(raw shr 24) and 0xFF}.${(raw shr 16) and 0xFF}." +
                "${(raw shr 8) and 0xFF}.${raw and 0xFF}"
        } else {
            String.format(Locale.ROOT, "fd00::%04x", raw)
        }
    val address = InetAddress.getByName(display)
    // 反向表存 InetAddress 的规范形 (IPv6 = fd00:0:0:0:0:0:0:42), 与 ipToDomain 的键
    // (hostAddress) 一致: releaseFakeIp 拿到的是 CONNECT 侧 hostAddress, 存 "fd00::0042"
    // 会让 removeByValue 永远 0 命中 → 反向表只进不出, 撑满 16384 后假 IP 池告急。
    val mappedIp = address.hostAddress ?: display
    domainToIp.put(dnsKey, mappedIp)
    ipToDomain.put(mappedIp, qname)
    pendingFakeIpRelease.remove(mappedIp)
    return DnsInterceptor.FakeIpAllocation(display, address)
}

/**
 * REMOTE 模式: 不做真实 DNS 解析, 分配假 IP
 * SOCKS5 CONNECT 时用域名, SSH 服务器自己解析
 *
 * A 查询:   返回 IPv4 假 IP (198.18.x.x)
 * AAAA 查询: 返回 IPv6 假 IP (fd00::N, 在 VPN fd00::1/64 范围内)
 *
 * [generation] 是本次查询所属的会话代际 (入口处捕获): 假 IP 映射与 DNS 缓存写入
 * 必须与它同处一个 [DnsInterceptor.sessionLock] 临界区, 中途会话切换则整段拒绝
 * (见 [commitDnsResponseAtomically])。
 */
@Suppress("LongParameterList") // 查询上下文 + 代际: 拆对象只是把同一份字段换个地方写
internal fun DnsInterceptor.handleRemoteDnsFakery(
    question: Record,
    originalQueryId: Int,
    srcIp: InetAddress,
    dstIp: InetAddress,
    srcPort: Int,
    generation: Long,
): Boolean {
    val qname = question.name.toString(true)
    val qtype = question.type

    // 非 A/AAAA 查询 (MX/TXT/PTR/ANY...): 走受保护 socket 直查系统 DNS 并回填,
    // 否则该查询会被吞掉导致解析必然失败
    if (qtype != org.xbill.DNS.Type.A && qtype != org.xbill.DNS.Type.AAAA) {
        if (protectSocket == null || systemDnsServers.isEmpty()) {
            Log.w(DnsInterceptor.TAG, "REMOTE 假IP: 不支持类型 $qtype 且无系统 DNS 可用, 跳过")
            VpnController.appLogThrottled(
                "DNS 查询类型不支持 · qtype=$qtype 无系统 DNS 可用, 已跳过 (应用解析将失败)",
                level = LogLevel.WARNING,
                throttleKey = "DNS 查询类型不支持",
            )
            return false
        }
        Log.d(DnsInterceptor.TAG, "REMOTE 假IP: 非 A/AAAA 类型 $qtype, 改走系统 DNS 直查")
        val queryId = nextQueryId()
        pendingQueries[queryId] =
            DnsInterceptor.DnsPendingQuery(
                queryId = queryId,
                originalQueryId = originalQueryId,
                srcIp = srcIp,
                srcPort = srcPort,
                dstIp = dstIp,
                dstPort = 53,
                question = question,
                // 入口代际 (参数), 不是此刻的当前值: 中途 reset 时该 pending 必须被 take 拒绝。
                generation = generation,
            )
        val msg = Message(originalQueryId)
        // 重建的查询**必须自己带上 RD** (递归期望): Message(id) 只建了空头部,
        // 旧实现漏了这一步 → 转发给系统 DNS 的查询 RD=0, 部分解析器对非递归查询
        // 直接回空答案 (REFUSED/SERVFAIL), 表现为 MX/TXT 一律解析失败。
        // 客户端原始查询里的 RD 不能直接照搬 (它可能带 AD/DO 等附加语义, 且本处
        // 只是原样转发问题段), 统一按递归查询处理。
        msg.header.setFlag(Flags.RD.toInt())
        msg.addRecord(question, Section.QUESTION)
        msg.header.setID(queryId)
        sendDnsOverProtectedSocket(msg.toWire(), queryId)
        return true
    }

    // 同一域名+类型返回相同假IP (key 包含类型, A 和 AAAA 独立分配)
    // 分配在 fakeIpAllocLock 内完成; 池耗尽时全量重建映射并重试一次 (见 resolveOrAllocateFakeIp)
    val dnsKey = dnsCacheKey(question.name, qtype)
    // 分配 (写映射表) 与缓存写入都在代际原子的提交里完成: 中途 reset 时不能把旧会话的
    // 映射/缓存写进新会话。两个标志只用于事后区分三种结局 (见下)。
    var sessionMatched = false
    var allocated = false
    commitDnsResponseAtomically(generation) {
        sessionMatched = true
        val allocation = resolveOrAllocateFakeIp(dnsKey, qname, qtype)
        if (allocation == null) {
            null
        } else {
            allocated = true
            val fakeInetAddress = allocation.address

            Log.d(DnsInterceptor.TAG, "REMOTE 假IP: $qname → ${allocation.display} (type=$qtype)")

            // 构建假 DNS 响应
            val response = Message(originalQueryId)
            response.header.setFlag(Flags.QR.toInt())
            response.header.setFlag(Flags.RD.toInt())
            response.header.setFlag(Flags.RA.toInt())
            response.header.setRcode(Rcode.NOERROR)
            response.addRecord(question, Section.QUESTION)

            val answer: Record =
                if (qtype == org.xbill.DNS.Type.A) {
                    org.xbill.DNS.ARecord(
                        question.name,
                        org.xbill.DNS.Type.A,
                        DnsInterceptor.FAKE_IP_TTL_SECONDS,
                        fakeInetAddress,
                    )
                } else {
                    org.xbill.DNS.AAAARecord(
                        question.name,
                        org.xbill.DNS.Type.AAAA,
                        DnsInterceptor.FAKE_IP_TTL_SECONDS,
                        fakeInetAddress,
                    )
                }
            response.addRecord(answer, Section.ANSWER)

            // 缓存 (TTL 与应答一致: 客户端过期重新查询时重新分配/复用假 IP 并重建映射)
            cacheDns(
                cacheEntryKey(dnsKey, DnsInterceptor.CACHE_TAG_TUNNEL),
                DnsInterceptor.CacheEntry(
                    records = listOf(answer),
                    expireAt = System.currentTimeMillis() + DnsInterceptor.FAKE_IP_TTL_SECONDS * 1000L,
                ),
            )

            // F10: 源 IP = 查询的目标地址 (客户端实际查询的 VPN DNS), 非假 IP
            DnsInterceptor.DnsResponse(
                srcIp = dstIp,
                dstIp = srcIp,
                dstPort = srcPort,
                data = response.toWire(),
                generation = generation,
            )
        }
    }

    // 会话已切换: 旧 TUN 的查询在新会话才走到这里, 是常态而不是故障
    // (与 takePendingQueryOrNull 同一口径) —— 按"已拦截"返回, 不记包错误,
    // 也不累计已解析 (什么都没解析)。
    if (!sessionMatched) return true
    // 代际没变但分配失败 = 池耗尽 (已记 ERROR), 与旧实现一致返回 false
    if (!allocated) return false
    queriesResolved.incrementAndGet()
    return true
}

/**
 * 缓存命中路径的提交: 在代际原子的临界区内重建假 IP 映射, 再投递 [response]。
 *
 * [response] 必须带着**读取缓存条目时**捕获的代际 ([DnsInterceptor.DnsResponse.generation]):
 * 若改用当前代际, 中途 reset 之后旧缓存条目的映射会被写进新会话
 * (应答本身随后被 offer 拒绝, 污染却留下)。
 */
internal fun DnsInterceptor.commitCachedDnsResponse(
    question: Record,
    cached: DnsInterceptor.CacheEntry,
    dnsKey: String,
    response: DnsInterceptor.DnsResponse,
): Boolean =
    commitDnsResponseAtomically(response.generation) {
        rebuildFakeIpMappings(question, cached.records, dnsKey)
        response
    }

/**
 * dnsCache 与 ipToDomain/domainToIp 是独立 LRU (各自淘汰): 命中 DNS 缓存也必须
 * 重建假 IP ↔ 域名映射, 否则映射被逐出后, 客户端拿缓存里的假 IP CONNECT 会一直
 * 收到 SOCKS 0x03 (最长整个 cacheTtl 内反复失败)。只重建假 IP 条目 —
 * SYSTEM 模式缓存里的真实 IP 不进表, 避免污染有限的 LRU 容量。
 */
internal fun DnsInterceptor.rebuildFakeIpMappings(
    question: Record,
    records: List<Record>,
    cacheKey: String,
) {
    if (question.type != org.xbill.DNS.Type.A && question.type != org.xbill.DNS.Type.AAAA) return
    val qname = question.name.toString(true)
    for (r in records) {
        val addr =
            when (r) {
                is org.xbill.DNS.ARecord -> r.address
                is org.xbill.DNS.AAAARecord -> r.address
                else -> null
            }
        val ipStr = addr?.hostAddress
        if (addr == null || ipStr == null || !VpnController.isFakeIp(addr)) continue
        ipToDomain.put(ipStr, qname)
        domainToIp.put(cacheKey, ipStr)
        // 缓存命中重建 = 该假 IP 仍被使用, 撤销待摘除登记
        pendingFakeIpRelease.remove(ipStr)
    }
}

internal fun DnsInterceptor.sendCachedResponse(
    question: Record,
    records: List<Record>,
    originalId: Int,
): Message {
    val response = Message(originalId)
    response.header.setFlag(Flags.QR.toInt())
    response.header.setFlag(Flags.RD.toInt())
    response.header.setFlag(Flags.RA.toInt())
    response.header.setRcode(Rcode.NOERROR)
    response.addRecord(question, Section.QUESTION)
    records.forEach { r ->
        // 假 IP 记录回包时重写短 TTL: 缓存命中路径不能把原始 300s TTL 泄漏给客户端
        val answer =
            when (r) {
                is org.xbill.DNS.ARecord ->
                    if (VpnController.isFakeIp(r.address)) {
                        org.xbill.DNS.ARecord(r.name, r.type, DnsInterceptor.FAKE_IP_TTL_SECONDS, r.address)
                    } else {
                        r
                    }
                is org.xbill.DNS.AAAARecord ->
                    if (VpnController.isFakeIp(r.address)) {
                        org.xbill.DNS.AAAARecord(r.name, r.type, DnsInterceptor.FAKE_IP_TTL_SECONDS, r.address)
                    } else {
                        r
                    }
                else -> r
            }
        response.addRecord(answer, Section.ANSWER)
    }
    return response
}

internal fun DnsInterceptor.sendErrorResponse(
    pending: DnsInterceptor.DnsPendingQuery,
    rcode: Int,
    logAsFailure: Boolean = true,
) {
    // 分阶段健康: 错误应答 (超时/SERVFAIL) 计数, 供 StageHealthEvaluator 判 DNS 段
    StageCounters.onDnsError()
    if (logAsFailure) {
        VpnController.appLogThrottled(
            "DNS 应答错误 · rcode=$rcode — 应用解析将失败 (超时/SERVFAIL)",
            level = LogLevel.WARNING,
            throttleKey = "DNS 应答错误",
        )
    }
    val response = Message(pending.originalQueryId)
    response.header.setFlag(Flags.QR.toInt())
    response.header.setFlag(Flags.RD.toInt())
    response.header.setFlag(Flags.RA.toInt())
    response.header.setRcode(rcode)
    response.addRecord(pending.question, Section.QUESTION)

    commitDnsResponseAtomically(pending.generation) {
        DnsInterceptor.DnsResponse(
            srcIp = pending.dstIp ?: InetAddress.getByName("8.8.8.8"),
            dstIp = pending.srcIp,
            dstPort = pending.srcPort,
            data = response.toWire(),
            // 错误应答同样属于发起它的那个会话: take 之后 reset 时必须被拒绝。
            generation = pending.generation,
        )
    }
}
