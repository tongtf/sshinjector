package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.TXTRecord
import org.xbill.DNS.Type
import java.net.InetAddress

/**
 * `DnsSystemResolver.onDnsResponse` 的报文校验与状态迁移 (B7 补强)。
 *
 * 每个用例都用真实 [DnsInterceptor] 实例 + dnsjava 组包, 锁死四条语义:
 * - 只有 QR 已置位且 `header.id == queryId` 的报文才算应答; 校验失败必须原样保留在途查询
 *   (它由 30s 超时清理兜底, 不能被错配报文提前消费)。
 * - 头部之后还必须交叉校验 QUESTION 段 (name 大小写不敏感 / type / class): 不匹配或缺段
 *   一律丢弃并**保留**在途查询 —— "缺失即放行"等于给伪造报文开后门。
 * - 解析失败是**终态**: 有在途查询则摘除并回 SERVFAIL, 没有则静默返回 (不凭空投递);
 *   一次损坏应答只留**一条**失败归因 (`DNS 响应解析失败`), 不再叠 `DNS 应答错误`。
 * - 成功应答固定写直连标签的缓存 (写侧永远是 d), 并建立真实 IP → 域名映射 (A/AAAA)。
 *
 * pendingQueries / dnsCache / pendingResponses 都是 companion 级共享状态, 所以每个用例
 * 前后都用 `resetSessionState()` 归零; 不发 socket、不需要 sleep、不需要 runTest (无挂起调用)。
 */
class DnsOnResponseTest {
    private lateinit var dns: DnsInterceptor

