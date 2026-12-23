package cn.srv0.sshinjector.domain.usecase

import android.app.ActivityManager
import android.os.Debug
import android.util.Log
import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.model.CategoryQuota
import cn.srv0.sshinjector.domain.model.ProfileLimits
import cn.srv0.sshinjector.domain.model.ResourceTier
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.AppLimitOverride
import cn.srv0.sshinjector.domain.vpn.AutoTuner
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.applyMapLimits
import cn.srv0.sshinjector.domain.vpn.trimCachesForMemoryPressure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/*
 * 资源档位、自动优化与内存看门狗 (从 [VpnController] 拆出的同包协作者)。
 *
 * 三层资源模型是 `档位(总闸) → 分类配额 → 单应用覆盖`, 只影响**容量**, 不改变路由/协议语义
 * (详见 AGENTS.md「资源档位」)。档位参数在连接时由 [applyResourceProfile] 一次性下发:
 * 连接级参数只对新连接生效, 全局上限立即生效; [memoryWatchdog] 只做软动作
 * (92% 裁缓存 + 收紧新连接 / 80% 恢复, 滞回), **绝不调用 `System.gc()`。
 *
 * 全部是 [VpnController] 的扩展函数: 状态仍由控制器持有, 这里不改阈值/文案/滞回语义。
 */

/** 自定义档连接下限 (低于它分类保底无法自洽)。 */
private const val CUSTOM_MIN_CONNS = 32

/** 自动优化使用的统计窗口 (天)。 */
private const val AUTO_WINDOW_DAYS = 7

/**
 * 从 DataStore 载入档位并下发 (P0)。
 *
 * 自定义档只覆盖两项 (连接上限 / 后台带宽): 其余参数取 DAY —— 参数越多越难解释,
 * 高级项留给后续版本。分类百分比若不自洽 (和≠100 / 保底超份额) 一律回退档位默认。
 */
internal suspend fun VpnController.applyResourceProfile() {
    try {
        val tier =
            settingsDataStore.resourceTierOrNull.first()?.let(ResourceTier::fromName)
                ?: recommendedTierForDevice()
        val base = tier.preset()
        val limits =
            if (tier == ResourceTier.CUSTOM) {
                base.copy(
                    maxConnections =
                        settingsDataStore.customMaxConnections
                            .first()
                            ?.coerceIn(CUSTOM_MIN_CONNS, SshIoDispatcher.MAX_THREADS)
                            ?: base.maxConnections,
                )
            } else {
                base
            }
        val quotas = parseQuotas(settingsDataStore.categoryPercents.first(), limits, tier)
        resource.limits.apply(tier, limits, quotas)
        resource.limits.setForcedMax(0)
        resource.usage.refreshLimits()
        domainStats.maxDomains = limits.domainStatsMax
        dnsInterceptor.applyMapLimits(limits.fakeIpMapMax, limits.realIpMapMax, limits.dnsCacheMax)
        addLog(
            "资源档位已生效 · ${resource.limits.summary()}",
            LogLevel.INFO,
        )
    } catch (e: CancellationException) {
        // DataStore.first() 是挂起点: 建连被取消时不得回退默认档继续往下走
        throw e
    } catch (e: Exception) {
        // 档位读取失败不能阻断连接: 回退默认档 (DAY) 并留一条可判读的日志
        resource.limits.apply(ResourceTier.DAY)
        resource.limits.setForcedMax(0)
        domainStats.maxDomains = ResourceTier.DAY.preset().domainStatsMax
        dnsInterceptor.applyMapLimits(
            ResourceTier.DAY.preset().fakeIpMapMax,
            ResourceTier.DAY.preset().realIpMapMax,
            ResourceTier.DAY.preset().dnsCacheMax,
        )
        VpnController.appLogThrottled(
            "资源档位读取失败 · ${e.message} — 已回退默认档",
            level = LogLevel.WARNING,
            throttleKey = "资源档位读取失败",
        )
    }
}

