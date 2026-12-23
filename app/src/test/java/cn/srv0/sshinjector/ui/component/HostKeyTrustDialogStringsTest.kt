package cn.srv0.sshinjector.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * [HostKeyTrustDialog] 的 i18n 契约 (纯 JVM: JDK DOM 解析器 + JUnit, 不碰 Compose / Android framework)。
 *
 * 对话框引用 7 个 `host_key_trust_*` key, 本用例锁住:
 * - 四份 locale (`values` / `values-en` / `values-ru` / `values-zh-rCN`) 都声明这 7 个 key 且恰好一次;
 * - 占位符跨语言一致且与调用契约相同 (`host` 传 host + port → `%1$s` + `%2$d`,
 *   `key_type` 传 keyType → `%1$s`, 其余无占位符): 少一个参数 `String.format` 直接抛异常,
 *   漏掉占位符则把原文/参数原样显示给用户;
 * - 没有空白文案, 没有多余/未编号的格式符;
 * - 标题 / 确认 / 取消在每种语言里两两不同 (互换任意两条也要红)。
 *
 * 与 `MainViewModelFormatTest` 同一套做法: 直接解析 `src/main/res` 下的真实 XML,
 * 工作目录必须是 `app/`。
 */
class HostKeyTrustDialogStringsTest {
    @Test
    fun `all seven keys exist exactly once in every locale`() {
        LOCALES.forEach { locale ->
            val counts = trustStringNodes(locale).groupingBy { it.getAttribute("name") }.eachCount()
            assertEquals("$locale: host_key_trust_* key set drifted", EXPECTED_KEYS, counts.keys)
            EXPECTED_KEYS.forEach { key ->
                assertEquals("$locale: <string name=\"$key\"> must be declared exactly once", 1, counts[key] ?: 0)
            }
        }
    }

    @Test
    fun `placeholder contract registers every locked key`() {
        assertEquals(
            "新增 host_key_trust_* key 必须在本用例显式登记占位符契约 (缺失/互换都要能判红)",
            EXPECTED_KEYS,
            EXPECTED_PLACEHOLDERS.keys,
        )
    }

    @Test
    fun `placeholders match the dialog contract in every locale`() {
        LOCALES.forEach { locale ->
            val values = trustValues(locale)
            EXPECTED_PLACEHOLDERS.forEach { (key, expected) ->
                assertEquals(
                    "$locale/$key: placeholder set drifted (host needs %1\$s + %2\$d, key_type %1\$s)",
                    expected,
                    placeholdersIn(values.getValue(key)),
                )
            }
        }
    }

    @Test
    fun `placeholder sets are identical across locales per key`() {
        val default = trustValues("values")
        LOCALES.forEach { locale ->
            val values = trustValues(locale)
            EXPECTED_KEYS.forEach { key ->
                assertEquals(
                    "$locale/$key: placeholders must match values/ exactly (a mismatch breaks String.format)",
                    placeholdersIn(default.getValue(key)),
                    placeholdersIn(values.getValue(key)),
                )
            }
        }
    }

    @Test
    fun `no translation is blank`() {
        LOCALES.forEach { locale ->
            trustValues(locale).forEach { (key, text) ->
                assertTrue("$locale/$key: value must not be blank", text.isNotBlank())
            }
        }
    }

    @Test
    fun `no unexpected format specifier appears`() {
        LOCALES.forEach { locale ->
            val values = trustValues(locale)
            EXPECTED_KEYS.forEach { key ->
                val text = values.getValue(key)
                val allowed = EXPECTED_PLACEHOLDERS.getValue(key)
                val found = placeholdersIn(text)
                found.forEach { specifier ->
                    assertTrue(
                        "$locale/$key: unexpected format specifier '$specifier' in \"$text\"",
                        specifier in allowed,
                    )
                }
                assertEquals(
                    "$locale/$key: every '%' must belong to a matched specifier (stray/unescaped %) in \"$text\"",
                    text.count { it == '%' },
                    found.sumOf { specifier -> specifier.count { it == '%' } },
                )
            }
        }
    }

