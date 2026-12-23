package cn.srv0.sshinjector.domain.vpn

/**
 * DNS 侧资源占用 (周期快照用): 假 IP 映射/真实 IP 映射/待摘除各自与上限的比例。
 *
 * 假 IP 池打满是"后续 CONNECT 全 0x03 → 卡连接中"的成因, 而它在日志里只表现为
 * 一堆分散的失败行; 这里给出**当前占用**, 一眼看出是不是快满了。
 */
internal fun DnsInterceptor.diagnostics(): String =
    "假 IP 映射 ${ipToDomain.size}/$fakeMapCapacity · " +
        "待摘除 ${pendingFakeIpRelease.size} · " +
        "真实 IP 映射 ${realIpToDomain.size}/$realMapCapacity · " +
        "域名→IP ${domainToIp.size}/$domainMapCapacity · " +
        // 应答队列溢出: 非零 = TUN 投递端停摆 (断连瞬间/客户端不收包), 队列 2048 被打满
        "应答丢弃 ${droppedDnsResponses.get()}"

/**
 * 会话边界 (connect 与 disconnect 都调用): 在途查询、DNS 缓存、待投递应答全部作废。
 * 上次会话的应答留在缓存里会让网络切换后继续返回旧网络的真实 IP (最长 TTL)。
 *
 * 整段在 [DnsInterceptor.sessionLock] 内完成 (与 offerDnsResponse/commitDnsResponse 互斥):
 * 代际推进与队列排空必须是同一个原子步骤, 否则"比对通过 → reset → 入队"的应答会留在
 * 新会话的队列里 (见 sessionLock 的 KDoc)。锁内只有内存操作, 不挂起、不做 IO。
 */
internal fun DnsInterceptor.resetSessionState() {
    synchronized(sessionLock) {
        sessionGeneration.incrementAndGet()
        pendingQueries.clear()
        dnsCache.clear()
        clearPendingResponses()
    }
}
