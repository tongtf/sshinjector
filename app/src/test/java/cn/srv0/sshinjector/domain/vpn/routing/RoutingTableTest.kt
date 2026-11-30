package cn.srv0.sshinjector.domain.vpn.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * 规则解析 + 匹配语义 (设计 §6.2 / §6.3 / 附录 A)。
 *
 * 这些用例锁的都是"配了却没反应"或"静默丢用户配置"的形态 —— 无 adb 现场最难归因的一类:
 * 规则在 UI 里看得见, 数据面却因为一行语法/顺序/大小写问题完全没生效。
 */
class RoutingTableTest {
    private val v4 = InetAddress.getByName("93.184.216.34")
    private val v6 = InetAddress.getByName("2001:db8::1")

    private fun table(
        text: String,
        exits: Set<String> = setOf("hk", "jp"),
    ): RoutingTable = RoutingTable.fromText(text, exits)

    private fun target(
        pkg: String? = null,
        domain: String? = null,
        ip: InetAddress = v4,
        port: Int = 443,
    ) = RouteTarget(pkg = pkg, domain = domain, ip = ip, port = port)

    @Test
    fun `app rule requires a resolved package name`() {
        val t = table("app:com.example.bank -> jp")

        assertEquals("jp", t.select(target(pkg = "com.example.bank")))
        assertNull("拿不到包名时 app 规则必须跳过 (绝不回退直连)", t.select(target(pkg = null)))
        assertNull(t.select(target(pkg = "com.example.other")))
    }

    @Test
    fun `app rule with port only matches that port`() {
        val t = table("app:com.example.video:443 -> hk")

        assertEquals("hk", t.select(target(pkg = "com.example.video", port = 443)))
        assertNull(t.select(target(pkg = "com.example.video", port = 80)))
    }

    @Test
    fun `domain rule matches apex and subdomains`() {
        val t = table("example.com -> hk")

        assertEquals("hk", t.select(target(domain = "example.com")))
        assertEquals("hk", t.select(target(domain = "a.b.example.com")))
        assertEquals("hk", t.select(target(domain = "EXAMPLE.com")))
        assertNull("后缀必须按标签边界, 不能是裸 endsWith", t.select(target(domain = "notexample.com")))
    }

    @Test
    fun `wildcard prefix is equivalent to the bare suffix`() {
        val t = table("*.googlevideo.com -> hk")

        assertEquals("hk", t.select(target(domain = "r1.googlevideo.com")))
        assertEquals("hk", t.select(target(domain = "googlevideo.com")))
    }

    @Test
    fun `domain rule is skipped when the domain is unknown`() {
        val t = table("example.com -> hk\ndefault -> jp")

        assertEquals("jp", t.select(target(domain = null)))
    }

    @Test
    fun `domain rule honours the port`() {
        val t = table("example.co.jp:443 -> jp")

        assertEquals("jp", t.select(target(domain = "example.co.jp", port = 443)))
        assertNull(t.select(target(domain = "example.co.jp", port = 80)))
    }

    @Test
    fun `cidr rules match by family and never cross families`() {
        val t = table("203.0.113.0/24 -> hk\n[2001:db8::]/32 -> jp")

        assertEquals("hk", t.select(target(ip = InetAddress.getByName("203.0.113.7"))))
        assertNull(t.select(target(ip = InetAddress.getByName("203.0.114.7"))))
        assertEquals("jp", t.select(target(ip = v6)))
        assertNull(
            "IPv4 规则不得命中 IPv6 目标 (跨族)",
            t.select(target(ip = InetAddress.getByName("2001:db9::1"))),
        )
        // 首字节 cb 00 71 07 == 203.0.113.7: 只按字节前缀比、不查地址族时这条会被 IPv4 规则误命中
        assertNull(
            "IPv6 目标的首 4 字节等于 203.0.113.7 时也不得命中 IPv4 规则",
            t.select(target(ip = InetAddress.getByName("cb00:7107::"))),
        )
    }

    @Test
    fun `exact ip is a 32 or 128 bit route`() {
        val t = table("198.51.100.7 -> hk\n[2001:db8::1] -> jp")

        assertEquals("hk", t.select(target(ip = InetAddress.getByName("198.51.100.7"))))
        assertNull(t.select(target(ip = InetAddress.getByName("198.51.100.8"))))
        assertEquals("jp", t.select(target(ip = v6)))
    }

