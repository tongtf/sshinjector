package cn.srv0.sshinjector.domain.vpn.routing

import cn.srv0.sshinjector.domain.vpn.exit.ExitId

/**
 * 单条规则的**行级**文本编辑 (一键路由用)。
 *
 * 为什么不用"解析 → 改模型 → 重新序列化": 那会把用户的注释、空行、缩进、手写空格
 * 与高级规则 (IP/CIDR/端口) 全部抹掉。这里只删/插**目标那一行**, 其它行逐字节保留。
 *
 * 插入位置由优先级决定 (行序即优先级):
 *  - 应用规则最先匹配 → 插到开头注释区之后 ([ExitRuleText.prependAppRule] 的同一位置语义);
 *  - 域名规则按规范序 (最长后缀优先, 同长按字母, 与 [SimpleRoutingPolicyCodec.toText] 一致)
 *    → 插到第一条"应排在其后"的域名规则之前; 没有域名规则则插到 `default` 之前;
 *    连 `default` 都没有则追加到末尾。
 *
 * 换行风格跟随原文: CRLF 为主的文本里, 新插入的行与结尾换行序列都用 `\r\n`, 既有行
 * 逐字节保留; 纯 LF 文本的输出与旧实现逐字节相同。
 *
 * 入口参数非法 (出口名/包名/域名不合法) 或新增会让规则数超过 [ExitRuleParser.MAX_RULES]
 * 时**原样返回** —— 调用方据此判断没写成功 (`RoutingRuleEditor` 会报 `changed=false`)。
 * 超上限必须拒绝而不是写进去: 解析器遇到第 513 行会**整份拒绝** (规则表变空), 等于把
 * 现有路由全部静默关掉。
 */
object RoutingRuleText {
    private const val LF = "\n"
    private const val CRLF = "\r\n"

    /**
     * 新增/更新一条 `app:` 规则。
     *
     * 先删掉所有同包名行 (含 `app:pkg:443` 这种带端口的变体 —— 简单模式只表达"整包"),
     * 再插到开头注释区之后。
     */
    fun upsertApp(
        text: String,
        packageName: String,
        exitId: String,
    ): String {
        val pkg = packageName.trim()
        val exit = exitId.trim().lowercase()
        if (!SimpleRoutingPolicyCodec.isValidPackage(pkg) || !ExitId.isValidReference(exit)) return text
        val exists = text.lineSequence().any { appPackageOf(it) == pkg }
        if (!exists && ruleCount(text) >= ExitRuleParser.MAX_RULES) return text
        val lineEnding = lineEndingOf(text)
        val kept =
            text
                .split(LF)
                .filterNot { appPackageOf(it) == pkg }
                .joinToString(LF)
        // prependAppRule 只按 `\n` 连接: 原文没有结尾换行时, 末行后面要新造一个行尾,
        // 先给末行补 `\r` 让它成为 CRLF (若插入点不在末尾, 多余的 `\r` 由 matchTrailingNewline 还原掉)。
        val keptForInsert = if (needsCrBeforeInsert(kept, lineEnding)) kept + '\r' else kept
        val rule = "app:$pkg -> $exit"
        val rewritten = ExitRuleText.prependAppRule(keptForInsert, pkg, exit)
        return matchTrailingNewline(text, fixInsertedLineEnding(rewritten, rule, lineEnding))
    }

    /**
     * 新增/更新一条域名规则。
     *
     * 先删掉同名后缀的行 (`example.com` / `*.example.com` / `example.com:443` 视为同一条),
     * 再按规范序 (最长后缀优先, 同长按字母) 插到合适位置。
     */
    fun upsertDomain(
        text: String,
        domain: String,
        exitId: String,
    ): String {
        val suffix = SimpleRoutingPolicyCodec.normalizeDomain(domain) ?: return text
        val exit = exitId.trim().lowercase()
        if (!ExitId.isValidReference(exit)) return text
        val lineEnding = lineEndingOf(text)
        val lines = text.split(LF).toMutableList()
        val exists = lines.any { domainSuffixOf(it) == suffix }
        if (!exists && ruleCount(text) >= ExitRuleParser.MAX_RULES) return text
        lines.removeAll { domainSuffixOf(it) == suffix }
        insertLine(lines, domainInsertIndex(lines, suffix), "$suffix -> $exit", lineEnding)
        return matchTrailingNewline(text, lines.joinToString(LF))
    }

    /**
     * 插入下标: 第一条"规范序上应排在新后缀之后"的域名规则之前; 否则 `default` 之前;
     * 否则最后一个非空行之后。
     *
     * 规范序与 [SimpleRoutingPolicyCodec.toText] 相同 (后缀长度降序, 同长按字母升序)。
     * **既有行永不重排** (行级改写只动目标行), 所以只相对"已排好序的邻居"定位:
     * 原文本本身乱序时 (如 `d` 在 `b` 前), 插 `c` 得 `c, d, b` —— 插入点正确, 但整块仍不
     * 全局有序。这是不重写旧行的必然代价, 不是排序缺陷。
     */
    private fun domainInsertIndex(
        lines: List<String>,
        newSuffix: String,
    ): Int {
        val newLength = newSuffix.length
        for (index in lines.indices) {
            val suffix = domainSuffixOf(lines[index])
            if (suffix != null) {
                // 更长的后缀先于新规则; 等长时字母更小的先于新规则。
                if (suffix.length < newLength) return index
                if (suffix.length == newLength && suffix > newSuffix) return index
            } else if (isDefaultLine(lines[index])) {
                return index
            }
        }
        var end = lines.size
        while (end > 0 && lines[end - 1].isBlank()) end--
        return end
    }

