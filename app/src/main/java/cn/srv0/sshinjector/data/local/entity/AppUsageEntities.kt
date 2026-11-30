package cn.srv0.sshinjector.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 按应用的历史用量 (P2), 日粒度。
 *
 * 只在 60s 批量写 (见 `AppUsageStore.flush`), 不参与数据面热路径。
 * [day] = 本地时区的 `yyyyMMdd` (不是 UTC: 用户理解"今天用了多少"是按本地 0 点切的)。
 * [pkg] 只是写入时的快照, 会被卸载/重装后的新包名覆盖 (uid 可能被系统复用)。
 */
@Entity(
    tableName = "app_usage_daily",
    primaryKeys = ["uid", "day"],
    indices = [Index("day")],
)
data class AppUsageEntity(
    @ColumnInfo(name = "uid") val uid: Int,
    @ColumnInfo(name = "day") val day: Int,
    @ColumnInfo(name = "upBytes") val upBytes: Long = 0,
    @ColumnInfo(name = "downBytes") val downBytes: Long = 0,
    @ColumnInfo(name = "conns") val conns: Int = 0,
    @ColumnInfo(name = "peakConns") val peakConns: Int = 0,
    @ColumnInfo(name = "activeMs") val activeMs: Long = 0,
    @ColumnInfo(name = "pkg") val pkg: String? = null,
    @ColumnInfo(name = "lastSeen") val lastSeen: Long = 0,
)

/**
 * 单应用覆盖 (P3 的落点, P1 的仲裁器也会读 [maxConns])。
 *
 * 与"分类配额"分开存: 分类是**全局策略** (6 行固定), 覆盖是**逐应用例外** (0..N 行)。
 * 无记录 = 跟随分类默认。`-1` = 未设置。
 */
@Entity(tableName = "app_limits")
data class AppLimitEntity(
    @PrimaryKey
    @ColumnInfo(name = "uid") val uid: Int,
    @ColumnInfo(name = "category") val category: String? = null,
    @ColumnInfo(name = "maxConns") val maxConns: Int = -1,
    /** MANUAL = 用户手动设置 (自动优化不得覆盖), AUTO = 自动优化写入。 */
    @ColumnInfo(name = "source") val source: String = SOURCE_MANUAL,
    @ColumnInfo(name = "updatedAt") val updatedAt: Long = 0,
) {
    companion object {
        const val SOURCE_MANUAL = "MANUAL"
        const val SOURCE_AUTO = "AUTO"
    }
}
