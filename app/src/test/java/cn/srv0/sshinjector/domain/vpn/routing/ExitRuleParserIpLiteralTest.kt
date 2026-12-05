package cn.srv0.sshinjector.domain.vpn.routing

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 非法 IPv4 文本不能进入 InetAddress.getByName (后者会按主机名走真实 DNS)。 */
class ExitRuleParserIpLiteralTest {
    @Test
    fun `malformed ipv4 literals are rejected before getByName`() {
        assertNull(ExitRuleParser.parseIpLiteral("300.1.1.1"))
        assertNull(ExitRuleParser.parseIpLiteral("1.2.3.400"))
        assertNull(ExitRuleParser.parseIpLiteral("192.168.1."))
        assertNull(ExitRuleParser.parseIpLiteral("10.0.0."))
        assertNull(ExitRuleParser.parseIpLiteral("1.2.3.4.5"))
        assertNull(ExitRuleParser.parseIpLiteral("example.com"))
    }

    @Test
    fun `valid literals still parse`() {
        assertNotNull(ExitRuleParser.parseIpLiteral("192.168.1.1"))
        assertNotNull(ExitRuleParser.parseIpLiteral("0.0.0.0"))
        assertNotNull(ExitRuleParser.parseIpLiteral("::1"))
        assertNotNull(ExitRuleParser.parseIpLiteral("2001:db8::1"))
    }
}