    @Test
    fun `ipv4 with port is accepted`() {
        val t = table("198.51.100.7:8443 -> hk")

        assertEquals("hk", t.select(target(ip = InetAddress.getByName("198.51.100.7"), port = 8443)))
        assertNull(t.select(target(ip = InetAddress.getByName("198.51.100.7"), port = 443)))
    }

    @Test
    fun `first matching rule wins in file order`() {
        val t =
            table(
                """
                app:com.example.bank -> jp
                example.com -> hk
                """.trimIndent(),
            )

        // 应用规则写在前面 → 同一个目标同时命中两条时 app 优先
        assertEquals("jp", t.select(target(pkg = "com.example.bank", domain = "example.com")))
        assertEquals("hk", t.select(target(pkg = "com.example.other", domain = "example.com")))
    }

    @Test
    fun `default is returned explicitly and may be a rule target`() {
        val t = table("example.com -> default\ndefault -> hk")

        assertEquals("default", t.select(target(domain = "example.com")))
        assertEquals("hk", t.select(target(domain = "other.com")))
    }

    @Test
    fun `default that is not the last line is dropped`() {
        val parsed = ExitRuleParser.parse("default -> hk\nexample.com -> jp")

        assertEquals(1, parsed.rules.size)
        assertTrue(parsed.rules.single() is ExitRule.Domain)
        assertTrue(parsed.issues.any { it.issue == RuleIssue.DEFAULT_NOT_LAST && it.lineNo == 1 })
    }

    @Test
    fun `unknown exit is kept but skipped until the exit exists`() {
        val t = table("example.com -> jp", exits = setOf("hk"))

        assertNull("出口不存在 → 这一行暂时等于不存在", t.select(target(domain = "example.com")))
        assertEquals(1, t.unresolvedRules.size)

        val resolved = t.withKnownExits(setOf("hk", "jp"))
        assertEquals("jp", resolved.select(target(domain = "example.com")))
        assertTrue(resolved.unresolvedRules.isEmpty())
    }

    @Test
    fun `duplicate target keeps the first occurrence`() {
        val parsed = ExitRuleParser.parse("example.com -> hk\nexample.com -> jp")

        assertEquals(1, parsed.rules.size)
        assertEquals("hk", parsed.rules.single().exitId)
        assertTrue(parsed.issues.any { it.issue == RuleIssue.DUPLICATE_TARGET && it.lineNo == 2 })
    }

    @Test
    fun `syntax errors drop only their own line`() {
        val parsed =
            ExitRuleParser.parse(
                """
                app:com -> hk
                example.com:0 -> hk
                203.0.113.0/99 -> hk
                example.com -> jp
                """.trimIndent(),
            )

        assertEquals(1, parsed.rules.size)
        assertEquals("example.com", (parsed.rules.single() as ExitRule.Domain).suffix)
        assertTrue(parsed.issues.any { it.issue == RuleIssue.INVALID_PACKAGE })
        assertTrue(parsed.issues.any { it.issue == RuleIssue.INVALID_PORT })
        assertTrue(parsed.issues.any { it.issue == RuleIssue.INVALID_CIDR })
    }

    @Test
    fun `catch all routes are rejected in favour of default`() {
        val parsed = ExitRuleParser.parse("0.0.0.0/0 -> hk\n::/0 -> jp")

        assertTrue(parsed.rules.isEmpty())
        assertEquals(2, parsed.issues.count { it.issue == RuleIssue.DEFAULT_ROUTE_REJECTED })
    }

    @Test
    fun `unspecified addresses are rejected instead of silently never matching`() {
        // 0.0.0.0 / :: 是"未指定地址": 规则编辑器的占位目标会误命中, 生产永不命中
        val parsed = ExitRuleParser.parse("0.0.0.0 -> hk\n:: -> jp\n0.0.0.0:443 -> hk")

        assertTrue(parsed.rules.isEmpty())
        assertEquals(3, parsed.issues.count { it.issue == RuleIssue.INVALID_TARGET })
    }

    @Test
    fun `invalid exit names are syntax errors but unknown ones are not`() {
        val parsed = ExitRuleParser.parse("example.com -> HK 1\nexample.com -> jp")

        assertEquals(1, parsed.rules.size)
        assertEquals("jp", parsed.rules.single().exitId)
        assertTrue(parsed.issues.any { it.issue == RuleIssue.INVALID_EXIT })
    }

    @Test
    fun `comments and blank lines are ignored`() {
        val parsed =
            ExitRuleParser.parse(
                """
                # 应用分流
                app:com.example.app -> jp

                  # 缩进注释
                example.com -> hk   # 行尾注释
                """.trimIndent(),
            )

        assertEquals(2, parsed.rules.size)
        assertTrue(parsed.issues.isEmpty())
    }

