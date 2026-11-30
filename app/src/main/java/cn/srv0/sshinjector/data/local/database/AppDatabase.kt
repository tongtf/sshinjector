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

        private val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE servers ADD COLUMN tunnelType TEXT NOT NULL DEFAULT 'socks5'")
                    db.execSQL("ALTER TABLE servers ADD COLUMN tunnelConfigJson TEXT DEFAULT NULL")
                }
            }

        private val MIGRATION_3_4 =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE servers DROP COLUMN tunnelType")
                    db.execSQL("ALTER TABLE servers DROP COLUMN tunnelConfigJson")
                    db.execSQL("ALTER TABLE servers ADD COLUMN socksPort INTEGER NOT NULL DEFAULT 1080")
                }
            }

        private val MIGRATION_4_5 =
            object : Migration(4, 5) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(ProxyExitSchema.CREATE_TABLE)
                    db.execSQL(ProxyExitSchema.INDEX_NAME)
                    db.execSQL(ProxyExitSchema.INDEX_SERVER_ID)
                }
            }

        private val MIGRATION_5_6 =
            object : Migration(5, 6) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `app_usage_daily` (
                            `uid` INTEGER NOT NULL,
                            `day` INTEGER NOT NULL,
                            `upBytes` INTEGER NOT NULL,
                            `downBytes` INTEGER NOT NULL,
                            `conns` INTEGER NOT NULL,
                            `peakConns` INTEGER NOT NULL,
                            `activeMs` INTEGER NOT NULL,
                            `pkg` TEXT,
                            `lastSeen` INTEGER NOT NULL,
                            PRIMARY KEY(`uid`, `day`)
                        )
                        """,
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_app_usage_daily_day` ON `app_usage_daily` (`day`)")
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `app_limits` (
                            `uid` INTEGER NOT NULL,
                            `category` TEXT,
                            `maxConns` INTEGER NOT NULL,
                            `updatedAt` INTEGER NOT NULL,
                            PRIMARY KEY(`uid`)
                        )
                        """,
                    )
                }
            }

        private val MIGRATION_6_7 =
            object : Migration(6, 7) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE `app_limits` ADD COLUMN `source` TEXT NOT NULL DEFAULT 'MANUAL'")
                }
            }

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
