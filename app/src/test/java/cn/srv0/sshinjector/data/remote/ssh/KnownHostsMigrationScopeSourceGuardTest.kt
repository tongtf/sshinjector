package cn.srv0.sshinjector.data.remote.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 迁移 scope **所有权**的结构守卫 (纯 JVM, 只读源码文本)。
 *
 * 行为面由 `KnownHostsManagerTest` 覆盖; 这里守的是"删一行照样编译、只在真机上表现为
 * scope/Job 越积越多或迁移永久停摆"的结构不变量:
 *
 * 1. `KnownHostsMigrationModule` 在单线程 IO 车道上提供**进程级** `@Singleton` scope
 *    (`SupervisorJob()` + 注入的 dispatcher), 而不是每个 `KnownHostsManager` 各建一个;
 * 2. `KnownHostsMigrator` 只**接收** scope, 类体里不得出现 `CoroutineScope(`;
 * 3. `KnownHostsManager` 的 `@Inject` 构造器接收 `@KnownHostsMigrationScope` 并原样转交;
 * 4. 只有次要构造器 (测试入口) 可以建临时 scope。
 *
 * 与 `DomainStatsStoreEpochSourceGuardTest` 同一套读源码方式: 兼容 cwd = `app/` 与仓库根,
 * 找不到文件就带绝对路径失败, 绝不静默跳过。
 */
class KnownHostsMigrationScopeSourceGuardTest {
    @Test
    fun `module binds the migration dispatcher to a single IO lane`() {
        val code = migratorCode()

        assertTrue(
            "迁移车道必须是 Dispatchers.IO.limitedParallelism(1) (全进程一条车道, 天然串行): " +
                "provideMigrationDispatcher 的绑定缺失或被改成多线程",
            Regex(
                """@KnownHostsMigrationDispatcher\s+fun provideMigrationDispatcher\(\)\s*:\s*""" +
                    """CoroutineDispatcher\s*=\s*Dispatchers\.IO\.limitedParallelism\(1\)""",
            ).containsMatchIn(code),
        )
    }

    @Test
    fun `module provides one process-wide migration scope`() {
        val code = migratorCode()

        assertTrue(
            "provideMigrationScope 必须同时带 @Provides/@Singleton/@KnownHostsMigrationScope " +
                "(进程级单例, 随进程存活): 注解栈缺失",
            Regex(
                """@Provides\s+@Singleton\s+@KnownHostsMigrationScope\s+fun provideMigrationScope\(""",
            ).containsMatchIn(code),
        )
        assertTrue(
            "scope 必须由 SupervisorJob() + 注入的单线程 dispatcher 组成并返回 CoroutineScope: " +
                "签名或表达式被改动",
            Regex(
                """fun provideMigrationScope\(\s*@KnownHostsMigrationDispatcher dispatcher: CoroutineDispatcher,""" +
                    """?\s*\)\s*:\s*CoroutineScope\s*=\s*CoroutineScope\(\s*SupervisorJob\(\)\s*\+\s*dispatcher\s*\)""",
            ).containsMatchIn(code),
        )
    }

    @Test
    fun `migrator takes the scope from outside and never builds its own`() {
        val code = migratorCode()
        val extent = classExtent(code, "internal class KnownHostsMigrator(")
        val source = code.substring(extent.first, extent.last + 1)

        assertTrue(
            "KnownHostsMigrator 的构造器必须接收 scope: CoroutineScope (由外部持有): 参数缺失",
            Regex("""scope\s*:\s*CoroutineScope""").containsMatchIn(source),
        )
        val creations = Regex("""CoroutineScope\s*\(""").findAll(source).map { it.range.first }.toList()
        assertTrue(
            "KnownHostsMigrator 不得自建 CoroutineScope(...) (每实例一个永不回收的 scope 才是泄漏): " +
                "at=$creations",
            creations.isEmpty(),
        )
        assertTrue(
            "迁移任务必须投递到注入的 scope 上 (scope.launch), 不是自建 scope 或 GlobalScope: 未找到",
            Regex("""scope\s*\.\s*launch\s*\{""").containsMatchIn(source),
        )
    }

    @Test
    fun `manager injects the qualified scope`() {
        val code = managerCode()

        assertTrue(
            "KnownHostsManager 的 @Inject 构造器必须接收 @KnownHostsMigrationScope scope: CoroutineScope: " +
                "参数缺失或丢了限定符",
            Regex(
                """@Inject\s+constructor\(\s*@ApplicationContext private val context: Context,\s*""" +
                    """@KnownHostsMigrationScope scope: CoroutineScope,?\s*\)""",
            ).containsMatchIn(code),
        )
    }

