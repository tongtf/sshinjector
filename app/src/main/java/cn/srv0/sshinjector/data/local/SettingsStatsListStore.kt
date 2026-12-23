package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.usecase.StatsListStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [StatsListStore] 的 DataStore 实现 (B2 分层收敛)。
 *
 * 纯委托: 键名、编码与"空白/空集 = 删除键"的语义都仍由 [SettingsDataStore] 的
 * `getAdBlockRulesFromStats` / `getDomainListAddedFromStats` / `getDomainListRemovedFromStats` /
 * `setStatsState` 保证, 本类不新增存储键、不改任何读写行为。
 */
@Singleton
class SettingsStatsListStore
    @Inject
    constructor(
        private val settings: SettingsDataStore,
    ) : StatsListStore {
        override suspend fun adBlockRulesFromStats(): String? = settings.getAdBlockRulesFromStats()

        override suspend fun domainListAddedFromStats(): Set<String> = settings.getDomainListAddedFromStats()

        override suspend fun domainListRemovedFromStats(): Set<String> = settings.getDomainListRemovedFromStats()

        override suspend fun setStatsState(
            ad: String,
            added: Set<String>,
            removed: Set<String>,
        ) {
            settings.setStatsState(ad = ad, added = added, removed = removed)
        }
    }
