package cn.srv0.sshinjector.ui.screen.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * [redactForExport] / [exportText] 的黄金用例 (2026-12-23 安全波次)。
 *
 * 全纯函数, 无 Android / 线程 / 时间依赖。每组输入都同时钉住两件事:
 * 该脱敏的 token 被替换, 其余结构 (时间戳、`[LEVEL]`、中文文案、标点) 逐字符不变。
 */
class LogRedactionTest {
    // ---- 1. IPv4 ----

    @Test
    fun `ipv4 is masked while log prefix and port survive`() {
        assertEquals(
            "10:00:00.123 [INFO] 本地代理 ***:8080 -> ***",
            redactForExport("10:00:00.123 [INFO] 本地代理 192.168.1.20:8080 -> 10.0.0.2"),
        )
    }

    @Test
    fun `invalid ipv4 octets are not masked as ipv4`() {
        // 999 不是合法八位组 → 不是 IP; 最后一段不是字母 TLD → 也不触发域名规则
        assertEquals("v999.1.1.1", redactForExport("v999.1.1.1"))
    }

    // ---- 2. IPv6 ----

    @Test
    fun `ipv6 compressed bracketed and loopback forms are masked`() {
        assertEquals(
            "10:00:00.123 [WARNING] DNS 服务器 [***]:53 与 *** 与 *** 与 ***",
            redactForExport(
                "10:00:00.123 [WARNING] DNS 服务器 [fd00::2]:53 与 2001:db8::1 与 ::1 与 ::ffff:192.168.1.1",
            ),
        )
    }

    @Test
    fun `clock times and mac addresses are not mistaken for ipv6`() {
        assertEquals(
            "10:00:00 [INFO] 耗时 12:34:56.789 毫秒, mac aa:bb:cc:dd:ee:ff",
            redactForExport("10:00:00 [INFO] 耗时 12:34:56.789 毫秒, mac aa:bb:cc:dd:ee:ff"),
        )
    }

    @Test
    fun `ipv6 zone id is masked together with the address`() {
        assertEquals("接口 *** 已就绪", redactForExport("接口 fe80::1%wlan0 已就绪"))
        // 方括号形式保留括号与服务端口, 只把地址与 zone 一起换掉
        assertEquals("[***]:53", redactForExport("[fe80::1%wlan0]:53"))
        // 无方括号的 zone + 端口: 端口不是地址的一部分, 仍要被留下
        assertEquals("***:53", redactForExport("fe80::1%wlan0:53"))
        // URI 编码的 zone (`%25` = `%`) 同样整体遮掉
        assertEquals("http://[***]/", redactForExport("http://[fe80::1%25wlan0]/"))
    }

    @Test
    fun `mask boundary keeps every valid ipv6 form masked`() {
        // 修边界 (把 `*` 当禁区) 之后, 各种合法形态必须仍被整体遮掉
        val cases =
            linkedMapOf(
                "1:2:3:4:5:6:7:8" to "***",
                "2001:db8::1" to "***",
                "::1" to "***",
                "[fd00::2]:53" to "[***]:53",
                "[::ffff:192.168.1.1]:443" to "[***]:443",
                "fe80::1%wlan0" to "***",
                "[fe80::1%wlan0]:53" to "[***]:53",
                "fe80::1%wlan0:53" to "***:53",
                "http://[fe80::1%25wlan0]/" to "http://[***]/",
                // 纯尾压缩 (单组 + `::`) 同样必须整体遮掉
                "1::" to "***",
                "fe80::" to "***",
                "[1::]:53" to "[***]:53",
                // 占位符带分隔符相邻时不影响后续地址
                "*** [fd00::2]:53" to "*** [***]:53",
                "[fd00::2]:53 ***" to "[***]:53 ***",
            )
        for ((input, expected) in cases) {
            assertEquals("合法 IPv6 必须整体遮掉 ($input)", expected, redactForExport(input))
        }
    }