    @Test
    fun `manager hands the injected scope to the migrator verbatim`() {
        val code = managerCode()
        val calls = Regex("""KnownHostsMigrator\s*\(""").findAll(code).toList()

        assertEquals("KnownHostsManager 必须恰好构造一个 KnownHostsMigrator: $calls", 1, calls.size)
        val open = calls.single().range.last
        val args = code.substring(open + 1, matchingParen(code, open))

        assertTrue(
            "KnownHostsMigrator 的实参必须以注入的 scope 本身收尾 (不得包一层新 scope): args=$args",
            Regex("""(?:^|,)\s*scope\s*$""").containsMatchIn(args),
        )
        assertTrue(
            "KnownHostsMigrator 的实参里不得创建 CoroutineScope(...): args=$args",
            !args.contains("CoroutineScope("),
        )
    }

    @Test
    fun `only secondary constructors create ephemeral scopes`() {
        val code = managerCode()
        val regions = secondaryConstructorDelegations(code)
        val creations = Regex("""CoroutineScope\s*\(""").findAll(code).map { it.range.first }.toList()
        val uncovered = creations.filter { at -> regions.none { at in it } }

        assertTrue(
            "KnownHostsManager 必须有测试用次要构造器 (传 scope 或调度器): regions=$regions",
            regions.size >= 2,
        )
        assertTrue(
            "测试用临时 scope 必须存在 (次要构造器建, 随测试结束回收): creations=$creations",
            creations.isNotEmpty(),
        )
        assertTrue(
            "CoroutineScope( 只允许出现在次要构造器的 this(...) 委托里, 生产 @Inject 构造器不得新建 scope: " +
                "uncovered=$uncovered regions=$regions",
            uncovered.isEmpty(),
        )

        val inject = indexOfRequired(code, "@Inject")
        val paramsOpen = indexOfRequired(code, "(", fromIndex = inject)
        val params = code.substring(paramsOpen, matchingParen(code, paramsOpen) + 1)
        assertTrue(
            "@Inject 构造器的参数表不得创建 CoroutineScope(...): params=$params",
            !params.contains("CoroutineScope("),
        )
    }

    @Test
    fun `missing source fails with the absolute candidate paths`() {
        val missing = "src/main/java/cn/srv0/sshinjector/data/remote/ssh/DoesNotExist.kt"
        val failure = assertThrows(AssertionError::class.java) { readSource(missing) }
        val message = failure.message.orEmpty()

        listOf(File(missing), File("app/$missing")).forEach { candidate ->
            assertTrue(
                "缺文件时必须报候选的绝对路径 ${candidate.absolutePath}: $message",
                message.contains(candidate.absolutePath),
            )
        }
    }

    private fun migratorCode(): String = codeOnly(readSource(KNOWN_HOSTS_MIGRATOR))

    private fun managerCode(): String = codeOnly(readSource(JSCH_KNOWN_HOSTS))

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根。 */
    private fun readSource(relative: String): String {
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
     * KDoc 里恰好提到被禁止的 `CoroutineScope(...)` 形态 ("各建一个 ... 才是真正的泄漏"), 直接在
     * 原文上搜索会假命中; 字符串必须保留, 否则类体里真实的 scope 构造会被一并抹掉。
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

    /** 从 [declaration] 起 (含构造器参数) 到类体配对 `}` 的区间。 */
    private fun classExtent(
        text: String,
        declaration: String,
    ): IntRange {
        val start = indexOfRequired(text, declaration)
        val ctorOpen = indexOfRequired(text, "(", fromIndex = start)
        val ctorClose = matchingParen(text, ctorOpen)
        val bodyOpen = indexOfRequired(text, "{", fromIndex = ctorClose)
        return start..matchingBrace(text, bodyOpen)
    }

    /** 每个次要构造器从 `internal constructor(` 到 `: this(...)` 委托结束的区间。 */
    private fun secondaryConstructorDelegations(text: String): List<IntRange> {
        val regions = mutableListOf<IntRange>()
        var from = 0
        while (true) {
            val marker = text.indexOf("internal constructor(", from)
            if (marker < 0) break
            val paramsOpen = marker + "internal constructor".length
            val paramsClose = matchingParen(text, paramsOpen)
            val colon = indexOfRequired(text, ":", fromIndex = paramsClose)
            val delegation = indexOfRequired(text, "this(", fromIndex = colon)
            val delegationClose = matchingParen(text, delegation + "this".length)
            regions += marker..delegationClose
            from = delegationClose + 1
        }
        return regions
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

    /** 从 [openIndex] 的 `(` 开始配对, 返回配对 `)` 的下标。 */
    private fun matchingParen(
        text: String,
        openIndex: Int,
    ): Int {
        if (openIndex !in text.indices || text[openIndex] != '(') {
            throw AssertionError("matchingParen 需要 `(` 作为起点: index=$openIndex")
        }
        var depth = 0
        var i = openIndex
        while (i < text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        throw AssertionError("从 $openIndex 开始的圆括号不配对")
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
        const val KNOWN_HOSTS_MIGRATOR =
            "src/main/java/cn/srv0/sshinjector/data/remote/ssh/KnownHostsMigrator.kt"
        const val JSCH_KNOWN_HOSTS = "src/main/java/cn/srv0/sshinjector/data/remote/ssh/JschKnownHosts.kt"
    }
}
