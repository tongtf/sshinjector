package cn.srv0.sshinjector.data.local.database

import androidx.room.migration.Migration
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 发版前**手动**迁移验证 (CI 无设备, 只保证 `assembleDebugAndroidTest` 能编译)。
 *
 * 与 JVM 的 `MigrationSqlTest` 互补: JVM 侧只能证明"列集合/方言", 这里才能证明
 * "Room 真的能按 schema 校验通过 5→6→7"。运行方式见
 * `docs/specs/2026-11-30-quality-hardening-plan.md` §7.3。
 */
@RunWith(AndroidJUnit4::class)
class DatabaseMigrationTest {
    @get:Rule
    val helper: MigrationTestHelper =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            AppDatabase::class.java,
        )

    private val dbName = "migration-test.db"

    @Test
    fun migrate5To7() {
        helper.createDatabase(dbName, 5).close()
        helper.runMigrationsAndValidate(
            dbName,
            7,
            true,
            migration(5, 6, MigrationSql.M5_6),
            migration(6, 7, MigrationSql.M6_7),
        )
    }

    /** 迁移对象只做"遍历执行同一份 SQL", 不在这里另写 DDL。 */
    private fun migration(
        from: Int,
        to: Int,
        sql: List<String>,
    ): Migration =
        object : Migration(from, to) {
            override fun migrate(db: SupportSQLiteDatabase) {
                sql.forEach { db.execSQL(it) }
            }
        }
}
