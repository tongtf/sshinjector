package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.dao.AppUsageDao
import cn.srv0.sshinjector.data.local.entity.AppLimitEntity
import cn.srv0.sshinjector.data.local.entity.AppUsageEntity
import cn.srv0.sshinjector.domain.vpn.AppLimitOverride
import cn.srv0.sshinjector.domain.vpn.AppUsageDailyRow
import cn.srv0.sshinjector.domain.vpn.AppUsageDelta
import cn.srv0.sshinjector.domain.vpn.AppUsagePersistence
import cn.srv0.sshinjector.domain.vpn.TrimOutcome
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [AppUsagePersistence] 的 Room 实现 (B2 分层收敛)。
 *
 * 只做"端口 ↔ DAO/实体"的映射, 不带任何策略: 累加语义、保留/有界清理的 SQL 仍由
 * [AppUsageDao] 的单条语句保证 (与拆分前逐字节相同, 见该 DAO 的 KDoc)。
 */
@Singleton
class RoomAppUsagePersistence
    @Inject
    constructor(
        private val dao: AppUsageDao,
    ) : AppUsagePersistence {
        override suspend fun add(delta: AppUsageDelta) =
            dao.add(
                uid = delta.uid,
                day = delta.day,
                up = delta.upBytes,
                down = delta.downBytes,
                conns = delta.conns,
                peak = delta.peakConns,
                activeMs = delta.activeMs,
                pkg = delta.pkg,
                now = delta.lastSeen,
            )

        override suspend fun since(fromDay: Int): List<AppUsageDailyRow> = dao.since(fromDay).map { it.toDomain() }

        override suspend fun deleteBefore(beforeDay: Int): Int = dao.deleteBefore(beforeDay)

        override suspend fun trimToMaxRows(
            maxRows: Int,
            maxDays: Int,
        ): TrimOutcome {
            val result = dao.trimToMaxRows(maxRows, maxDays)
            return TrimOutcome(deletedDays = result.deletedDays, remainingRows = result.remainingRows)
        }

        override suspend fun countAll(): Int = dao.countAll()

        override suspend fun deleteOldestDay(): Int = dao.deleteOldestDay()

        override suspend fun limits(): List<AppLimitOverride> = dao.limits().map { it.toDomain() }

        override suspend fun upsertLimits(rows: List<AppLimitOverride>) = dao.upsertLimits(rows.map { it.toEntity() })

        override suspend fun deleteLimits(uids: List<Int>) = dao.deleteLimits(uids)
    }

private fun AppUsageEntity.toDomain(): AppUsageDailyRow =
    AppUsageDailyRow(
        uid = uid,
        day = day,
        upBytes = upBytes,
        downBytes = downBytes,
        conns = conns,
        peakConns = peakConns,
        activeMs = activeMs,
        pkg = pkg,
        lastSeen = lastSeen,
    )

private fun AppLimitEntity.toDomain(): AppLimitOverride =
    AppLimitOverride(
        uid = uid,
        category = category,
        maxConns = maxConns,
        source = source,
        updatedAt = updatedAt,
    )

private fun AppLimitOverride.toEntity(): AppLimitEntity =
    AppLimitEntity(
        uid = uid,
        category = category,
        maxConns = maxConns,
        source = source,
        updatedAt = updatedAt,
    )
