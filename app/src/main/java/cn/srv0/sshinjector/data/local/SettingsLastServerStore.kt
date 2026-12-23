package cn.srv0.sshinjector.data.local

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.repository.LastServerStore
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [LastServerStore] 的 DataStore 实现 (B2 分层收敛)。
 *
 * 纯委托: 键 (`last_server_id`) 与"清除 = 删键而不是写 0"的语义都仍由 [SettingsDataStore] 的
 * `lastServerId` / `setLastServerId` / `clearLastServerId` 保证, 本类不新增存储键、不改任何读写行为。
 */
@Singleton
class SettingsLastServerStore
    @Inject
    constructor(
        private val settings: SettingsDataStore,
    ) : LastServerStore {
        override val lastServerId: Flow<Long?> get() = settings.lastServerId

        override suspend fun setLastServerId(id: Long) = settings.setLastServerId(id)

        override suspend fun clearLastServerId() = settings.clearLastServerId()
    }
