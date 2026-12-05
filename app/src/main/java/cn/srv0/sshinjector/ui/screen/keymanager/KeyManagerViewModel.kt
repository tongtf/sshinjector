package cn.srv0.sshinjector.ui.screen.keymanager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.KeyKind
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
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

        private val _error = MutableSharedFlow<String>(extraBufferCapacity = 1)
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
                _keys.value = list
                _activeKey.value = list.firstOrNull()
            } catch (e: Exception) {
                _error.tryEmit("读取密钥列表失败: ${e.message}")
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
                } catch (e: Exception) {
                    _error.tryEmit("生成失败: ${e.message}")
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
                } catch (e: Exception) {
                    _error.tryEmit("导入失败: ${e.message}")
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
                } catch (e: Exception) {
                    _error.tryEmit("导入失败: ${e.message}")
                }
            }
        }

        fun deleteKey(alias: String) {
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) { keyManager.deleteKey(alias) }
                    refreshNow()
                } catch (e: Exception) {
                    _error.tryEmit("删除失败: ${e.message}")
                }
            }
        }

        fun deleteAllKeys() {
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) { keyManager.deleteAllKeys() }
                    refreshNow()
                } catch (e: Exception) {
                    _error.tryEmit("删除失败: ${e.message}")
                }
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
