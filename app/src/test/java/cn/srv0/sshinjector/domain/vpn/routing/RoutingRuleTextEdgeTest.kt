package cn.srv0.sshinjector.domain.vpn.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RoutingRuleText] 的边界行为 (B7 测试补强, 与 [RoutingRuleTextTest] 不重复)。
 *
 * 锁定的都是"重构顺手就会改坏"的细节:
 * - 行级改写只动目标行: 注释 / 空行 / 高级行 (IP、CIDR、端口) / 原文换行个数逐字节保留;
 * - 插入位置 = 规范序 (长度降序, 同长按字母, 与 `SimpleRoutingPolicyCodec.toText` 同口径) 上
 *   第一条"应排在其后"的域名规则之前; **既有行永不重排** (乱序旧文本只相对邻居定位);
 * - CRLF 文本: 既有行保留 `\r`, 新插入的行与尾部换行序列同样跟随 `\r\n` 风格
 *   (不混出裸 `\n` 行尾)。
 *
 * `||b^` / `@@||b^` 属于广告名单语法 (`StatsRuleText`, 用例在 `StatsRuleTextTest`);
 * 路由文本里对应的是"只删后缀完全相同的行" (见 domain upsert 用例)。
 */
class RoutingRuleTextEdgeTest {
    @Test
    fun `comments blank lines and advanced rules survive with three trailing newlines`() {
        val text =
            "# ---- 域名 ----\n\n" +
                "203.0.113.0/24 -> hk\n" +
                "[2001:db8::]/32 -> us\n" +
                "10.0.0.5:8443 -> jp\n\n\n"

        assertEquals(
            "# ---- 域名 ----\n\n" +
                "203.0.113.0/24 -> hk\n" +
                "[2001:db8::]/32 -> us\n" +
                "10.0.0.5:8443 -> jp\n" +
                "example.com -> hk\n\n\n",
            RoutingRuleText.upsertDomain(text, "example.com", "hk"),
        )
    }

    @Test
    fun `missing trailing newline is not invented`() {
        val text = "# c\n\nexample.com -> hk"

        val result = RoutingRuleText.upsertDomain(text, "api.example.com", "jp")

        assertEquals("# c\n\napi.example.com -> jp\nexample.com -> hk", result)
        assertFalse("原文没有结尾换行, 改写后也不能新增", result.endsWith("\n"))
    }

    @Test
    fun `CRLF lines keep their slash-r and the inserted line uses CRLF too`() {
        val text = "# note\r\nexample.com -> hk\r\ndefault -> hk\r\n"

        val result = RoutingRuleText.upsertDomain(text, "api.example.com", "jp")

        // 既有行 (含最后的 default) 的 `\r` 原样保留; 新插入的行同样是 `\r\n`。
        assertEquals("# note\r\napi.example.com -> jp\r\nexample.com -> hk\r\ndefault -> hk\r\n", result)
        assertTrue("被保留的末行仍是 CRLF", result.endsWith("default -> hk\r\n"))
        assertFalse("不得出现裸 \\n 行尾", result.split("\n").dropLast(1).any { !it.endsWith("\r") })
    }

    @Test
    fun `CRLF tail is preserved when the inserted rule becomes the last line`() {
        val text = "app:x.y -> hk\r\n"

        // 插入行成为最后一行, 尾部序列仍是原来的 `\r\n` (不是裸 `\n`)。
        assertEquals(
            "app:x.y -> hk\r\napi.example.com -> jp\r\n",
            RoutingRuleText.upsertDomain(text, "api.example.com", "jp"),
        )
    }

    @Test
    fun `domain block stays longest suffix first`() {
        val text = "a.b.example.com -> jp\nb.example.com -> us\nexample.com -> hk\ndefault -> hk"

        assertEquals(
            "a.b.example.com -> jp\nzz.example.com -> hk\nb.example.com -> us\nexample.com -> hk\ndefault -> hk",
            RoutingRuleText.upsertDomain(text, "zz.example.com", "hk"),
        )
    }