    /** 该行是域名规则时返回规范化后缀 (`*.` 已剥、小写), 否则 null。 */
    @Suppress("ReturnCount") // 五种"不是域名规则"的形态各自早退, 合并反而绕
    private fun domainSuffixOf(line: String): String? {
        val target = targetOf(line) ?: return null
        if (target == "default" || target.startsWith("app:") || target.startsWith("[")) return null
        if (target.contains('/')) return null
        val split = ExitRuleParser.splitPort(target) ?: return null
        if (ExitRuleParser.parseIpLiteral(split.first) != null) return null
        val suffix =
            split.first
                .removePrefix("*.")
                .trimEnd('.')
                .lowercase()
        return if (ExitRuleParser.isValidDomain(suffix)) suffix else null
    }

    /** 该行是 `app:` 规则时返回包名 (带端口也照常返回), 否则 null。 */
    private fun appPackageOf(line: String): String? {
        val target = targetOf(line) ?: return null
        if (!target.startsWith("app:")) return null
        return ExitRuleParser.splitPort(target.removePrefix("app:"))?.first
    }

    /** 取 `->` 左侧的目标文本 (去掉行尾注释); 没有箭头返回 null。 */
    private fun targetOf(line: String): String? {
        val body = line.substringBefore('#').trim()
        val arrow = body.indexOf("->")
        if (arrow <= 0) return null
        return body.substring(0, arrow).trim()
    }

    private fun isDefaultLine(line: String): Boolean = targetOf(line) == "default"

    /**
     * 与 [ExitRuleParser] 同口径的规则行数: 去掉注释/空行后的非空行, 含 `default` 与非法行
     * (解析器的计数在语法校验之前, 超限判定看的就是这个数)。
     */
    private fun ruleCount(text: String): Int {
        val lines = text.lineSequence()
        return lines.count { it.substringBefore('#').trim().isNotEmpty() }
    }

    /**
     * 文本的换行风格: CRLF 行数严格多于裸 LF 时用 CRLF, 否则 (含平票、空文本) 用 LF。
     * 纯 LF 文本因此完全走旧路径; 混合文本按多数, 少数派的行原样保留自己的 `\r`。
     */
    private fun lineEndingOf(text: String): String {
        var crlf = 0
        var lf = 0
        for (index in text.indices) {
            if (text[index] != '\n') continue
            if (index > 0 && text[index - 1] == '\r') crlf++ else lf++
        }
        return if (crlf > lf) CRLF else LF
    }

    /**
     * 在 [index] 处插一行, 行尾跟随原文风格。
     *
     * [lines] 来自 `text.split("\n")`: 既有行自带自己的 `\r`, 用 `\n` 连接即可逐字节复原。
     * 插入行没有"自己的旧行尾", 所以由这里补:
     *  - 插入行后面还有行 → 内容补 `\r`, 与连接符拼成 `\r\n`;
     *  - 插在无行尾的末行之后 → 前一行也新造了一个行尾, 同样补 `\r`;
     *  - 插成无行尾的最后一行 → 都不补, 不留孤立的 `\r`。
     */

    private fun insertLine(
        lines: MutableList<String>,
        index: Int,
        content: String,
        lineEnding: String,
    ) {
        if (lineEnding == CRLF) {
            if (index == lines.size && index > 0 && !lines[index - 1].endsWith('\r')) {
                lines[index - 1] = lines[index - 1] + '\r'
            }
            if (index < lines.size) {
                lines.add(index, content + '\r')
                return
            }
        }
        lines.add(index, content)
    }

    /** 末行没有行尾且原文是 CRLF 风格时, 先补一个 `\r` 再交给只认 `\n` 的 prependAppRule。 */
    private fun needsCrBeforeInsert(
        text: String,
        lineEnding: String,
    ): Boolean {
        if (lineEnding != CRLF) return false
        if (text.isEmpty()) return false
        if (text.endsWith(LF)) return false
        if (text.endsWith('\r')) return false
        return true
    }

    /**
     * [ExitRuleText.prependAppRule] 只写裸 `\n`, CRLF 文本里插进来的那一行会与相邻行风格不一致。
     * 这里只修**新插入的那一行** (既有行不动): 它后面还有换行时, 把行尾补成 `\r\n`。
     * 同包名的旧行在调用前已删掉, 所以该行内容在文本里唯一; 插成无行尾的末行时原样返回
     * (不留孤立的 `\r`)。纯 LF 文本直接返回, 逐字节不变。
     */
    private fun fixInsertedLineEnding(
        text: String,
        insertedLine: String,
        lineEnding: String,
    ): String {
        if (lineEnding != CRLF) return text
        val lines = text.split(LF).toMutableList()
        val index = lines.indexOfFirst { it == insertedLine }
        if (index < 0 || index == lines.lastIndex) return text
        lines[index] = insertedLine + '\r'
        return lines.joinToString(LF)
    }

    /**
     * 保留原文**原样**的结尾换行序列 (`\n` / `\r\n` / 连续多个换行都算):
     * `lineSequence()` 会吃掉所有末尾换行, 文本改写必须与用户原来的结尾逐字节一致
     * (原来有几个换行就保留几个, 原来没有就不新增)。
     *
     * 只按 `\n` 计数会把 CRLF 文本的尾部退化成裸 `\n`; 连 `\r` 一起取整段序列
     * 才能原样还原。不含 `\r` 的输入上这与旧实现完全等价。
     */
    private fun matchTrailingNewline(
        original: String,
        rewritten: String,
    ): String {
        val trailing = original.takeLastWhile { it == '\n' || it == '\r' }
        return rewritten.trimEnd { it == '\n' || it == '\r' } + trailing
    }
}
