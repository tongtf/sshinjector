package cn.srv0.sshinjector.domain.vpn.routing

/**
 * 出口改名/删除时对**规则文本**的行级改写 (设计 §8.11: 规则文本只由用户在 UI 显式操作才改)。
 *
 * 为什么必须有它: 规则里的出口名和出口表是**两份数据**(DataStore 文本 vs Room 行), 改名不联动
 * 就会让 N 条规则静默失效 —— 用户看到的是"规则还在, 就是不生效", 这是最难自查的一类。
 *
 * 只用文本操作、不做完整解析: 保留行序、注释、缩进与用户手写的空格 (解析后重新序列化会把
 * 用户的排版全部抹掉)。
 */
object ExitRuleText {
    /** 把 `-> from` 逐行改写为 `-> to`; 没有引用时**原样返回** (含换行符)。 */
    fun renameExit(
        text: String,
        from: String,
        to: String,
    ): String {
        val target = from.trim().lowercase()
        if (target.isEmpty()) return text
        val renamed =
            text
                .lineSequence()
                .joinToString("\n") { line ->
                    val (body, comment) = splitLine(line)
                    val arrow = body.indexOf("->")
                    if (arrow <= 0) return@joinToString line
                    val exitStart = arrow + 2
                    val exitName = body.substring(exitStart).trim()
                    if (exitName.lowercase() != target) return@joinToString line
                    val ws = body.substring(exitStart).takeWhile { it.isWhitespace() }
                    val tail = body.substring(body.trimEnd().length)
                    body.substring(0, exitStart) + ws + to.trim() + tail + comment
                }
        return restoreTrailingNewlines(text, renamed)
    }

    /**
     * 删除所有引用该出口的规则行。
     * @return 新文本 + 被删除的行数 (0 = 没有任何改动, 调用方据此决定是否写回)
     */
    fun removeExitRules(
        text: String,
        exitName: String,
    ): Pair<String, Int> {
        val target = exitName.trim().lowercase()
        if (target.isEmpty()) return text to 0
        var removed = 0
        val kept =
            text
                .lineSequence()
                .filter { line ->
                    val (body, _) = splitLine(line)
                    val arrow = body.indexOf("->")
                    val match = arrow > 0 && body.substring(arrow + 2).trim().lowercase() == target
                    if (match) removed++
                    !match
                }.joinToString("\n")
        return if (removed == 0) text to 0 else restoreTrailingNewlines(text, kept) to removed
    }

    /**
     * `lineSequence()` 会吃掉**所有**末尾换行 (`"a\n\n"` → `["a", ""]` → `"a\n"`), 只补一个
     * 仍然会少一行。文本改写对"没有改动尾部"的编辑必须逐字节保留原来的结尾, 所以按原来的
     * 换行个数重建尾部。
     */
    private fun restoreTrailingNewlines(
        original: String,
        rewritten: String,
    ): String {
        val newlineCount = original.takeLastWhile { it == '\n' }.length
        return rewritten.trimEnd('\n') + "\n".repeat(newlineCount)
    }

    /**
     * 把一条 `app:` 规则插到**规则区最前面**（应用分流优先），同时保证 `default` 仍在最后。
     *
     * 为什么不能直接 append 到末尾:
     * - 行序即优先级 —— 追加到末尾的 app 规则会被前面的域名规则覆盖, 用户点了 `app:X -> hk`
     *   却仍然走域名规则;
     * - 若文本以 `default -> x` 结尾, 追加后 default 不再是最后一行 → 解析时**整行被丢弃**
     *   (用户的兜底规则静默消失)。
     *
     * 同一个目标 (`app:<包名>`) 已存在时**就地替换出口**, 不追加第二条: 解析器对重复 target
     * 只保留首行, 追加的那条 (即使出口不同) 会被静默丢弃 —— 用户改的出口看起来"没生效"。
     * 就地替换也保住原来的行序, 不改变它与域名规则之间的 first-match 优先级。
     *
     * @return 新文本; 已经指向同一出口 (逐字节相同) 时原样返回
     */
    fun prependAppRule(
        text: String,
        packageName: String,
        exitId: String,
    ): String {
        val target = "app:$packageName"
        val lines = text.split("\n").toMutableList()
        val existing = lines.indexOfFirst { appTargetOf(it) == target }
        if (existing >= 0) {
            val replaced = replaceExitReference(lines[existing], exitId)
            if (replaced == lines[existing]) return text
            lines[existing] = replaced
            return lines.joinToString("\n")
        }
        // 新增一行会触发解析器的整份拒绝 (第 513 行 → 规则表为空), 已满时原样返回
        if (ruleLineCount(text) >= ExitRuleParser.MAX_RULES) return text
        // 跳过开头的注释/空行 (用户常写 `# ---- 应用分流 ----` 这种分区标题)
        var insertAt = 0
        while (insertAt < lines.size) {
            val l = lines[insertAt]
            if (l.isBlank() || l.trimStart().startsWith("#")) insertAt++ else break
        }
        // 全是注释/空行时不要追加到末尾的空行之后 (会凭空多出一行)
        if (insertAt == lines.size) {
            while (insertAt > 0 && lines[insertAt - 1].isBlank()) insertAt--
        }
        lines.add(insertAt, "$target -> $exitId")
        // split/join 成对保留尾部空行 (Kotlin 的 split 不丢结尾空串), 不要再修复换行个数。
        return lines.joinToString("\n")
    }

    /** `->` 左侧若是 `app:<包名>` 则返回该目标文本 (带端口变体不算"同一目标")。 */
    private fun appTargetOf(line: String): String? {
        val body = line.substringBefore('#').trim()
        val arrow = body.indexOf("->")
        if (arrow <= 0) return null
        val target = body.substring(0, arrow).trim()
        return if (target.startsWith("app:")) target else null
    }

    /** 只替换一行 `->` 右侧的出口名, 保留缩进/空格/行尾注释 (仅用于同目标的就地改写)。 */
    private fun replaceExitReference(
        line: String,
        exitId: String,
    ): String {
        val (body, comment) = splitLine(line)
        val arrow = body.indexOf("->")
        if (arrow <= 0) return line
        val exitStart = arrow + 2
        val ws = body.substring(exitStart).takeWhile { it.isWhitespace() }
        val tail = body.substring(body.trimEnd().length)
        return body.substring(0, exitStart) + ws + exitId.trim() + tail + comment
    }

    /** 与 [ExitRuleParser] 同口径: 去掉注释/空行后的非空行数 (含 `default` 与非法行)。 */
    private fun ruleLineCount(text: String): Int {
        val lines = text.lineSequence()
        return lines.count { it.substringBefore('#').trim().isNotEmpty() }
    }

    /** 把一行拆成"内容"与"行尾注释" (`#` 之后原样保留, 含 `#`)。 */
    private fun splitLine(line: String): Pair<String, String> {
        val idx = line.indexOf('#')
        return if (idx < 0) line to "" else line.substring(0, idx) to line.substring(idx)
    }
}
