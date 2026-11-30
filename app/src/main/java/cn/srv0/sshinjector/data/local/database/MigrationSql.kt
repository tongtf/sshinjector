package cn.srv0.sshinjector.data.local.database

/**
 * 全部 Room 迁移的 SQL 原文 (`AppDatabase` 只负责遍历执行)。
 *
 * 抽出来的唯一理由是可测: `MigrationSqlTest` 在 JVM 上用 sqlite-jdbc 真正建库跑一遍,
 * 才能在没有 androidTest 的 CI 里发现方言不兼容 (Android 13 = SQLite 3.32) 与列漂移。
 * **这些字符串一个字节都不要动** —— 已升级到 v7 的设备走的是另一条路径, 改字面量只会让
 * "同一个版本号两种表结构" 的新漂移。新增迁移只能追加 `M7_8` 这样的新条目。
 */
internal object MigrationSql {
    /** 2 → 3: 隧道类型 + 隧道配置 (socks5 成为唯一实现, 配置改存 JSON) */
    val M2_3: List<String> =
        listOf(
            "ALTER TABLE servers ADD COLUMN tunnelType TEXT NOT NULL DEFAULT 'socks5'",
            "ALTER TABLE servers ADD COLUMN tunnelConfigJson TEXT DEFAULT NULL",
        )

    /** 3 → 4: 撤掉隧道类型, 改为本地 SOCKS 端口 */
    val M3_4: List<String> =
        listOf(
            "ALTER TABLE servers DROP COLUMN tunnelType",
            "ALTER TABLE servers DROP COLUMN tunnelConfigJson",
            "ALTER TABLE servers ADD COLUMN socksPort INTEGER NOT NULL DEFAULT 1080",
        )

    /** 4 → 5: 多出口 (proxy_exits 表 + 两个索引) */
    val M4_5: List<String> =
        listOf(
            ProxyExitSchema.CREATE_TABLE,
            ProxyExitSchema.INDEX_NAME,
            ProxyExitSchema.INDEX_SERVER_ID,
        )

    /** 5 → 6: 应用用量 (app_usage_daily) + 单应用限额 (app_limits) */
    val M5_6: List<String> =
        listOf(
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
            "CREATE INDEX IF NOT EXISTS `index_app_usage_daily_day` ON `app_usage_daily` (`day`)",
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

    /** 6 → 7: app_limits 增加 source 列 (MANUAL / AUTO) */
    val M6_7: List<String> =
        listOf(
            "ALTER TABLE `app_limits` ADD COLUMN `source` TEXT NOT NULL DEFAULT 'MANUAL'",
        )
}