    @Before
    fun setUp() {
        dns = DnsInterceptor()
        // 会话边界: 清在途查询 / DNS 缓存 / 待投递应答 (三者都是 companion 级共享状态)
        dns.resetSessionState()
        // 这些是进程级 object, 跨用例残留 (照抄 AppLogHubTest 的隔离方式)
        StageCounters.reset()
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        dns.resetSessionState()
        StageCounters.reset()
        AppLogHub.resetForTest()
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    // ---- 1. 损坏报文 ----

    @Test
    fun `malformed response with a pending query consumes it and enqueues SERVFAIL`() {
        dns.seedPendingQueryForTest(queryId = 7200, qname = "bad.example")

        dns.onDnsResponse(7200, malformed)

        assertEquals("损坏应答仍是该查询的终态, 必须摘除", 0, dns.getStats().pendingQueries)
        val resp = nextQueuedResponse()
        assertNotNull("必须回一条错误应答, 否则客户端只能等到解析超时", resp)
        val message = Message(resp!!.data)
        assertEquals(Rcode.SERVFAIL, message.header.rcode)
        assertEquals("必须恢复客户端原始查询 ID", 0x1234, message.header.id)
        assertEquals(
            "SERVFAIL 必须计入分阶段健康的 DNS 错误段",
            1L,
            StageCounters.snapshot(false, 0).dnsErrors,
        )
        assertEquals(
            "一次损坏应答只留一条归因 (解析失败), 不能再叠 'DNS 应答错误'",
            mapOf("DNS 响应解析失败" to 1L),
            AppMetrics.countsForTest(),
        )
    }

    @Test
    fun `malformed response without a pending query is a silent no-op`() {
        dns.onDnsResponse(7201, malformed)

        assertNull("没有在途查询时不得凭空投递应答", nextQueuedResponse())
        assertTrue(
            "没有在途查询就没有可归因的事件, 一条失败都不该记",
            AppMetrics.countsForTest().isEmpty(),
        )
    }

    // ---- 2. 头部校验 ----

    @Test
    fun `response with a mismatched header id keeps the pending query`() {
        dns.seedPendingQueryForTest(queryId = 7210, qname = "id.example")

        dns.onDnsResponse(7210, response("id.example", id = 7211, answers = listOf(aRecord("id.example"))))

        assertEquals("ID 不符不得取走在途查询", 1, dns.getStats().pendingQueries)
        assertNull("ID 不符不得投递应答", nextQueuedResponse())
    }

    @Test
    fun `message without the QR flag is not treated as a response`() {
        dns.seedPendingQueryForTest(queryId = 7211, qname = "qr.example")

        dns.onDnsResponse(
            7211,
            response("qr.example", id = 7211, qr = false, answers = listOf(aRecord("qr.example"))),
        )

        assertEquals("没有 QR 位的报文不是应答", 1, dns.getStats().pendingQueries)
        assertNull(nextQueuedResponse())
    }

    // ---- 2b. QUESTION 交叉校验 (ID 对得上但问题段不同 = 别人的应答) ----

    @Test
    fun `response with a mismatched question is dropped without consuming the pending query`() {
        val ip = "203.0.113.30"
        dns.seedPendingQueryForTest(queryId = 7260, qname = "victim.example")

        dns.onDnsResponse(
            7260,
            response("attacker.example", id = 7260, answers = listOf(aRecord("attacker.example", ip))),
        )

        assertEquals(
            "QUESTION 不匹配不得取走在途查询 (交给 30s 超时清理)",
            1,
            dns.getStats().pendingQueries,
        )
        assertNull("QUESTION 不匹配不得投递应答", nextQueuedResponse())
        assertTrue("QUESTION 不匹配不得写缓存", dns.dnsCache.isEmpty())
        assertNull("别人的应答 IP 不得映射到受害域名", dns.lookupDomain(ip))
    }

    @Test
    fun `response question with a different type is dropped`() {
        val addressText = "2001:db8::61"
        val address = InetAddress.getByName(addressText)
        dns.seedPendingQueryForTest(queryId = 7261, qname = "type.example", qtype = Type.A)

        dns.onDnsResponse(
            7261,
            response(
                "type.example",
                qtype = Type.AAAA,
                id = 7261,
                answers = listOf(aaaaRecord("type.example", address)),
            ),
        )

        assertEquals("QTYPE 不匹配不得取走在途查询", 1, dns.getStats().pendingQueries)
        assertNull(nextQueuedResponse())
        assertTrue(dns.dnsCache.isEmpty())
        assertNull(dns.lookupDomain(addressText))
    }

    @Test
    fun `response without a question section is dropped (missing must not pass)`() {
        dns.seedPendingQueryForTest(queryId = 7262, qname = "noq.example")

        dns.onDnsResponse(
            7262,
            response("noq.example", id = 7262, includeQuestion = false, answers = listOf(aRecord("noq.example"))),
        )

        assertEquals(
            "缺 QUESTION 也必须丢弃并保留在途查询 (否则伪造报文可借缺失字段放行)",
            1,
            dns.getStats().pendingQueries,
        )
        assertNull(nextQueuedResponse())
        assertTrue(dns.dnsCache.isEmpty())
    }

    @Test
    fun `question matching is case insensitive and still resolves`() {
        val ip = "203.0.113.31"
        dns.seedPendingQueryForTest(queryId = 7263, qname = "case.example")

        dns.onDnsResponse(
            7263,
            response("CASE.Example", id = 7263, answers = listOf(aRecord("CASE.Example", ip))),
        )

        assertEquals("大小写不同的同一问题必须匹配", 0, dns.getStats().pendingQueries)
        assertNotNull(nextQueuedResponse())
        assertEquals("缓存键用 pending 的原始名字", setOf("d|case.example.${Type.A}"), dns.dnsCache.keys)
        assertEquals("case.example", dns.lookupDomain(ip))
    }

    // ---- 3. 成功应答 (A / AAAA / 非地址类型) ----

    @Test
    fun `valid A response is cached under the direct tag and mapped back`() {
        val ip = "203.0.113.10"
        dns.seedPendingQueryForTest(queryId = 7220, qname = "a.example", qtype = Type.A)

        dns.onDnsResponse(7220, response("a.example", id = 7220, answers = listOf(aRecord("a.example", ip))))

        assertEquals(0, dns.getStats().pendingQueries)
        val resp = nextQueuedResponse()
        assertNotNull(resp)
        assertEquals(
            ip,
            Message(resp!!.data)
                .getSection(Section.ANSWER)
                .filterIsInstance<ARecord>()
                .single()
                .address.hostAddress,
        )
        assertEquals(
            "真实应答只写直连标签 (写侧固定 d), 不得混入隧道标签",
            setOf("d|a.example.${Type.A}"),
            dns.dnsCache.keys,
        )
        assertEquals("真实 IP → 域名映射供 CONNECT/日志反查", "a.example", dns.lookupDomain(ip))
    }

    @Test
    fun `valid AAAA response follows the same direct-tag path`() {
        val address = InetAddress.getByName("2001:db8::60")
        dns.seedPendingQueryForTest(queryId = 7230, qname = "v6.example", qtype = Type.AAAA)

        dns.onDnsResponse(
            7230,
            response("v6.example", qtype = Type.AAAA, id = 7230, answers = listOf(aaaaRecord("v6.example", address))),
        )

        assertEquals(setOf("d|v6.example.${Type.AAAA}"), dns.dnsCache.keys)
        assertEquals("IPv6 路径同样建立真实 IP 映射", "v6.example", dns.lookupDomain(requireNotNull(address.hostAddress)))
    }

    @Test
    fun `TXT response is cached under the direct tag too`() {
        dns.seedPendingQueryForTest(queryId = 7240, qname = "txt.example", qtype = Type.TXT)

        dns.onDnsResponse(
            7240,
            response("txt.example", qtype = Type.TXT, id = 7240, answers = listOf(txtRecord("txt.example"))),
        )

        assertEquals(
            "非 A/AAAA 的应答同样固定直连标签 (读取侧 cachePolicyTag 也恒为 d)",
            setOf("d|txt.example.${Type.TXT}"),
            dns.dnsCache.keys,
        )
    }

    // ---- 4. 重复投递 ----

    @Test
    fun `delivering the same response twice enqueues it once`() {
        val resolvedBefore = dns.getStats().queriesResolved
        dns.seedPendingQueryForTest(queryId = 7250, qname = "dup.example")
        val wire = response("dup.example", id = 7250, answers = listOf(aRecord("dup.example", "203.0.113.20")))

        dns.onDnsResponse(7250, wire)
        dns.onDnsResponse(7250, wire)

        assertEquals(
            "第二次必须因在途查询已被消费而丢弃",
            resolvedBefore + 1,
            dns.getStats().queriesResolved,
        )
        assertNotNull(nextQueuedResponse())
        assertNull("同一条应答不得重复入队", nextQueuedResponse())
    }

    // ---- 5. offer 侧跨会话闸门 (take 之后才 reset 的窗口) ----

    /**
     * takePendingQueryOrNull 通过之后 resetSessionState 才跑: 旧 pending 组出的错误应答
     * 不得进入新会话的队列 (reset 的排空发生在它入队之前)。
     */
    @Test
    fun `error response for a pending query taken before a session reset is rejected`() {
        dns.seedPendingQueryForTest(queryId = 7270, qname = "error-race.example")
        val pending = dns.takePendingQueryOrNull(7270)
        assertNotNull("前置: 在途查询必须取得到", pending)
        val staleBefore = dns.staleDnsResponsesForTest()
        val droppedBefore = dns.droppedDnsResponsesForTest()

        dns.resetSessionState() // 取走之后才切换会话
        dns.sendErrorResponse(pending!!, Rcode.SERVFAIL)

        assertEquals("旧应答必须被拒绝", staleBefore + 1, dns.staleDnsResponsesForTest())
        assertEquals("不得混入队列满丢弃", droppedBefore, dns.droppedDnsResponsesForTest())
        assertNull("新会话队列里不得出现旧应答", nextQueuedResponse())
    }

    /** 同一窗口的成功应答: DnsResponse 带的是 pending 的代际, offer 必须拒绝。 */
    @Test
    fun `response stamped with a pre-reset generation is rejected at offer`() {
        dns.seedPendingQueryForTest(queryId = 7271, qname = "ok-race.example")
        val pending = dns.takePendingQueryOrNull(7271)!!
        val staleBefore = dns.staleDnsResponsesForTest()

        dns.resetSessionState()

        val accepted =
            dns.offerDnsResponseForTest(
                DnsInterceptor.DnsResponse(
                    srcIp = pending.dstIp ?: InetAddress.getByName("8.8.8.8"),
                    dstIp = pending.srcIp,
                    dstPort = pending.srcPort,
                    data = ByteArray(0),
                    generation = pending.generation,
                ),
            )

        assertFalse("旧代际的成功应答不得入队", accepted)
        assertEquals(staleBefore + 1, dns.staleDnsResponsesForTest())
        assertNull(nextQueuedResponse())
    }

    /**
     * 应答在 reset **之后**才构造, 代际只能来自旧 pending (不是构造时的当前值):
     * 入队与投递闸门两处都必须拒绝。
     *
     * 这是"删除默认参数"要防的形态: `DnsResponse(generation = dnsSessionGeneration.get())`
     * 会让这条旧查询的应答带上新会话代际, 于是 offer/acceptForDelivery 都认为它新鲜,
     * 最终写到新 TUN (旧客户端的 5-tuple, 端口复用时甚至答错查询)。
     */
    @Test
    fun `a response built after a reset from an old pending query is rejected at offer and delivery`() {
        dns.seedPendingQueryForTest(queryId = 7290, qname = "late-old.example")
        val pending = dns.takePendingQueryOrNull(7290)!!
        val staleBefore = dns.staleDnsResponsesForTest()

        dns.resetSessionState() // 旧查询已在手里, 会话已切换

        val late =
            DnsInterceptor.DnsResponse(
                srcIp = pending.dstIp ?: InetAddress.getByName("8.8.8.8"),
                dstIp = pending.srcIp,
                dstPort = pending.srcPort,
                data = ByteArray(0),
                generation = pending.generation,
            )
        assertEquals("构造必须原样保留传入的代际 (不得改写成当前值)", pending.generation, late.generation)

        assertFalse("旧查询的应答不得入队", dns.offerDnsResponseForTest(late))
        assertEquals(staleBefore + 1, dns.staleDnsResponsesForTest())
        assertFalse("已取到手上的旧应答也不得写 TUN", dns.acceptForDelivery(late))
        assertEquals("投递闸门拒绝沿用同一个 stale 计数", staleBefore + 2, dns.staleDnsResponsesForTest())
        assertNull(nextQueuedResponse())
    }

    /**
     * 结构守卫: `DnsResponse` 不得有带默认值的构造参数。
     *
     * 语义上"默认 = 构造时读当前代际", 只要有人把默认参数加回来, 上面的行为用例就会被
     * 悄悄绕过 (旧查询的应答自动变新鲜)。Kotlin 给带默认值的构造器生成一个合成的
     * mask 构造器 (`<init>(..., int, DefaultConstructorMarker)`), 用 Java 反射即可确定性地
     * 断言它不存在; 不需要 kotlin-reflect。
     */
    @Test
    fun `DnsResponse exposes no constructor that can silently capture the current generation`() {
        val constructors = DnsInterceptor.DnsResponse::class.java.declaredConstructors

        assertTrue(
            "出现合成构造器 = 某个参数有默认值 (代际可被静默捕获): " +
                constructors.joinToString { "params=${it.parameterCount} synthetic=${it.isSynthetic}" },
            constructors.none { it.isSynthetic },
        )
        val primary = constructors.single()
        assertEquals(
            "全部字段都必须显式传入 (srcIp/dstIp/dstPort/data/generation)",
            5,
            primary.parameterCount,
        )
    }

    /** 正常应答照常投递, 且绝不累加陈旧计数 (两个计数器互不串)。 */
    @Test
    fun `normal resolver path never touches the stale counter`() {
        val staleBefore = dns.staleDnsResponsesForTest()
        dns.seedPendingQueryForTest(queryId = 7272, qname = "normal.example")

        dns.onDnsResponse(7272, response("normal.example", id = 7272, answers = listOf(aRecord("normal.example"))))

        assertNotNull("前置: 正常应答必须投递", nextQueuedResponse())
        assertEquals("正常路径不得累计陈旧计数", staleBefore, dns.staleDnsResponsesForTest())
    }

    // ---- 6. 提交换阶段: take 之后 reset 依然不得写缓存/映射/入队 ----

    /**
     * take 已通过代际校验, 但提交前会话切换: [commitDnsResponse] 在 sessionLock 内复查,
     * 既不能写 dnsCache / realIpToDomain, 也不能入队 (旧实现会先写再被 offer 拒绝)。
     */
    @Test
    fun `reset between take and commit leaves cache mapping and queue untouched`() {
        val ip = "203.0.113.40"
        val droppedBefore = dns.droppedDnsResponsesForTest()
        dns.seedPendingQueryForTest(queryId = 7280, qname = "commit-race.example")
        val pending = dns.takePendingQueryOrNull(7280)
        assertNotNull("前置: 在途查询必须取得到", pending)
        val staleBefore = dns.staleDnsResponsesForTest()

        dns.resetSessionState() // take 之后才切换会话

        val message =
            Message(
                response("commit-race.example", id = 7280, answers = listOf(aRecord("commit-race.example", ip))),
            )
        val committed = dns.commitDnsResponse(pending!!, message, message.getSection(Section.ANSWER))

        assertFalse("旧会话的应答不得提交", committed)
        assertTrue("不得写 DNS 缓存", dns.dnsCache.isEmpty())
        assertNull("不得建立真实 IP 映射", dns.lookupDomain(ip))
        assertNull("不得入队", nextQueuedResponse())
        assertEquals("跨会话拒绝沿用同一个 stale 计数", staleBefore + 1, dns.staleDnsResponsesForTest())
        assertEquals("不得混入队列满丢弃", droppedBefore, dns.droppedDnsResponsesForTest())
    }

    /** 当前代际的提交照常写缓存/真实 IP 映射并入队, 且不累计陈旧计数。 */
    @Test
    fun `commit on the current generation writes cache mapping and queue`() {
        val ip = "203.0.113.41"
        dns.seedPendingQueryForTest(queryId = 7281, qname = "commit-ok.example")
        val pending = dns.takePendingQueryOrNull(7281)!!
        val staleBefore = dns.staleDnsResponsesForTest()

        val message =
            Message(
                response("commit-ok.example", id = 7281, answers = listOf(aRecord("commit-ok.example", ip))),
            )
        assertTrue(dns.commitDnsResponse(pending, message, message.getSection(Section.ANSWER)))

        assertEquals(setOf("d|commit-ok.example.${Type.A}"), dns.dnsCache.keys)
        assertEquals("commit-ok.example", dns.lookupDomain(ip))
        assertNotNull("正常提交必须入队", nextQueuedResponse())
        assertEquals("正常路径不得累计陈旧计数", staleBefore, dns.staleDnsResponsesForTest())
    }

    /**
     * 锁外准备的报文必须与旧实现逐字节一致: 恢复客户端原始查询 ID, 序列化结果不变。
     *
     * 期望值用同一份上行字节走同样的 parse→setID→toWire 得到 (只依赖 dnsjava 的确定性,
     * 不假设它重新压缩后与原始字节相同)。
     */
    @Test
    fun `commit restores the original query id and keeps the wire bytes identical`() {
        val ip = "203.0.113.42"
        dns.seedPendingQueryForTest(queryId = 7282, qname = "wire.example")
        val pending = dns.takePendingQueryOrNull(7282)!!
        val upstream = response("wire.example", id = 7282, answers = listOf(aRecord("wire.example", ip)))
        val expected = Message(upstream).apply { header.setID(0x1234) }.toWire()
        // 探测序列化时的锁持有情况: toWire 只碰本地报文, 必须在 sessionLock 之外完成
        val lockHeld = booleanArrayOf(true)
        val message =
            object : Message(upstream) {
                override fun toWire(): ByteArray {
                    lockHeld[0] = Thread.holdsLock(dns.sessionLock)
                    return super.toWire()
                }
            }

        assertTrue(dns.commitDnsResponse(pending, message, message.getSection(Section.ANSWER)))

        val resp = nextQueuedResponse()
        assertNotNull("正常提交必须入队", resp)
        assertFalse("序列化必须在 sessionLock 外完成 (否则拉长 reset 要等的临界区)", lockHeld[0])
        assertEquals("必须恢复客户端原始查询 ID", 0x1234, Message(resp!!.data).header.id)
        assertArrayEquals("除 ID 外序列化必须逐字节一致", expected, resp.data)
    }

    /**
     * 队列满不是跨会话: [commitDnsResponse] 的旧契约照样返回 true (调用方据此累计已解析),
     * 缓存/映射照写, 只计一次 dropped, 绝不混入 stale。
     */
    @Test
    fun `queue full during commit keeps the session-matched return and counts one drop`() {
        val ip = "203.0.113.43"
        dns.seedPendingQueryForTest(queryId = 7283, qname = "commit-full.example")
        val pending = dns.takePendingQueryOrNull(7283)!!
        fillPendingResponses()
        val droppedBefore = dns.droppedDnsResponsesForTest()
        val staleBefore = dns.staleDnsResponsesForTest()
        val message =
            Message(
                response(
                    "commit-full.example",
                    id = 7283,
                    answers = listOf(aRecord("commit-full.example", ip)),
                ),
            )

        val committed = dns.commitDnsResponse(pending, message, message.getSection(Section.ANSWER))

        assertTrue("队列满不属于跨会话: 旧契约仍返回 true", committed)
        assertEquals("队列满仍必须写缓存", setOf("d|commit-full.example.${Type.A}"), dns.dnsCache.keys)
        assertEquals("队列满仍必须写映射", "commit-full.example", dns.lookupDomain(ip))
        assertEquals("满队列丢弃必须恰好 +1", droppedBefore + 1, dns.droppedDnsResponsesForTest())
        assertEquals("队列满绝不算跨会话", staleBefore, dns.staleDnsResponsesForTest())
        dns.clearPendingResponses()
    }

    /** 队列满时 onDnsResponse 仍算"已解析" (旧口径): 只有跨会话才不累计。 */
    @Test
    fun `onDnsResponse still counts a resolved query when the queue is full`() {
        dns.seedPendingQueryForTest(queryId = 7284, qname = "full-path.example")
        fillPendingResponses()
        val droppedBefore = dns.droppedDnsResponsesForTest()
        val resolvedBefore = dns.getStats().queriesResolved

        dns.onDnsResponse(
            7284,
            response(
                "full-path.example",
                id = 7284,
                answers = listOf(aRecord("full-path.example", "203.0.113.44")),
            ),
        )

        assertEquals("在途查询已被消费", 0, dns.getStats().pendingQueries)
        assertEquals("队列满不影响已解析计数 (旧口径)", resolvedBefore + 1, dns.getStats().queriesResolved)
        assertEquals("满队列丢弃必须恰好 +1", droppedBefore + 1, dns.droppedDnsResponsesForTest())
        dns.clearPendingResponses()
    }

    // ---- 7. 代际原子的提交: 计算之后、提交之前 reset 不得留下缓存/映射 ----

    /**
     * 假 IP 路径 ([DnsInterceptor.handleRemoteDnsFakery]):
     * 入口捕获代际, 提交前会话切换 → 整段拒绝。
     *
     * 旧实现先写 domainToIp/ipToDomain 与 dnsCache, 再 offer: 应答会被 offer 拒绝, 但那次
     * 写入已经落进新会话 (reset 清过缓存, 这份写入却是 reset 之后的)。
     */
    @Test
    fun `fake ip commit after a session reset writes no cache no mapping and no queue`() {
        dns.resetAllFakeIpsForTest()
        val staleBefore = dns.staleDnsResponsesForTest()
        val resolvedBefore = dns.getStats().queriesResolved
        val question = Record.newRecord(DnsInterceptor.absoluteName("fake-race.example"), Type.A, DClass.IN, 0)
        val generation = dns.sessionGenerationForTest()

        dns.resetSessionState() // 计算之后、提交之前切换会话

        val handled =
            dns.handleRemoteDnsFakery(
                question = question,
                originalQueryId = 0x4242,
                srcIp = clientIp,
                dstIp = serverIp,
                srcPort = 40000,
                generation = generation,
            )

        assertTrue("会话切换是常态: 按已拦截处理, 不记包错误", handled)
        assertTrue("不得写 DNS 缓存", dns.dnsCache.isEmpty())
        assertEquals("不得写域名→假 IP 映射", 0, dns.domainToIp.size)
        assertEquals("不得写假 IP→域名映射", 0, dns.ipToDomain.size)
        assertNull("不得入队", nextQueuedResponse())
        assertEquals("跨会话拒绝只记一次陈旧", staleBefore + 1, dns.staleDnsResponsesForTest())
        assertEquals("什么都没解析, 不得累计已解析", resolvedBefore, dns.getStats().queriesResolved)
    }

    /** 假 IP 路径的正常提交: 缓存/映射各写一次, 应答恰好入队一次。 */
    @Test
    fun `fake ip commit on the current generation writes cache mapping and queue once`() {
        dns.resetAllFakeIpsForTest()
        val staleBefore = dns.staleDnsResponsesForTest()
        val question = Record.newRecord(DnsInterceptor.absoluteName("fake-ok.example"), Type.A, DClass.IN, 0)

        val handled =
            dns.handleRemoteDnsFakery(
                question = question,
                originalQueryId = 0x4243,
                srcIp = clientIp,
                dstIp = serverIp,
                srcPort = 40001,
                generation = dns.sessionGenerationForTest(),
            )

        assertTrue(handled)
        val resp = nextQueuedResponse()
        assertNotNull("正常路径必须入队", resp)
        val answer = Message(resp!!.data).getSection(Section.ANSWER).filterIsInstance<ARecord>().single()
        assertEquals("198.18.0.1", answer.address.hostAddress)
        assertEquals("fake-ok.example", dns.lookupDomain("198.18.0.1"))
        assertEquals(setOf("t|fake-ok.example.${Type.A}"), dns.dnsCache.keys)
        assertNull("只能入队一次", nextQueuedResponse())
        assertEquals("正常路径不得累计陈旧计数", staleBefore, dns.staleDnsResponsesForTest())
    }

    /**
     * 缓存命中路径 ([DnsInterceptor.commitCachedDnsResponse]): 重建映射与入队同处一个临界区。
     * 代际是**读取缓存条目时**捕获的, 中途 reset 则映射不得重建、应答不得入队。
     */
    @Test
    fun `cached response commit after a session reset writes no mapping and no queue`() {
        dns.resetAllFakeIpsForTest()
        val staleBefore = dns.staleDnsResponsesForTest()
        val question = Record.newRecord(DnsInterceptor.absoluteName("cached-race.example"), Type.A, DClass.IN, 0)
        val fakeIp = "198.18.0.77"
        val cached =
            DnsInterceptor.CacheEntry(
                records = listOf(ARecord(question.name, DClass.IN, 300, InetAddress.getByName(fakeIp))),
                expireAt = System.currentTimeMillis() + 30_000,
            )
        val generation = dns.sessionGenerationForTest()
        val response =
            DnsInterceptor.DnsResponse(
                srcIp = serverIp,
                dstIp = clientIp,
                dstPort = 40002,
                data = ByteArray(0),
                generation = generation,
            )

        dns.resetSessionState()

        val committed = dns.commitCachedDnsResponse(question, cached, dns.dnsCacheKey(question.name, Type.A), response)

        assertFalse(committed)
        assertTrue("不得写 DNS 缓存", dns.dnsCache.isEmpty())
        assertNull("不得重建假 IP 映射", dns.lookupDomain(fakeIp))
        assertEquals("不得写域名→假 IP 映射", 0, dns.domainToIp.size)
        assertNull("不得入队", nextQueuedResponse())
        assertEquals(staleBefore + 1, dns.staleDnsResponsesForTest())
    }

    /** 缓存命中路径的正常提交: 重建映射并入队一次, 不累计陈旧计数。 */
    @Test
    fun `cached response commit on the current generation rebuilds mapping and enqueues once`() {
        dns.resetAllFakeIpsForTest()
        val staleBefore = dns.staleDnsResponsesForTest()
        val question = Record.newRecord(DnsInterceptor.absoluteName("cached-ok.example"), Type.A, DClass.IN, 0)
        val fakeIp = "198.18.0.78"
        val dnsKey = dns.dnsCacheKey(question.name, Type.A)
        val cached =
            DnsInterceptor.CacheEntry(
                records = listOf(ARecord(question.name, DClass.IN, 300, InetAddress.getByName(fakeIp))),
                expireAt = System.currentTimeMillis() + 30_000,
            )
        val response =
            DnsInterceptor.DnsResponse(
                srcIp = serverIp,
                dstIp = clientIp,
                dstPort = 40003,
                data = ByteArray(0),
                generation = dns.sessionGenerationForTest(),
            )

        assertTrue(dns.commitCachedDnsResponse(question, cached, dnsKey, response))

        assertEquals("cached-ok.example", dns.lookupDomain(fakeIp))
        assertEquals(fakeIp, dns.domainToIp.get(dnsKey))
        assertNotNull("正常提交必须入队", nextQueuedResponse())
        assertNull("只能入队一次", nextQueuedResponse())
        assertEquals("正常路径不得累计陈旧计数", staleBefore, dns.staleDnsResponsesForTest())
    }

    /** 队列满时原子提交的语义不变: 缓存/映射照写, 只计一次 dropped, 不混入 stale。 */
    @Test
    fun `queue full during an atomic fake ip commit still writes and counts one drop`() {
        dns.resetAllFakeIpsForTest()
        val filler =
            DnsInterceptor.DnsResponse(
                srcIp = serverIp,
                dstIp = clientIp,
                dstPort = 1,
                data = ByteArray(0),
                generation = dns.sessionGenerationForTest(),
            )
        while (dns.offerDnsResponseForTest(filler)) {
            // 填满有界队列 (容量固定, 循环必然结束); 最后一次失败本身也会计一次 dropped,
            // 所以基线必须在填满之后取。
        }
        val droppedBefore = dns.droppedDnsResponsesForTest()
        val staleBefore = dns.staleDnsResponsesForTest()
        val resolvedBefore = dns.getStats().queriesResolved
        val question = Record.newRecord(DnsInterceptor.absoluteName("full.example"), Type.A, DClass.IN, 0)

        val handled =
            dns.handleRemoteDnsFakery(question, 0x4244, clientIp, serverIp, 40004, dns.sessionGenerationForTest())

        assertTrue("队列满不改变调用方成功语义 (与旧实现一致)", handled)
        assertEquals("队列满仍必须写缓存", setOf("t|full.example.${Type.A}"), dns.dnsCache.keys)
        assertEquals("队列满仍必须写映射", "full.example", dns.lookupDomain("198.18.0.1"))
        assertEquals("满队列丢弃必须恰好 +1", droppedBefore + 1, dns.droppedDnsResponsesForTest())
        assertEquals("队列满绝不算跨会话", staleBefore, dns.staleDnsResponsesForTest())
        assertEquals("已解析计数照旧", resolvedBefore + 1, dns.getStats().queriesResolved)
        dns.clearPendingResponses()
    }

    // ---- helpers ----

    private val clientIp: InetAddress = InetAddress.getByName("10.0.0.2")

    private val serverIp: InetAddress = InetAddress.getByName("8.8.8.8")

    /** 非阻塞取一条待投递应答 (onDnsResponse 不是挂起函数, 无需 runTest)。 */
    private fun nextQueuedResponse(): DnsInterceptor.DnsResponse? = dns.pendingResponses.tryReceive().getOrNull()

    /**
     * 填满有界应答队列。最后一次失败的 offer 本身也会计一次 dropped,
     * 所以 dropped 基线必须在调用之后取。容量固定, 循环必然结束。
     */
    private fun fillPendingResponses() {
        val filler =
            DnsInterceptor.DnsResponse(
                srcIp = serverIp,
                dstIp = clientIp,
                dstPort = 1,
                data = ByteArray(0),
                generation = dns.sessionGenerationForTest(),
            )
        while (dns.offerDnsResponseForTest(filler)) {
            // 填到拒绝为止
        }
    }

    private fun aRecord(
        qname: String,
        ip: String = "203.0.113.1",
    ): Record = ARecord(Name.fromString("$qname."), DClass.IN, 300, InetAddress.getByName(ip))

    private fun aaaaRecord(
        qname: String,
        address: InetAddress,
    ): Record = AAAARecord(Name.fromString("$qname."), DClass.IN, 300, address)

    private fun txtRecord(qname: String): Record = TXTRecord(Name.fromString("$qname."), DClass.IN, 300, "hello=dns")

    /**
     * 用 dnsjava 组一个应答报文 (rcode 恒为 NOERROR); [qr] = false 时是"长得像应答的查询",
     * [includeQuestion] = false 时没有 QUESTION 段 (钉住"缺失即丢弃")。
     */
    @Suppress("LongParameterList") // 测试报文构造器: 每个参数控制一个 DNS 字段
    private fun response(
        qname: String,
        id: Int,
        qtype: Int = Type.A,
        answers: List<Record> = emptyList(),
        qr: Boolean = true,
        includeQuestion: Boolean = true,
    ): ByteArray {
        val message = Message()
        message.header.id = id
        if (qr) message.header.setFlag(Flags.QR.toInt())
        if (includeQuestion) {
            message.addRecord(Record.newRecord(Name.fromString("$qname."), qtype, DClass.IN, 0), Section.QUESTION)
        }
        answers.forEach { message.addRecord(it, Section.ANSWER) }
        return message.toWire()
    }

    private val malformed = byteArrayOf(0x12, 0x34, 0x01) // 3 字节连 DNS 头都不够 → WireParseException
}