    @Test
    fun `more than the line budget refuses the whole document`() {
        val text = (0..ExitRuleParser.MAX_RULES).joinToString("\n") { "h$it.example.com -> hk" }

        val parsed = ExitRuleParser.parse(text)
        assertFalse(parsed.ok)
        assertTrue("超限必须整体拒绝保存, 不能静默截断", parsed.rules.isEmpty())
        assertTrue(parsed.issues.any { it.issue == RuleIssue.TOO_MANY_RULES })
    }

    @Test
    fun `has domain rule ignores ports and app rules`() {
        val t = table("app:com.example.app -> jp\nexample.com:443 -> hk")

        assertTrue("端口限定不影响 D-5 的隧道提升判定", t.hasDomainRule("example.com"))
        assertTrue(t.hasDomainRule("a.example.com"))
        assertFalse(t.hasDomainRule("other.com"))
        assertFalse("app 规则不能提升域名", t.hasDomainRule("com.example.app"))
    }

    @Test
    fun `unresolved domain rule does not promote traffic into the tunnel`() {
        val t = table("example.com -> jp", exits = setOf("hk"))

        assertFalse("出口不存在的规则是惰性的, 不能改变直连/隧道判定", t.hasDomainRule("example.com"))
    }

    @Test
    fun `two defaults keep the last one and drop it when it is not last`() {
        // 逐行 insert 再事后删的旧写法在这里会把**两条都丢**: 第二条按重复删掉, 第一条按非末行删掉
        val parsed = ExitRuleParser.parse("default -> hk\nexample.com -> jp\ndefault -> jp")
        assertEquals(2, parsed.rules.size)
        assertEquals("jp", parsed.rules.last().exitId)
        assertTrue(parsed.rules.last() is ExitRule.Default)

        val notLast = ExitRuleParser.parse("default -> hk\ndefault -> jp\nexample.com -> hk")
        assertTrue(notLast.rules.none { it is ExitRule.Default })
        assertTrue(notLast.issues.any { it.issue == RuleIssue.DEFAULT_NOT_LAST })
    }

    @Test
    fun `domain exit resolves the specific exit for D-5 promotion`() {
        val t = table("example.com -> hk\nexample.co.jp -> jp")

        assertEquals("hk", t.domainExitFor("a.example.com"))
        assertEquals("jp", t.domainExitFor("example.co.jp"))
        assertNull(t.domainExitFor("other.com"))
    }

    @Test
    fun `has app rule decides whether the data plane pays the uid wait`() {
        assertFalse("没有 app 规则时不该等 uid (50ms 只付给能命中的连接)", table("example.com -> hk").hasAppRule)
        assertTrue(table("app:com.example.bank -> jp").hasAppRule)
        assertFalse(
            "引用不存在出口的 app 规则是惰性的, 不该让数据面白等",
            table("app:com.example.bank -> nope", exits = setOf("hk")).hasAppRule,
        )
    }

    @Test
    fun `an all numeric target is not accepted as a domain`() {
        // 用户多打一个点 (1.2.3.4.5) 时旧实现会当成域名规则, 永不命中
        val parsed = ExitRuleParser.parse("1.2.3.4.5 -> hk")

        assertTrue(parsed.rules.isEmpty())
        assertTrue(parsed.issues.any { it.issue == RuleIssue.INVALID_TARGET })
    }

    @Test
    fun `a hostname in a cidr rule is rejected without resolving dns`() {
        // 旧实现把整段交给 CidrRoute.parse → InetAddress.getByName 会**真的解析 example.com**,
        // 于是"用户笔误的一行"变成解析器里的秒级 DNS 阻塞。现在必须是纯语法拒绝。
        val parsed = ExitRuleParser.parse("example.com/24 -> hk")
        assertTrue(parsed.rules.isEmpty())
        assertTrue(parsed.issues.any { it.issue == RuleIssue.INVALID_CIDR })

        assertTrue(ExitRuleParser.parse("203.0.113.0/33 -> hk").issues.any { it.issue == RuleIssue.INVALID_CIDR })
        assertTrue(ExitRuleParser.parse("2001:db8::/129 -> hk").issues.any { it.issue == RuleIssue.INVALID_CIDR })
    }

    @Test
    fun `empty text yields an empty table`() {
        val t = table("")

        assertTrue(t.isEmpty)
        assertNull(t.select(target(domain = "example.com")))
    }
}
