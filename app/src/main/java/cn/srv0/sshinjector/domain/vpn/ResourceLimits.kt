package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ProfileLimits
import cn.srv0.sshinjector.domain.model.ResourceTier
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 运行时资源上限 (P0)。
 *
 * 单一真相源: 连接时由 `VpnController.connect` 从 `SettingsDataStore` 载入档位并 [apply]。
 * 各消费方**读字段**而不是缓存常量:
 * - 每连接参数 (管道/窗口/pending/缓冲/队列) 在**建立连接时**读一次 → 新连接生效;
 * - 全局参数 (连接上限/缓存/日志/看门狗) 立即生效。
 *
 * 为什么不用构造注入: 这些值在 DI 构造时还不存在 (要等 DataStore 读盘), 且必须能热更新。
 */
@Singleton
class ResourceLimits
    @Inject
    constructor() {
        @Volatile
        private var state: State = State(ResourceTier.DAY, ResourceTier.DAY.preset(), ResourceTier.DAY.defaultQuotas())

        val tier: ResourceTier get() = state.tier

        val limits: ProfileLimits get() = state.limits

        val quotas: Map<AppCategory, CategoryQuota> get() = state.quotas

        /**
         * 单应用连接上限覆盖 (uid → cap), 由 `AppUsageStore.refreshLimits()` 从 DB 载入。
         * 空 = 全部跟随分类。仲裁器读它, 所以改完立刻对新连接生效。
         */
        @Volatile
        var appCaps: Map<Int, Int> = emptyMap()
            private set

        @Synchronized
        fun setAppCaps(caps: Map<Int, Int>) {
            appCaps = caps
        }

        /**
         * 单应用**分类覆盖** (uid → 分类), 同样由 `AppUsageStore.refreshLimits()` 载入。
         * 用户在"应用单独限制"里指定分类后, 仲裁器按它而不是自动分类结果。
         */
        @Volatile
        var appCategories: Map<Int, AppCategory> = emptyMap()
            private set

        @Synchronized
        fun setAppCategories(categories: Map<Int, AppCategory>) {
            appCategories = categories
        }

        /** 用户手动锁定过上限的 uid (自动优化不得覆盖/撤销)。 */
        @Volatile
        var manualAppUids: Set<Int> = emptySet()
            private set

        @Synchronized
        fun setManualAppUids(uids: Set<Int>) {
            manualAppUids = uids
        }

        /** 最近一次自动优化的结果摘要 (设置页展示, 空 = 本会话还没有数据)。 */
        @Volatile
        var lastAutoSummary: String = ""
            private set

        @Synchronized
        fun setAutoSummary(summary: String) {
            lastAutoSummary = summary
        }

        /**
         * 看门狗收紧的临时连接上限 (0 = 不限制)。**只由 [ResourceArbiter] 在准入时取 min** ——
         * 不去重建 `ConnectionBudget` (它每会话固定, 重建会丢 permit 计数)。
         */
        @Volatile
        var forcedMaxConnections: Int = 0
            private set

        @Synchronized
        fun setForcedMax(limit: Int) {
            forcedMaxConnections = limit.coerceAtLeast(0)
        }

        /**
         * 应用一档配置; [quotas] 为空时用档位默认。
         *
         * [apply] / [applyQuotas] / [setForcedMax] 都是**读改写同一份 state** —— UI 手动应用
         * 与 `AutoTuner` 自动优化并发时, 未加锁的 `state = state.copy(...)` 会互相覆盖
         * (对方刚写入的档位/配额丢失)。统一用 `@Synchronized` 串行化写入。
         */
        @Synchronized
        fun apply(
            tier: ResourceTier,
            limits: ProfileLimits = tier.preset(),
            quotas: Map<AppCategory, CategoryQuota> = tier.defaultQuotas(),
        ) {
            state = State(tier, limits, quotas)
        }

        /** 只改分类配额 (设置页实时调整), 保留当前档位与容量参数。 */
        @Synchronized
        fun applyQuotas(quotas: Map<AppCategory, CategoryQuota>) {
            state = state.copy(quotas = quotas)
        }

        /** 快照里用的短摘要: 目标 PSS 已由 `内存 PSS x/target` 表达, 这里不重复。 */
        @Synchronized
        fun snapshotText(): String = "档位 ${state.tier.name.lowercase()} · 并发 ${state.limits.maxConnections}"

        /** 当前配置的一句话摘要 (连接日志用)。 */
        @Synchronized
        fun summary(): String =
            "档位 ${state.tier.name.lowercase()} · 并发 ${state.limits.maxConnections} · " +
                "目标 PSS ${state.limits.targetPssMb}MB"

        private data class State(
            val tier: ResourceTier,
            val limits: ProfileLimits,
            val quotas: Map<AppCategory, CategoryQuota>,
        )
    }