/** 首次连接 (用户没选过档位): 低内存机型自动用 LITE, 其余 DAY。 */
private fun VpnController.recommendedTierForDevice(): ResourceTier =
    try {
        val am = context.getSystemService(ActivityManager::class.java)
        ResourceTier.recommendFor(
            isLowRamDevice = am?.isLowRamDevice == true,
            memoryClassMb = am?.largeMemoryClass ?: 512,
        )
    } catch (_: Exception) {
        ResourceTier.DAY
    }

private fun VpnController.parseQuotas(
    csv: String,
    limits: ProfileLimits,
    tier: ResourceTier,
): Map<AppCategory, CategoryQuota> {
    val defaults = tier.defaultQuotas()
    if (csv.isBlank()) return defaults
    val percents =
        csv.split(',').mapNotNull { it.trim().toIntOrNull() }.takeIf { it.size == AppCategory.entries.size }
            ?: return defaults
    val quotas =
        AppCategory.entries
            .mapIndexed { index, category ->
                category to (defaults[category] ?: CategoryQuota(0, 0)).copy(percent = percents[index])
            }.toMap()
    return if (limits.validateQuotas(quotas) == null) quotas else defaults
}

/**
 * 自动优化 (P0-P3 的智能化层): 连接时按最近 7 天用量调一次,
 * **用户手动设置的值一律不碰** (`source=MANUAL` 的 uid 由 `manualAppUids` 排除)。
 *
 * 做三件事, 全部只在"有统计样本"时发生:
 * 1. 分类配额按实际连接占比重新分配 (70% 观测 + 30% 现状, 变化 <5 个百分点不落库);
 * 2. 峰值 ≥8 的大户自动设单应用上限 (峰值+2); 自动上限长期用不到一半则撤销;
 * 3. 自动分类为 OTHER 但流量形状明显的应用, 自动归到 下载/浏览器/社交通讯。
 *
 * 失败只记日志, 不影响连接 —— 自动优化的定位是"锦上添花", 不能成为新故障源。
 */
internal suspend fun VpnController.autoOptimize() {
    if (!settingsDataStore.autoOptimize.first()) return
    try {
        val summaries = resource.usage.summaries(AUTO_WINDOW_DAYS)
        if (summaries.isEmpty()) return
        val categoryOf: (Int) -> AppCategory = { uid ->
            resource.limits.appCategories[uid] ?: resource.classifier.classify(uid)
        }

        val categoryManual = settingsDataStore.categoryPercentsManual.first()
        val conns = summaries.groupingBy { categoryOf(it.uid) }.fold(0L) { acc, item -> acc + item.conns }
        val quotas =
            if (categoryManual) {
                null // 用户手动固定了分类配额, 自动优化不再碰
            } else {
                AutoTuner.quotasFromUsage(conns, resource.limits.quotas, resource.limits.limits)
            }
        if (quotas != null) {
            settingsDataStore.setCategoryPercents(
                AppCategory.entries.joinToString(",") { quotas[it]?.percent?.toString() ?: "0" },
            )
            resource.limits.applyQuotas(quotas)
        }

        val caps =
            AutoTuner.appCapChanges(
                summaries = summaries,
                currentCaps = resource.limits.appCaps,
                manualUids = resource.limits.manualAppUids,
                categoryOf = categoryOf,
                limits = resource.limits.limits,
                quotas = resource.limits.quotas,
            )
        caps.forEach { change ->
            if (change.create) {
                resource.usage.setAppLimit(
                    uid = change.uid,
                    category = null,
                    maxConns = change.maxConns,
                    source = AppLimitOverride.SOURCE_AUTO,
                )
            } else {
                resource.usage.clearAppCap(change.uid, source = AppLimitOverride.SOURCE_AUTO)
            }
        }

        var recategorized = 0
        for (summary in summaries) {
            val unknown =
                summary.uid !in resource.limits.manualAppUids &&
                    !resource.limits.appCategories.containsKey(summary.uid) &&
                    resource.classifier.classify(summary.uid) == AppCategory.OTHER
            if (unknown) {
                val guess = AutoTuner.categoryForUnknown(summary)
                if (guess != null) {
                    resource.usage.setAppLimit(
                        uid = summary.uid,
                        category = guess,
                        maxConns = -1,
                        source = AppLimitOverride.SOURCE_AUTO,
                    )
                    recategorized++
                }
            }
        }

        val summaryText =
            buildString {
                if (quotas != null) append("分类配额已按用量更新")
                if (caps.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("应用上限调整 ${caps.size} 条")
                }
                if (recategorized > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("自动归类 $recategorized 个应用")
                }
            }
        if (summaryText.isNotEmpty()) {
            resource.limits.setAutoSummary(summaryText)
            addLog("自动优化 · $summaryText (${AUTO_WINDOW_DAYS} 天样本)", LogLevel.INFO)
        }
    } catch (e: CancellationException) {
        // 会话取消/重建: 不能被归成一次"自动优化失败"并吞掉取消语义
        throw e
    } catch (e: Exception) {
        VpnController.appLogThrottled(
            "自动优化失败 · ${e.message} — 本次沿用现有配置",
            level = LogLevel.WARNING,
            throttleKey = "自动优化失败",
        )
    }
}

