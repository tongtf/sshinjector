package cn.srv0.sshinjector.res

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * L2-4 的机器化: 每个资源文件在各 locale 下的 key 必须一致,
 * 且译文不得为空/照抄默认语言。
 *
 * 覆盖范围 = 默认 `values/` 与 `values-{en,ru,zh-rCN}/` 下的四份文件:
 * `strings.xml` + 三个拆分文件 (`strings_domain_routing` / `strings_log_routing` / `strings_routing_editor`)。
 *
 * 规则:
 * - 默认 `values/` 里 `translatable="false"` 的条目**允许**只存在于默认文件
 *   (`settings_license_content` 就是这种情况 —— 人工核对容易误判成"漏翻译");
 * - 其余 key: 三个语言文件必须全部覆盖;
 * - 语言文件里不允许出现默认文件没有的孤儿 key (拼错 = 永远不生效);
 * - 每个本地化值非空;
 * - `en` / `ru` 不得逐字照抄默认 (中文) 文案, 例外仅限 [languageNeutralKeys]
 *   (专有名词 / 缩写 / 占位符 / 语言自称等, 翻译成任何语言都应当相同)。
 */
class StringResourceParityTest {
    private val resDir = File("src/main/res")
    private val locales = listOf("values-en", "values-ru", "values-zh-rCN")

    /** 与默认语言不同、必须真正翻译的两个 locale (`values-zh-rCN` 与默认同语言, 不参与)。 */
    private val translatedLocales = listOf("values-en", "values-ru")

    /** 与 `values/` 同名的四份文件都要做 parity —— 拆分后别只盯 `strings.xml`。 */
    private val resourceFiles =
        listOf(
            "strings.xml",
            "strings_domain_routing.xml",
            "strings_log_routing.xml",
            "strings_routing_editor.xml",
        )

    /**
     * 允许与默认文案**逐字相同**的 key (显式白名单, 且只对 en/ru 生效)。
     *
     * 全部是"跨语言同形"的合法项:
     * - 专有名词 / 缩写: `app_name`, `dashboard_ipv4/ipv6/cpu`, `settings_mtu`, `server_mtu`,
     *   `settings_github`, `settings_github_url`, `settings_license*`, `domain_list_url_hint`, `server_mtu_info`;
     * - 通用占位符: `server_placeholder_*`, `wizard_placeholder_login_*`,
     *   `settings_probe_url_hint`, `settings_ad_block_remote_hint`, `multi_exit_rules_placeholder`;
     * - 语言自称: `language_chinese/english/russian` (各自用母语书写, 与默认语言无关)。
     *
     * 新增"确实跨语言同形"的文案时在此登记;
     * 普通的漏翻译必须在这里红, 不允许无脑扩充。
     */
    private val languageNeutralKeys =
        setOf(
            "app_name",
            "dashboard_ipv4",
            "dashboard_ipv6",
            "dashboard_cpu",
            "settings_mtu",
            "server_mtu",
            "server_mtu_info",
            "settings_github",
            "settings_github_url",
            "settings_license",
            "settings_license_dialog_title",
            "domain_list_url_hint",
            "settings_probe_url_hint",
            "settings_ad_block_remote_hint",
            "multi_exit_rules_placeholder",
            "domain_list_url_placeholder",
            "routing_domain_placeholder",
            "server_placeholder_host",
            "server_placeholder_port",
            "server_placeholder_username",
            "server_placeholder_socks",
            "wizard_placeholder_login_username",
            "wizard_placeholder_login_password",
            "language_chinese",
            "language_english",
            "language_russian",
        )

    private data class StringEntry(
        val translatable: Boolean,
        val value: String,
    )

    /**
     * 工作目录哨兵: 单测从这里读的是相对路径 `src/main/res`, 只有 cwd = `app/` 时成立。
     * 显式断言比"文件为空/不存在"更早、更明确地失败, 避免换 IDE 工作目录后亮绿灯。
     */
    private fun requireAppWorkingDir() {
        assertTrue(
            "working dir must be app/ (cwd=${File(".").absolutePath}, " +
                "expected ${resDir.absolutePath} to be a directory) — " +
                "换 IDE/CI 工作目录后这里必须先红, " +
                "否则相对路径读不到文件会被误判成通过",
            resDir.isDirectory,
        )
    }

    private fun readStrings(file: File): Map<String, StringEntry> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val out = LinkedHashMap<String, StringEntry>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            if (name.isEmpty()) continue
            out[name] =
                StringEntry(
                    translatable = el.getAttribute("translatable").lowercase() != "false",
                    value = el.textContent,
                )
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
                val missing = base.filterValues { it.translatable }.keys - localized.keys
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

    @Test
    fun `every localized value is non-blank`() {
        requireAppWorkingDir()
        for (fileName in resourceFiles) {
            for (locale in locales) {
                val file = File(resDir, "$locale/$fileName")
                assertTrue("$locale/$fileName 不存在", file.isFile)
                val localized = readStrings(file)
                val blank = localized.filterValues { it.value.isBlank() }.keys
                assertTrue("$locale/$fileName 存在空白译文 (会显示为空): $blank", blank.isEmpty())
            }
        }
    }

    @Test
    fun `en and ru must not copy the default language verbatim`() {
        requireAppWorkingDir()
        for (fileName in resourceFiles) {
            val baseFile = File(resDir, "values/$fileName")
            assertTrue("values/$fileName 不存在", baseFile.isFile)
            val base = readStrings(baseFile)
            for (locale in translatedLocales) {
                val file = File(resDir, "$locale/$fileName")
                assertTrue("$locale/$fileName 不存在", file.isFile)
                val localized = readStrings(file)
                val copied =
                    localized
                        .filter { (key, entry) ->
                            key !in languageNeutralKeys &&
                                base[key]?.value == entry.value &&
                                entry.value.isNotBlank()
                        }.keys
                assertTrue(
                    "$locale/$fileName 有译文与默认语言逐字相同 (漏翻译?), " +
                        "若确实跨语言同形请登记到 languageNeutralKeys: $copied",
                    copied.isEmpty(),
                )
            }
        }
    }
}