    @Test
    fun `equal length domains insert alphabetically like the codec canonical order`() {
        val text = "a.example.com -> hk\nb.example.com -> hk\ndefault -> hk"

        // 与 SimpleRoutingPolicyCodec.toText 同口径: 同长按字母 → c 排在 a/b 之后。
        assertEquals(
            "a.example.com -> hk\nb.example.com -> hk\nc.example.com -> jp\ndefault -> hk",
            RoutingRuleText.upsertDomain(text, "c.example.com", "jp"),
        )
    }

    @Test
    fun `equal length inserts in arbitrary order end up alphabetically sorted`() {
        // 按 b → c → a 的顺序插入, 结果必须是 a/b/c 而不是插入顺序。
        var text = "default -> hk"
        text = RoutingRuleText.upsertDomain(text, "b.example.com", "hk")
        text = RoutingRuleText.upsertDomain(text, "c.example.com", "hk")
        text = RoutingRuleText.upsertDomain(text, "a.example.com", "hk")

        assertEquals(
            "a.example.com -> hk\nb.example.com -> hk\nc.example.com -> hk\ndefault -> hk",
            text,
        )
    }

    @Test
    fun `inserting into an existing equal length group keeps it sorted`() {
        var text = "b.example.com -> hk\nd.example.com -> hk\ndefault -> hk"
        text = RoutingRuleText.upsertDomain(text, "c.example.com", "hk")
        text = RoutingRuleText.upsertDomain(text, "a.example.com", "hk")

        assertEquals(
            "a.example.com -> hk\nb.example.com -> hk\nc.example.com -> hk\nd.example.com -> hk\ndefault -> hk",
            text,
        )
    }

    @Test
    fun `unsorted pre existing group is not rewritten, only positioned against its neighbour`() {
        // 既有行乱序 (d 在 b 前) 时不重排旧行: c 只插在第一条"应排在其后"的旧行 (d) 之前。
        // 这是"行级改写只动目标行"的必然代价: 旧行不被改写, 也就不会被引入新的乱序。
        val text = "d.example.com -> hk\nb.example.com -> hk\ndefault -> hk"

        assertEquals(
            "c.example.com -> jp\nd.example.com -> hk\nb.example.com -> hk\ndefault -> hk",
            RoutingRuleText.upsertDomain(text, "c.example.com", "jp"),
        )
    }

    @Test
    fun `different lengths still order longest suffix first`() {
        val text = "sub.example.com -> us\nexample.com -> hk\ndefault -> hk"

        assertEquals(
            "sub.example.com -> us\nm.example.com -> jp\nexample.com -> hk\ndefault -> hk",
            RoutingRuleText.upsertDomain(text, "m.example.com", "jp"),
        )
    }

    @Test
    fun `default stays last when the new equal length domain sorts after the group`() {
        val text = "a.example.com -> hk\nb.example.com -> hk\ndefault -> hk"

        assertEquals(
            "a.example.com -> hk\nb.example.com -> hk\nz.example.com -> jp\ndefault -> hk",
            RoutingRuleText.upsertDomain(text, "z.example.com", "jp"),
        )
    }

    @Test
    fun `CRLF and trailing newline survive an equal length insert`() {
        val text = "b.example.com -> hk\r\ndefault -> hk\r\n"

        val result = RoutingRuleText.upsertDomain(text, "a.example.com", "jp")

        assertEquals("a.example.com -> jp\r\nb.example.com -> hk\r\ndefault -> hk\r\n", result)
        assertTrue("结尾换行原样保留", result.endsWith("\r\n"))
        assertFalse("不得混出裸 \\n 行尾", result.split("\n").dropLast(1).any { !it.endsWith("\r") })
    }

    @Test
    fun `upserted domain block round trips through the codec unchanged`() {
        val text = "b.example.com -> hk\nexample.com -> hk\ndefault -> hk"

        val result = RoutingRuleText.upsertDomain(text, "a.example.com", "jp")
        val parsed = SimpleRoutingPolicyCodec.parse(result) as SimplePolicyResult.Ok

        // 规范序 (长度降序, 同长按字母) 幂等: 简单模式保存一次不再翻行序。
        assertEquals(result, SimpleRoutingPolicyCodec.toText(parsed.policy))
    }

    @Test
    fun `default stays last even with trailing comments and blank lines`() {
        val text = "example.com -> hk\ndefault -> hk\n# trailing note\n\n"

        assertEquals(
            "example.com -> hk\na.com -> jp\ndefault -> hk\n# trailing note\n\n",
            RoutingRuleText.upsertDomain(text, "a.com", "jp"),
        )
    }

