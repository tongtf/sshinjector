package cn.srv0.sshinjector.domain.vpn

/**
 * 应用用量/单应用覆盖的持久化端口 (B2 分层收敛)。
 *
 * domain 只声明"要什么", Room / DAO / 实体全部留在 data 层: 实现是
 * `data/local/RoomAppUsagePersistence`, Hilt 绑定见 `di/UsageModule`。
 *
 * 语义与旧 `AppUsageDao` 一一对应: 累加写入是单条 `INSERT ... ON CONFLICT DO UPDATE`
 * (不是读改写, 并发累加不会丢更新); 保留/有界清理按"整天"删除。
 */
interface AppUsagePersistence {
    /** 累加一行日用量: 同一 (uid, day) 上字节/连接数/活跃时长求和, 峰值取 max, pkg 空值不覆盖。 */
    suspend fun add(delta: AppUsageDelta)

    /** 读取 day >= [fromDay] 的日行 (窗口聚合用)。 */
    suspend fun since(fromDay: Int): List<AppUsageDailyRow>

    /** 删除 day < [beforeDay] 的行 (90 天保留), 返回删除行数。 */
    suspend fun deleteBefore(beforeDay: Int): Int

    /** 当前日用量表行数 ([AppUsageStore] 的有界清理判据)。 */
    suspend fun countAll(): Int

    /** 删除最旧的一整天, 返回删除行数 (0 = 表已空)。 */
    suspend fun deleteOldestDay(): Int

    /** 全部单应用覆盖行。 */
    suspend fun limits(): List<AppLimitOverride>

    /** 按 uid 覆盖写单应用覆盖行。 */
    suspend fun upsertLimits(rows: List<AppLimitOverride>)

    /** 按 uid 删除单应用覆盖行。 */
    suspend fun deleteLimits(uids: List<Int>)
}

/** 60s 批量刷盘的一条日用量增量 (uid + 本地日期 yyyyMMdd 为一行)。 */
data class AppUsageDelta(
    val uid: Int,
    val day: Int,
    val upBytes: Long,
    val downBytes: Long,
    val conns: Int,
    val peakConns: Int,
    val activeMs: Long,
    val pkg: String?,
    val lastSeen: Long,
)

/** 从持久层读出的一行日用量 (与 [AppUsageDelta] 同列, 值是累计后的)。 */
data class AppUsageDailyRow(
    val uid: Int,
    val day: Int,
    val upBytes: Long,
    val downBytes: Long,
    val conns: Int,
    val peakConns: Int,
    val activeMs: Long,
    val pkg: String?,
    val lastSeen: Long,
)

/**
 * 单应用覆盖行 (等价于旧的 `AppLimitEntity`, 但不依赖 Room)。
 *
 * 无记录 = 跟随分类默认; [maxConns] `-1` = 未设置; [source] MANUAL = 用户手动
 * (自动优化不得覆盖), AUTO = 自动优化写入。
 */
data class AppLimitOverride(
    val uid: Int,
    val category: String? = null,
    val maxConns: Int = -1,
    val source: String = SOURCE_MANUAL,
    val updatedAt: Long = 0,
) {
    companion object {
        const val SOURCE_MANUAL = "MANUAL"
        const val SOURCE_AUTO = "AUTO"
    }
}
