package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [ProbeUrlValidator.isValid] 的边界矩阵。
 *
 * 结论都由 `java.net.URI` 的解析语义决定, 几条容易误解的实际行为:
 * - **scheme 大小写不敏感**: `URI.scheme` 保留原始大小写 (`HTTP://host` → `"HTTP"`), 校验器用
 *   `equals(..., ignoreCase = true)` 比较 `http`/`https`, 所以 `HTTP://host` / `Https://host` 都接受
 *   (与 `ConnectivityProber.parseEndpoint` 的 `lowercase()` 判据一致);
 * - **端口范围不校验**: `:0` / `:99999` 都算合法, 真正连接时由 socket 层 (`InetSocketAddress`)
 *   报错;
 * - **非 ASCII (Unicode/IDN) 主机名被拒**: URI 能解析, 但 `getHost()` 对这类宿主名返回 `null`;
 *   用户必须输入 punycode (`xn--`) 形式;
 * - **端口非数字 (`:abc`) 不抛异常**: URI 照样构造成功, 只是 `host` 变成 `null`, 同样被拒;
 * - 首尾空白不属于合法 URL (调用方负责先 trim)。
 */
class ProbeUrlValidatorTest {
    private fun assertValid(url: String) {
        assertEquals("应接受: [$url]", true, ProbeUrlValidator.isValid(url))
    }

    private fun assertInvalid(url: String) {
        assertEquals("应拒绝: [$url]", false, ProbeUrlValidator.isValid(url))
    }

    @Test
    fun `accepts http and https with a host`() {
        assertValid("http://probe.example")
        assertValid("https://probe.example/")
    }

    @Test
    fun `accepts explicit port path query and fragment`() {
        assertValid("http://probe.example:8080/health?q=1")
        assertValid("https://probe.example:8443/path#frag")
    }

    @Test
    fun `accepts IPv4 and bracketed IPv6 literals`() {
        assertValid("http://192.168.0.1:8080/")
        assertValid("http://[::1]:8080/health")
    }

    @Test
    fun `accepts userinfo because URI still exposes the host`() {
        assertValid("http://user:pass@probe.example:8080/health")
        assertValid("http://user@probe.example/")
    }

    @Test
    fun `does not validate port range so out of range ports pass here`() {
        // 端口 0..65535 的约束属于 socket 层 (InetSocketAddress), 实际连接时才报错;
        // 校验器只要求 URI 可解析, 所以这两个值在这里都是 true。
        assertValid("http://probe.example:0/")
        assertValid("http://probe.example:99999/")
    }

    @Test
    fun `accepts punycode host but rejects raw unicode host`() {
        // 实测: URI("http://例子.测试/") 能构造, 但 getHost() == null → 被拒。
        assertInvalid("http://例子.测试/")
        assertValid("http://xn--fsqu00a.xn--0zwm56d/")
    }

    @Test
    fun `rejects empty blank and scheme-less input`() {
        assertInvalid("")
        assertInvalid("   ")
        assertInvalid("probe.example/health")
    }

    @Test
    fun `rejects non http schemes`() {
        assertInvalid("ftp://probe.example")
    }

    @Test
    fun `rejects missing or empty host`() {
        assertInvalid("http://")
        assertInvalid("https://")
        assertInvalid("http://:8080/")
    }

    @Test
    fun `rejects non numeric port because URI host becomes null`() {
        // URI("http://probe.example:abc/") 不抛异常, 但 host 解析为 null → 被拒。
        assertInvalid("http://probe.example:abc/")
    }

    @Test
    fun `rejects embedded whitespace`() {
        assertInvalid("http://probe example.com")
        assertInvalid("http://probe.example/pa th")
    }

    @Test
    fun `rejects CR and LF header injection`() {
        assertInvalid("http://probe.example\nX-Injected: y")
        assertInvalid("http://probe.example\rX-Injected: y")
    }

    @Test
    fun `scheme match is case insensitive`() {
        // URI.scheme 保留原始大小写, 校验器 ignoreCase 比较, 与 parseEndpoint 的 lowercase 一致。
        assertValid("HTTP://probe.example")
        assertValid("Https://probe.example/path")
        assertValid("hTtP://probe.example:8080/health?q=1")
        assertValid("hTTpS://probe.example:8443/path#frag")
    }

    @Test
    fun `case insensitive scheme still requires a host`() {
        assertInvalid("HTTP://")
        assertInvalid("HTTP://:8080/")
        assertInvalid("Https://probe.example:abc/")
    }

    @Test
    fun `accepts 65536 because the port range belongs to the socket layer`() {
        // u16 上界是 65535; 65536 仍被 URI 接受, InetSocketAddress 真正连接时才拒绝。
        assertValid("http://probe.example:65535/")
        assertValid("http://probe.example:65536/path")
        assertInvalid("http://probe.example:8o80/")
        // 负数端口另说: URI 解析 authority 时 getHost() 直接为 null → 按 host 规则被拒, 不是端口范围检查。
        assertInvalid("http://probe.example:-1/")
    }

    @Test
    fun `accepts full userinfo with password`() {
        assertValid("http://user:pass@probe.example:8080/path")
    }

    @Test
    fun `accepts full IPv6 literal but rejects malformed brackets`() {
        assertValid("http://[2001:db8::1]:8080/path")
        // 缺右括号 / 非十六进制组: URI 构造即抛 URISyntaxException。
        assertInvalid("http://[::1/")
        assertInvalid("http://[zz::1]/")
    }

    @Test
    fun `rejects leading or trailing whitespace because the caller trims`() {
        // KDoc: 输入框与 ViewModel 都先 trim 再校验, 带空白本身不是合法 URL。
        assertInvalid(" http://probe.example/")
        assertInvalid("http://probe.example/ ")
    }

    @Test
    fun `rejects a space inside the path`() {
        assertInvalid("http://probe.example/health check")
    }

    @Test
    fun `rejects another unicode host and accepts its punycode form`() {
        assertInvalid("http://bücher.example/")
        assertValid("http://xn--bcher-kva.example/")
    }

    @Test
    fun `rejects scheme relative mailto scheme only and authority only forms`() {
        // 无 scheme (`URI.scheme == null`) 时 ignoreCase 比较返回 false, 不会 NPE。
        assertInvalid("//probe.example/path")
        assertInvalid("mailto:x@probe.example")
        assertInvalid("http:")
        assertInvalid("http:///path")
    }

    @Test
    fun `accepts host with only a query or fragment`() {
        assertValid("http://probe.example?q=1")
        assertValid("https://probe.example#frag")
    }

    @Test
    fun `rejects embedded tab and bare newline`() {
        assertInvalid("http://probe.example\t/health")
        assertInvalid("http://probe.example/pa\nth")
    }

    @Test
    fun `mixed case scheme with authority only is still rejected`() {
        assertInvalid("hTtP://:8080/")
    }
}