    @Test
    fun `ipv6 mask adjacency counterexamples are idempotent and keep no raw secret`() {
        // stream-202 反例: 首轮只有域名 / IPv4 规则命中, 把自己的 `***` 留在 `hex::` 旁边;
        // 旧边界允许 `*`, 次轮就把这个前缀当成 IPv6 再遮一次 (第三轮起才稳定)。
        val cases =
            listOf(
                Ipv6Adjacency("1::a.com", "1::***.com", listOf("a.com")),
                Ipv6Adjacency("fe80::1.example.com", "fe80::***.com", listOf("1.example.com")),
                Ipv6Adjacency("1.2.3.4::1", "***::1", listOf("1.2.3.4")),
                Ipv6Adjacency("1::a.com:443", "1::***.com:443", listOf("a.com")),
                Ipv6Adjacency("[1::a.com]", "[1::***.com]", listOf("a.com")),
                Ipv6Adjacency("a::b.co", "a::***.co", listOf("b.co")),
                Ipv6Adjacency("dead::beef.com", "dead::***.com", listOf("beef.com")),
            )
        for (case in cases) {
            val once = redactForExport(case.input)
            assertEquals("首轮 ($case)", case.once, once)
            assertEquals("次轮必须幂等 ($case)", once, redactForExport(once))
            assertEquals("三轮必须幂等 ($case)", once, redactForExport(redactForExport(once)))
            for (secret in case.secrets) {
                assertFalse("`$secret` 原样残留 ($case)", once.contains(secret))
            }
        }
    }

    @Test
    fun `a literal star adjacent to an address is treated as a mask`() {
        // 有意的取舍: `*` 是占位符字符, 所以地址紧挨**字面**星号时整体漏遮 (见文件头已知限制)。
        // 反过来让 `*` 做边界, 相邻 token 的 `***` 会在重复导出时被越遮越多。
        assertEquals("2001:db8::1*", redactForExport("2001:db8::1*"))
        assertEquals("*2001:db8::1", redactForExport("*2001:db8::1"))
    }

    @Test
    fun `cpp scope operators are not mistaken for ipv6`() {
        // 尾边界早期只挡 hex 字符: `std::map` 的 `d::`、`std::cout` 的 `d::c`、
        // `foo::bar` 的 `::ba` 都被当成地址片段遮掉。非 hex 字母或 `_` 说明后面是
        // 更长的标识符, 不是地址的延续。
        val cases =
            linkedMapOf(
                "std::map" to "std::map",
                "std::vector" to "std::vector",
                "std::cout" to "std::cout",
                "std::array" to "std::array",
                "std::string" to "std::string",
                "std::deque" to "std::deque",
                "std::__1::vector" to "std::__1::vector",
                "std::map<int, std::vector<int>>" to "std::map<int, std::vector<int>>",
                "using namespace std::chrono_literals;" to "using namespace std::chrono_literals;",
                "foo::bar" to "foo::bar",
            )
        for ((input, expected) in cases) {
            assertEquals("C++ 标识符不得被当成 IPv6 ($input)", expected, redactForExport(input))
        }
    }

    @Test
    fun `ipv6 followed directly by an identifier letter keeps both`() {
        // 同一收紧的取舍: 地址后直接粘非 hex 字母时整体不遮。这些都不是合法地址
        // (`x` / `ms` 不是 hex group, 也没有 `%` zone id)。
        assertEquals("1::x", redactForExport("1::x"))
        assertEquals("fe80::1ms", redactForExport("fe80::1ms"))
        // 合法形态 (hex 续写 / 标点 / zone id) 不受影响
        assertEquals("***", redactForExport("1::2"))
        assertEquals("***", redactForExport("fe80::1"))
        assertEquals("***:53", redactForExport("fe80::1%wlan0:53"))
        assertEquals("[***]:53", redactForExport("[1::]:53"))
    }

    // ---- 3. 域名 ----

    @Test
    fun `domain keeps only the tld and leaves the rest of the line alone`() {
        val input = "10:00:00.123 [INFO] 隧道通道就绪 ·rr1---sn-2x3.googlevideo.com:443 — 建连耗时 120ms"
        assertEquals(
            "10:00:00.123 [INFO] 隧道通道就绪 ·***.com:443 — 建连耗时 120ms",
            redactForExport(input),
        )
    }

