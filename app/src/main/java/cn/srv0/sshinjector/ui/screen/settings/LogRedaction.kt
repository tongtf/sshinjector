package cn.srv0.sshinjector.ui.screen.settings

/*
 * 导出/剪贴板脱敏 (2026-12-23 安全波次)。
 *
 * 应用内日志列表**永远显示原文**; 本文件的函数只处理"离开本机"的那份文本
 * (复制到剪贴板 / 导出到下载目录)。结构 (时间戳、`[INFO]` 等级、中文文案、标点)
 * 原样保留, 只替换可识别的地址类 token。
 *
 * 脱敏口径:
 * - 占位符统一为 [LOG_REDACTION_MASK] (`***`): 它本身不会再被任何规则命中, 所以
 *   [redactForExport] **幂等** (对已脱敏文本再跑一次结果不变)。
 * - IPv4 / IPv6 整体替换 (`192.168.1.5:8080` → `***:8080`, `[fd00::2]:53` → `[***]:53`);
 *   IPv6 的 zone id 连同地址一起遮 (`fe80::1%wlan0` → `***`, `[fe80::1%wlan0]:53` → `[***]:53`)。
 * - URL 凭据: `scheme://user[:pass]@` 与 scheme-relative 的 `//user[:pass]@` 里的
 *   `user[:pass]@` 整段替换成 `***@`。`//` 只在 token 开头才算 authority
 *   (前面是行首/空白/标点; 前面是单词字符、`/` 或 `:` 时不算, 所以 `path//user@host` 不动)。
 * - 凭据被遮掉之后, authority 里的**单标签主机**也整段遮掉:
 *   `https://user@host/path` → `https://` 后接 `***@***` 再接 `/path`;
 *   `//user:pass@host:1080/x` → `//` 后接 `***@***` 再接 `:1080/x`。这是能区分 authority
 *   与路径/散文的最窄规则: 只有已经出现 `***@` 的 authority 才动手, 因此 URL authority
 *   之外的 `localhost` / 普通散文、以及没有凭据的 `https://localhost:8443` 都保持原样;
 *   多标签主机仍交给域名规则 (保留 TLD)。
 * - 域名**保留最后一段 (TLD)**: `rr1---sn-abc.googlevideo.com` → `***.com`。
 *   保留 TLD 是为了还能看出是哪类服务, 同时不泄漏可识别的主机名; 不做公共后缀解析
 *   (`a.b.example.co.uk` → `***.uk`)。
 * - 域名判定用**精选 TLD 白名单**而不是"最后一段是字母": JVM 上没有公共后缀库,
 *   而"任意字母后缀"会把 `LogViewModel.kt` / `proguard-rules.pro` / `build.gradle.kts` /
 *   `foo.sh` / `java.util.Date` 这类文件名和类名当成域名。白名单外的后缀一律不动。
 * - 邮箱地址**整体保留**: 域名规则两侧都不跨过 `@`, 所以 `foo@bar.com` 不会变成
 *   `foo@***.com`; 只有 `@` 前的 IP 仍按 IP 规则遮。
 * - `·<host>:<port>` 形式的 token (日志里目标主机固定在 `·` 之后, 中间**最多一个空格**)
 *   若主机不是域名/IP, 也把主机替换为 `***` 并保留空格与端口
 *   (`·myhost:22` → `·***:22`, `· myhost:22` → `· ***:22`)。
 *
 * 已知无法安全判定、**不处理**的形态 (见交付报告 "residual risk"):
 * - 紧挨占位符 `***` 的 IPv6 字面量: `*` 视为占位符的一部分, 永不构成地址边界
 *   (`2001:db8::1*` 这类地址后紧跟字面星号的形态整体不遮)。反过来做就会重复脱敏:
 *   `1::a.com` 首轮只遮域名得到 `1::***.com`, 次轮把 `hex::` 前缀当成地址再遮一次;
 * - 地址后**直接**粘标识符字符的 token (`1::x`、`fe80::1ms`): 尾边界把 `[0-9A-Za-z_]`
 *   都当作标识符的延续, 整体不遮。放宽就会把 `std::map` 遮成 `st***map`;
 * - 不带端口也不在 `·` 之后的单标签主机名 (如 `出口 hk 已就绪`), 以及**没有凭据**的
 *   URL authority 里的单标签主机 (`https://localhost:8443`);
 * - 裸 `user:pass@host` (没有 scheme 也没有 `//`) 不识别为 userinfo;
 * - URL 路径/查询串/片段、用户名与应用名, 以及邮箱地址本身 (整体保留, 见上);
 * - 白名单外的 TLD (`example.zip`)、authority 里未知 TLD 的多标签主机
 *   (`https://user@foo.corp`) 与不带 `·` 的 `host:port`。
 *
 * 刻意的取舍 (无法两全时宁可这样): 四段点分数字与版本号不可区分,
 * `1.2.3.4` 一律按 IPv4 遮; `1.2.7`、MAC 地址、时钟时间不遮; `·` 后的 `name:数字`
 * (如 `· 1h:30m`) 会被当成主机遮掉, 因为时长和主机名在文本上同形。
 */

