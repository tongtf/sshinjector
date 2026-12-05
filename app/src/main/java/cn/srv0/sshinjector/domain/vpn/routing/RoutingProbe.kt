package cn.srv0.sshinjector.domain.vpn.routing

import cn.srv0.sshinjector.domain.vpn.CidrRoute
import java.net.Inet6Address
import java.net.InetAddress

/**
 * 规则编辑器里的"测试框" (设计 §13.3): 把用户输入解析成 [RouteTarget] 再走一遍 [RoutingTable.select]。
 *
 * 为什么要有它: 规则是纯文本 + 行序即优先级 + 后缀匹配 + 出口可能不存在, 用户无法靠肉眼判断
 * "这条规则到底命中没有"。测试框用**同一份**解析结果与匹配算法回答, 不另写一套判定
 * (两套判定的分歧就是最坏的一种 bug: UI 说命中, 数据面走 default)。
 *
 * 支持的输入形态 (与规则目标语法同构):
 * - `example.com` / `example.com:443` / `*.example.com`
 * - `1.2.3.4` / `1.2.3.4:443` / `2001:db8::1` / `[2001:db8::1]:443`
 * - `app:com.example.bank` / `app:com.example.bank:443`
 * - 直接粘贴 URL (`https://example.com/path`) —— 取 host 部分
 */
object RoutingProbe {
    /** 域名输入没有真实 IP; 用 0.0.0.0 占位 (`0.0.0.0/0` 规则已在解析期被拒, 不会误命中)。 */
    private val PLACEHOLDER_IP: InetAddress = InetAddress.getByName("0.0.0.0")

    private const val PORT_MIN = 1
    private const val PORT_MAX = 65535

    const val DEFAULT_PORT = 443

    data class Parsed(
        val target: RouteTarget?,
        val error: String?,
    )

    data class Evaluation(
        /** 命中的出口名; null 且 [error] 为 null = 未命中任何规则 → 走 default。 */
        val exitId: String?,
        val error: String?,
        val target: RouteTarget?,
    )

    fun parse(
        query: String,
        defaultPort: Int = DEFAULT_PORT,
    ): Parsed {
        var text = query.trim()
        if (text.isEmpty()) return Parsed(null, "请输入域名、IP 或 app:包名")

        // 允许直接粘贴 URL: 只取 scheme 之后、路径/查询之前的部分
        if (text.contains("://")) text = text.substringAfter("://").substringBefore('/').substringBefore('?')
        // `#` (URL 片段 / 规则注释) 与 `@` (userinfo) 都不可能出现在合法目标里, 一律剥掉
        if ('#' in text) text = text.substringBefore('#')
        if ('@' in text) text = text.substringAfterLast('@')
        if (text.isEmpty()) return Parsed(null, "请输入域名、IP 或 app:包名")
        // CIDR 是网段不是单个目标; 过宽网段还会误命中 [PLACEHOLDER_IP] (与解析器拒绝
        // 0.0.0.0/:: 及 prefix 0 的口径一致), 明确拒绝而不是让它伪装成域名非法。
        if ('/' in text) return Parsed(null, cidrError(text))

        return when {
            text.startsWith("app:") -> parseApp(text, defaultPort)
            text.startsWith("[") -> parseBracketed(text, defaultPort)
            else -> parseHost(text, defaultPort)
        }
    }

    fun evaluate(
        table: RoutingTable,
        query: String,
        defaultPort: Int = DEFAULT_PORT,
    ): Evaluation {
        val parsed = parse(query, defaultPort)
        val target = parsed.target ?: return Evaluation(null, parsed.error, null)
        return Evaluation(exitId = select(table, target), error = null, target = target)
    }

    /**
     * 与 [RoutingTable.select] 相同的 first-match 语义, 但对域名/应用输入额外跳过"只因为
     * 占位地址 [PLACEHOLDER_IP] 才命中"的网段规则。
     *
     * 测试框没有真实 IP, 只能用 `0.0.0.0` 占位; 而 `0.1.2.3/1` 这类低前缀规则会把占位地址
     * 也吞进去 (真实数据面的 `dstIp` 永远不可能是 `0.0.0.0`), 于是测试框报出一个实际不存在
     * 的命中。与 [ExitRuleParser] 拒绝 `0.0.0.0` / `::` 及 prefix 0 的口径一致 —— 这种只能
     * 匹配占位地址的规则不是有效目标。
     */
    @Suppress("LoopWithTooManyJumpStatements") // 逐个过滤规则, 两个 continue 各自表达一种跳过原因
    private fun select(
        table: RoutingTable,
        target: RouteTarget,
    ): String? {
        if (target.ip != PLACEHOLDER_IP) return table.select(target)
        for (rule in table.rules) {
            if (!table.isResolved(rule)) continue
            if (rule is ExitRule.Network && CidrRoute.matches(PLACEHOLDER_IP, rule.route)) continue
            if (rule.matches(target)) return rule.exitId
        }
        return null
    }

