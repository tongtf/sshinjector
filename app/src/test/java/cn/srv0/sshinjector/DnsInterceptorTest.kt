package cn.srv0.sshinjector

import cn.srv0.sshinjector.domain.vpn.AdBlocker
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.GfwListMatcher
import cn.srv0.sshinjector.domain.vpn.VpnNetwork
import cn.srv0.sshinjector.domain.vpn.applyMapLimits
import cn.srv0.sshinjector.domain.vpn.cancelFakeIpRelease
import cn.srv0.sshinjector.domain.vpn.clampFakeIpCounter
import cn.srv0.sshinjector.domain.vpn.clearPendingResponses
import cn.srv0.sshinjector.domain.vpn.diagnostics
import cn.srv0.sshinjector.domain.vpn.droppedDnsResponsesForTest
import cn.srv0.sshinjector.domain.vpn.exhaustFakeIpCounterForTest
import cn.srv0.sshinjector.domain.vpn.fakeIpCounterForTest
import cn.srv0.sshinjector.domain.vpn.getStats
import cn.srv0.sshinjector.domain.vpn.nextQueryIdForTest
import cn.srv0.sshinjector.domain.vpn.offerDnsResponseForTest
import cn.srv0.sshinjector.domain.vpn.onDnsResponse
import cn.srv0.sshinjector.domain.vpn.pollResponse
import cn.srv0.sshinjector.domain.vpn.processDnsQuery
import cn.srv0.sshinjector.domain.vpn.resetAllFakeIpsForTest
import cn.srv0.sshinjector.domain.vpn.resetSessionState
import cn.srv0.sshinjector.domain.vpn.resolveLocally
import cn.srv0.sshinjector.domain.vpn.seedPendingQueryForTest
import cn.srv0.sshinjector.domain.vpn.seedRealIpMappingForTest
import cn.srv0.sshinjector.domain.vpn.sessionGenerationForTest
import cn.srv0.sshinjector.domain.vpn.setQueryIdCounterForTest
import cn.srv0.sshinjector.domain.vpn.sweepPendingFakeIpReleaseForTest
import cn.srv0.sshinjector.domain.vpn.trimMappingsForTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Opcode
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DnsInterceptorTest {
    /**
     * 2026-10-19 真机: 白名单模式 (dnsMode=2) 下 `activeNetwork` 就是本 VPN, 它的 DNS 恒为
     * [VpnNetwork.TUN_IP] (`addDnsServer(10.0.0.2)`); 拿它当上游时, 受保护 socket 会把查询发到
     * **物理链路**上的 10.0.0.2 —— 无人应答, 现象是统计页「解析真实 IP」永远"解析不到"。
     * 这里钉住: 上游只剩 TUN IP 时**直接返回空且不发起任何 socket 查询** (`protectSocket` 设为
     * `fail` 来证明"一个查询都没发")。
     */
    @Test
    fun `resolveLocally never queries the vpn tun ip as upstream`() {
        val dns = DnsInterceptor()
        dns.setProtectFunction {
            fail("上游只有 TUN IP 时不得发起任何查询")
            false
        }
        dns.setSystemDnsServers(listOf(VpnNetwork.TUN_IP))
        assertTrue(dns.resolveLocally("example.com", timeoutMs = 50).isEmpty())
    }

    /**
     * D-5: 域名命中**出口规则**时, 即使不在域名分流名单里也必须走隧道 (假 IP)。
     *
     * 漏了这一步的现场: `DOMAIN_SPLIT` 下域名解析成真实 IP → 真实 IP 没有 TUN 路由 → 连接根本
     * 不进 TUN → 出口规则一条都不生效 (UI 里规则配得好好的, 数据面毫无反应)。
     */
    @Test
    fun `an exit rule promotes a domain into the tunnel in split mode`() {
        val dns = DnsInterceptor()

        assertFalse("未接线时保持改造前判定", dns.domainRoutesToTunnel("example.com"))

        // 生产实现是 `RoutingTable.hasDomainRule` (内部小写化); 这里用等价谓词
        dns.setExitDomainRulePredicate { it.lowercase() == "example.com" }
        assertTrue(dns.domainRoutesToTunnel("example.com"))
        assertTrue("匹配走 hasDomainRule 的后缀语义", dns.domainRoutesToTunnel("Example.COM"))
        assertFalse(dns.domainRoutesToTunnel("other.com"))

        dns.setExitDomainRulePredicate(null)
        assertFalse("关闭多出口必须回到原判定", dns.domainRoutesToTunnel("example.com"))
    }

    @Test
    fun `resolveLocally builds an absolute question name`() {
        // 2026-10-19 真机 (S14): 点「解析真实 IP」每次都只有
        // `本地解析查询失败 · connectivitycheck.gstatic.com (type=1) — RelativeNameException:
        //  '…' is not an absolute name`, 一个包都没发出去 —— dnsjava 的 Name 必须是**绝对名**,
        // 而域名来自网络 (形态不可控), 构造前必须把 origin 补上。这条同时是"包能发出去"的前提。
        val name = DnsInterceptor.absoluteName("connectivitycheck.gstatic.com")
        assertTrue("必须是绝对名 (尾点), 否则 dnsjava 抛 RelativeNameException", name.isAbsolute)
        assertEquals("connectivitycheck.gstatic.com.", name.toString())
        // 已带尾点 / 前后空白都收敛到同一个名字
        assertEquals(name, DnsInterceptor.absoluteName("connectivitycheck.gstatic.com."))
        assertEquals(name, DnsInterceptor.absoluteName(" connectivitycheck.gstatic.com "))
    }

    @Test
    fun `fake-ip write and read share the same cache key (F12-d)`() {
        runBlocking {
            val dns = DnsInterceptor()
            // pendingResponses 是 companion 级共享队列: 先排空, 保证下面取到的是本用例的应答
            dns.clearPendingResponses()
            val wire = buildQuery("example.com", Type.A)

            assertTrue(dns.processDnsQuery(ByteBuffer.wrap(wire.clone()), clientIp, gatewayIp, 40000, 53))
            val afterFirst = dns.getStats()
            assertTrue("first query must be a cache miss", afterFirst.cacheMisses >= 1)
            assertEquals(0, afterFirst.cacheHits)
            val firstIp = firstAnsweredIp(dns)

            // 第二次同名同类型查询: 写入键与读取键不一致时永远 miss
            assertTrue(dns.processDnsQuery(ByteBuffer.wrap(wire.clone()), clientIp, gatewayIp, 40001, 53))
            val afterSecond = dns.getStats()
            assertTrue("identical second query must hit the cache", afterSecond.cacheHits >= 1)
            assertEquals(
                "same name+type must return the same fake ip",
                firstIp,
                firstAnsweredIp(dns),
            )
        }
    }

    /**
     * 假 IP 计数器 clamp 必须按**无符号**比较: 198.18.0.0 的高位是 1, 作为 [Int] 是负数。
     *
     * 曾经 `resetFakeIpCounters` 用 `maxOf(cur.toLong(), maxSeen, FAKE_IP_BASE.toLong())` ——
     * 符号扩展成负 long, 而 `maxSeen` 是从字节拼出的正 long; `domainToIp` 里没有 IPv4 条目
     * (`maxSeen == 0`) 时 `maxOf(负, 0, 负)` 恒等于 **0** → 计数器被打回 0 →
     * 下一次分配拿到 0.0.0.1, `rawIp > FAKE_IP_MAX` 判为"池耗尽",
     * REMOTE 模式所有 A 记录解析失败且**不自愈** (分配失败 → 永远没有 IPv4 → 下轮再清零)。
     */
    @Test
    fun `resetFakeIpCounterNeverFallsBelowBase`() {
        val dns = DnsInterceptor()
        val base = (198 shl 24) or (18 shl 16) // 198.18.0.0 (Int 为负数 —— 这正是陷阱)
        val mid = base or 0x0012_3456
        val maxSeen = (198L shl 24) or (18L shl 16) or 0x1234

        // 剩余映射里没有 IPv4 条目 (maxSeen=0): 绝不能被打回 0
        assertEquals(base, dns.clampFakeIpCounter(base, 0))
        // 计数器已推进过 (高位为 1 → 负 Int) 必须原样保留
        assertEquals(mid, dns.clampFakeIpCounter(mid, 0))
        // 剩余映射的最大值优先 (重置到已用到的最大假 IP)
        assertEquals(maxSeen.toInt(), dns.clampFakeIpCounter(base, maxSeen))
        // 段外/未初始化 (旧 bug 形态 0、1) 必须被拉回基线
        assertEquals(base, dns.clampFakeIpCounter(0, 0))
        assertEquals(base, dns.clampFakeIpCounter(1, 0))
    }

    /**
     * 真实 IP 映射 (SYSTEM / DOMAIN_SPLIT 未命中路径的 DNS 回包) 必须进**独立的表**:
     * 单表时真实 IP 基数远超 16384, LRU 一淘汰就把假 IP 映射挤掉 → 客户端拿本地缓存的
     * 假 IP 发 CONNECT → 拿不到域名 → SOCKS 0x03 → 下载卡"连接中"。
     */
    @Test
    fun `real ip mappings must not evict fake ip mappings`() {
        val dns = DnsInterceptor()
        dns.seedFakeIpMappingForTest("198.18.0.2", "example.test")

        // 分表后 lookupDomain 仍要能反查真实 IP (连接日志靠它显示域名)
        var lastRealIp = ""
        // 压满真实 IP 表 (上限 8192): 30000 条远超容量, 必然触发淘汰
        repeat(30_000) { i ->
            lastRealIp = "10.${(i shr 16) and 0xFF}.${(i shr 8) and 0xFF}.${i and 0xFF}"
            dns.seedRealIpMappingForTest(lastRealIp, "h$i.example")
        }
        assertNotNull(dns.lookupDomain(lastRealIp))

        dns.trimMappingsForTest()

        assertNotNull(
            "fake IP mapping must survive a real-IP flood",
            dns.lookupDomain("198.18.0.2"),
        )

        // 假 IP 释放只动假 IP 表, 真实 IP 表不受影响
        dns.releaseFakeIp("198.18.0.2")
        // 归零后进入摘除宽限期, 宽限期内仍可解析 (客户端可能还持有这张假 IP, 立即删会 0x03)
        assertNotNull(dns.lookupDomain("198.18.0.2"))
        dns.sweepPendingFakeIpReleaseForTest(Long.MAX_VALUE)
        assertNull(dns.lookupDomain("198.18.0.2"))
        assertNotNull(dns.lookupDomain(lastRealIp))
    }

    /**
     * 档位下发的映射容量 (P0): 在会话边界整表重建, 旧映射丢弃、诊断显示新上限。
     * (重建而不是逐条淘汰: 丢弃的映射由下一次 DNS 查询重建, 且不会留下"旧上限"的假象。)
     */
    @Test
    fun `applyMapLimits rebuilds tables with the new capacity`() {
        val dns = DnsInterceptor()
        dns.seedFakeIpMappingForTest("198.18.0.9", "old.test")
        dns.applyMapLimits(fake = 4, real = 2, cache = 2)

        assertNull("会话边界重建后旧映射应丢弃", dns.lookupDomain("198.18.0.9"))
        assertTrue(dns.diagnostics().contains("假 IP 映射 0/4"))
        assertTrue(dns.diagnostics().contains("真实 IP 映射 0/2"))

        // 新容量必须真的生效: 种 5 条 (> 4) 后 trim, 旧映射被淘汰且剩余 ≤ 新上限
        repeat(5) { i -> dns.seedFakeIpMappingForTest("198.18.1.${i + 1}", "new$i.test") }
        dns.trimMappingsForTest()
        val remaining = (1..5).count { dns.lookupDomain("198.18.1.$it") != null }
        assertTrue("超限后必须淘汰旧映射, 实际剩余 $remaining", remaining < 5)
        assertTrue("剩余条数不得超过新容量 4, 实际 $remaining", remaining <= 4)
    }

    /**
     * 宽限期内新连接复用同一张假 IP → 必须撤销待摘除, 到点扫描不得删。
     * (真机现场: 映射在一条存活 137s 的连接还在用时被扫掉, 关闭日志只剩裸 IP。)
     */
    @Test
    fun `cancelFakeIpRelease keeps a mapping that is reused during the grace`() {
        val dns = DnsInterceptor()
        dns.seedFakeIpMappingForTest("198.18.0.7", "reuse.test")

        assertTrue(dns.releaseFakeIp("198.18.0.7"))
        assertNotNull("归零后宽限期内仍可解析", dns.lookupDomain("198.18.0.7"))

        // 新连接复用这张假 IP (TcpStateMachine.acquireFakeIp 的同款调用)
        dns.cancelFakeIpRelease("198.18.0.7")
        dns.sweepPendingFakeIpReleaseForTest(Long.MAX_VALUE)
        assertNotNull(
            "mapping reused during the grace must survive the sweep",
            dns.lookupDomain("198.18.0.7"),
        )

        // 再次归零 → 重新登记 → 到点才删
        dns.releaseFakeIp("198.18.0.7")
        dns.sweepPendingFakeIpReleaseForTest(Long.MAX_VALUE)
        assertNull(dns.lookupDomain("198.18.0.7"))
    }

    @Test
    fun `AAAA query returns empty answer when ipv6 disabled (S5)`() {
        runBlocking {
            val dns = DnsInterceptor()
            // pendingResponses 是 companion 级共享队列: 先排空, 保证下面取到的是本用例的应答
            dns.clearPendingResponses()
            dns.setEnableIPv6(false)
            val wire = buildQuery("v6.example.com", Type.AAAA)

            assertTrue(dns.processDnsQuery(ByteBuffer.wrap(wire), clientIp, gatewayIp, 40002, 53))
            // 应答必须真的投递出去 (只看 stats 无法区分"已入队"与"内容正确")
            val resp = withTimeout(2_000) { dns.pollResponse() }
            assertNotNull("空 AAAA 应答也必须入队 (丢弃会让客户端等到解析超时)", resp)
            val message = Message(resp!!.data)
            assertEquals(Rcode.NOERROR, message.header.rcode)
            assertTrue(
                "AAAA ANSWER 段必须为空 (逼客户端回落 A 记录), 实际 ${message.getSection(Section.ANSWER)}",
                message.getSection(Section.ANSWER).isEmpty(),
            )
            assertEquals("问题段必须原样带回", 1, message.getSection(Section.QUESTION).size)
            // 同时锁死未分配/缓存 fd00 假 IP
            val stats = dns.getStats()
            assertEquals("empty AAAA answer must be enqueued", 1, stats.queriesResolved)
            assertEquals("no fake ipv6 must be allocated or cached", 0, stats.cacheSize)
        }
    }

    /**
     * 池耗尽必须**自愈**: 计数器推到上限后, 新域名的分配要触发全量重建 (清空两张映射表 +
     * 计数复位) 并重试一次, 而不是像旧实现那样永久返回 false
     * (REMOTE 模式此后所有 A 记录都解析不出来, 且不会恢复)。
     *
     * 同时锁死"回拨只发生在全量重建": 重建是整体清空, 不是按值回收再复用。
     */
    @Test
    fun `exhaustionTriggersSelfHealingReset`() {
        val dns = DnsInterceptor()
        val base = (198 shl 24) or (18 shl 16) // 198.18.0.0 (Int 为负数 —— 与生产一致)
        val poolMax = (198 shl 24) or (19 shl 16) or 0xFFFF // 198.19.255.255
        // 干净起点, 保证下面走的是"未命中 → 分配"而不是快路径复用
        dns.resetAllFakeIpsForTest()
        dns.exhaustFakeIpCounterForTest()
        assertEquals("seeded counter must sit at the pool max", poolMax, dns.fakeIpCounterForTest())

        val wire = buildQuery("heal.example", Type.A)
        assertTrue(
            "allocation after exhaustion must self-heal instead of failing permanently",
            dns.processDnsQuery(ByteBuffer.wrap(wire), clientIp, gatewayIp, 40010, 53),
        )
        // 自愈 = 计数复位到 base 后再分配一次 → base+1 (旧实现会停在 MAX 且返回 false)
        assertEquals("counter must be rewound to base+1 by the reset", base + 1, dns.fakeIpCounterForTest())
        assertEquals(
            "new domain must map to the first re-issued fake ip",
            "heal.example",
            dns.lookupDomain("198.18.0.1"),
        )
    }

    /**
     * N 个线程并发分配不同域名: 绝不能发出重复的假 IP。
     *
     * 重复 = 两个域名共用一张假 IP → 客户端 A 的 CONNECT 被解析成域名 B 的目标 (跨域名串号)。
     * 分配路径的"取号 → 写两张映射表"必须在同一把锁内完成。
     *
     * 线程全部 daemon + 有界 [CountDownLatch.await] (项目曾因无界等待挂死 CI 26 分钟)。
     */
    @Test
    fun `concurrentAllocDoesNotIssueDuplicateFakeIp`() {
        val dns = DnsInterceptor()
        dns.resetAllFakeIpsForTest()
        val threads = 32
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = ConcurrentLinkedQueue<Throwable>()

        repeat(threads) { i ->
            Thread {
                try {
                    start.await(30, TimeUnit.SECONDS)
                    val wire = buildQuery("c$i.example", Type.A)
                    if (!dns.processDnsQuery(ByteBuffer.wrap(wire), clientIp, gatewayIp, 50_000 + i, 53)) {
                        failures.add(IllegalStateException("allocation failed for c$i.example"))
                    }
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        start.countDown()
        assertTrue("concurrent allocations must finish (bounded wait)", done.await(30, TimeUnit.SECONDS))
        assertTrue("no allocation may fail: $failures", failures.isEmpty())

        // 干净起点 + N 次分配 → 假 IP 必落在 198.18.0.1..N, 且每张都映射到不同域名
        val domains = (1..threads).mapNotNull { dns.lookupDomain("198.18.0.$it") }
        assertEquals("every allocated fake ip must resolve to a domain", threads, domains.size)
        assertEquals("fake ips must not be shared across domains (no duplicates)", threads, domains.toSet().size)
    }

    /**
     * F1: 内部查询 ID 必须落在 1..65535 并回绕到 1。
     *
     * 旧实现 `incrementAndGet()` 会越过 65535: 写进 DNS 头部时被 dnsjava 截断成低位
     * (65536 → 0), 之后每条查询都是 ID 0 —— `pendingQueries` 互相覆盖, 应答投给错误的问题,
     * 客户端因 ID 不符丢弃应答 (表现为解析超时, 而日志里看不出任何异常)。
     */
    @Test
    fun `query id wraps from 65535 back to 1 (F1)`() {
        val dns = DnsInterceptor()
        dns.setQueryIdCounterForTest(0xFFFE)

        assertEquals("65535 仍是合法 ID, 必须照常发出", 0xFFFF, dns.nextQueryIdForTest())
        assertEquals("回绕目标必须是 1 (0 是'未设置', 且旧实现在 65536 处截断成 0)", 1, dns.nextQueryIdForTest())
        assertEquals("回绕后继续 2、3…", 2, dns.nextQueryIdForTest())

        // 旧实现残留的越界值 (>= 65536) 也必须被拉回合法区间, 不能继续截断
        dns.setQueryIdCounterForTest(0x2_0000)
        assertEquals(1, dns.nextQueryIdForTest())
        dns.setQueryIdCounterForTest(0x1_0000)
        assertEquals(1, dns.nextQueryIdForTest())

        dns.setQueryIdCounterForTest(0)
    }

    /**
     * I-14: 待投递应答队列必须有界 (2048), 满队列只计数 + 节流 WARNING, 不抛异常、不阻塞。
     *
     * 无界 Channel 在 TUN 投递停摆 (断连瞬间 / 客户端不收包) 时会让应答对象无限堆积;
     * 有界后丢掉的应答由客户端重试补回, 但**必须可见** (`diagnostics()` 的 `应答丢弃 N`)。
     */
    @Test
    fun `offerDnsResponse counts drops when the bounded queue is full (I-14)`() {
        val dns = DnsInterceptor()
        // pendingResponses 是 companion 级共享队列 —— 先清掉其它用例可能残留的应答
        dns.clearPendingResponses()
        val droppedBefore = dns.droppedDnsResponsesForTest()
        val resp =
            DnsInterceptor.DnsResponse(
                srcIp = gatewayIp,
                dstIp = clientIp,
                dstPort = 40000,
                data = ByteArray(0),
                // 队列语义不依赖代际: 用当前会话代际, 确保 offer 不被 stale 闸门拒绝。
                generation = dns.sessionGenerationForTest(),
            )

        // 不写死容量: 一直塞到拒绝为止 (上界 4096 只用于避免死循环)。
        // 注意: 拒绝发生在循环里那一次 (不能再用 while 条件多调一次, 否则计数 +2)。
        var accepted = 0
        var rejected = false
        while (accepted < 4096) {
            if (!dns.offerDnsResponseForTest(resp)) {
                rejected = true
                break
            }
            accepted++
        }
        assertEquals("有界队列容量应为 2048 (见 PENDING_RESPONSE_CAPACITY)", 2048, accepted)
        assertTrue("队列满后必须拒绝入队", rejected)
        assertEquals("满队列丢弃必须计数", droppedBefore + 1, dns.droppedDnsResponsesForTest())

        // 收尾: 排空, 避免污染后续用例 (队列是 companion 共享的)
        dns.clearPendingResponses()
        assertTrue("排空后必须能重新入队", dns.offerDnsResponseForTest(resp))
        dns.clearPendingResponses()
    }

    /**
     * 会话代际 (2026-11-25): 上一会话发起的查询在新会话才回来时, 必须整条丢弃 ——
     * 既不能进 `dnsCache`, 也不能建 `realIpToDomain` 映射 (旧 TUN 的 5-tuple)。
     */
    @Test
    fun `response with a mismatched header id is dropped without consuming the pending query`() {
        val dns = DnsInterceptor()
        dns.seedPendingQueryForTest(queryId = 7100, qname = "id.example")

        dns.onDnsResponse(7100, buildResponse("id.example", id = 7101))

        assertEquals("错配 ID 不得取走在途查询", 1, dns.getStats().pendingQueries)
        assertEquals("错配 ID 不得进缓存", 0, dns.getStats().cacheSize)
    }

    @Test
    fun `response without the QR flag is dropped`() {
        val dns = DnsInterceptor()
        dns.seedPendingQueryForTest(queryId = 7102, qname = "qr.example")
        val query = Message()
        query.header.id = 7102
        query.header.setFlag(Flags.RD.toInt())
        query.addRecord(
            Record.newRecord(Name.fromString("qr.example."), Type.A, DClass.IN),
            Section.QUESTION,
        )

        dns.onDnsResponse(7102, query.toWire())

        assertEquals("没有 QR 位的报文不是应答", 1, dns.getStats().pendingQueries)
        assertEquals(0, dns.getStats().cacheSize)
    }

    @Test
    fun `stale session generation response is dropped before cache and mapping`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        val current = dns.sessionGenerationForTest()
        // 模拟"上一会话发起、本会话才回来"的在途查询
        dns.seedPendingQueryForTest(queryId = 7001, qname = "stale.example", generation = current - 1)
        val ip = "93.184.216.34"
        dns.onDnsResponse(7001, buildResponse("stale.example", listOf(aRecord("stale.example", ip)), id = 7001))

        assertEquals("跨会话应答不得入缓存", 0, dns.getStats().cacheSize)
        assertNull("跨会话应答不得建立真实 IP 映射", dns.lookupDomain(ip))
        assertEquals("在途查询应已被取走 (remove-and-drop)", 0, dns.getStats().pendingQueries)
    }

    /** 当前代际的成功应答必须入缓存并建立 IP→域名映射 (反向表供 CONNECT/日志使用)。 */
    @Test
    fun `current generation NOERROR answer is cached and mapped to the domain`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        dns.seedPendingQueryForTest(queryId = 7002, qname = "fresh.example")
        val ip = "93.184.216.35"
        dns.onDnsResponse(7002, buildResponse("fresh.example", listOf(aRecord("fresh.example", ip)), id = 7002))

        assertEquals("成功应答必须入缓存", 1, dns.getStats().cacheSize)
        assertEquals("真实 IP 必须映射回域名", "fresh.example", dns.lookupDomain(ip))
    }

    /**
     * 只缓存成功且有答案的应答: NXDOMAIN/SERVFAIL/空 ANSWER 若按 300s 缓存,
     * 上游一次抖动会让域名在 5 分钟内一直"解析不到"。
     */
    @Test
    fun `SERVFAIL and empty answers are not cached`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()

        dns.seedPendingQueryForTest(queryId = 7003, qname = "servfail.example")
        dns.onDnsResponse(7003, buildResponse("servfail.example", rcode = Rcode.SERVFAIL, id = 7003))
        assertEquals("SERVFAIL 不得缓存", 0, dns.getStats().cacheSize)

        dns.seedPendingQueryForTest(queryId = 7004, qname = "empty.example")
        dns.onDnsResponse(7004, buildResponse("empty.example", id = 7004))
        assertEquals("空 ANSWER 不得缓存", 0, dns.getStats().cacheSize)
    }

    /** 会话边界: `resetSessionState()` 推进代际并清空在途查询与缓存。 */
    @Test
    fun `resetSessionState clears cache and in-flight queries`() {
        val dns = DnsInterceptor()
        dns.resetSessionState()
        dns.seedPendingQueryForTest(queryId = 7005, qname = "session.example")
        val ip = "93.184.216.36"
        dns.onDnsResponse(7005, buildResponse("session.example", listOf(aRecord("session.example", ip)), id = 7005))
        assertEquals("前置: 成功应答已入缓存", 1, dns.getStats().cacheSize)

        val generationBefore = dns.sessionGenerationForTest()
        dns.resetSessionState()
        assertEquals("会话边界必须推进代际", generationBefore + 1, dns.sessionGenerationForTest())
        assertEquals("会话边界必须清缓存", 0, dns.getStats().cacheSize)
        assertEquals("会话边界必须清在途查询", 0, dns.getStats().pendingQueries)
    }

    // ---- processDnsQuery 的入口过滤与 REMOTE 分支 ----

    @Test
    fun `non QUERY opcode is rejected before interception`() {
        val dns = DnsInterceptor()
        dns.clearPendingResponses()
        val m = Message()
        m.header.id = 0x4001
        m.header.setOpcode(Opcode.STATUS)
        m.addRecord(Record.newRecord(Name.fromString("example.com."), Type.A, DClass.IN, 0), Section.QUESTION)

        assertFalse(dns.processDnsQuery(ByteBuffer.wrap(m.toWire()), clientIp, gatewayIp, 40010, 53))
        assertEquals("非 QUERY 不得计入拦截", 0, dns.getStats().queriesIntercepted)
        assertEquals("非 QUERY 不得留待投递查询", 0, dns.getStats().pendingQueries)
    }

    @Test
    fun `error rcode query is rejected before interception`() {
        val dns = DnsInterceptor()
        dns.clearPendingResponses()
        val m = Message()
        m.header.id = 0x4002
        m.header.setRcode(Rcode.FORMERR)
        m.addRecord(Record.newRecord(Name.fromString("example.com."), Type.A, DClass.IN, 0), Section.QUESTION)

        assertFalse(dns.processDnsQuery(ByteBuffer.wrap(m.toWire()), clientIp, gatewayIp, 40011, 53))
        assertEquals(0, dns.getStats().queriesIntercepted)
    }

    @Test
    fun `query without a question section is rejected`() {
        val dns = DnsInterceptor()
        dns.clearPendingResponses()
        val m = Message()
        m.header.id = 0x4003

        assertFalse(dns.processDnsQuery(ByteBuffer.wrap(m.toWire()), clientIp, gatewayIp, 40012, 53))
        assertEquals(0, dns.getStats().queriesIntercepted)
    }

    @Test
    fun `malformed packet is rejected without throwing`() {
        val dns = DnsInterceptor()
        dns.clearPendingResponses()
        // 3 字节不足以构成 DNS 头: Message(wire) 抛 WireParseException, 必须被兜住返回 false
        assertFalse(dns.processDnsQuery(ByteBuffer.wrap(byteArrayOf(0x12, 0x34, 0x01)), clientIp, gatewayIp, 40013, 53))
        assertEquals(0, dns.getStats().queriesIntercepted)
    }

    @Test
    fun `blocked A query answers 0_0_0_0 without allocating a fake ip`() {
        runBlocking {
            val dns = DnsInterceptor()
            dns.clearPendingResponses()
            val blocker = AdBlocker()
            blocker.setMatcher(GfwListMatcher.parse("||ads.example.com^"))
            dns.setAdBlocker(blocker)
            dns.setEnabledAdBlock(true)

            assertTrue(query(dns, "ads.example.com", Type.A, 40014))
            val resp = withTimeout(2_000) { dns.pollResponse() }
            assertNotNull("广告命中必须真的回包 (不能静默丢弃)", resp)
            val answer = Message(resp!!.data).getSection(Section.ANSWER).filterIsInstance<ARecord>().single()
            assertEquals("A 记录必须黑洞到 0.0.0.0", "0.0.0.0", answer.address.hostAddress)

            val stats = dns.getStats()
            assertEquals(1, stats.adBlockCount)
            assertEquals(1, stats.queriesIntercepted)
            assertEquals("广告命中不得分配假 IP / 进缓存", 0, stats.cacheSize)
            assertEquals("广告命中不得进入真实解析", 0, stats.queriesResolved)
        }
    }

    @Test
    fun `blocked AAAA query answers an empty set instead of 0_0_0_0`() {
        runBlocking {
            val dns = DnsInterceptor()
            dns.clearPendingResponses()
            val blocker = AdBlocker()
            blocker.setMatcher(GfwListMatcher.parse("||ads.example.com^"))
            dns.setAdBlocker(blocker)
            dns.setEnabledAdBlock(true)

            assertTrue(query(dns, "ads.example.com", Type.AAAA, 40015))
            val resp = withTimeout(2_000) { dns.pollResponse() }
            assertNotNull(resp)
            val message = Message(resp!!.data)
            assertEquals(Rcode.NOERROR, message.header.rcode)
            assertTrue(
                "AAAA 不得回 IPv4 的 0.0.0.0, 必须空答案逼客户端回落 A",
                message.getSection(Section.ANSWER).isEmpty(),
            )
        }
    }

    @Test
    fun `remote mode AAAA allocates an fd00 fake address and maps it back`() {
        runBlocking {
            val dns = DnsInterceptor()
            dns.clearPendingResponses()
            dns.setEnableIPv6(true)

            assertTrue(query(dns, "v6.example.com", Type.AAAA, 40016))
            val resp = withTimeout(2_000) { dns.pollResponse() }
            assertNotNull(resp)
            val answer = Message(resp!!.data).getSection(Section.ANSWER).filterIsInstance<AAAARecord>().single()
            val host = requireNotNull(answer.address.hostAddress)
            assertTrue(
                "IPv6 假 IP 必须落在 fd00::/8, 实际 $host",
                host.startsWith("fd00:"),
            )
            assertEquals(
                "假 IPv6 必须能按地址反查到域名 (CONNECT 依赖)",
                "v6.example.com",
                dns.lookupDomain(host),
            )
        }
    }

    @Test
    fun `remote mode non A or AAAA without system dns is rejected`() {
        val dns = DnsInterceptor()
        dns.clearPendingResponses()
        // 默认 protectSocket=null 且 systemDnsServers 为空: MX 无法回填真实解析
        assertFalse(query(dns, "mail.example.com", Type.MX, 40017))
        assertEquals(1, dns.getStats().queriesIntercepted)
        assertEquals(0, dns.getStats().queriesResolved)
    }

    private val clientIp: InetAddress = InetAddress.getByName("10.0.0.2")
    private val gatewayIp: InetAddress = InetAddress.getByName("10.0.0.2")

    private fun aRecord(
        qname: String,
        ip: String,
    ): Record = ARecord(Name.fromString("$qname."), DClass.IN, 300, InetAddress.getByName(ip))

    private fun buildResponse(
        qname: String,
        answers: List<Record> = emptyList(),
        rcode: Int = Rcode.NOERROR,
        qtype: Int = Type.A,
        id: Int = 0x1234,
    ): ByteArray {
        val m = Message()
        m.header.id = id
        m.header.setFlag(Flags.QR.toInt())
        m.header.rcode = rcode
        m.addRecord(Record.newRecord(Name.fromString("$qname."), qtype, DClass.IN, 0), Section.QUESTION)
        answers.forEach { m.addRecord(it, Section.ANSWER) }
        return m.toWire()
    }

    /** 取走一条待投递应答并返回 ANSWER 段首个 A 记录的地址 (有界等待; 队列是 companion 共享的)。 */
    private suspend fun firstAnsweredIp(dns: DnsInterceptor): String {
        val resp = withTimeout(2_000) { dns.pollResponse() }
        assertNotNull("每次查询都必须产出应答", resp)
        val answer = Message(resp!!.data).getSection(Section.ANSWER).filterIsInstance<ARecord>().firstOrNull()
        assertNotNull("假 IP 应答必须带 A 记录", answer)
        return requireNotNull(answer!!.address.hostAddress)
    }

    /** 用测试固定五元组跑一条查询 (避免每个用例重复 ByteBuffer/端口样板)。 */
    private fun query(
        dns: DnsInterceptor,
        qname: String,
        qtype: Int,
        srcPort: Int,
    ): Boolean = dns.processDnsQuery(ByteBuffer.wrap(buildQuery(qname, qtype)), clientIp, gatewayIp, srcPort, 53)

    private fun buildQuery(
        qname: String,
        qtype: Int,
    ): ByteArray {
        val m = Message()
        m.header.id = 0x1234
        m.header.setFlag(Flags.RD.toInt())
        m.addRecord(Record.newRecord(Name.fromString("$qname."), qtype, DClass.IN, 0), Section.QUESTION)
        return m.toWire()
    }
}