    @Test
    fun `multi label domain is fully masked down to the tld`() {
        assertEquals("***.uk", redactForExport("a.b.example.co.uk"))
    }

    @Test
    fun `file names versions and unknown suffixes stay untouched`() {
        assertEquals(
            "LogViewModel.kt v1.2.7 build.gradle.kts proguard-rules.pro R.string",
            redactForExport("LogViewModel.kt v1.2.7 build.gradle.kts proguard-rules.pro R.string"),
        )
    }

    @Test
    fun `three part version and dotted java class are not domains`() {
        assertEquals("v1.2.7 java.util.Date 1.2.7", redactForExport("v1.2.7 java.util.Date 1.2.7"))
    }

    @Test
    fun `shell script and proguard file names stay untouched`() {
        assertEquals(
            "foo.sh proguard-rules.pro LogViewModel.kt",
            redactForExport("foo.sh proguard-rules.pro LogViewModel.kt"),
        )
    }

    // ---- 4. `·host:port` ----

    @Test
    fun `host port after the separator masks single label hosts but keeps the port`() {
        assertEquals("TCP ·***:22 已建立", redactForExport("TCP ·myhost:22 已建立"))
        assertEquals("TCP ·***:1080 已建立", redactForExport("TCP ·127.0.0.1:1080 已建立"))
    }

    @Test
    fun `domain host after the separator keeps the tld exactly once`() {
        assertEquals("·***.com:443", redactForExport("·example.com:443"))
    }

    @Test
    fun `numeric token after the separator is not treated as a host`() {
        assertEquals("·12:34", redactForExport("·12:34"))
    }

    @Test
    fun `one space after the separator is allowed and the host is still masked`() {
        assertEquals("TCP · ***:22 已建立", redactForExport("TCP · myserver:22 已建立"))
        assertEquals("TCP · ***:1080 已建立", redactForExport("TCP · 127.0.0.1:1080 已建立"))
    }

    @Test
    fun `numeric token after the separator with a space is still not a host`() {
        assertEquals("· 12:34", redactForExport("· 12:34"))
    }

    // ---- 5. URL ----

    @Test
    fun `url host is masked while scheme and path survive`() {
        assertEquals(
            "probe https://***.com/connecttest.txt",
            redactForExport("probe https://www.msftconnecttest.com/connecttest.txt"),
        )
        assertEquals(
            "http://***:53/dns-query",
            redactForExport("http://1.1.1.1:53/dns-query"),
        )
    }

    @Test
    fun `url userinfo is masked and the host keeps only its tld`() {
        assertEquals(
            "https://***@***.com/v1/token?x=1",
            redactForExport("https://user:pass@api.example.com/v1/token?x=1"),
        )
        assertEquals(
            "socks5://***@***.com:1080",
            redactForExport("socks5://alice@proxy.example.com:1080"),
        )
    }

    @Test
    fun `url userinfo is masked even for a single label host`() {
        // 凭据遮掉后 authority 里的单标签主机也遮 (旧版只遮凭据, 主机属于已知限制)
        assertEquals("https://***@***/path", redactForExport("https://user:pass@host/path"))
    }

    // ---- 5b. scheme-relative / authority 主机 ----

    @Test
    fun `scheme relative userinfo is masked without a scheme`() {
        assertEquals("//***@***/path", redactForExport("//user:pass@host/path"))
        assertEquals(
            "//***@***.com:8080/x",
            redactForExport("//alice:s3cret@proxy.example.com:8080/x"),
        )
    }

    @Test
    fun `email addresses are not treated as userinfo or a domain`() {
        assertEquals("foo@bar.com", redactForExport("foo@bar.com"))
        assertEquals(
            "联系 foo@bar.com 或 admin@example.cn",
            redactForExport("联系 foo@bar.com 或 admin@example.cn"),
        )
    }

