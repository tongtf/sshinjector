package cn.srv0.sshinjector.data.local.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * 迁移 SQL 的**真实方言回归** (JVM 上用 sqlite-jdbc 建库跑一遍)。
 *
 * 为什么需要它: `androidTest` 的 `MigrationTestHelper` 不在 CI 里跑, 而 `ProxyExitSchemaTest`
 * 只做文本比对 —— 两者都发现不了"SQL 语法在新版 SQLite 上合法, 在老版本上不合法"这类问题。
 * 真机是 **Android 13 = SQLite 3.32**, 而开发机上的 sqlite-jdbc 是 3.47: 3.35 引入的
 * `DROP COLUMN` / `STRICT` / `RETURNING` 在这里**不会报错**, 所以必须显式守卫
 * (见 `newSyntaxIsNotUsedInRecentMigrations`)。
 *
 * 数据面等价性靠"原文一字未改" + `AppDatabaseVersionTest`; 这里只管"这份原文跑得通,
 * 且跑完的列/默认值/索引与 v6/v7 的实体定义一致"。
 */
class MigrationSqlTest {
    private fun schemaFile(version: Int): File {
        val dir = "schemas/cn.srv0.sshinjector.data.local.database.AppDatabase"
        return File(dir, "$version.json")
    }

    /**
     * 用导出 schema 里的 `createSql` 建出 v5 库。
     *
     * 不从 Kotlin 源码里拼 DDL: 那是被测对象自己; 也不用 `org.json` (单测里是抛异常的桩)。
     * `${TABLE_NAME}` 是 Room 的占位符, 替换成实体自己的表名。
     */
    private fun createV5Database(): Connection {
        val file = schemaFile(5)
        assertTrue("缺少导出 schema: ${file.absolutePath}", file.isFile)
        val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        val statement = connection.createStatement()
        try {
            for ((table, createSql) in parseTables(file.readText())) {
                val sql = createSql.replace(TABLE_NAME_PLACEHOLDER, table)
                assertTrue("5.json 的 createSql 未替换模板: $sql", !sql.contains("TABLE_NAME"))
                statement.execute(sql)
            }
        } finally {
            statement.close()
        }
        return connection
    }

    /** 从 Room 导出的 json 文本里抽出 (tableName, createSql) 对。 */
    private fun parseTables(json: String): List<Pair<String, String>> {
        val tables = mutableListOf<Pair<String, String>>()
        TABLE_NAME_REGEX.findAll(json).forEach { match ->
            val table = match.groupValues[1]
            val rest = json.substring(match.range.last + 1)
            val sqlMatch = CREATE_SQL_REGEX.find(rest)
            requireNotNull(sqlMatch) { "5.json 里表 $table 没有 createSql" }
            tables.add(table to unescapeJson(sqlMatch.groupValues[1]))
        }
        return tables
    }

