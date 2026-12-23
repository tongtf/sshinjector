package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableSource
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [RoutingTableSource] 的 DataStore 实现 (B2 分层收敛)。
 *
 * 纯委托: 键名与"无键"默认值仍由 [SettingsDataStore] 的
 * `multiExitEnabled` / `multiExitFailoverEnabled` / `multiExitRules` 保证,
 * 本类不新增存储键、不改任何读取行为。
 */
@Singleton
class SettingsRoutingTableSource
    @Inject
    constructor(
        private val settings: SettingsDataStore,
    ) : RoutingTableSource {
        override val multiExitEnabled: Flow<Boolean> get() = settings.multiExitEnabled

        override val multiExitFailoverEnabled: Flow<Boolean> get() = settings.multiExitFailoverEnabled

        override val multiExitRules: Flow<String> get() = settings.multiExitRules
    }
