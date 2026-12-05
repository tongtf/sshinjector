package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.DomainListState
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.net.URI
import javax.inject.Inject

@HiltViewModel
class DomainListSettingsViewModel
    @Inject
    constructor(
        private val domainListManager: DomainListManager,
        private val settingsDataStore: SettingsDataStore,
    ) : ViewModel() {
        val state: StateFlow<DomainListState> =
            domainListManager.state
                .stateIn(viewModelScope, SharingStarted.Eagerly, DomainListState.Idle)

        val domainListUrl: StateFlow<String> =
            settingsDataStore.domainListUrl
                .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsDataStore.DEFAULT_DOMAIN_LIST_URL)

        fun updateList() = viewModelScope.launch { domainListManager.update() }

        /**
         * 只持久化"非空 + http(s)"的地址。空串绝不能落库: DataStore 的默认值只在
         * 键**不存在**时生效, 写进空串后 `fetch("")` 会让之后每次刷新都失败。
         */
        fun setDomainListUrl(url: String) {
            val cleaned = url.trim()
            if (!isValidDomainListUrl(cleaned)) return
            viewModelScope.launch { settingsDataStore.setDomainListUrl(cleaned) }
        }

        fun resetToDefault() =
            viewModelScope.launch {
                settingsDataStore.setDomainListUrl(SettingsDataStore.DEFAULT_DOMAIN_LIST_URL)
            }

        companion object {
            /** 与探测端点同判据: 非空、scheme 为 http/https、且带 host。 */
            internal fun isValidDomainListUrl(raw: String): Boolean =
                runCatching {
                    val uri = URI(raw)
                    (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
                }.getOrDefault(false)
        }
    }