    @Test
    fun `default only text gets the domain before it`() {
        assertEquals(
            "example.com -> jp\ndefault -> hk",
            RoutingRuleText.upsertDomain("default -> hk", "example.com", "jp"),
        )
    }

    @Test
    fun `duplicate suffix variants collapse into one line`() {
        val text = "example.com -> hk\nsub.example.com -> us\nexample.com:443 -> hk"

        val result = RoutingRuleText.upsertDomain(text, "example.com", "jp")

        assertEquals("sub.example.com -> us\nexample.com -> jp", result)
        assertEquals(1, result.lines().count { it.startsWith("example.com") })
    }

    @Test
    fun `upserting the same exit is a byte for byte no-op`() {
        val text = "a.example.com -> us\nexample.com -> hk\ndefault -> hk"

        assertEquals(text, RoutingRuleText.upsertDomain(text, "example.com", "hk"))
    }

    @Test
    fun `domain upsert only rewrites the exact suffix line`() {
        val text =
            "# b.example.com -> hk\n" +
                "@@b.example.com -> hk\n" +
                "sub.b.example.com -> us\n" +
                "b.example.com -> hk\n" +
                "default -> hk"

        val result = RoutingRuleText.upsertDomain(text, "b.example.com", "jp")

        assertEquals(
            "# b.example.com -> hk\n" +
                "@@b.example.com -> hk\n" +
                "sub.b.example.com -> us\n" +
                "b.example.com -> jp\n" +
                "default -> hk",
            result,
        )
        assertTrue(
            "注释/例外形态的行不是域名规则, 不得被删",
            result.contains("@@b.example.com -> hk"),
        )
    }

    @Test
    fun `upserting an absent domain only inserts and deletes nothing`() {
        val text = "example.com -> hk\ndefault -> hk"

        assertEquals(
            "api.example.com -> jp\nexample.com -> hk\ndefault -> hk",
            RoutingRuleText.upsertDomain(text, "api.example.com", "jp"),
        )
    }

    @Test
    fun `app upsert preserves trailing newline presence and absence`() {
        assertEquals(
            "app:com.example.bank -> jp",
            RoutingRuleText.upsertApp("app:com.example.bank -> hk", "com.example.bank", "jp"),
        )
        assertEquals(
            "app:com.example.bank -> jp\n",
            RoutingRuleText.upsertApp("app:com.example.bank -> hk\n", "com.example.bank", "jp"),
        )
    }

    @Test
    fun `app upsert collapses port variants and duplicates into one line`() {
        val text = "app:com.example.bank:443 -> hk\napp:com.example.bank -> us\ndefault -> hk"

        val result = RoutingRuleText.upsertApp(text, "com.example.bank", "jp")

        assertEquals("app:com.example.bank -> jp\ndefault -> hk", result)
        assertEquals(1, result.lines().count { it.startsWith("app:com.example.bank") })
    }

    @Test
    fun `blank only text keeps its blank lines after the new rule`() {
        assertEquals(
            "example.com -> hk\n\n",
            RoutingRuleText.upsertDomain("\n\n", "example.com", "hk"),
        )
    }

    @Test
    fun `comment only text without trailing newline stays without one`() {
        val result = RoutingRuleText.upsertDomain("# a\n# b", "example.com", "hk")

        assertEquals("# a\n# b\nexample.com -> hk", result)
        assertFalse(result.endsWith("\n"))
    }

    @Test
    fun `domain on the first line is still ordered by suffix length`() {
        val text = "example.com -> hk\n# tail"

        assertEquals(
            "sub.example.com -> jp\nexample.com -> hk\n# tail",
            RoutingRuleText.upsertDomain(text, "sub.example.com", "jp"),
        )
    }

    @Test
    fun `domain on the last line keeps its place after a shorter insert`() {
        val text = "app:x.y -> us\nexample.com -> hk"

        assertEquals(
            "app:x.y -> us\na.example.com -> jp\nexample.com -> hk",
            RoutingRuleText.upsertDomain(text, "a.example.com", "jp"),
        )
    }
}