    @Test
    fun `single label authority host is masked once credentials are masked`() {
        assertEquals("https://***@***/path", redactForExport("https://user@host/path"))
        assertEquals("https://***@***:8443/x", redactForExport("https://user:pass@intranet:8443/x"))
        // authority 内的 localhost 也是单标签主机; 规则统一, 不做特例
        assertEquals("https://***@***:8080/x", redactForExport("https://user@localhost:8080/x"))
    }

    @Test
    fun `single label hosts outside a url authority stay untouched`() {
        assertEquals(
            "localhost 已就绪, 出口 host 正常",
            redactForExport("localhost 已就绪, 出口 host 正常"),
        )
        // 没有凭据的 authority 不动: 单标签主机可能只是路径或普通主机名
        assertEquals("https://localhost:8443/health", redactForExport("https://localhost:8443/health"))
        // scheme-relative 但没有凭据: 同样不当成需要遮的 authority
        assertEquals("//host/path", redactForExport("//host/path"))
    }

    @Test
    fun `path without a scheme is not over masked as userinfo`() {
        assertEquals("/user@host/path", redactForExport("/user@host/path"))
        assertEquals("a//b@c", redactForExport("a//b@c"))
    }

    @Test
    fun `url authority with port keeps the port when the host is masked`() {
        assertEquals(
            "https://***@***.com:8443/v1",
            redactForExport("https://alice@api.example.com:8443/v1"),
        )
        assertEquals("//***@***:1080", redactForExport("//bob@host:1080"))
    }

    @Test
    fun `new authority forms are idempotent`() {
        val once = redactForExport("//user:pass@host/path https://user@host:8443/x foo@bar.com")
        assertEquals("//***@***/path https://***@***:8443/x foo@bar.com", once)
        assertEquals(once, redactForExport(once))
    }

    // ---- 6. 中文文本不变 ----

    @Test
    fun `chinese text without addresses is byte identical`() {
        val text = "连接成功，已运行 3 分钟；上行 1.2MB，下行 0.3MB。"
        assertEquals(text, redactForExport(text))
    }

    // ---- 7. 多处出现 ----

    @Test
    fun `every occurrence in one line is masked`() {
        assertEquals(
            "***.com -> ***.cn, *** and ***, [***]",
            redactForExport("a.com -> b.cn, 1.2.3.4 and 5.6.7.8, [::1]"),
        )
    }

    // ---- 8. 已脱敏输入 ----

    @Test
    fun `already redacted input is unchanged`() {
        val text = "*** · [***]:53 · ***.com:443 · ·***:22"
        assertEquals(text, redactForExport(text))
    }

    @Test
    fun `redaction is idempotent on mixed input`() {
        val once =
            redactForExport(
                "10:00:00.123 [WARNING] ·hk.srv0.cn:33567 [fd00::4]:53 1.2.3.4 " +
                    "https://api.ipify.org/ip ·myhost:22",
            )
        assertEquals(once, redactForExport(once))
    }

    @Test
    fun `redaction is idempotent for userinfo zone ids and spaced hosts`() {
        val once = redactForExport("https://u:p@a.example.com/x [fe80::1%wlan0]:53 · myserver:22")
        assertEquals("https://***@***.com/x [***]:53 · ***:22", once)
        assertEquals(once, redactForExport(once))
    }

    // ---- 9. 空输入 ----

    @Test
    fun `empty input stays empty`() {
        assertEquals("", redactForExport(""))
    }

    // ---- 10. 对抗性输入 (ReDoS / 栈深度 / 输出长度上界) ----

