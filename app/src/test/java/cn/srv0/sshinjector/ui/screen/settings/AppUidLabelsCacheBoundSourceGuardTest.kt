package cn.srv0.sshinjector.ui.screen.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [AppUidLabels] 的**有界缓存**结构守卫 (纯 JVM, 只读源码文本)。
 *
 * 行为面由 [AppUidLabelsTest] 覆盖 (LRU 顺序 / 硬上限 / 并发不串值); 这里守的是
 * "删一行照样编译, 出错只表现为内存随见过的 uid 无界增长"的结构不变量:
 *
 * 1. 缓存字段就是 `LabelLruCache(MAX_CACHED_LABELS)`, 且代码里没有 `ConcurrentHashMap`;
 * 2. `MAX_CACHED_LABELS` >= 每次刷新的 uid 预算 `MAX_APP_LABELS` (两者都为正);
 * 3. `LabelLruCache` 用访问序 `LinkedHashMap` (accessOrder = true) + `removeEldestEntry = size > maxSize`;
 * 4. `label(uid)` 负 uid 先早退、缓存读取是单次查找、只有解析成功才 `cache.put`。
 *
 * 与 [AdBlockSettingsScreenSourceGuardTest] 同一套读源码方式: 兼容 cwd = `app/` (Gradle) 与仓库根,
 * 找不到文件就带绝对路径失败, 绝不静默跳过。
 */
class AppUidLabelsCacheBoundSourceGuardTest {
    @Test
    fun `cache field is the bounded lru keyed by MAX_CACHED_LABELS`() {
        assertTrue(
            "AppUidLabels 的缓存必须是 `LabelLruCache(MAX_CACHED_LABELS)`: " +
                "无界 map 会随见过的 uid 持续增长",
            Regex("""LabelLruCache\s*\(\s*MAX_CACHED_LABELS\s*\)""").containsMatchIn(appUidLabelsCode()),
        )
    }

    @Test
    fun `label cache is not backed by a ConcurrentHashMap`() {
        val hits = Regex("""ConcurrentHashMap""").findAll(appUidLabelsCode()).toList()

        assertEquals(
            "AppUidLabels 不得使用 ConcurrentHashMap (无界 + 定期 trim 正是被 LRU 替换掉的形态): " +
                "命中下标 ${hits.map { it.range.first }}",
            0,
            hits.size,
        )
    }

    @Test
    fun `cache capacity covers at least one full refresh budget`() {
        val cached = maxCachedLabels()
        val budget = maxAppLabels()

        assertTrue("MAX_CACHED_LABELS 必须是正的整数常量: $cached", cached > 0)
        assertTrue("MAX_APP_LABELS 必须是正的整数常量: $budget", budget > 0)
        assertTrue(
            "缓存容量 ($cached) 不得低于每次刷新的 uid 预算 ($budget): " +
                "低于预算时一次刷新就会挤掉自己刚解析的条目, 缓存退化为全未命中",
            cached >= budget,
        )
    }

    @Test
    fun `lru map is constructed in access order`() {
        val code = appUidLabelsCode()

        assertTrue(
            "LabelLruCache 必须用 LinkedHashMap 承载条目 (淘汰顺序依赖它的迭代顺序)",
            Regex("""LinkedHashMap\s*<""").containsMatchIn(code),
        )
        assertTrue(
            "LinkedHashMap 必须以 accessOrder = true 构造 (第三参 true): 否则 get 不提升 MRU, " +
                "LRU 退化成插入序 FIFO",
            Regex("""LinkedHashMap\s*<[^>]*>\s*\([^)]*,\s*true\s*\)""").containsMatchIn(code),
        )
    }

    @Test
    fun `eviction is a hard bound enforced inside put`() {
        assertTrue(
            "LabelLruCache 必须覆写 removeEldestEntry 并返回 `size > maxSize` " +
                "(硬上限在 put 内生效, 不靠外部定期 trim)",
            Regex("""override\s+fun\s+removeEldestEntry\s*\([^)]*\)\s*:\s*Boolean\s*=\s*size\s*>\s*maxSize""")
                .containsMatchIn(appUidLabelsCode()),
        )
    }

