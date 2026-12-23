package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTextStore
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [RoutingTextStore] 的 DataStore 实现 (B2 分层收敛)。
 *
 * 纯委托: 键、默认值与"null/空串 = 删除键"的语义都仍由 [SettingsDataStore] 的
 * `multiExitEnabled` / `multiExitRules` / `setMultiExitRules` 保证, 本类不新增存储键、
 * 不改任何读写行为。
 */
@Singleton
class SettingsRoutingTextStore
    @Inject
    constructor(
        private val settings: SettingsDataStore,
    ) : RoutingTextStore {
        override val multiExitEnabled: Flow<Boolean> get() = settings.multiExitEnabled

        override val multiExitRules: Flow<String> get() = settings.multiExitRules

        override suspend fun setMultiExitRules(rules: String?) = settings.setMultiExitRules(rules)
    }