/** 脱敏占位符: 必须自身不会再被任何规则命中, 否则重复导出会继续改写 (幂等性)。 */
const val LOG_REDACTION_MASK = "***"

/**
 * 把一条日志文本脱敏成可导出的版本。
 *
 * 纯函数, 无 Android 依赖; 对空串返回空串, 对已脱敏输入返回原样。
 */
fun redactForExport(text: String): String {
    if (text.isEmpty()) return text
    // 顺序固定: IPv6 先于 IPv4 (v4-mapped 形态含点分四段); URL 凭据先于 authority 主机
    // (主机规则靠 `***@` 定位), authority 主机先于域名 (凭据后的域名不再被域名规则跨 `@`
    // 命中); 域名先于 `·host:port` (域名规则会把主机名收敛成 `***<.tld>`,
    // 后者只补漏单标签主机)。
    var out = IPV6.replace(text, LOG_REDACTION_MASK)
    out = IPV4.replace(out, LOG_REDACTION_MASK)
    out = URL_USERINFO.replace(out, "$LOG_REDACTION_MASK@")
    out = SCHEME_RELATIVE_USERINFO.replace(out) { "//$LOG_REDACTION_MASK@" }
    out = URL_AUTHORITY_HOST.replace(out) { match -> maskAuthorityHost(match) }
    out = maskDomainsIn(out)
    out =
        SEPARATOR_HOST_PORT.replace(out) { match ->
            val gap = match.groupValues[1]
            val host = match.groupValues[2]
            val port = match.groupValues[3]
            if (looksLikeHost(host) && !isMaskedHost(host)) {
                "·$gap$LOG_REDACTION_MASK:$port"
            } else {
                match.value
            }
        }
    return out
}

/** 导出开关的纯策略: [redact] 为 true 时脱敏, 否则原样返回 (开关状态由 ViewModel 持有)。 */
fun exportText(
    raw: String,
    redact: Boolean,
): String = if (redact) redactForExport(raw) else raw

// ---- 内部规则 ----

private const val HEX = "[0-9A-Fa-f]{1,4}"
private const val OCTET = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"

/** IPv6 zone id (`%wlan0` / URI 编码的 `%25wlan0`): 接口名, 随地址一起脱敏。 */
private const val ZONE_ID = "%[0-9A-Za-z._~-]+"

/**
 * 常见 TLD 白名单 (公网 gTLD/ccTLD + mDNS/内网后缀)。
 *
 * 刻意**不收**与源码/文档扩展名冲突的后缀: `kt`、`ts`、`js`、`md`、`py`、`sh`、`rs`、`ml`、
 * `pro` 等。宁可漏掉个别真实域名, 也不要把文件名/类名打成 `***.kt`。
 */
private val KNOWN_TLDS: Set<String> =
    setOf(
        // 常见 gTLD
        "com",
        "net",
        "org",
        "info",
        "biz",
        "io",
        "dev",
        "app",
        "xyz",
        "top",
        "site",
        "online",
        "cloud",
        "tech",
        "me",
        "tv",
        "cc",
        "ai",
        "co",
        "fm",
        "gg",
        "to",
        "ws",
        "club",
        "space",
        "live",
        "news",
        "blog",
        "shop",
        "store",
        "link",
        "click",
        "download",
        "review",
        "stream",
        "science",
        "trade",
        "zone",
        "city",
        "email",
        "social",
        "network",
        "solutions",
        "services",
        "systems",
        "software",
        "digital",
        "media",
        "world",
        "life",
        "mobi",
        "asia",
        "cat",
        "jobs",
        "tel",
        "travel",
        "museum",
        "aero",
        "coop",
        // 日志里真会出现的 ccTLD
        "cn",
        "hk",
        "tw",
        "mo",
        "sg",
        "jp",
        "kr",
        "us",
        "uk",
        "de",
        "fr",
        "ru",
        "nl",
        "ca",
        "au",
        "in",
        "br",
        "es",
        "it",
        "ch",
        "se",
        "no",
        "fi",
        "dk",
        "pl",
        "cz",
        "at",
        "be",
        "ie",
        "pt",
        "gr",
        "tr",
        "il",
        "ae",
        "sa",
        "za",
        "mx",
        "ar",
        "cl",
        "nz",
        "vn",
        "th",
        "my",
        "id",
        "ph",
        "pk",
        "bd",
        "lk",
        "np",
        "kh",
        "la",
        "mm",
        "im",
        "je",
        "sk",
        "si",
        "hr",
        "eu",
        // 非公网后缀: mDNS / 内网命名 / 反向解析
        "local",
        "lan",
        "internal",
        "arpa",
    )

