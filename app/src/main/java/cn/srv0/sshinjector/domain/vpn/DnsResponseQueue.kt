package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import androidx.annotation.VisibleForTesting
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import org.xbill.DNS.DClass
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Type
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

/**
 * 显式中止一条在途查询 (protect 未注入 / protect 失败 / 受保护查询超时)。
 *
 * 不走 [onDnsResponse]: 该路径只接受**真实报文**, 空 ByteArray 会在解析器里抛异常,
 * 再叠一条 "DNS 响应解析失败" + "DNS 应答错误" —— protect 失败本身已有自己那条
 * WARNING, 重复两条只是把"故障归因"搅浑。这里直接摘除 pending 并回 SERVFAIL
 * (调用方已按真实成因记过日志, 所以不再重复记)。
 */
internal fun DnsInterceptor.abortPendingQuery(
    queryId: Int,
    reason: String,
) {
    val pending = takePendingQueryOrNull(queryId) ?: return
    Log.w(DnsInterceptor.TAG, ">>> [DnsInterceptor] [$queryId] 查询中止 ($reason), 回 SERVFAIL")
    sendErrorResponse(pending, Rcode.SERVFAIL, logAsFailure = false)
}

/**
 * 取出并校验在途查询 (remove 即消费); 会话已切换或已被清理时返回 null。
 *
 * 会话切换时 resetSessionState 会清空 pendingQueries, 在途应答在这里被丢弃是常态,
 * 不是故障 (WARN 会进"故障归因"并制造假噪声)。
 */
internal fun DnsInterceptor.takePendingQueryOrNull(queryId: Int): DnsInterceptor.DnsPendingQuery? {
    val pending = pendingQueries.remove(queryId)
    if (pending == null) {
        Log.d(DnsInterceptor.TAG, ">>> [DnsInterceptor] [$queryId] onDnsResponse: pending already cleared")
        return null
    }
    if (pending.generation != sessionGeneration.get()) {
        // 跨会话应答: 旧 TUN 的 5-tuple, 投给新会话只会污染结果
        Log.d(DnsInterceptor.TAG, ">>> [DnsInterceptor] [$queryId] stale response from previous session dropped")
        return null
    }
    return pending
}

/**
 * 跨会话陈旧应答的拒绝数 (进程级累计)。
 *
 * 与队列满丢弃 [DnsInterceptor.droppedDnsResponses] **分开**: 非零只说明会话切换时还有
 * 在途查询回来 (正常的边界竞争), 不是投递端跟不上。两种成因混在一起时前者会让后者
 * 看起来比实际更严重, 也无法判断队列本身是否健康。
 */
private val staleDnsResponses = AtomicLong(0)

/**
 * 把 DNS 应答放入待投递队列 (唯一入口, 见 [PENDING_RESPONSE_CAPACITY])。
 *
 * 代际比对与入队在同一把 [DnsInterceptor.sessionLock] 内完成 (与 [resetSessionState] 互斥):
 * 两步之间若插入一次 reset (推进代际并排空队列), 旧会话组出的应答就会留在新会话的队列里,
 * 被新会话投递到新 TUN (旧客户端的 5-tuple, 端口复用时甚至答错查询)。
 *
 * 队列满只**计数 + 节流 WARNING**, 不改变控制流: 调用点分布在上行解析/缓存/错误应答
 * 各路径, 抛异常或阻塞会污染 DNS 处理协程; 丢掉的应答由客户端重试自然补回。
 *
 * @return true = 已入队; false = 跨会话被拒, 或队列满 (已计入 [droppedDnsResponses])
 */
internal fun DnsInterceptor.offerDnsResponse(resp: DnsInterceptor.DnsResponse): Boolean {
    // 锁内的日志路径是非阻塞的 (AppLogHub 只做 CHM 与 SharedFlow.tryEmit), 不引入等待。
    synchronized(sessionLock) {
        if (resp.generation != sessionGeneration.get()) {
            rejectStaleDnsResponse()
            return false
        }
        if (pendingResponses.trySend(resp).isSuccess) return true
        val dropped = droppedDnsResponses.incrementAndGet()
        VpnController.appLogThrottled(
            "DNS 应答丢弃 · 队列已满 (累计 $dropped)",
            level = LogLevel.WARNING,
            throttleKey = "DNS 应答丢弃",
        )
        return false
    }
}

/**
 * 记一次跨会话陈旧应答 (代际不符): 计数 + 节流 INFO。
 *
 * 调用方必须持 [DnsInterceptor.sessionLock] (与代际比对同临界区), 由 [offerDnsResponse]、
 * [commitDnsResponse] 与 [acceptForDelivery] 共用 —— 三个拒绝点的口径必须一致, 且
 * [staleDnsResponses] 与队列满的 [DnsInterceptor.droppedDnsResponses] 始终分开。
 */
internal fun DnsInterceptor.rejectStaleDnsResponse() {
    val stale = staleDnsResponses.incrementAndGet()
    VpnController.appLogThrottled(
        "DNS 陈旧应答丢弃 · 会话已切换 (累计 $stale)",
        level = LogLevel.INFO,
        throttleKey = "DNS 陈旧应答丢弃",
    )
}

