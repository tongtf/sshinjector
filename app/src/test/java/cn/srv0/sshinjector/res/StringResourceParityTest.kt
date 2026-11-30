package cn.srv0.sshinjector.res

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * L2-4 的机器化: 每个资源文件在各 locale 下的 key 必须一致。
 *
 * 覆盖范围 = 默认 `values/` 与 `values-{en,ru,zh-rCN}/` 下的四份文件:
 * `strings.xml` + 三个拆分文件 (`strings_domain_routing` / `strings_log_routing` / `strings_routing_editor`)。
 *
 * 规则:
 * - 默认 `values/` 里 `translatable="false"` 的条目**允许**只存在于默认文件
 *   (`settings_license_content` 就是这种情况 —— 人工核对容易误判成"漏翻译");
 * - 其余 key: 三个语言文件必须全部覆盖;
 * - 语言文件里不允许出现默认文件没有的孤儿 key (拼错 = 永远不生效)。
 */
class StringResourceParityTest {
    private val resDir = File("src/main/res")
    private val locales = listOf("values-en", "values-ru", "values-zh-rCN")

    /** 与 `values/` 同名的四份文件都要做 parity —— 拆分后别只盯 `strings.xml`。 */
    private val resourceFiles =
        listOf(
            "strings.xml",
            "strings_domain_routing.xml",
            "strings_log_routing.xml",
            "strings_routing_editor.xml",
        )

    /**
     * 工作目录哨兵: 单测从这里读的是相对路径 `src/main/res`, 只有 cwd = `app/` 时成立。
     * 显式断言比"文件为空/不存在"更早、更明确地失败, 避免换 IDE 工作目录后亮绿灯。
     */
    private fun requireAppWorkingDir() {
        assertTrue(
            "working dir must be app/ (cwd=${File(".").absolutePath}, " +
                "expected ${resDir.absolutePath} to be a directory) — 换 IDE/CI 工作目录后这里必须先红, " +
                "否则相对路径读不到文件会被误判成通过",
            resDir.isDirectory,
        )
    }

    private fun readStrings(file: File): Map<String, Boolean> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val out = LinkedHashMap<String, Boolean>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            if (name.isEmpty()) continue
            out[name] = el.getAttribute("translatable").lowercase() != "false"
        }
        return out
    }

    @Test
    fun `localized files cover every translatable default key`() {
        requireAppWorkingDir()
        for (fileName in resourceFiles) {
            val baseFile = File(resDir, "values/$fileName")
            assertTrue("values/$fileName 不存在 (拆分文件没加进来?)", baseFile.isFile)
            val base = readStrings(baseFile)
            assertTrue("values/$fileName 为空或路径不对", base.isNotEmpty())
            for (locale in locales) {
                val file = File(resDir, "$locale/$fileName")
                assertTrue("$locale/$fileName 不存在", file.isFile)
                val localized = readStrings(file)
                val missing = base.filterValues { it }.keys - localized.keys
                assertTrue("$locale/$fileName 缺少默认文案: $missing", missing.isEmpty())
            }
        }
    }

    @Test
    fun `localized files have no orphan keys`() {
        requireAppWorkingDir()
        for (fileName in resourceFiles) {
            val baseFile = File(resDir, "values/$fileName")
            assertTrue("values/$fileName 不存在 (拆分文件没加进来?)", baseFile.isFile)
            val base = readStrings(baseFile)
            for (locale in locales) {
                val file = File(resDir, "$locale/$fileName")
                assertTrue("$locale/$fileName 不存在", file.isFile)
                val localized = readStrings(file)
                val orphan = localized.keys - base.keys
                assertTrue("$locale/$fileName 有默认文件不存在的 key (拼错?): $orphan", orphan.isEmpty())
            }
        }
    }
}