/**
 * IPv6 (含压缩形式、v4-mapped 与 zone id)。
 *
 * 负向环视挡住更长的十六进制/点分序列, 也保证时间戳 `12:34:56.789` 不会被当成地址
 * (它以 `.` 开头接数字, 后环视直接否决; 而 `12:34:56` 这种三段冒号形式不匹配任何分支)。
 * 裸 `::` (未指定地址) 不匹配 —— 它在日志里更容易是分隔符而不是地址。
 *
 * 两侧边界都把 `*` 当禁区 (见 [IPV6_TAIL]): 占位符 [LOG_REDACTION_MASK] 就是三个星号,
 * 若允许地址紧挨着它, 重复导出会越遮越多 (`1::a.com` → `1::***.com` → `******.com`)。
 *
 * 带 zone id 时结尾只校验 zone 边界 ([IPV6_TAIL]): `fe80::1%wlan0:53` 的 `:53` 是端口,
 * `fe80::1%wlan0.` 的句号是标点, 都不该让整个地址放弃脱敏。
 */
private val IPV6 =
    Regex(
        "(?<![0-9A-Fa-f:.*])(" +
            "(?:$HEX:){7}$HEX" + "|" +
            "(?:$HEX:){1,7}:" + "|" +
            "(?:$HEX:){1,6}:$HEX" + "|" +
            "(?:$HEX:){1,5}(?::$HEX){1,2}" + "|" +
            "(?:$HEX:){1,4}(?::$HEX){1,3}" + "|" +
            "(?:$HEX:){1,3}(?::$HEX){1,4}" + "|" +
            "(?:$HEX:){1,2}(?::$HEX){1,5}" + "|" +
            "$HEX:(?::$HEX){1,6}" + "|" +
            ":(?::$HEX){1,7}" + "|" +
            "::(?:ffff(?::0{1,4})?:)?\\d{1,3}(?:\\.\\d{1,3}){3}" + "|" +
            "(?:$HEX:){1,4}:\\d{1,3}(?:\\.\\d{1,3}){3}" +
            ")" + IPV6_TAIL,
    )

/**
 * IPv6 的结尾判定: 能带 zone id 就带, 带了只校验 zone 自身的边界; 否则要求后面不是
 * 标识符字符 (`[0-9A-Za-z_]`), 也不是地址延续 (`:`) 或点分/占位符 (`.` / `*`)。
 *
 * 早期只挡十六进制字符, 于是 C++ 作用域里的 `std::map` / `std::vector` / `std::cout` /
 * `foo::bar` 被当成地址片段遮掉 (`st***map`、`foo***r`)。非 hex 字母或 `_` 同样说明
 * 后面是更长的标识符而不是地址的延续, 所以边界按完整标识符字符集判定。
 *
 * `*` 是 [LOG_REDACTION_MASK] 的字符: 一条 token 先被别的规则遮成 `***` 之后, 若这里仍允许
 * 匹配, 下一轮就会把相邻的 `hex::` 前缀当成地址 (counterexample: `fe80::1.example.com`
 * → `fe80::***.com` → `******.com`)。左边界同理 (`1.2.3.4::1` → `***::1` → `******`)。
 * 代价是地址紧挨字面星号 (`2001:db8::1*`) 时整体漏遮, 见文件头已知限制。
 *
 * 同一收紧后的代价: 地址后**直接**粘一个非 hex 字母时整体漏遮 (`1::x`、`fe80::1ms`)。
 * 合法地址的续写只能是 hex group (由其它分支整体匹配)、zone id (上面那条) 或标点,
 * 所以真实地址不受影响; 纯尾压缩 `1::` / `fe80::` 仍由本分支遮掉。
 */
