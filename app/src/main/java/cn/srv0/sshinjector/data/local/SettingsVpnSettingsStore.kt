package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.usecase.VpnSettingsStore
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [VpnSettingsStore] 的 DataStore 实现 (B2 分层收敛)。
 *
 * 纯委托: 键名与"无键"默认值仍由 [SettingsDataStore] 的同名属性/方法保证,
 * 本类不新增存储键、不改任何读写行为。
 */
@Singleton
class SettingsVpnSettingsStore
    @Inject
    constructor(
        private val settings: SettingsDataStore,
    ) : VpnSettingsStore {
        override val resourceTierOrNull: Flow<String?> get() = settings.resourceTierOrNull

        override val customMaxConnections: Flow<Int?> get() = settings.customMaxConnections

        override val categoryPercents: Flow<String> get() = settings.categoryPercents

        override val autoOptimize: Flow<Boolean> get() = settings.autoOptimize

        override val categoryPercentsManual: Flow<Boolean> get() = settings.categoryPercentsManual

        override suspend fun setCategoryPercents(csv: String) {
            settings.setCategoryPercents(csv)
        }

        override val dnsMode: Flow<Int> get() = settings.dnsMode

        override val probeUrl: Flow<String?> get() = settings.probeUrl

        override val adBlockEnabled: Flow<Boolean> get() = settings.adBlockEnabled

        override val adBlockRules: Flow<String> get() = settings.adBlockRules

        override val adBlockRulesFromStats: Flow<String> get() = settings.adBlockRulesFromStats
    }