/** 仅供单测: 直接调用 [offerDnsResponse] (需要私有队列的满队列语义)。 */
@VisibleForTesting
internal fun DnsInterceptor.offerDnsResponseForTest(resp: DnsInterceptor.DnsResponse): Boolean = offerDnsResponse(resp)

/** 仅供单测: 读应答队列溢出丢弃数 (断言"满队列必须计数")。 */
@VisibleForTesting
internal fun DnsInterceptor.droppedDnsResponsesForTest(): Long = droppedDnsResponses.get()

/** 仅供单测: 读跨会话陈旧应答的拒绝数 (断言"reset 之后旧代际应答不得入队")。 */
@VisibleForTesting
internal fun DnsInterceptor.staleDnsResponsesForTest(): Long = staleDnsResponses.get()

/** 仅供单测: 把内部查询 ID 计数器推到指定位 (断言 65535 → 1 回绕)。 */
@VisibleForTesting
internal fun DnsInterceptor.setQueryIdCounterForTest(value: Int) {
    queryIdCounter.set(value)
}

/** 仅供单测: 取下一个内部查询 ID (生产路径在 [processDnsQuery]/假 IP 分支内调用)。 */
@VisibleForTesting
internal fun DnsInterceptor.nextQueryIdForTest(): Int = nextQueryId()

/**
 * 获取待发送的 DNS 响应
 * 由 VpnService 调用写回 TUN 接口
 */
@Suppress("ktlint:standard:function-signature")
internal suspend fun DnsInterceptor.pollResponse(): DnsInterceptor.DnsResponse? =
    pendingResponses.receiveCatching().getOrNull()

/**
 * 投递前复核 (delivery loop 专用): 这条已取出的应答是否仍属于当前会话。
 *
 * [pollResponse] 取到条目之后、写 TUN 之前可能插入一次 [resetSessionState] (断开或重连):
 * reset 能排空队列, 却管不到**已经在手**的那一条。不复核就会把它写进新会话的 TUN
 * (旧客户端的 5-tuple, 端口复用时甚至答错查询) —— 这是入队侧代际校验之后的残余窗口。
 *
 * 返回 false 时已计入 [staleDnsResponses] (与 [offerDnsResponse]/[commitDnsResponse] 同一口径)
 * 并节流记一条 INFO, 调用方**不得**再写 TUN。
 *
 * 比对与计数在 [DnsInterceptor.sessionLock] 内 (短临界区, 与 reset 互斥); **TUN 写必须在
 * 锁外**: writeBlocking 在队列满时最长等 10s, 持锁会把断开路径的 resetSessionState 一起卡住。
 * 因此本函数只把窗口缩到"复核之后 → 真正写 TUN"的一瞬, 不是零窗口。
 */
internal fun DnsInterceptor.acceptForDelivery(resp: DnsInterceptor.DnsResponse): Boolean {
    synchronized(sessionLock) {
        if (resp.generation != sessionGeneration.get()) {
            rejectStaleDnsResponse()
            return false
        }
    }
    return true
}

/**
 * 排空待发送 DNS 响应队列。
 * VPN 断开时调用: 避免旧会话残留响应在新会话的 dnsResponseDeliveryLoop 中被拾取,
 * 携带过期客户端地址写入新 TUN 接口。
 */
internal fun DnsInterceptor.clearPendingResponses() {
    while (pendingResponses.tryReceive().isSuccess) {
        // 丢弃残留响应
    }
}

/** 仅供单测: 种一条在途查询, 返回当前会话代际 (用于验证代际丢弃与成功缓存语义)。 */
@VisibleForTesting
internal fun DnsInterceptor.seedPendingQueryForTest(
    queryId: Int,
    qname: String,
    qtype: Int = Type.A,
    generation: Long? = null,
): Long {
    pendingQueries[queryId] =
        DnsInterceptor.DnsPendingQuery(
            queryId = queryId,
            originalQueryId = 0x1234,
            srcIp = InetAddress.getByName("10.0.0.2"),
            srcPort = 40000,
            dstIp = InetAddress.getByName("8.8.8.8"),
            dstPort = 53,
            question = Record.newRecord(DnsInterceptor.absoluteName(qname), qtype, DClass.IN, 0),
            generation = generation ?: sessionGeneration.get(),
        )
    return sessionGeneration.get()
}

/** 仅供单测: 当前会话代际。 */
@VisibleForTesting
internal fun DnsInterceptor.sessionGenerationForTest(): Long = sessionGeneration.get()

internal fun DnsInterceptor.getStats() =
    DnsStats(
        queriesIntercepted = queriesIntercepted.get(),
        queriesResolved = queriesResolved.get(),
        cacheHits = cacheHits.get(),
        cacheMisses = cacheMisses.get(),
        adBlockCount = adBlockCount.get(),
        pendingQueries = pendingQueries.size,
        cacheSize = dnsCache.size,
    )
