package cn.srv0.sshinjector.data.local.database

/**
 * 全部 Room 迁移的 SQL 原文 (`AppDatabase` 只负责遍历执行)。
 *
 * 抽出来的唯一理由是可测: `MigrationSqlTest` 在 JVM 上用 sqlite-jdbc 真正建库跑一遍,
 * 才能在没有 androidTest 的 CI 里发现方言不兼容 (Android 13 = SQLite 3.32) 与列漂移。
 * **除 M3_4 为 SQLite 3.32 兼容性做的等价改写外, 这些字符串一个字节都不要动** ——
 * 已升级到 v7 的设备不重跑迁移, 改写 M3_4 只影响仍停在 v3 的用户, 且结果列必须与 4.json
 * 一致 (由 `MigrationSqlTest` 钉住)。新增迁移只能追加 `M7_8` 这样的新条目。
 */
internal object MigrationSql {
    /** 2 → 3: 隧道类型 + 隧道配置 (socks5 成为唯一实现, 配置改存 JSON) */
    val M2_3: List<String> =
        listOf(
            "ALTER TABLE servers ADD COLUMN tunnelType TEXT NOT NULL DEFAULT 'socks5'",
            "ALTER TABLE servers ADD COLUMN tunnelConfigJson TEXT DEFAULT NULL",
        )

    /**
     * 3 → 4: 撤掉隧道类型, 改为本地 SOCKS 端口。
     *
     * 不能用 3.35 才有的 `DROP COLUMN` —— 目标设备 Android 13 的 SQLite 是 3.32,
     * 仍停在 v3 的用户升级时会直接语法错崩溃。用建新表 + 拷贝 + 改名实现同样的 v4 结构
     * (v3/v4 的 servers 都没有索引, 不需要重建索引)。
     */
    val M3_4: List<String> =
        listOf(
            """
            CREATE TABLE `servers_new` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `name` TEXT NOT NULL,
                `host` TEXT NOT NULL,
                `port` INTEGER NOT NULL,
                `username` TEXT NOT NULL,
                `keyAlias` TEXT NOT NULL,
                `keyAlgorithm` TEXT NOT NULL,
                `keyPassphrase` TEXT,
                `password` TEXT,
                `isActive` INTEGER NOT NULL,
                `mtu` INTEGER NOT NULL,
                `keepAliveInterval` INTEGER NOT NULL,
                `enableIPv6` INTEGER NOT NULL,
                `dnsMode` TEXT NOT NULL,
                `remoteDnsServer` TEXT NOT NULL,
                `hostKeyFingerprint` TEXT,
                `allowedPackages` TEXT,
                `excludedRoutes` TEXT,
                `socksPort` INTEGER NOT NULL DEFAULT 1080,
                `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            INSERT INTO `servers_new` (
                `id`, `name`, `host`, `port`, `username`, `keyAlias`, `keyAlgorithm`,
                `keyPassphrase`, `password`, `isActive`, `mtu`, `keepAliveInterval`,
                `enableIPv6`, `dnsMode`, `remoteDnsServer`, `hostKeyFingerprint`,
                `allowedPackages`, `excludedRoutes`, `socksPort`, `createdAt`, `updatedAt`
            )
            SELECT
                `id`, `name`, `host`, `port`, `username`, `keyAlias`, `keyAlgorithm`,
                `keyPassphrase`, `password`, `isActive`, `mtu`, `keepAliveInterval`,
                `enableIPv6`, `dnsMode`, `remoteDnsServer`, `hostKeyFingerprint`,
                `allowedPackages`, `excludedRoutes`, 1080, `createdAt`, `updatedAt`
            FROM `servers`
            """.trimIndent(),
            "DROP TABLE `servers`",
            "ALTER TABLE `servers_new` RENAME TO `servers`",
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
