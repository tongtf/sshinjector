package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import org.junit.After
import org.junit.Assert.assertEquals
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
        assertEquals("IPv6 路径同样建立真实 IP 映射", "v6.example", dns.lookupDomain(address.hostAddress))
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

    // ---- helpers ----

    /** 非阻塞取一条待投递应答 (onDnsResponse 不是挂起函数, 无需 runTest)。 */
    private fun nextQueuedResponse(): DnsInterceptor.DnsResponse? = dns.pendingResponses.tryReceive().getOrNull()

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