/**
 * 内存看门狗 (P0): 30s 采样一次 PSS。
 *
 * - **只做软动作**: 超 92% 先裁缓存, 再把连接上限压到当前活跃数 (拒新, 不拆老);
 * - 回到 80% 以下恢复档位上限; 带滞回, 避免在阈值附近来回抖;
 * - `Debug.getPss()` 是公开 API (KB), 读 /proc, 30s 一次开销可忽略;
 * - **不调用 System.gc()**: 卡 UI 且不保证回收, 靠结构上限而不是靠 GC 兜底。
 */
internal fun VpnController.memoryWatchdog() {
    val target = resource.limits.limits.targetPssMb
    val pssMb =
        try {
            (Debug.getPss() / 1024L).toInt()
        } catch (_: Exception) {
            return
        }
    lastPssMb = pssMb
    if (connectionBudgetHolder.current == null) return
    when {
        pssMb > target * 92 / 100 -> {
            if (!watchdogTightened) {
                watchdogTightened = true
                trimCaches()
                // 收紧到"当前活跃数": 现有连接不拆, 只拒新连接 (arbiter 取 min 后生效)
                resource.limits.setForcedMax(resource.arbiter.activeTotal().coerceAtLeast(1))
                VpnController.appLogThrottled(
                    "内存逼近档位上限 · PSS ${pssMb}MB / ${target}MB — 已裁剪缓存并收紧新连接",
                    level = LogLevel.WARNING,
                    throttleKey = "内存逼近档位上限",
                )
            }
        }
        pssMb < target * 80 / 100 && watchdogTightened -> {
            watchdogTightened = false
            resource.limits.setForcedMax(0)
            VpnController.appLogThrottled(
                "内存已回落 · PSS ${pssMb}MB / ${target}MB — 恢复档位上限",
                level = LogLevel.INFO,
                throttleKey = "内存已回落",
            )
        }
    }
    // 预算每会话固定 (重建会丢失 permit 计数): 档位在会话中改了也只对下次连接生效。
    // 看门狗只负责把 PSS 读数带进快照并裁剪缓存。
}

/** 裁剪可选缓存 (看门狗/onTrimMemory 共用): 只降低"可丢"的数据, 不动连接。 */
internal fun VpnController.trimCaches() {
    try {
        domainStats.maybeTrim(System.currentTimeMillis(), force = true)
        dnsInterceptor.trimCachesForMemoryPressure()
    } catch (e: Exception) {
        Log.w("VpnController", "trimCaches failed: ${e.message}")
    }
}

/**
 * 系统内存压力回调 (SshVpnService.onTrimMemory 转发)。
 * 只做"可丢"缓存的裁剪, 不动连接 —— 系统在后台压缩内存时, 拆连接会让下载中断。
 */
@Suppress("DEPRECATION") // onTrimMemory 的级别常量在 API 34 标记 deprecated, 但仍是最通用的判据
internal fun VpnController.requestCacheTrim(level: Int) {
    // 只置标志: onTrimMemory 在主线程, 真正的淘汰 (O(n) 扫描 + 排序) 交给 100ms 巡检
    if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
        VpnController.trimRequested = true
    }
}
