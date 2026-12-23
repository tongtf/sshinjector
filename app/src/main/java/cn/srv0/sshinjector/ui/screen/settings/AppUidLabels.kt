package cn.srv0.sshinjector.ui.screen.settings

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * uid → 可读应用名 (④ 按应用归属的展示层)。
 *
 * 放在 UI 侧而不是 [cn.srv0.sshinjector.domain.vpn.AppUidResolver] 里: 这是**展示**语义, 域名统计的
 * 数据面只认识 uid 这个机器事实。结果**缓存** —— 一次刷新的 distinct uid 数量级 = 用户真用过的应用数
 * (几十), `PackageManager` 查询每次 ~ms, 缓存后重复刷新零成本。
 *
 * 拿不到名字时退化成 `uid N` (不隐藏事实): 系统共享 uid / 已卸载应用 / 被限制查询时都会走到这里。
 *
 * **失败结果不进缓存**: `uid N` / 包名兜底都是"这一次没解析出来"的退化值, 缓存它们会让
 * "应用刚安装 / PackageManager 正在更新 / 查询被临时限制"变成整个进程生命周期都显示不出来 ——
 * 与 `AppIdentity` 的"不写负缓存"同一条纪律。
 *
 * **缓存有界 (LRU)**: 容量 [MAX_CACHED_LABELS] = 256, 由 [LabelLruCache] 淘汰最久未使用的条目,
 * 不再随见过的 uid 无界增长。依据: 展示层每次刷新最多解析 [DomainStatsViewModel.MAX_APP_LABELS]
 * (= 64) 个 uid, 而缓存跨刷新复用, 一个会话见到的 distinct uid 是预算的几倍 (应用来来去去) ——
 * 256 = 4 倍预算足够让常驻集基本全命中, 同时把内存钉在 ≤ 256 个 (Int, String) 条目 (数十 KB)。
 * 被淘汰只意味着多一次 ~ms 的 PackageManager 查询, 不改变任何返回值。
 */
@Singleton
class AppUidLabels
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        private val cache = LabelLruCache(MAX_CACHED_LABELS)

        /** 查 uid 的可读名 (命中缓存直接返回; 绝不抛; 失败结果不缓存)。 */
        fun label(uid: Int): String {
            if (uid < 0) return ""
            // 一次查找 (命中即返回): 不要拆成 containsKey + get, 那会在锁内查两次。
            cache[uid]?.let { return it }
            val pm = context.packageManager
            // 共享 uid (system / 外置存储 / 多包同 uid) 没有"一个"应用名: `firstOrNull` 会随机挑一个
            // 并缓存成该 uid 的名字, 与"退化 uid N"的承诺矛盾 → 只有**唯一**包才解析。
            val pkg =
                runCatching { pm.getPackagesForUid(uid)?.singleOrNull() }.getOrNull()
                    ?: return fallback(uid)
            val label =
                runCatching { pm.getApplicationLabel(applicationInfo(pm, pkg)).toString() }
                    .getOrNull()
            if (label == null || label.isBlank()) return pkg // 退化值, 不缓存: 下一次刷新仍能解析出真名
            cache.put(uid, label)
            return label
        }

        /** minSdk 33: 优先用 typed flags 重载 (int flags 版本自 API 33 起 deprecated)。 */
        private fun applicationInfo(
            pm: PackageManager,
            pkg: String,
        ): ApplicationInfo =
            runCatching { pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)) }
                .getOrNull()
                ?: legacyApplicationInfo(pm, pkg)

        /**
         * 兜底旧签名。
         *
         * 保留它有两个原因: ① JVM 单测跑的是 mockable `android.jar`, `ApplicationInfoFlags.of`
         * 这类静态方法返回默认值 (null), typed 重载拿不到结果; ② 个别 ROM 的 PackageManager
         * 对 flags 重载返回 null。两者都只是"这一次没解析出来", 继续走旧签名比直接退化成
         * 包名更有信息量 (与旧行为一致)。真机上 typed 重载是常态路径。
         */
        @Suppress("DEPRECATION")
        private fun legacyApplicationInfo(
            pm: PackageManager,
            pkg: String,
        ): ApplicationInfo = pm.getApplicationInfo(pkg, 0)

        private fun fallback(uid: Int): String = "uid $uid"

        internal companion object {
            /** 展示缓存容量 (LRU): 4 × 每次刷新的 uid 预算 (64), 见类 KDoc。 */
            internal const val MAX_CACHED_LABELS = 256
        }
    }

/**
 * 线程安全的有界 LRU 缓存 (Int → String): 访问序 [LinkedHashMap] + 一把锁。
 *
 * 不用 `ConcurrentHashMap` + 定期 trim: trim 需要"快照 → 排序 → 删除", 期间并发写入会被误删或
 * 漏删, 而且两次 trim 之间照样无界增长。访问序 LinkedHashMap 把淘汰放进 [put] 自身
 * (`removeEldestEntry`), 容量是**硬上限**; [get] 与重复 [put] 都把条目移到 MRU。
 *
 * 代价是读也要进锁, 但临界区只有一次 O(1) 哈希查找 (微秒级), 与它省掉的 PackageManager
 * 查询 (~ms) 相比可忽略。[AppUidLabels.label] 的解析过程留在锁外, 锁内不做 IPC。
 */
internal class LabelLruCache(
    private val maxSize: Int,
) {
    init {
        require(maxSize > 0) { "maxSize must be positive: $maxSize" }
    }

    private val lock = Any()

    // accessOrder = true: get 与重复 put 都把条目移到队尾 (MRU), 队首即淘汰候选。
    private val entries =
        object : LinkedHashMap<Int, String>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>): Boolean = size > maxSize
        }

    /** 读取并把条目提升为 MRU; 未命中返回 null。 */
    operator fun get(key: Int): String? = synchronized(lock) { entries[key] }

    /** 写入 (已存在的 key 更新值并提升为 MRU); 超出容量时在同一临界区内淘汰 LRU 条目。 */
    fun put(
        key: Int,
        value: String,
    ) {
        synchronized(lock) { entries[key] = value }
    }

    val size: Int
        get() = synchronized(lock) { entries.size }

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}