    /**
     * 对抗性输入的公共断言: 不抛异常、5s 内完成 (仅 DoS 护栏, 不钉精确耗时)、
     * 输出长度受控、二次脱敏幂等。返回首次脱敏结果, 供各用例追加语义断言。
     *
     * [maxGrowth] 默认 16: 占位符 `***` 只在极短域名上比原文长 (`a.co` → `***.co`, +2),
     * 其余规则都是收缩。唯一例外是 `//a@b` 这类 token (`a@` → `***@` 与 `b` → `***`
     * 各 +2), 由调用方给出线性上界。
     *
     * 2026-12-23 安全波次曾在此记录两个未修缺陷: 长点分标签串的 `StackOverflowError`
     * 与相邻 `//a@b//a@b` 不幂等。两者已在生产代码修复, 回归用例分别是
     * `long dotted label runs are scanned without a stack overflow` 与
     * `adjacent scheme relative tokens are idempotent`。
     */
    private fun redactWithinBound(
        input: String,
        maxGrowth: Int = 16,
    ): String {
        val startedAt = System.nanoTime()
        val once = redactForExport(input)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue(
            "脱敏耗时 ${elapsedMs}ms 超过 5000ms 上限 (输入 ${input.length} 字符)",
            elapsedMs < 5_000,
        )
        assertTrue(
            "输出长度失控: ${once.length} > ${input.length} + $maxGrowth",
            once.length <= input.length + maxGrowth,
        )
        assertEquals("二次脱敏必须幂等", once, redactForExport(once))
        return once
    }

    @Test
    fun `adversarial punctuation and hex runs are not catastrophic`() {
        val input =
            "@".repeat(20_000) + ".".repeat(20_000) + "-".repeat(20_000) + ":".repeat(20_000) +
                "deadbeef0123456789".repeat(2_500)
        // 没有任何规则命中: 整段原样保留 (也证明长 `.` / `:` 跑不会拖成指数回溯)
        assertEquals(input, redactWithinBound(input))
        assertEquals("@".repeat(100_000), redactWithinBound("@".repeat(100_000)))
    }

    @Test
    fun `adversarial ipv6 bracket and zone fragments are not catastrophic`() {
        val brackets = "[".repeat(50_000) + "]".repeat(50_000)
        assertEquals(brackets, redactWithinBound(brackets))
        // 每个 token 的地址与 zone 一起遮掉, 方括号与服务端口保留
        assertEquals("[***]:".repeat(7_000), redactWithinBound("[::1%wlan0]:".repeat(7_000)))
        // 100k 字符的 zone id: 只能整体遮掉, 不能被 zone 的 `+` 拖成回溯
        assertEquals("[***]:53", redactWithinBound("[fe80::1%" + "a".repeat(100_000) + "]:53"))
        // 后跟 `:` 时 IPv6 尾判不通过, 由 IPv4 规则遮掉点分四段
        assertEquals("::ffff:***:".repeat(6_000), redactWithinBound("::ffff:1.2.3.4:".repeat(6_000)))
        assertEquals("1:".repeat(50_000), redactWithinBound("1:".repeat(50_000)))
        assertEquals(
            "1:2:3:4:5:6:7:8:".repeat(5_600),
            redactWithinBound("1:2:3:4:5:6:7:8:".repeat(5_600)),
        )
        assertEquals(
            "dead.beef:1234.".repeat(9_000),
            redactWithinBound("dead.beef:1234.".repeat(9_000)),
        )
    }

    @Test
    fun `adversarial separator and scheme relative repetitions are not catastrophic`() {
        assertEquals("·***:22".repeat(15_000), redactWithinBound("·host:22".repeat(15_000)))
        assertEquals("· ***:22 ".repeat(8_000), redactWithinBound("· myserver:22 ".repeat(8_000)))
        // 端口超过 5 位时整段不动: 主机规则不能把数字当端口吞掉
        assertEquals(
            "·host:1234567890".repeat(6_000),
            redactWithinBound("·host:1234567890".repeat(6_000)),
        )
        // 每个 token `a@`→`***@` (+2) 与 `b`→`***` (+2), 线性增长由 maxGrowth 表达
        assertEquals(
            "//***@*** ".repeat(25_000),
            redactWithinBound("//a@b ".repeat(25_000), maxGrowth = 4 * 25_000),
        )
        // 没有 `@` 的 `//` 串一个都不该匹配
        val noAt = ("//" + "a".repeat(99)).repeat(1_000)
        assertEquals(noAt, redactWithinBound(noAt))
        assertEquals("x://" + "a".repeat(100_000), redactWithinBound("x://" + "a".repeat(100_000)))
    }

