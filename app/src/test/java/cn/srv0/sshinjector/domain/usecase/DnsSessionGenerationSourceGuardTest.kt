package cn.srv0.sshinjector.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * DNS 会话代际的**来源**结构守卫 (纯 JVM, 只读源码文本)。
 *
 * 行为面由 `DnsDeliveryGenerationTest` / `DnsInterceptorTest` 的代际用例覆盖; 这里守的是
 * "删一行照样编译、出错只能靠真机日志倒推"的结构不变量:
 *
 * 1. `VpnTunIo.startTunWriter` 从顶层 `dnsSessionGeneration` 取样出口标签, 不经
 *    `DnsInterceptor` 静态访问代际;
 * 2. `DnsInterceptor.sessionGeneration` 只是指向进程级存储的实例别名, 存储本身是顶层
 *    `dnsSessionGeneration` (嵌套类 `DnsResponse` 拿不到外层实例);
 * 3. 全仓主源码零处 `DnsInterceptor.sessionGeneration` 静态访问, 且存储只有一处声明;
 * 4. `DnsResponse.generation` 的文档写明它是**来源会话**的值, 不是构造时现读。
 *
 * 与 `DnsDeliveryGenerationSourceGuardTest` 同一套读源码方式: 兼容 cwd = `app/` 与仓库根,
 * 找不到文件就带绝对路径失败, 绝不静默跳过。
 */
class DnsSessionGenerationSourceGuardTest {
    @Test
    fun `writer tag is sampled from the process level generation`() {
        val code = codeOnly(readSource(VPN_TUN_IO))
        val start = indexOfRequired(code, START_TUN_WRITER)
        val sample = indexOfRequired(code, SAMPLE, fromIndex = start)
        val handOff = indexOfRequired(code, "sessionTag = sessionTag,", fromIndex = start)
        val writer = indexOfRequired(code, "tunWriter =", fromIndex = start)

        assertTrue(
            "startTunWriter 必须先取样 `$SAMPLE` 再建出口 (出口身份创建时定死, 生命周期内不可变): " +
                "sample=$sample writer=$writer",
            sample < writer,
        )
        assertTrue(
            "取样到的 sessionTag 必须交给 TunWriter (否则标签与出口身份脱钩): sample=$sample handOff=$handOff",
            sample < handOff,
        )
        assertTrue(
            "VpnTunIo 必须直接 import 顶层 dnsSessionGeneration (而不是经 DnsInterceptor 取): " +
                code.lines().filter { it.startsWith("import") && it.contains("dnsSessionGeneration") },
            code.contains("import cn.srv0.sshinjector.domain.vpn.dnsSessionGeneration"),
        )
        val staticAccess = Regex(STATIC_ACCESS).findAll(code).map { it.value }.toList()
        assertTrue(
            "VpnTunIo.kt 不得静态访问 DnsInterceptor.sessionGeneration (实例成员经类名访问 = 编译错/遮蔽): " +
                staticAccess,
            staticAccess.isEmpty(),
        )
    }

    @Test
    fun `instance alias points at the process level storage`() {
        val code = codeOnly(readSource(DNS_INTERCEPTOR))
        val alias = "internal val sessionGeneration: AtomicLong = dnsSessionGeneration"

        assertTrue(
            "DnsInterceptor 必须声明实例别名 `$alias` (嵌套类 DnsResponse 拿不到外层实例): " +
                code.lines().filter { it.contains("sessionGeneration") },
            Regex("""(?m)^\s*${Regex.escape(alias)}\s*$""").containsMatchIn(code),
        )
        val topLevel = "internal val dnsSessionGeneration = AtomicLong(0)"
        assertTrue(
            "顶层存储必须以列 0 声明 `$topLevel` (缩进在类内 = 不再是进程级唯一存储): " +
                code.lines().filter { it.contains("dnsSessionGeneration") },
            Regex("""(?m)^${Regex.escape(topLevel)}\s*$""").containsMatchIn(code),
        )
    }