    /**
     * json 字符串反转义: 只需要 `\"` 与 `\n` 这两类 (Room 的 DDL 里不会有别的转义),
     * 其余 `\X` 原样保留 —— 宁可让 SQL 报错暴露, 也不要猜着改 SQL 文本。
     */
    private fun unescapeJson(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"' -> out.append('"')
                    'n' -> out.append('\n')
                    '\\' -> out.append('\\')
                    else -> out.append(c).append(next)
                }
                i += 2
            } else {
                out.append(c)
                i += 1
            }
        }
        return out.toString()
    }

    private fun run(
        connection: Connection,
        statements: List<String>,
    ) {
        connection.createStatement().use { statement ->
            statements.forEach { sql -> statement.execute(sql) }
        }
    }

    private fun columns(
        connection: Connection,
        table: String,
    ): List<String> {
        val names = mutableListOf<String>()
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(`$table`)").use { rows ->
                while (rows.next()) {
                    names.add(rows.getString("name"))
                }
            }
        }
        return names
    }

    private fun sourceColumn(
        connection: Connection,
        table: String,
    ): Map<String, Any?> {
        var notNull = 0
        var defaultValue: String? = null
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(`$table`)").use { rows ->
                while (rows.next()) {
                    if (rows.getString("name") == "source") {
                        notNull = rows.getInt("notnull")
                        defaultValue = rows.getString("dflt_value")
                    }
                }
            }
        }
        return mapOf("notnull" to notNull, "dflt_value" to defaultValue)
    }

    @Test
    fun `sqlite jdbc provides a usable sqlite`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT sqlite_version()").use { rows ->
                    assertTrue("sqlite_version() 没有返回行", rows.next())
                    val version = rows.getString(1)
                    assertNotNull(version)
                    assertTrue("sqlite_version() 返回了空串", version.isNotEmpty())
                    println("[MigrationSqlTest] sqlite-jdbc = SQLite $version (真机 Android 13 = 3.32)")
                }
            }
        }
    }

    @Test
    fun `v3 to v4 rebuild matches the exported schema and keeps existing rows`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            val createSql =
                parseTables(schemaFile(3).readText())
                    .first { it.first == "servers" }
                    .second
                    .replace(TABLE_NAME_PLACEHOLDER, "servers")
            connection.createStatement().use { it.execute(createSql) }
            connection.createStatement().use {
                it.execute(
                    "INSERT INTO `servers` (`name`,`host`,`port`,`username`,`keyAlias`,`keyAlgorithm`," +
                        "`isActive`,`mtu`,`keepAliveInterval`,`enableIPv6`,`dnsMode`,`remoteDnsServer`," +
                        "`tunnelType`,`createdAt`,`updatedAt`) VALUES " +
                        "('n','example.com',22,'u','k','ECDSA_P256',0,1500,30,1,'REMOTE','','socks5',1,2)",
                )
            }

            // 库已经是 v3 (含 tunnelType/tunnelConfigJson), 只需跑 3→4
            run(connection, MigrationSql.M3_4)

            val cols = columns(connection, "servers")
            assertTrue("v4 必须有 socksPort", cols.contains("socksPort"))
            assertFalse("v4 不得再保留 tunnelType", cols.contains("tunnelType"))
            assertFalse("v4 不得再保留 tunnelConfigJson", cols.contains("tunnelConfigJson"))
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT `name`, `socksPort` FROM `servers`").use { rows ->
                    assertTrue(rows.next())
                    assertEquals("n", rows.getString("name"))
                    assertEquals(1080, rows.getInt("socksPort"))
                }
            }
        }
    }

    @Test
    fun `newSyntaxIsNotUsedInRecentMigrations`() {
        // Android 13 的 SQLite 是 3.32: 3.35 才有的 DROP COLUMN / STRICT / RETURNING 会直接
        // 报语法错 (升级崩在用户手机上, 无补救)。开发机的 3.47 不报, 所以只能靠文本守卫。
        val forbidden = listOf("DROP COLUMN", "STRICT", "RETURNING")
        val recent =
            mapOf(
                "M2_3" to MigrationSql.M2_3,
                "M3_4" to MigrationSql.M3_4,
                "M5_6" to MigrationSql.M5_6,
                "M6_7" to MigrationSql.M6_7,
            )
        for ((name, statements) in recent) {
            for (sql in statements) {
                val normalized = sql.uppercase()
                for (keyword in forbidden) {
                    assertTrue(
                        "$name 用了 SQLite 3.35+ 语法 `$keyword` (Android 13 = 3.32 不支持): $sql",
                        !normalized.contains(keyword),
                    )
                }
            }
        }
    }

    @Test
    fun `v5 to v7 migrations produce the exported tables`() {
        createV5Database().use { connection ->
            run(connection, MigrationSql.M5_6)
            run(connection, MigrationSql.M6_7)

            assertEquals(
                "app_usage_daily 的列与 v6/v7 实体不一致 (Room 会在升级时抛 Migration didn't properly handle)",
                listOf(
                    "uid",
                    "day",
                    "upBytes",
                    "downBytes",
                    "conns",
                    "peakConns",
                    "activeMs",
                    "pkg",
                    "lastSeen",
                ),
                columns(connection, "app_usage_daily"),
            )

            val appLimitsColumns = listOf("uid", "category", "maxConns", "updatedAt", "source")
            assertEquals(
                "app_limits 的列与 v7 实体不一致",
                appLimitsColumns.sorted(),
                columns(connection, "app_limits").sorted(),
            )

            val source = sourceColumn(connection, "app_limits")
            // Room 的实体没写 defaultValue, 所以这条 DEFAULT 只用于老行回填; 值必须是字符串字面量
            // `'MANUAL'` (PRAGMA 会把带引号的字面量原样回显, 没有引号就会退回成数字/空)。
            assertEquals("source 列必须是 NOT NULL", 1, source["notnull"])
            assertEquals("source 列的默认值必须写回 'MANUAL'", "'MANUAL'", source["dflt_value"])
        }
    }

    @Test
    fun `v5 to v7 migrations create the day index`() {
        createV5Database().use { connection ->
            run(connection, MigrationSql.M5_6)
            run(connection, MigrationSql.M6_7)

            val indices = mutableListOf<String>()
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA index_list(`app_usage_daily`)").use { rows ->
                    while (rows.next()) {
                        indices.add(rows.getString("name"))
                    }
                }
            }
            assertTrue(
                "缺少 index_app_usage_daily_day (按天巡检/淘汰会全表扫): $indices",
                indices.contains("index_app_usage_daily_day"),
            )
        }
    }

    private companion object {
        private const val TABLE_NAME_PLACEHOLDER = "\${TABLE_NAME}"

        private val TABLE_NAME_REGEX = Regex("\"tableName\"\\s*:\\s*\"([^\"]+)\"")

        /** `[^"\\]` / `\\.` 两段: createSql 里可能有转义的引号或换行, 不能简单匹配到下一个引号。 */
        private val CREATE_SQL_REGEX = Regex("\"createSql\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    }
}