    @Test
    fun `long dotted label runs are scanned without a stack overflow`() {
        // 旧 DOMAIN 正则的重复组每层标签递归一层: 这两个输入修复前直接 StackOverflowError
        // (约 8KB / 50KB, 默认栈在 2000~4000 标签之间溢出)。
        val dangling = "a.".repeat(4_000) + "a"
        assertEquals(dangling, redactWithinBound(dangling))
        val numeric = "1.".repeat(25_000)
        assertEquals(numeric, redactWithinBound(numeric))
        // 同一形态但以已知 TLD 收尾: 整段收敛成一个占位符, 输出与标签层数无关
        assertEquals("***.com", redactWithinBound("a.".repeat(4_000) + "com"))
        assertEquals("***.com", redactWithinBound("1.".repeat(25_000) + "com"))
    }

    @Test
    fun `adjacent scheme relative tokens are idempotent`() {
        // 旧 lookbehind 允许 `*`: 首个 token 遮成 `//***@***` 后, 第二个 `//` 的前导字符从
        // `b` 变成 `*`, 下一轮又被当成 token 开头, 每轮多遮一个。
        val once = redactForExport("//a@b//a@b")
        assertEquals("//***@***//a@b", once)
        assertEquals("相邻 token 的第二次脱敏必须是 no-op", once, redactForExport(once))
        // 空格分隔的形态本来就幂等: 两个 token 都被遮
        val spaced = redactForExport("//a@b //a@b")
        assertEquals("//***@*** //***@***", spaced)
        assertEquals(spaced, redactForExport(spaced))
    }

    @Test
    fun `adversarial 1MB mixed log stays linear and still redacts addresses`() {
        val input = mixedLog(1 shl 20)
        val once = redactWithinBound(input)
        assertTrue("1MB 日志至少应被遮掉一部分", once.length < input.length)
        assertFalse("IPv4 不得泄漏", once.contains("192.168.1.20"))
        assertFalse("IPv6 不得泄漏", once.contains("[fd00::2]"))
        assertFalse("URL 凭据不得泄漏", once.contains("s3cret"))
        assertTrue("普通 hex id 不应被误遮", once.contains("deadbeef0123456789"))
    }

    /** 确定性的 1MB 日志样本文本 (多行模板循环后按 [size] 截断)。 */
    private fun mixedLog(size: Int): String {
        val lines =
            arrayOf(
                "10:00:00.123 [INFO] 隧道通道就绪 ·rr1---sn-2x3.googlevideo.com:443 " +
                    "[fd00::2]:53 192.168.1.20 耗时 120ms",
                "10:00:01.456 [WARNING] SSH 通道统计 ·hk.srv0.cn:33567 上行 1.2MB " +
                    "下行 0.3MB id deadbeef0123456789",
                "10:00:02.789 [ERROR] 本地代理无响应 ·example.com:8080 " +
                    "https://user:pass@api.example.com/v1/token?x=1",
                "10:00:03.012 [INFO] TCP 连接结束 ·a.b.example.co.uk:443 存活 3s 上行 517B 下行 90210B",
                "10:00:04.345 [DEBUG] 回程写入 TUN 阻塞 ·cdn.example.net:8443 耗时 12ms 会话 S1234567",
                "10:00:05.678 [INFO] sock 10.0.0.2:53 -> 2001:db8::1:5353 mac aa:bb:cc:dd:ee:ff v1.2.7",
                "10:00:06.901 [WARNING] 隧道无回程 ·update.kiwibrowser.com.unused:443 已写 517B / 读回 0B",
                "10:00:07.234 [INFO] //alice:s3cret@proxy.example.com:1080/x · myserver:22 fe80::1%wlan0:53",
            )
        val sb = StringBuilder(size + 256)
        var i = 0
        while (sb.length < size) {
            sb.append(lines[i % lines.size]).append('\n')
            i++
        }
        return sb.substring(0, size)
    }

    // ---- 11. 导出开关的纯策略 ----

    @Test
    fun `export text follows the toggle without touching the raw path`() {
        val raw = "10:00:00.123 [ERROR] ·example.com:443 192.168.1.1"
        assertEquals(raw, exportText(raw, redact = false))
        assertEquals(
            "10:00:00.123 [ERROR] ·***.com:443 ***",
            exportText(raw, redact = true),
        )
    }

