package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController

/*
 * 连接级租约: 假 IP 的活动连接计数 (归零才释放 DNS 映射, 且带宽限期撤销复查)
 * 与分类配额占用。两者都在 markEstablished 的 synchronized(conn) 内 acquire,
 * 在 closeTcpConnection 的同一把锁内 release —— 配对纪律见 AGENTS「假 IP 生命周期」。
 *
 * 全部是 TcpStateMachine 的同包扩展。
 */

/**
 * 假 IP 生命周期: 连接建立时 [acquireFakeIp] 记一次活动连接, 关闭时归还,
 * **归零才真正释放 DNS 映射**。
 *
 * 不能在单条连接关闭时就删映射: 同一域名常有并发 TCP (HTTP/2 多路复用),
 * 先关的那条会删掉仍在用的映射 → 后续 CONNECT 拿到 SOCKS 0x03 被拒,
 * 表现为"下载卡在连接中"。也不能不删: 映射只增不减会耗尽假 IP 池
 * (16384 条上限, 长会话必然打满)。
 */
internal fun TcpStateMachine.acquireFakeIp(ip: String) {
    fakeIpActiveConns.merge(ip, 1) { a, b -> a + b }
    // 宽限期内复用同一张假 IP (客户端有 DNS 缓存, 期间不会有新查询) → 撤销待摘除。
    // 没有这一步, 60s 到点扫描会把仍在用的映射删掉 → 该域名的新 CONNECT 拿 SOCKS 0x03,
    // 关闭日志也只剩裸 IP (现场指纹见 DnsInterceptor.cancelFakeIpRelease)。
    dnsInterceptor?.cancelFakeIpRelease(ip)
}

internal fun TcpStateMachine.releaseUnusedFakeIps(conn: TcpConnection) {
    // 只有真正 acquire 过才递减 (见 TcpConnection.fakeIpAcquired): SYN 期/SOCKS 各失败分支
    // 也会走 closeTcpConnection, 无条件递减会把同域名活跃连接的计数扣成 0 → 误删映射。
    if (!conn.fakeIpAcquired) return
    conn.fakeIpAcquired = false
    val ip = VpnController.fakeIpOrNull(conn.dstIp) ?: return
    // compute 保留 0 值条目 (返回 null 会让 CHM 直接删条目, 后面的 remove(ip,0) 恒 false
    // → releaseFakeIp 成死代码, 映射永不释放, 只剩 30s LRU trim 兜底)。
    fakeIpActiveConns.compute(ip) { _, cur -> if (cur == null || cur <= 1) 0 else cur - 1 }
    // 原子判定"是否由本次归零": 条目已是 0 才移除成功; 并发 acquire 会把它改回 ≥1 → 失败,
    // 于是不删仍在使用的映射。
    if (fakeIpActiveConns.remove(ip, 0)) {
        dnsInterceptor?.releaseFakeIp(ip)
        // 登记与并发 acquire 的交错复查: 若在 releaseFakeIp 写登记之前已有新连接复用
        // 同一张假 IP, 它的 cancel 可能早于登记 → 以计数为准再撤一次, 否则宽限期满删的
        // 是一条活连接的映射。
        if ((fakeIpActiveConns[ip] ?: 0) > 0) dnsInterceptor?.cancelFakeIpRelease(ip)
    }
}

/** 供单测使用: 当前仍在活动的某假 IP 连接数 (归零即映射已释放)。 */
internal fun TcpStateMachine.fakeIpActiveConnCount(ip: String): Int = fakeIpActiveConns[ip] ?: 0

/**
 * 分类配额 (P1) 的**唯一占用入口**。
 *
 * 时机: 在 `markEstablished` 的 `synchronized(conn)` **内部**调用 (与 Closed 复查同一临界区;
 * 此时 uid 反查通常已完成, 通道已建但 SYN-ACK 未发)。拒绝时由调用方走 closeTcpConnection。
 * uid 未知 ([AppUidResolver.NO_UID]) 时**直接放行** —— 反查失败成片时若按 OTHER 5% 配额去拒,
 * 会把整个隧道打成"什么都连不上"; 未知连接只受全局预算 (ConnectionBudget) 约束。
 *
 * 返回 false = 分类已满, 调用方必须关闭通道并按失败路径走 (closeTcpConnection 会发 RST)。
 */
internal fun TcpStateMachine.acquireCategoryPermitLocked(conn: TcpConnection): Boolean {
    val ctx = resource ?: return true
    val uid = conn.appUid
    if (uid < 0) return true
    // 用户手动指定的分类优先; 自动分类结果在 uid 回调线程**预先算好** (conn.appCategory),
    // 这里只读内存 —— 不能在 conn 监视器里做 PackageManager IPC (packetLoop 会撞同一把锁)。
    val category = ctx.limits.appCategories[uid] ?: conn.appCategory
    if (category == null) return true // 分类尚未完成: 只受全局预算约束, 不赌 OTHER 5%
    conn.appCategory = category
    if (!ctx.arbiter.tryAcquire(category, uid)) {
        VpnController.appLogThrottled(
            "分类配额已满 · ${target(conn)} — ${category.name.lowercase()} (${ctx.arbiter.diagnostics()})",
            level = LogLevel.WARNING,
            throttleKey = "分类配额已满",
        )
        return false
    }
    conn.categoryHeld = true
    ctx.usage.recordActive(uid, ctx.arbiter.activeOfUid(uid))
    return true
}
