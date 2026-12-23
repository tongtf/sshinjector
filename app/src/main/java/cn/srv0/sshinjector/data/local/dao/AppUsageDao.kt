package cn.srv0.sshinjector.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.data.local.entity.AppUsageEntity

/**
 * 应用用量 (P2) 与应用覆盖 (P3) 的 DAO。
 *
 * 累加用 `INSERT ... ON CONFLICT DO UPDATE` 单语句完成 (不是 read-modify-write):
 * 60s 批量刷盘时多条连接可能同时在累加, 读改写会丢更新。
 */
@Dao
interface AppUsageDao {
    @Query(
        """
        INSERT INTO app_usage_daily(uid, day, upBytes, downBytes, conns, peakConns, activeMs, pkg, lastSeen)
        VALUES (:uid, :day, :up, :down, :conns, :peak, :activeMs, :pkg, :now)
        ON CONFLICT(uid, day) DO UPDATE SET
            upBytes = upBytes + excluded.upBytes,
            downBytes = downBytes + excluded.downBytes,
            conns = conns + excluded.conns,
            peakConns = MAX(peakConns, excluded.peakConns),
            activeMs = activeMs + excluded.activeMs,
            pkg = COALESCE(excluded.pkg, pkg),
            lastSeen = excluded.lastSeen
        """,
    )
    @Suppress("LongParameterList") // 一条用量行的全部列; 拆成对象会让 Room 生成器更啰嗦
    suspend fun add(
        uid: Int,
        day: Int,
        up: Long,
        down: Long,
        conns: Int,
        peak: Int,
        activeMs: Long,
        pkg: String?,
        now: Long,
    )

    @Query("SELECT * FROM app_usage_daily WHERE day >= :fromDay ORDER BY day DESC")
    suspend fun since(fromDay: Int): List<AppUsageEntity>

    @Query("DELETE FROM app_usage_daily WHERE day < :beforeDay")
    suspend fun deleteBefore(beforeDay: Int): Int

    @Query("SELECT COUNT(*) FROM app_usage_daily")
    suspend fun countAll(): Int

    /** 删除最旧的一整天 (返回删除行数; 0 = 表已空)。 */
    @Query("DELETE FROM app_usage_daily WHERE day = (SELECT MIN(day) FROM app_usage_daily)")
    suspend fun deleteOldestDay(): Int

    /**
     * 在**单个事务**里把日用量表淘汰到 [maxRows] 行以内 (整天删除, 最多 [maxDays] 天)。
     *
     * 为什么必须是一个 DAO 方法而不是调用方循环: 事务外的 count/delete 交替, 两次调用之间可以
     * 插进别的写入或另一次淘汰, 表状态在循环中途漂移 (并发下"剩余行数"不可信)。事务内 count 与
     * 删除看到同一份快照, 返回的 [AppUsageTrimResult.remainingRows] 就是事务结束时的真实行数。
     *
     * 语义与旧 `AppUsageStore` 内联循环逐条一致: 只有行数 `> maxRows` 才删 (恰好等于上限不删);
     * 每删一天重新计数; `deleteOldestDay` 返回 0 (表已空) 立即停止; 最多删 [maxDays] 天。
     * 任一步抛异常时整个事务回滚 (一行不删), 异常原样抛给调用方。
     */
    @Transaction
    suspend fun trimToMaxRows(
        maxRows: Int,
        maxDays: Int,
    ): AppUsageTrimResult {
        var rows = countAll()
        var deletedDays = 0
        while (rows > maxRows && deletedDays < maxDays) {
            if (deleteOldestDay() <= 0) break
            rows = countAll()
            deletedDays++
        }
        return AppUsageTrimResult(deletedDays = deletedDays, remainingRows = rows)
    }

    @Query("SELECT * FROM app_limits")
    suspend fun limits(): List<AppLimitEntity>

    @Upsert
    suspend fun upsertLimits(rows: List<AppLimitEntity>)

    @Query("DELETE FROM app_limits WHERE uid IN (:uids)")
    suspend fun deleteLimits(uids: List<Int>)
}

/** [AppUsageDao.trimToMaxRows] 的结果: 本次事务删掉的整天数与事务结束时的行数。 */
data class AppUsageTrimResult(
    val deletedDays: Int,
    val remainingRows: Int,
)
