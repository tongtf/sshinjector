package cn.srv0.sshinjector.ui.screen.keymanager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.KeyKind
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.data.remote.ssh.deleteAllKeys
import cn.srv0.sshinjector.data.remote.ssh.getKeyAlgorithm
import cn.srv0.sshinjector.data.remote.ssh.getKeyCreationDate
import cn.srv0.sshinjector.data.remote.ssh.isBiometricProtected
import cn.srv0.sshinjector.data.remote.ssh.listKeyAliases
import cn.srv0.sshinjector.ui.component.UiMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class KeyInfo(
    val alias: String,
    val algorithm: String,
    val createdAt: String,
    val publicKey: String,
    val kind: KeyKind,
    val isBiometricProtected: Boolean,
)

@HiltViewModel
class KeyManagerViewModel
    @Inject
    constructor(
        private val keyManager: SshKeyManager,
        @ApplicationContext private val context: Context,
        private val settingsDataStore: SettingsDataStore,
    ) : ViewModel() {
        private val _keys = MutableStateFlow<List<KeyInfo>>(emptyList())
        val keys = _keys.asStateFlow()

        private val _activeKey = MutableStateFlow<KeyInfo?>(null)
        val activeKey = _activeKey.asStateFlow()

        private val _error = MutableSharedFlow<UiMessage>(extraBufferCapacity = 1)
        val error = _error.asSharedFlow()

        /** T-24: 生成/导入成功信号 —— 页面据此才返回, 失败时留在原页并弹错误。 */
        private val _success = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val success = _success.asSharedFlow()

        fun refresh() {
            viewModelScope.launch { refreshNow() }
        }

        /** 阻塞 Keystore 查询统一跑 IO; 失败必须进 error, 不能静默把列表清空。 */
        private suspend fun refreshNow() {
            try {
                val list =
                    withContext(Dispatchers.IO) {
                        keyManager.listKeyAliases().mapNotNull { alias ->
                            try {
                                val publicKey = keyManager.getPublicKey(alias)
                                val algo = keyManager.getKeyAlgorithm(alias)
                                val createdAt = keyManager.getKeyCreationDate(alias)
                                val kind = keyManager.getKeyKind(alias)
                                val bio = kind == KeyKind.GENERATED && keyManager.isBiometricProtected(alias)
                                KeyInfo(alias, algo, createdAt, publicKey, kind, bio)
                            } catch (e: Exception) {
                                null
                            }
                        }
                    }
                val previousAlias = _activeKey.value?.alias
                _keys.value = list
                // 当前选中项仍在列表里就保留; 被删除或首次加载时回落到第一把密钥。
                _activeKey.value = list.firstOrNull { it.alias == previousAlias } ?: list.firstOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.tryEmit(UiMessage.Res(R.string.key_error_load, listOf(e.message.orEmpty())))
            }
        }

        fun generateKeyPair(
            alias: String,
            algorithm: Int,
            requireBiometric: Boolean,
        ) {
            viewModelScope.launch {
                try {
                    val useBiometric = requireBiometric || settingsDataStore.biometricUnlock.first()
                    withContext(Dispatchers.IO) { keyManager.generateKeyPair(alias, algorithm, useBiometric) }
                    refreshNow()
                    _success.tryEmit(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(UiMessage.Res(R.string.key_error_generate, listOf(e.message.orEmpty())))
                }
            }
        }

        fun importPrivateKey(
            alias: String,
            pem: String,
            passphrase: String? = null,
        ) {
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) { keyManager.importPrivateKey(alias, pem, passphrase) }
                    refreshNow()
                    _success.tryEmit(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(UiMessage.Res(R.string.key_error_import, listOf(e.message.orEmpty())))
                }
            }
        }

        fun importPublicKey(
            alias: String,
            pubKey: String,
        ) {
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) { keyManager.importPublicKey(alias, pubKey) }
                    refreshNow()
                    _success.tryEmit(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(UiMessage.Res(R.string.key_error_import, listOf(e.message.orEmpty())))
                }
            }
        }

        /** 选中一把密钥作为「当前密钥」; alias 不在列表里时保持原选择。 */
        fun selectKey(alias: String) {
            val key = _keys.value.firstOrNull { it.alias == alias } ?: return
            _activeKey.value = key
        }

        /**
         * 删除单把密钥。返回 [Deferred] 让调用方等到真正成功后再提示;
         * 失败已通过 [error] 上报, 这里只返回 false, 不额外弹成功。
         */
        fun deleteKey(alias: String): Deferred<Boolean> =
            viewModelScope.async {
                try {
                    withContext(Dispatchers.IO) { keyManager.deleteKey(alias) }
                    refreshNow()
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(UiMessage.Res(R.string.key_error_delete, listOf(e.message.orEmpty())))
                    false
                }
            }

        /** 删除全部密钥; 语义同 [deleteKey]。 */
        fun deleteAllKeys(): Deferred<Boolean> =
            viewModelScope.async {
                try {
                    withContext(Dispatchers.IO) { keyManager.deleteAllKeys() }
                    refreshNow()
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(UiMessage.Res(R.string.key_error_delete, listOf(e.message.orEmpty())))
                    false
                }
            }

        fun copyPublicKey(text: String): Boolean =
            try {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (clipboard != null) {
                    val clip = ClipData.newPlainText("SSH Public Key", text)
                    clipboard.setPrimaryClip(clip)
                    true
                } else {
                    false
                }
            } catch (e: Exception) {
                false
            }
    }
