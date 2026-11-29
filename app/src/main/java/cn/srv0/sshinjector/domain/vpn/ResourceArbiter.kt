package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 分类并发仲裁 (P1)。
 *
 * 规则 (与设计文档一致):
 * 1. **份额可借**: 某分类在自己的份额内直接放行 (只要全局未满);
 * 2. **保底不可借**: 借用必须给"其它分类尚未满足的保底"留出空位 ——
 *    否则浏览器会把社交/系统类挤到保底线以下, 推送直接断;
 * 3. **全局是硬顶**: 任何情况下 `总活跃 + 1 <= maxConnections`。
 *
 * 连接数级别 (每秒个位数) 的双层判断, 用一把锁换正确性是划算的:
 * 这里出错的表现是"某类应用连不上/推送断", 比一次加锁的开销严重得多。
 */
@Singleton
class ResourceArbiter
    @Inject
    constructor(
        private val limits: ResourceLimits,
    ) {
        private val lock = Any()
        private val activeByCategory = HashMap<AppCategory, Int>()
        private val activeByUid = HashMap<Int, Int>()

        /** 尝试占用一个分类名额; false = 应拒绝该连接 (仅影响这一个连接)。 */
        fun tryAcquire(
            category: AppCategory,
            uid: Int,
        ): Boolean =
            synchronized(lock) {
                val globalCap = limits.limits.maxConnections
                val total = activeByCategory.values.sum()
                val catActive = activeByCategory[category] ?: 0
                if (total >= globalCap) return false

                val quota = limits.quotas[category] ?: DEFAULT_QUOTA
                val share = shareOf(quota, globalCap)
                // 保底是**保证**不是"考虑因素": 低于保底时永远优先放行 (总和保底 ≤ 全局上限由档位校验保证),
                // 否则"其它分类的未满足保底"会把本分类自己的保底也卡住 (互相等待 = 都到不了保底)。
                val withinFloor = catActive < quota.minConns
                val withinShare = withinFloor || catActive < share
                // 其它分类还需要多少条才能满足保底 (借用时必须给它们留着)
                val unmetFloors =
                    limits.quotas.entries.sumOf { (other, otherQuota) ->
                        if (other == category) return@sumOf 0
                        val used = activeByCategory[other] ?: 0
                        (otherQuota.minConns - used).coerceAtLeast(0)
                    }
                val borrowable = globalCap - total - unmetFloors
                if (!withinShare && borrowable <= 0) return false

                activeByCategory[category] = catActive + 1
                activeByUid[uid] = (activeByUid[uid] ?: 0) + 1
                true
            }

        /** 归还一个名额; 与 [tryAcquire] 必须严格配对 (Connection 的 close 只跑一次)。 */
        fun release(
            category: AppCategory,
            uid: Int,
        ) {
            synchronized(lock) {
                val cat = activeByCategory[category] ?: 0
                if (cat <= 1) activeByCategory.remove(category) else activeByCategory[category] = cat - 1
                val mine = activeByUid[uid] ?: 0
                if (mine <= 1) activeByUid.remove(uid) else activeByUid[uid] = mine - 1
            }
        }

        fun activeTotal(): Int = synchronized(lock) { activeByCategory.values.sum() }

        fun activeOf(category: AppCategory): Int = synchronized(lock) { activeByCategory[category] ?: 0 }

        fun activeOfUid(uid: Int): Int = synchronized(lock) { activeByUid[uid] ?: 0 }

        /** 已达分类上限 (用于日志/快照判读)。 */
        fun isCategoryFull(category: AppCategory): Boolean =
            synchronized(lock) {
                val globalCap = limits.limits.maxConnections
                val total = activeByCategory.values.sum()
                val catActive = activeByCategory[category] ?: 0
                val share = shareOf(limits.quotas[category] ?: DEFAULT_QUOTA, globalCap)
                total >= globalCap || (catActive >= share && total >= globalCap - unmetFloorsLocked(category))
            }

        fun diagnostics(): String =
            synchronized(lock) {
                AppCategory.entries.joinToString(" · ") { "${it.name.lowercase()} ${activeByCategory[it] ?: 0}" } +
                    " · 合计 ${activeByCategory.values.sum()}/${limits.limits.maxConnections}"
            }

        private fun unmetFloorsLocked(exclude: AppCategory): Int =
            limits.quotas.entries.sumOf { (other, quota) ->
                if (other == exclude) return@sumOf 0
                (quota.minConns - (activeByCategory[other] ?: 0)).coerceAtLeast(0)
            }

        private fun shareOf(
            quota: CategoryQuota,
            globalCap: Int,
        ): Int = (globalCap * quota.percent / 100).coerceAtLeast(1)

        private companion object {
            val DEFAULT_QUOTA = CategoryQuota(percent = 0, minConns = 0)
        }
    }