    @Test
    fun `negative uid returns before touching the context or the cache`() {
        val body = labelBody()
        val guard = indexOfRequired(body, "if (uid < 0)")
        val cacheRead = indexOfRequired(body, "cache[uid]")
        val contextUse = indexOfRequired(body, "context.packageManager")

        assertTrue(
            "负 uid 的早退必须排在缓存读取之前 (无归属哨兵不得进入 LRU): " +
                "guard=$guard cacheRead=$cacheRead",
            guard < cacheRead,
        )
        assertTrue(
            "负 uid 的早退必须排在 context 访问之前 (无归属哨兵不得触发 PackageManager): " +
                "guard=$guard context=$contextUse",
            guard < contextUse,
        )
    }

    @Test
    fun `cache read is one lookup without containsKey`() {
        val body = labelBody()

        assertTrue(
            "缓存读取必须是单次查找 `cache[uid]?.let { return it }` " +
                "(containsKey + get 会在锁内查两次)",
            Regex("""cache\[uid\]\?\.let\s*\{\s*return\s+it\s*\}""").containsMatchIn(body),
        )
        assertEquals(
            "label(uid) 不得用 containsKey 预查缓存",
            0,
            Regex("""containsKey""").findAll(body).count(),
        )
        assertEquals(
            "label(uid) 对缓存只允许一次读取",
            1,
            Regex("""cache\[uid\]""").findAll(body).count(),
        )
    }

    @Test
    fun `only a resolved label is cached`() {
        val puts = Regex("""cache\.put\s*\(""").findAll(appUidLabelsCode()).toList()

        assertEquals(
            "cache.put 全文件只允许一处 (负缓存会把'刚安装/被限制'的应用名永久钉死): " +
                "下标 ${puts.map { it.range.first }}",
            1,
            puts.size,
        )
        val body = labelBody()
        val blankGuard = indexOfRequired(body, "label.isBlank()")
        val putInBody = indexOfRequired(body, "cache.put(")
        assertTrue(
            "cache.put 必须排在 label 空值退化分支之后 (只缓存成功解析出的真名): " +
                "put=$putInBody guard=$blankGuard",
            putInBody > blankGuard,
        )
    }