    @Test
    fun `main sources never access the generation through DnsInterceptor`() {
        val files = mainSources()
        assertTrue(
            "扫描集合必须覆盖真实源码树 (找到 ${files.size} 个 .kt, 需同时含 DnsInterceptor.kt 与 VpnTunIo.kt)",
            files.any { it.name == "DnsInterceptor.kt" } && files.any { it.name == "VpnTunIo.kt" },
        )
        val pattern = Regex(STATIC_ACCESS)
        val offenders =
            files.flatMap { file ->
                pattern.findAll(codeOnly(file.readText())).map { "${file.name}:${it.value}" }.toList()
            }
        assertTrue(
            "主源码不得静态访问 DnsInterceptor.sessionGeneration " +
                "(代际只能经顶层 dnsSessionGeneration 或实例内部读写): $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `DnsResponse generation is documented as the origin session value`() {
        val raw = readSource(DNS_INTERCEPTOR)
        val anchor = indexOfRequired(raw, "val generation: Long,")
        val kdocStart = raw.lastIndexOf("/**", anchor)
        assertTrue("val generation 之前必须有 KDoc (来源语义只靠它表达): anchor=$anchor", kdocStart >= 0)
        val kdocEnd = indexOfRequired(raw, "*/", fromIndex = kdocStart)
        assertTrue(
            "最近的 KDoc 必须是 val generation 的紧邻文档 (中间不得夹其它声明): " +
                raw.substring(kdocEnd + 2, anchor).trim(),
            raw.substring(kdocEnd + 2, anchor).isBlank(),
        )
        val kdoc = raw.substring(kdocStart, kdocEnd + 2)
        listOf(
            "组包时的会话代际",
            "**没有默认值, 每个构造点必须显式传入**",
            "`pending.generation`",
            "入口处**一次**捕获",
            "绝不在此刻重读",
        ).forEach { marker ->
            assertTrue("DnsResponse.generation 的 KDoc 必须说明来源 (缺 `$marker`): $kdoc", kdoc.contains(marker))
        }
        assertTrue(
            "KDoc 必须写明构造时现读的默认参数已删除 (否则 reset 后构造的旧应答会带新代际): $kdoc",
            kdoc.contains("默认 `dnsSessionGeneration.get()`") && kdoc.contains("已删除"),
        )
        assertTrue(
            "DnsResponse.generation 不得有默认值 (`= dnsSessionGeneration...` = 构造时现读): anchor=$anchor",
            !raw.contains("generation: Long = dnsSessionGeneration"),
        )
    }

    @Test
    fun `the process level generation is declared exactly once across main sources`() {
        val pattern = Regex("""\bval dnsSessionGeneration\b""")
        val declarations =
            mainSources().flatMap { file ->
                pattern.findAll(codeOnly(file.readText())).map { "${file.name}:${it.value}" }.toList()
            }
        assertEquals(
            "dnsSessionGeneration 全仓必须恰好一处 val 声明 (两份存储 = 一个代际被推进两次或漏推进): " +
                declarations,
            1,
            declarations.size,
        )
    }

    @Test
    fun `missing source fails with resolved absolute paths`() {
        val missing = "src/main/java/cn/srv0/sshinjector/domain/obs/DoesNotExist.kt"
        val failure = assertThrows(AssertionError::class.java) { readFirstExisting(listOf(missing)) }
        val message = failure.message.orEmpty()

        assertTrue(
            "缺文件时必须报解析后的绝对路径 (cwd=${File(".").absolutePath}): $message",
            message.contains(File(missing).absolutePath),
        )
        assertTrue(
            "缺文件时必须带上 cwd 便于判读 (cwd=${File(".").absolutePath}): $message",
            message.contains("cwd=${File(".").absolutePath}"),
        )
    }

    private fun mainSources(): List<File> =
        resolveDir(MAIN_SOURCES)
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()

    private fun resolveDir(relative: String): File {
        val candidates = listOf(File(relative), File("app/$relative"))
        val dir = candidates.firstOrNull { it.isDirectory }
        if (dir == null) {
            throw AssertionError(
                "缺少源码目录 $relative (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { it.absolutePath },
            )
        }
        return dir
    }

    /** 读生产源码; 兼容 cwd = `app/` (Gradle) 与 cwd = 仓库根。 */
    private fun readSource(relative: String): String = readFirstExisting(listOf(relative, "app/$relative"))

    private fun readFirstExisting(candidates: List<String>): String {
        val file = candidates.map(::File).firstOrNull { it.isFile }
        if (file == null) {
            throw AssertionError(
                "缺少源码文件 (cwd=${File(".").absolutePath}); 已尝试: " +
                    candidates.joinToString { File(it).absolutePath },
            )
        }
        return file.readText()
    }

    /**
     * 去掉注释、保留字符串原文的代码视图。
     *
     * KDoc 里会提到 `DnsInterceptor.sessionGeneration` / `dnsSessionGeneration.get()` 这类被守卫的
     * 标记, 直接在原文上搜索会产生假命中; 字符串必须保留, 断言才看得到字面量。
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

    private companion object {
        const val VPN_TUN_IO = "src/main/java/cn/srv0/sshinjector/domain/usecase/VpnTunIo.kt"
        const val DNS_INTERCEPTOR = "src/main/java/cn/srv0/sshinjector/domain/vpn/DnsInterceptor.kt"
        const val MAIN_SOURCES = "src/main/java"
        const val START_TUN_WRITER = "internal fun VpnController.startTunWriter("
        const val SAMPLE = "val sessionTag = dnsSessionGeneration.get()"

        /** 静态访问 = 类名点成员, 且成员名后不再接标识符 (`sessionGenerationForTest` 不算)。 */
        const val STATIC_ACCESS = """DnsInterceptor\.sessionGeneration(?!\w)"""
    }
}