    @Test
    fun `title confirm and cancel are pairwise distinct in every locale`() {
        LOCALES.forEach { locale ->
            val values = trustValues(locale)
            val title = values.getValue("host_key_trust_title")
            val confirm = values.getValue("host_key_trust_confirm")
            val cancel = values.getValue("host_key_trust_cancel")
            assertNotEquals("$locale: title and confirm must differ", title, confirm)
            assertNotEquals("$locale: title and cancel must differ", title, cancel)
            assertNotEquals("$locale: confirm and cancel must differ", confirm, cancel)
        }
    }

    @Test
    fun `dialog source references exactly the locked key set`() {
        val source = File("src/main/java/cn/srv0/sshinjector/ui/component/HostKeyTrustDialog.kt")
        assertTrue("$source 不存在 (单测工作目录必须是 app/)", source.isFile)
        val referenced =
            Regex("""R\.string\.(host_key_trust_\w+)""")
                .findAll(source.readText())
                .map { it.groupValues[1] }
                .toSet()
        assertEquals(
            "HostKeyTrustDialog.kt 引用的 key 与锁定集合不一致 (新增/删除文案必须同步本用例)",
            EXPECTED_KEYS,
            referenced,
        )
    }

    private companion object {
        private const val KEY_PREFIX = "host_key_trust_"

        private val resDir = File("src/main/res")

        private val LOCALES = listOf("values", "values-en", "values-ru", "values-zh-rCN")

        /** 对话框引用的 7 个 key, 与 `HostKeyTrustDialog.kt` 的 `stringResource` 一一对应。 */
        private val EXPECTED_KEYS =
            setOf(
                "host_key_trust_title",
                "host_key_trust_host",
                "host_key_trust_key_type",
                "host_key_trust_fingerprint_label",
                "host_key_trust_hint",
                "host_key_trust_confirm",
                "host_key_trust_cancel",
            )

        /**
         * 每个 key 允许且必须出现的占位符。`host` 由调用点传 `(host, port)` 两个参数,
         * `key_type` 传一个; 其余文案在对话框里不带参数。
         */
        private val EXPECTED_PLACEHOLDERS =
            mapOf(
                "host_key_trust_title" to emptySet(),
                "host_key_trust_host" to setOf("%1\$s", "%2\$d"),
                "host_key_trust_key_type" to setOf("%1\$s"),
                "host_key_trust_fingerprint_label" to emptySet(),
                "host_key_trust_hint" to emptySet(),
                "host_key_trust_confirm" to emptySet(),
                "host_key_trust_cancel" to emptySet(),
            )

        /**
         * Java/Android 格式符 (位置参数可选, 允许 flags/宽度/精度)。用它扫描是为了让
         * "`%s` 忘写编号" / "`%o` 之类的意外转换" 也落进同一个判定, 而不是只白名单已知串。
         * 用字符类包住美元符号, 既避开 Kotlin 字符串模板, 又让它在正则里是字面量而不是行尾锚点。
         */
        private val SPECIFIER = Regex("""%(?:\d+[$])?[-#+ 0,(<]*\d*(?:\.\d+)?[a-zA-Z%]""")

        /** 某个 locale 目录里全部 `<string>` 节点 (保留重复声明, 供计数用)。 */
        private fun stringNodesIn(localeDir: String): List<Element> {
            val file = File(resDir, "$localeDir/strings.xml")
            assertTrue("$file 不存在 (单测工作目录必须是 app/)", file.isFile)
            val nodes =
                DocumentBuilderFactory
                    .newInstance()
                    .newDocumentBuilder()
                    .parse(file)
                    .getElementsByTagName("string")
            return (0 until nodes.length).map { nodes.item(it) as Element }
        }

        private fun trustStringNodes(localeDir: String): List<Element> =
            stringNodesIn(localeDir).filter { it.getAttribute("name").startsWith(KEY_PREFIX) }

        /** `name → 文案`; 顺带断言 key 集合没有漂移, 后续用例取值时不会静默拿到 null。 */
        private fun trustValues(localeDir: String): Map<String, String> {
            val values = trustStringNodes(localeDir).associate { it.getAttribute("name") to it.textContent }
            assertEquals("$localeDir: host_key_trust_* key set drifted", EXPECTED_KEYS, values.keys)
            return values
        }

        private fun placeholdersIn(text: String): Set<String> = SPECIFIER.findAll(text).map { it.value }.toSet()
    }
}