    @Test
    fun `missing source fails with the absolute candidate paths`() {
        var failure: AssertionError? = null
        try {
            sourceText(MISSING_SOURCE)
        } catch (e: AssertionError) {
            failure = e
        }

        assertTrue("缺失源码必须显式失败, 不得静默返回空内容", failure != null)
        val message = failure?.message.orEmpty()
        assertTrue(
            "失败信息必须包含 cwd 下的候选绝对路径: $message",
            message.contains(File(MISSING_SOURCE).absolutePath),
        )
        assertTrue(
            "失败信息必须包含仓库根布局的候选绝对路径: $message",
            message.contains(File("app/$MISSING_SOURCE").absolutePath),
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun appUidLabelsCode(): String = codeOnly(sourceText(APP_UID_LABELS))

    private fun labelBody(): String = functionBody(appUidLabelsCode(), "fun label(uid: Int): String")

    private fun maxCachedLabels(): Int = intConst(appUidLabelsCode(), "MAX_CACHED_LABELS", APP_UID_LABELS)

    /**
     * 每次刷新的 uid 预算。
     *
     * 执行点在 `DomainStatsPublishing.kt` (`collectAppLabel` 的
     * `labels.size >= DomainStatsViewModel.MAX_APP_LABELS`), 声明在 `DomainStatsViewModel` 的 companion 里。
     * 所以先读 `DomainStatsPublishing.kt`: 它自己声明了就就地解析, 否则按它引用的
     * `<Owner>.MAX_APP_LABELS` 到同包 `<Owner>.kt` 解析声明。只读 ViewModel 会让
     * "执行点删掉预算"静默通过, 只读 `DomainStatsPublishing.kt` 则永远找不到声明。
     */
    private fun maxAppLabels(): Int {
        val publishing = codeOnly(sourceText(DOMAIN_STATS_PUBLISHING))
        Regex("""const\s+val\s+MAX_APP_LABELS\s*=\s*(\d+)""").find(publishing)?.let { return it.groupValues[1].toInt() }

        val reference =
            Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*MAX_APP_LABELS""").find(publishing)
                ?: throw AssertionError(
                    "$DOMAIN_STATS_PUBLISHING 既未声明也未引用 MAX_APP_LABELS: " +
                        "缓存容量失去'每次刷新预算'这个依据",
                )
        val declarationFile = SETTINGS_DIR + reference.groupValues[1] + ".kt"
        return intConst(codeOnly(sourceText(declarationFile)), "MAX_APP_LABELS", declarationFile)
    }

    private fun intConst(
        code: String,
        name: String,
        file: String,
    ): Int {
        val match =
            Regex("""const\s+val\s+$name\s*=\s*(\d+)""").find(code)
                ?: throw AssertionError("$file 缺少 `const val $name = <整数字面量>` 声明")
        return match.groupValues[1].toInt()
    }

    /** 读源码; 兼容 cwd = `app/` 与仓库根, 找不到就带绝对路径失败, 绝不静默跳过。 */
    private fun sourceText(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"))
        val file = candidates.firstOrNull { it.isFile }
        if (file == null) {
            throw AssertionError(
                "缺少源码文件 $relative (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { it.absolutePath },
            )
        }
        return file.readText()
    }

    /**
     * 去掉注释、保留字符串原文的代码视图。
     *
     * KDoc 里提到的 `ConcurrentHashMap` / `containsKey` 不能算命中; 字符串必须保留, 否则
     * `if (uid < 0) return ""` 这类标记会失真。
     */
    private fun codeOnly(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> {
                    val end = text.indexOf('\n', i)
                    i = if (end < 0) text.length else end
                }
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                }
                text[i] == '"' -> {
                    val start = i
                    i++
                    while (i < text.length && text[i] != '"') {
                        i += if (text[i] == '\\') 2 else 1
                    }
                    if (i < text.length) i++ // 跳过收尾引号
                    out.append(text, start, i)
                }
                else -> {
                    out.append(text[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    /** 从 [signature] 起的函数体 (含两端花括号), 花括号配对定界; 只对代码视图调用。 */
    private fun functionBody(
        text: String,
        signature: String,
    ): String {
        val start = indexOfRequired(text, signature)
        val open = indexOfRequired(text, "{", fromIndex = start)
        return text.substring(open, matchingBrace(text, open) + 1)
    }

    /** 找标记并返回下标; 找不到直接失败 (返回 -1 继续比较只会得到无意义的断言)。 */
    private fun indexOfRequired(
        text: String,
        marker: String,
        fromIndex: Int = 0,
    ): Int {
        val index = text.indexOf(marker, fromIndex)
        if (index < 0) throw AssertionError("源码里缺少标记 `$marker` (from=$fromIndex)")
        return index
    }

    /** 从 [openIndex] 的 `{` 开始配对, 返回配对 `}` 的下标; 跳过字符串字面量。 */
    private fun matchingBrace(
        text: String,
        openIndex: Int,
    ): Int {
        if (openIndex !in text.indices || text[openIndex] != '{') {
            throw AssertionError("matchingBrace 需要 `{` 作为起点: index=$openIndex")
        }
        var depth = 0
        var i = openIndex
        while (i < text.length) {
            when (text[i]) {
                '"' -> {
                    i++
                    while (i < text.length && text[i] != '"') {
                        i += if (text[i] == '\\') 2 else 1
                    }
                }
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        throw AssertionError("从 $openIndex 开始的花括号不配对")
    }

    private companion object {
        const val SETTINGS_DIR = "src/main/java/cn/srv0/sshinjector/ui/screen/settings/"
        const val APP_UID_LABELS = "src/main/java/cn/srv0/sshinjector/ui/screen/settings/AppUidLabels.kt"
        const val DOMAIN_STATS_PUBLISHING =
            "src/main/java/cn/srv0/sshinjector/ui/screen/settings/DomainStatsPublishing.kt"
        const val MISSING_SOURCE = "src/main/java/cn/srv0/sshinjector/ui/screen/settings/DefinitelyMissing.kt"
    }
}