private const val IPV6_TAIL = "(?:(?:$ZONE_ID)(?![0-9A-Za-z._~-])|(?![0-9A-Za-z_:.*]))"

/** IPv4 (每段 0-255)。四段点分数字与版本号不可区分, 这里宁可多脱敏。 */
private val IPV4 = Regex("(?<![\\d.])(?:$OCTET\\.){3}$OCTET(?![\\d.])")

/**
 * URL 凭据: `scheme://user[:pass]@` 里的 `user[:pass]@` 整段替换。
 *
 * 只用 `://` 作锚点 (邮箱地址不受影响); greedy 到 authority 内最后一个 `@`, 因为密码里
 * 原样出现 `@` 时真正的分隔符是最后一个。`/`、`?`、`#` 结束 authority, 所以路径/查询串
 * 里的 `@` (如 `https://example.com/@user`) 不会被误当成凭据。
 */
private val URL_USERINFO = Regex("(?<=://)[^/\\s?#]+@")

/**
 * Scheme-relative 凭据: `//user[:pass]@host` 里的 `user[:pass]@` (没有 `://`)。
 *
 * `//` 必须是 token 开头 (前面是行首/空白/标点), 否则 `a//b@c` 这种路径片段会被误当
 * authority。与 [URL_USERINFO] 分开写: `https://` 的 `//` 前面是 `:` 由 [URL_USERINFO]
 * 处理, 这里明确排除, 不重复匹配。`//foo@bar.com` 与 scheme-relative URL 无法区分,
 * 按 userinfo 处理 (有意的歧义取舍)。
 *
 * lookbehind 额外排除 `*`: 占位符 [LOG_REDACTION_MASK] 以 `*` 结尾, 相邻 token
 * (`//a@b//a@b`) 首轮遮完后第二个 `//` 的前导字符就变成 `*`。不排除的话下一轮它又被
 * 当成 token 开头, 每轮多遮一个, [redactForExport] 就不幂等; 排除后 `*` 一律视作
 * "上一个 authority 的延续" (它确实是), 第二个 `//` 按路径处理保持原样。
 */
private val SCHEME_RELATIVE_USERINFO = Regex("(?<![\\w:/*])//([^/\\s?#]+@)")

/**
 * 已遮掉凭据的 authority 主机: `scheme://` 或 `//` 之后紧跟 `***@host`。
 *
 * 只在 `***@` 之后生效, 所以普通散文里的单标签主机与 `localhost:1080` 不受影响。
 * 主机字符集不含 `:` (端口留在原处), 也不含 `[` (IPv6 已由地址规则遮成 `[***]`)。
 */
private val URL_AUTHORITY_HOST = Regex("(://|//)\\*\\*\\*@([A-Za-z0-9._-]+)")

/** `·[ ]<host>:<port>`: 主机不含空白与常见分隔符, 端口 1-5 位且后面不再接数字/冒号。 */
private val SEPARATOR_HOST_PORT = Regex("·( ?)([^\\s·—,;()\\[\\]]+):(\\d{1,5})(?![\\d:])")

private fun maskDomain(value: String): String {
    val labels = value.split('.')
    val tld = labels.last()
    return if (tld.lowercase() in KNOWN_TLDS) "$LOG_REDACTION_MASK.$tld" else value
}

/**
 * 域名扫描: 手写线性扫描, 匹配口径与旧正则 `(?<![\w@-])((?:label\.)+tld)(?![\w@-])` 对齐。
 *
 * 旧实现的重复组每叠一层标签就递归一层, 长点分标签串 (`"a.".repeat(4000)` 约 8KB) 在默认
 * 栈上直接 `StackOverflowError` (2026-12-23 安全波次实测, 2000~4000 标签之间溢出)。
 * 扫描器没有递归, 每段字符只走一次: 没有可遮的 TLD 时跳到已解析前缀末尾, 命中时消费到
 * TLD, 因此耗时与输入长度成线性, 长度本身不构成上限。
 *
 * 口径 (与旧正则逐条一致):
 * - 起点: 标签首字符是 ASCII 字母数字, 且前一个字符不属于 `[\w@-]` (JVM 默认 ASCII `\w`);
 * - 至少两段; 末段 (TLD) 是 2-24 个 ASCII 字母;
 * - TLD 之后的字符不属于 `[\w@-]` (TLD 后面还有 `.` 时边界天然成立);
 * - 候选整体命中后仍交给 [maskDomain] 按 [KNOWN_TLDS] 决定是否真遮 (白名单外原样保留)。
 *
 * 两侧排除 `@`: 邮箱的域名段 (`foo@bar.com`) 整体保留, 也避免把 local part 里形如域名的
 * 片段 (`a.com@example.com`) 改写成 `***.com@…`。URL authority 里的主机在
 * [URL_AUTHORITY_HOST] 单独处理, 不依赖这条规则跨过 `@`。
 */