    /** 测试框只接受单个目标; 并显式点出"会误命中占位地址"的过宽网段。 */
    private fun cidrError(text: String): String {
        val slash = text.indexOf('/')
        val ip = ExitRuleParser.parseIpLiteral(text.substring(0, slash))
        val prefix = text.substring(slash + 1).toIntOrNull()
        val maxPrefix = if (ip is Inet6Address) 128 else 32
        val tooWide =
            ip != null &&
                prefix != null &&
                prefix in 0..maxPrefix &&
                (prefix == 0 || CidrRoute.matches(PLACEHOLDER_IP, CidrRoute(ip, prefix)))
        return if (tooWide) {
            "网段过宽 (会误命中 0.0.0.0/:: 占位), 请改用 default 规则"
        } else {
            "CIDR 不能作为测试目标, 请输入单个域名或 IP"
        }
    }

    private fun parseApp(
        text: String,
        defaultPort: Int,
    ): Parsed {
        val split = ExitRuleParser.splitPort(text.removePrefix("app:"))
        if (split == null) return Parsed(null, "端口需为 1-65535")
        if (!ExitRuleParser.isValidPackage(split.first)) return Parsed(null, "包名非法 (如 com.example.app)")
        return Parsed(
            RouteTarget(pkg = split.first, domain = null, ip = PLACEHOLDER_IP, port = split.second ?: defaultPort),
            null,
        )
    }

    @Suppress("ReturnCount") // 缺括号/非 IPv6/any-local/端口非法多个拒绝出口
    private fun parseBracketed(
        text: String,
        defaultPort: Int,
    ): Parsed {
        val close = text.indexOf(']')
        if (close < 0) return Parsed(null, "IPv6 缺少 \"]\"")
        val ip = ExitRuleParser.parseIpLiteral(text.substring(1, close))
        // 与 ExitRuleParser.parseBracketedTarget 同一判据: 方括号只表示 IPv6
        if (ip !is Inet6Address) return Parsed(null, "方括号里必须是 IPv6 地址")
        // `[::]` 是 any-local, 不是 PLACEHOLDER_IP (0.0.0.0) → 会绕过 [select] 的占位跳过,
        // 让 `::/1` 这类过宽规则报出数据面永远不可能出现的命中。与 IPv4 分支同口径拒绝。
        if (ip.isAnyLocalAddress) return Parsed(null, "0.0.0.0 / :: 不是有效目标, 请改用 default")
        val rest = text.substring(close + 1)
        val port = if (rest.isEmpty()) defaultPort else bracketedPort(rest)
        if (port == null) return Parsed(null, "方括号后只能跟 \":端口\"")
        if (port !in PORT_MIN..PORT_MAX) return Parsed(null, "端口需为 1-65535")
        return Parsed(RouteTarget(domain = null, ip = ip, port = port), null)
    }

    private fun bracketedPort(rest: String): Int? = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() else null

    @Suppress("ReturnCount") // 纯 IP/域名/非法三种退出路径
    private fun parseHost(
        text: String,
        defaultPort: Int,
    ): Parsed {
        // 纯 IP 先判: IPv6 若先按最后一个 ':' 切端口会被切坏
        val literal = ExitRuleParser.parseIpLiteral(text)
        if (literal != null) {
            // 与解析器一致: 0.0.0.0 / :: 是占位地址, 用来测试只会得到假命中
            if (literal.isAnyLocalAddress) return Parsed(null, "0.0.0.0 / :: 不是有效目标, 请改用 default")
            return Parsed(RouteTarget(domain = null, ip = literal, port = defaultPort), null)
        }

        val split = ExitRuleParser.splitPort(text)
        if (split == null) return Parsed(null, "端口需为 1-65535")
        val port = split.second ?: defaultPort
        val splitIp = ExitRuleParser.parseIpLiteral(split.first)
        if (splitIp != null) {
            if (splitIp.isAnyLocalAddress) return Parsed(null, "0.0.0.0 / :: 不是有效目标, 请改用 default")
            return Parsed(RouteTarget(domain = null, ip = splitIp, port = port), null)
        }

        val suffix =
            split.first
                .removePrefix("*.")
                .trimEnd('.')
                .lowercase()
        if (!ExitRuleParser.isValidDomain(suffix)) return Parsed(null, "域名非法 (如 example.com)")
        return Parsed(RouteTarget(domain = suffix, ip = PLACEHOLDER_IP, port = port), null)
    }
}
