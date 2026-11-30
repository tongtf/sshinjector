package cn.srv0.sshinjector.data.local.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `@Database(version = N)` 与"导出 schema 目录 + 迁移注册"的一致性。
 *
 * 纯文本解析而不是反射: `@Database` 是 CLASS retention, 运行时拿不到。三件事任一漂移都会让
 * 用户升级时崩 (`Migration didn't properly handle` / `Room cannot verify the data integrity`):
 * ① 改了实体却没 bump `version`; ② bump 了 `version` 却没导出新 schema; ③ 写了迁移却忘了注册。
 */
class AppDatabaseVersionTest {
    private fun sourceFile(): File = File("src/main/java/cn/srv0/sshinjector/data/local/database/AppDatabase.kt")

    private fun schemaDir(): File = File("schemas/cn.srv0.sshinjector.data.local.database.AppDatabase")

    private fun sourceText(): String {
        val file = sourceFile()
        assertTrue("缺少 AppDatabase.kt: ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    private fun schemaVersions(): List<Int> {
        val versions = mutableListOf<Int>()
        for (file in schemaDir().listFiles().orEmpty()) {
            val match = SCHEMA_FILE_REGEX.find(file.name)
            if (match != null) {
                versions.add(match.groupValues[1].toInt())
            }
        }
        return versions
    }

    private fun declaredVersion(source: String): Int {
        val matches = VERSION_REGEX.findAll(source).map { it.groupValues[1] }.toList()
        assertEquals("@Database 里应当恰好有一个 `version = N`: $matches", 1, matches.size)
        return matches.single().toInt()
    }

    @Test
    fun `database version matches the newest exported schema`() {
        val versions = schemaVersions()
        assertTrue("schema 目录为空: ${schemaDir().absolutePath}", versions.isNotEmpty())
        assertEquals(
            "version 必须与导出 schema 的最大编号一致, 否则 Room 打开 DB 时会找不到自己的 schema 或漏跑迁移",
            versions.max(),
            declaredVersion(sourceText()),
        )
    }

    @Test
    fun `every exported schema version is contiguous`() {
        val versions = schemaVersions().sorted()
        assertTrue("schema 目录为空", versions.isNotEmpty())
        assertEquals(
            "导出 schema 必须从 1 连续到 N (中间缺号 = 某个版本的升级路径从未被导出过)",
            (1..versions.max()).toList(),
            versions,
        )
    }

    @Test
    fun `every migration step between v2 and the current version is declared and registered`() {
        val source = sourceText()
        val current = declaredVersion(source)

        // v1 没有对应的 1→2 迁移, 这是有意的: v1 初始即 v2 (1.json 只是首次导出时的历史基线,
        // Android 13 之前不可达 —— 本仓库从未发布过 version = 1 的 APK), 所以从 2 开始要求。
        // 这里仍然校验 1.json 存在 (它是对账链的起点), 只是不把它当成"必须有一条迁移"的硬检查。
        assertTrue("缺少 1.json 基线 schema", schemaDir().resolve("1.json").isFile)

        for (from in 2 until current) {
            val name = "MIGRATION_${from}_${from + 1}"
            assertTrue(
                "缺少迁移声明 `private val $name` (v$from → v${from + 1})",
                Regex("""private\s+val\s+$name\b""").containsMatchIn(source),
            )
            assertTrue(
                "迁移 $name 没有注册到 Room: 缺少 .addMigrations($name)",
                source.contains(".addMigrations($name)"),
            )
        }
    }

    private companion object {
        private val SCHEMA_FILE_REGEX = Regex("^(\\d+)\\.json$")

        private val VERSION_REGEX = Regex("""\bversion\s*=\s*(\d+)""")
    }
}