    // ---- 12. 属性测试 (确定性模糊输入) ----

    /** 一条 IPv6 邻接反例: 原文、首轮期望, 以及首轮之后不得原样残留的秘密片段。 */
    private data class Ipv6Adjacency(
        val input: String,
        val once: String,
        val secrets: List<String>,
    )

    /** 拼进模糊输入的敏感 token, 以及它被脱敏后不得原样残留的片段。 */
    private data class Splice(
        val text: String,
        val secrets: List<String>,
    )

    /**
     * 确定性属性测试 (1000 轮, 固定种子 [Random]42, 无时序依赖): 用对抗性字母表
     * (`a-z` `A-Z` `0-9` `.` `:` `@` `-` `/` `[` `]` `%` 空格 `·`) 拼 0..200 字符,
     * 偶尔插入已知 IPv4 / IPv6 / 域名 / 带凭据的 URL / `·host:port` (两侧补空格, 保证是
     * 独立 token), 每轮断言:
     *
     * 1. 不抛异常;
     * 2. 幂等: 第二次脱敏与第一次逐字符相等;
     * 3. 输出长度 ≤ 输入长度 × 2 + 16: 每条规则的替换最多比原文长 2 (`***` 替 ≥1 字符的
     *    主机/标签), 最密的增长点是 `//a@b` (5 字符 → 9, 1.8 倍), 2 倍是保守上界;
     * 4. 插入的 token 是独立 token 时, 它的秘密片段不得原样残留。
     *
     * 失败信息带轮次、完整输入与两次输出; 种子固定, 可精确复现。
     */
    @Test
    fun `property fuzz over adversarial alphabet is total bounded and idempotent`() {
        val random = Random(42)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.:@-/[]% ·"
        val splices =
            listOf(
                Splice("192.168.1.20", listOf("192.168.1.20")),
                Splice("[fd00::2]:53", listOf("fd00::2")),
                Splice("secret.example.com", listOf("secret.example.com")),
                Splice("https://user:pass@secret.example.com/v1?q=1", listOf("user:pass", "secret.example.com")),
                Splice("·myhost:22", listOf("myhost")),
            )
        repeat(1000) { round ->
            val (input, inserted) = fuzzInput(random, alphabet, splices)
            val once =
                try {
                    redactForExport(input)
                } catch (t: Throwable) {
                    throw AssertionError("第 $round 轮: 脱敏抛出异常\n输入: <$input>", t)
                }
            val twice = redactForExport(once)
            assertEquals(
                "第 $round 轮: 二次脱敏不幂等\n输入: <$input>\n第一次: <$once>\n第二次: <$twice>",
                once,
                twice,
            )
            assertTrue(
                "第 $round 轮: 输出 ${once.length} 字符超过输入 ${input.length} 的 2 倍 + 16\n" +
                    "输入: <$input>\n输出: <$once>",
                once.length <= input.length * 2 + 16,
            )
            for (splice in inserted) {
                for (secret in splice.secrets) {
                    assertFalse(
                        "第 $round 轮: 拼接的 `$secret` 原样残留\n输入: <$input>\n输出: <$once>",
                        once.contains(secret),
                    )
                }
            }
        }
    }

    /** 生成一轮模糊输入: 0..200 字符垃圾被 0..2 个拼接 token 切开, token 两侧保证空格。 */
    private fun fuzzInput(
        random: Random,
        alphabet: String,
        splices: List<Splice>,
    ): Pair<String, List<Splice>> {
        val spliceCount = random.nextInt(3)
        var remaining = random.nextInt(201)
        val sb = StringBuilder()
        val inserted = mutableListOf<Splice>()
        repeat(spliceCount + 1) { part ->
            val take = if (part == spliceCount) remaining else random.nextInt(remaining + 1)
            repeat(take) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
            remaining -= take
            if (part < spliceCount) {
                val splice = splices[random.nextInt(splices.size)]
                if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
                sb.append(splice.text).append(' ')
                inserted += splice
            }
        }
        return sb.toString() to inserted
    }
}
