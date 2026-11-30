package cn.srv0.sshinjector.data.local.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.srv0.sshinjector.data.local.converter.Converters
import cn.srv0.sshinjector.data.local.dao.AppUsageDao
import cn.srv0.sshinjector.data.local.dao.ProxyExitDao
import cn.srv0.sshinjector.data.local.dao.ServerDao
import cn.srv0.sshinjector.data.local.dao.WhitelistDao
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.data.local.entity.AppUsageEntity
import cn.srv0.sshinjector.data.local.entity.ProxyExitEntity
import cn.srv0.sshinjector.data.local.entity.ServerEntity
import cn.srv0.sshinjector.data.local.entity.WhitelistAppEntity

@Database(
    entities = [
        ServerEntity::class,
        WhitelistAppEntity::class,
        ProxyExitEntity::class,
        AppUsageEntity::class,
        AppLimitEntity::class,
    ],
    version = 7,
    exportSchema = true,
)
@TypeConverters(
    Converters::class,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun serverDao(): ServerDao

    abstract fun whitelistDao(): WhitelistDao

    abstract fun proxyExitDao(): ProxyExitDao

    abstract fun appUsageDao(): AppUsageDao

    companion object {
        @Volatile private var instance: AppDatabase? = null

        /** SQL 原文在 `MigrationSql`, 这里只做"按顺序执行"的壳 (可被 JVM 单测覆盖)。 */
        private fun migration(
            from: Int,
            to: Int,
            statements: List<String>,
        ): Migration =
            object : Migration(from, to) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    statements.forEach { db.execSQL(it) }
                }
            }

        private val MIGRATION_2_3 = migration(2, 3, MigrationSql.M2_3)

        private val MIGRATION_3_4 = migration(3, 4, MigrationSql.M3_4)

        private val MIGRATION_4_5 = migration(4, 5, MigrationSql.M4_5)

        private val MIGRATION_5_6 = migration(5, 6, MigrationSql.M5_6)

        private val MIGRATION_6_7 = migration(6, 7, MigrationSql.M6_7)

        fun getInstance(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                val created =
                    Room
                        .databaseBuilder(
                            context.applicationContext,
                            AppDatabase::class.java,
                            "sshinjector.db",
                        ).addMigrations(MIGRATION_2_3)
                        .addMigrations(MIGRATION_3_4)
                        .addMigrations(MIGRATION_4_5)
                        .addMigrations(MIGRATION_5_6)
                        .addMigrations(MIGRATION_6_7)
                        .build()
                instance = created
                created
            }
    }
}
