package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.xbill.DNS.Name
import org.xbill.DNS.RelativeNameException
import org.xbill.DNS.TextParseException

/**
 * `DnsInterceptor.absoluteName` (B7 补强)。
 *
 * 背景: dnsjava 的 [Name] 必须是绝对名, 而域名来自网络 (DNS 应答/用户点选), 形态不可控:
 * `Name.fromString(name)` 对相对名直接抛 [RelativeNameException], 查询根本发不出去
 * (2026-10-19 真机: 点「解析真实 IP」每次只有 `RelativeNameException: … is not an absolute name`,
 * 0 个包发出)。absoluteName 传 `Name.root` 作 origin 把相对名补成绝对名。
 */
class DnsAbsoluteNameTest {
    @Test
    fun `relative name gets the root origin appended`() {
        val name = DnsInterceptor.absoluteName("example.com")
        assertTrue("必须补成绝对名, 否则 dnsjava 拒绝构造查询", name.isAbsolute)
        assertEquals("example.com.", name.toString())
        assertEquals("example.com 是 2 个标签 + root", 3, name.labels())
    }

    @Test
    fun `already absolute name is unchanged`() {
        assertEquals(Name.fromString("example.com."), DnsInterceptor.absoluteName("example.com."))
    }

    @Test
    fun `surrounding whitespace is trimmed`() {
        assertEquals(
            DnsInterceptor.absoluteName("example.com"),
            DnsInterceptor.absoluteName("  example.com  "),
        )
    }

    @Test
    fun `multi label name keeps every label`() {
        val name = DnsInterceptor.absoluteName("a.b.c.d.e.f")
        assertEquals("6 个标签 + root", 7, name.labels())
        assertEquals("a.b.c.d.e.f.", name.toString())
    }

    @Test
    fun `unicode name is accepted and stays absolute`() {
        // dnsjava 接受 Latin-1 范围内的字符; toString 会把非 ASCII 转义 (ü → \252)。
        val name = DnsInterceptor.absoluteName("münchen.example")
        assertTrue(name.isAbsolute)
        assertEquals(Name.fromString("münchen.example."), name)
    }

    @Test
    fun `single label name hangs off the root`() {
        val name = DnsInterceptor.absoluteName("com")
        assertEquals("com.", name.toString())
        assertEquals(Name.fromString("com."), name)
    }

    @Test
    fun `bare root dot is a documented gap`() {
        // 现状 (不是期望): absoluteName 先 trimEnd('.') 再解析, "." 变成 "" →
        // dnsjava 抛 TextParseException("empty name")。root 只能用 Name.root 表达。
        // 若将来改成返回 Name.root, 本用例必须同步更新。
        try {
            DnsInterceptor.absoluteName(".")
            fail("absoluteName(\".\") 当前会抛 TextParseException; 修复后请更新本用例")
        } catch (e: RelativeNameException) {
            fail("origin 已是 Name.root, 不应出现 RelativeNameException: ${e.message}")
        } catch (e: TextParseException) {
            assertEquals("empty name", e.message)
        }
    }
}
