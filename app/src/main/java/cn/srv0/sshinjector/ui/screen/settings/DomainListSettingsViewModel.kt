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
         * 落库前只把 scheme 归一成小写 ([lowercaseScheme]), host/path/query 原样保留。
         */
        fun setDomainListUrl(url: String) {
            val cleaned = url.trim()
            if (!isValidDomainListUrl(cleaned)) return
            val normalized = lowercaseScheme(cleaned)
            viewModelScope.launch { settingsDataStore.setDomainListUrl(normalized) }
        }

        fun resetToDefault() =
            viewModelScope.launch {
                settingsDataStore.setDomainListUrl(SettingsDataStore.DEFAULT_DOMAIN_LIST_URL)
            }

        companion object {
            /**
             * 非空、scheme 为 http/https、且带 host。scheme **大小写不敏感**
             * (`URI.scheme` 保留原始大小写) — 下载侧 `RemoteListFetcher` 反正会 lowercase protocol。
             */
            internal fun isValidDomainListUrl(raw: String): Boolean =
                runCatching {
                    val uri = URI(raw)
                    val scheme = uri.scheme
                    (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
                        !uri.host.isNullOrBlank()
                }.getOrDefault(false)

            /**
             * 只 lowercase `://` 之前的 scheme, 其余部分逐字节保留。
             * 不用 `URI` 重建: 多参构造器会重排/重编码各段, 这不是本函数要的"只改 scheme"。
             * `lowercase()` 是 locale 无关的; 无 `://` 的输入原样返回 (校验已挡住, 纯防御)。
             */
            internal fun lowercaseScheme(url: String): String {
                val separator = url.indexOf("://")
                if (separator <= 0) return url
                return url.substring(0, separator).lowercase() + url.substring(separator)
            }
        }
    }
