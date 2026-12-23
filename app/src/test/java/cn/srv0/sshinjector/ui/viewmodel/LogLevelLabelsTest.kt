package cn.srv0.sshinjector.ui.viewmodel

import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.obs.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * `LogLevel.labelRes()` 的映射面门禁。
 *
 * 与 `MainViewModelFormatTest` 的多语言防线同一套路: 不手抄文案表, 而是 DOM 解析真实
 * `strings.xml`, 用 `R.string` 的字段名对齐 XML 的 `name`。锁三件事:
 * 1. 逐枚举显式映射 (互换任意两个 labelRes 必须红 —— 只断言"非空"抓不到互换);
 * 2. id 非 0 且互不相同 (两个级别共用一条文案 = 日志筛选/导出无法区分级别);
 * 3. 四语种 (`values` / `values-en` / `values-ru` / `values-zh-rCN`) 齐全且非空。
 */
class LogLevelLabelsTest {
    @Test
    fun `every log level is explicitly mapped to its label resource`() {
        val expected =
            mapOf(
                LogLevel.INFO to R.string.log_level_info,
                LogLevel.DEBUG to R.string.log_level_debug,
                LogLevel.SUCCESS to R.string.log_level_success,
                LogLevel.ERROR to R.string.log_level_error,
                LogLevel.WARNING to R.string.log_level_warning,
            )
        assertEquals(
            "新增 LogLevel 必须在本测试显式登记 labelRes 映射",
            LogLevel.entries.toSet(),
            expected.keys,
        )
        expected.forEach { (level, res) ->
            assertEquals("LogLevel.${level.name}.labelRes 映射被改动或互换", res, level.labelRes())
        }
    }

    @Test
    fun `label resource ids are non zero and distinct`() {
        val ids = LogLevel.entries.map { it.labelRes() }
        assertTrue("labelRes 不得返回 0 (无效资源): $ids", ids.all { it != 0 })
        assertEquals("每个级别必须有独立的 R.string id, 实际: $ids", ids.size, ids.toSet().size)
    }

    @Test
    fun `every locale declares a non blank label for each level`() {
        locales.forEach { locale ->
            val strings = stringsIn(locale)
            val missing =
                LogLevel.entries
                    .map { fieldNameOf(it.labelRes()) }
                    .filter { strings[it].isNullOrBlank() }
            assertTrue("$locale 缺日志级别文案 (或为空): $missing", missing.isEmpty())
        }
    }

    private companion object {
        private val resDir = File("src/main/res")
        private val locales = listOf("values", "values-en", "values-ru", "values-zh-rCN")

        /** 某个 locale 目录里 `strings.xml` 的 `name -> 文案`。 */
        private fun stringsIn(localeDir: String): Map<String, String> {
            requireAppWorkingDir()
            val file = File(resDir, "$localeDir/strings.xml")
            assertTrue("$file 不存在", file.isFile)
            val nodes =
                DocumentBuilderFactory
                    .newInstance()
                    .newDocumentBuilder()
                    .parse(file)
                    .getElementsByTagName("string")
            val strings = HashMap<String, String>()
            for (i in 0 until nodes.length) {
                val element = nodes.item(i) as Element
                val name = element.getAttribute("name")
                if (name.isNotEmpty()) strings[name] = element.textContent
            }
            return strings
        }

        /** `R.string` id → 字段名 (= XML 里的 `name`), 与 `MainViewModelFormatTest.fieldNameOf` 同口径。 */
        private fun fieldNameOf(id: Int): String =
            R.string::class.java.declaredFields
                .firstOrNull { field ->
                    field.isAccessible = true
                    field.getInt(null) == id
                }?.name
                ?: throw AssertionError("R.string 里找不到 id 0x${Integer.toHexString(id)} 对应的字段")

        /**
         * 工作目录哨兵: 只有 cwd = `app/` 时相对路径 `src/main/res` 才成立。
         * 换 IDE/CI 工作目录后这里必须先红, 否则"读不到资源"会被误判成通过。
         */
        private fun requireAppWorkingDir() {
            assertTrue(
                "working dir must be app/ (cwd=${File(".").absolutePath}, " +
                    "expected ${resDir.absolutePath} to be a directory)",
                resDir.isDirectory,
            )
        }
    }
}
