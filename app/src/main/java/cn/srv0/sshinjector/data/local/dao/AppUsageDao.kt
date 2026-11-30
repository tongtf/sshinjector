package cn.srv0.sshinjector.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.data.local.entity.AppUsageEntity
import kotlinx.coroutines.flow.Flow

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

    @Query("SELECT * FROM app_usage_daily ORDER BY day DESC LIMIT :limit")
    suspend fun latest(limit: Int): List<AppUsageEntity>

    @Query("DELETE FROM app_usage_daily WHERE day < :beforeDay")
    suspend fun deleteBefore(beforeDay: Int): Int

    @Query("SELECT COUNT(*) FROM app_usage_daily")
    suspend fun countAll(): Int

    /** 删除最旧的一整天 (返回删除行数; 0 = 表已空)。 */
    @Query("DELETE FROM app_usage_daily WHERE day = (SELECT MIN(day) FROM app_usage_daily)")
    suspend fun deleteOldestDay(): Int

    @Query("SELECT * FROM app_limits")
    fun limitsFlow(): Flow<List<AppLimitEntity>>

    @Query("SELECT * FROM app_limits")
    suspend fun limits(): List<AppLimitEntity>

    @Upsert
    suspend fun upsertLimits(rows: List<AppLimitEntity>)

    @Query("DELETE FROM app_limits WHERE uid IN (:uids)")
    suspend fun deleteLimits(uids: List<Int>)
}