private fun maskDomainsIn(text: String): String {
    val n = text.length
    var copied = 0
    var i = 0
    var out: StringBuilder? = null
    while (i < n) {
        if (!isAsciiAlnum(text[i]) || (i > 0 && isDomainBoundary(text[i - 1]))) {
            i++
            continue
        }
        var pos = i
        var labelIndex = 0
        var tldEnd = -1
        var validEnd = i
        while (pos < n) {
            val labelStart = pos
            while (pos < n && isLabelChar(text[pos])) pos++
            val validLabel = isValidLabel(text, labelStart, pos)
            if (validLabel) {
                labelIndex++
                validEnd = pos
                if (labelIndex >= 2 && isTldShaped(text, labelStart, pos)) {
                    val after = if (pos < n) text[pos] else '.'
                    if (after == '.' || !isDomainBoundary(after)) tldEnd = pos
                }
            }
            val moreLabels = validLabel && pos < n && text[pos] == '.'
            if (!moreLabels) break
            pos++
        }
        if (tldEnd > i) {
            val sb = out ?: StringBuilder(n).also { out = it }
            sb.append(text, copied, i)
            sb.append(maskDomain(text.substring(i, tldEnd)))
            copied = tldEnd
            i = tldEnd
        } else {
            i = maxOf(validEnd, i + 1)
        }
    }
    val sb = out ?: return text
    sb.append(text, copied, n)
    return sb.toString()
}

/** 单个 DNS 标签的最大长度 (RFC 1035)。 */
private const val MAX_LABEL_LENGTH = 63

private fun isAsciiAlnum(c: Char): Boolean = c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z'

private fun isAsciiLetter(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'

private fun isLabelChar(c: Char): Boolean = isAsciiAlnum(c) || c == '-'

/** 一个合法 DNS 标签: 1-63 字符, 首尾 ASCII 字母数字 (中间允许 `-`)。 */
private fun isValidLabel(
    text: String,
    start: Int,
    end: Int,
): Boolean {
    if (end - start !in 1..MAX_LABEL_LENGTH) return false
    return isAsciiAlnum(text[start]) && isAsciiAlnum(text[end - 1])
}

/** `[\w@-]` 的 ASCII 口径 (JVM 默认 `\w` 不含 Unicode 字母): 只有它才阻断域名边界。 */
private fun isDomainBoundary(c: Char): Boolean = isAsciiAlnum(c) || c == '_' || c == '@' || c == '-'

private fun isTldShaped(
    text: String,
    start: Int,
    end: Int,
): Boolean {
    if (end - start !in 2..24) return false
    for (k in start until end) if (!isAsciiLetter(text[k])) return false
    return true
}

/**
 * 遮掉凭据后的 authority 主机。
 *
 * 单标签主机整段遮 (`host` → `***`); 多标签主机沿用域名口径 (已知 TLD 保留 TLD,
 * 未知 TLD 原样)。末尾的根点 (`.`) 不参与判定, 原样保留。已遮过的主机不重复处理,
 * 保证幂等。
 */
private fun maskAuthorityHost(match: MatchResult): String {
    val prefix = match.groupValues[1]
    val host = match.groupValues[2]
    if (isMaskedHost(host)) return match.value
    val core = host.trimEnd('.')
    val suffix = host.substring(core.length)
    val maskedHost =
        when {
            core.isEmpty() -> return match.value
            core.contains('.') -> maskDomain(core)
            looksLikeHost(core) -> LOG_REDACTION_MASK
            else -> return match.value
        }
    return "$prefix$LOG_REDACTION_MASK@$maskedHost$suffix"
}

/** 至少带一个字母或已是占位符的主机才值得脱敏 (纯数字是序号/时间, 不是主机)。 */
private fun looksLikeHost(host: String): Boolean = host.any { it.isLetter() || it == '*' }

private fun isMaskedHost(host: String): Boolean = host.startsWith("*") || host.all { it == '*' || it == '.' }
