package cn.srv0.sshinjector.ui.screen.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.KnownHostsManager
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.data.remote.ssh.listKeyAliases
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.ui.component.UiMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class ServerEditViewModel
    @Inject
    constructor(
        private val serverRepository: ServerRepository,
        private val serverDeleter: ServerDeleter,
        private val keyManager: SshKeyManager,
        private val knownHostsManager: KnownHostsManager,
        private val settingsDataStore: SettingsDataStore,
    ) : ViewModel() {
        private val _saved = MutableStateFlow(false)
        val saved = _saved.asStateFlow()

        private val _keyAliases = MutableStateFlow<List<String>>(emptyList())
        val keyAliases = _keyAliases.asStateFlow()

        private val _error = MutableSharedFlow<UiMessage>(extraBufferCapacity = 1)
        val error = _error.asSharedFlow()

        private val _message = MutableSharedFlow<UiMessage>(extraBufferCapacity = 1)
        val message = _message.asSharedFlow()

        /**
         * 全局网络设置 (null 字段 = 未设置, 运行时回退 per-server)。
         * 编辑页据此提示"全局覆盖中"。
         */
        private val _globalSettings = MutableStateFlow(GlobalNetworkSettings(null, null, null))
        val globalSettings = _globalSettings.asStateFlow()

        /** 当前 known_hosts 中已信任的主机指纹 (T-11 可见化; null = 尚未信任)。 */
        private val _storedFingerprint = MutableStateFlow<String?>(null)
        val storedFingerprint = _storedFingerprint.asStateFlow()

        /**
         * 指纹读取的请求代号 (只在主线程读写: 调用点都在 Compose/ViewModel 侧)。
         *
         * host/port 由输入框驱动, 连续击键会让多次读取重叠; 慢的那次读完了另一台主机的
         * 指纹后写回, UI 就会显示与当前输入框不匹配的指纹。每次发起读取自增, 回调只在
         * 代号仍是"最后一次请求"时才落值。[resetHostKey] 也会自增以作废在途读取 ——
         * 否则重置后旧读取返回会把刚清掉的指纹"复活"。
         */
        private var fingerprintRequestId = 0

        init {
            // 不在 init 里异步加载密钥: 页面进入时会显式 refreshKeys() (LaunchedEffect/下拉),
            // 避免构造期把协程挂在旧 Main dispatcher 上 (测试/旋转竞态)。
            viewModelScope.launch {
                settingsDataStore.mtu
                    .combine(settingsDataStore.keepAlive) { mtu, keepAlive -> mtu to keepAlive }
                    .combine(settingsDataStore.enableIPv6) { (mtu, keepAlive), ipv6 ->
                        GlobalNetworkSettings(mtu, keepAlive, ipv6)
                    }.collect { _globalSettings.value = it }
            }
        }

        data class GlobalNetworkSettings(
            val mtu: Int?,
            val keepAlive: Int?,
            val enableIPv6: Boolean?,
        )

        fun refreshKeys() {
            viewModelScope.launch { refreshKeysNow() }
        }

        private suspend fun refreshKeysNow() {
            try {
                _keyAliases.value = withContext(Dispatchers.IO) { keyManager.listKeyAliases() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.tryEmit(
                    UiMessage.Res(R.string.server_edit_error_load_keys, listOf(e.message.orEmpty())),
                )
            }
        }

        /** 刷新已信任指纹 (服务器编辑页展示; host 为空/端口非法时视为未信任)。 */
        fun refreshStoredFingerprint(
            host: String,
            port: Int,
        ) {
            val h = host.trim()
            val requestId = ++fingerprintRequestId
            viewModelScope.launch {
                val fingerprint =
                    try {
                        withContext(Dispatchers.IO) {
                            if (h.isEmpty() || port <= 0) {
                                null
                            } else {
                                knownHostsManager.getStoredFingerprint(h, port)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 只有仍是最新请求才提示/清值: 过期请求讲的是旧 host/port, 会误导当前输入。
                        // 清值保留原语义 (读失败 = 未知), 但只允许最新请求清, 且 resetHostKey
                        // 已把在途请求作废, 不会出现"重置后又被清掉/复活"。
                        if (requestId == fingerprintRequestId) {
                            _error.tryEmit(
                                UiMessage.Res(
                                    R.string.server_edit_error_load_fingerprint,
                                    listOf(e.message.orEmpty()),
                                ),
                            )
                            _storedFingerprint.value = null
                        }
                        return@launch
                    }
                // 只有仍是最新一次请求才落值: 重叠读取 / 重置后的在途读取都不能覆盖当前状态
                if (requestId != fingerprintRequestId) return@launch
                _storedFingerprint.value = fingerprint
            }
        }

        fun resetHostKey(
            serverId: Long,
            host: String,
            port: Int,
        ) {
            // 作废在途的指纹读取: 它们返回的是重置前的状态, 写回会把「尚未信任」重新点亮
            ++fingerprintRequestId
            viewModelScope.launch {
                try {
                    // 只删 known_hosts 不够: DB 指纹非空时 check() 以它为权威源, 必须两处都清。
                    // 两次调用都是单次小操作 (Room 的 suspend 已切线程, 文件删除极小), 保留在
                    // 原 dispatcher 以免测试/调用方需要额外的 IO 同步点。
                    knownHostsManager.removeHostKey(host.trim(), port)
                    serverRepository.resetHostKeyFingerprint(serverId)
                    // T-11: 重置后 UI 立即回到「尚未信任」, 无需等下次进页
                    _storedFingerprint.value = null
                    _message.tryEmit(UiMessage.Res(R.string.server_edit_fingerprint_reset))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(
                        UiMessage.Res(
                            R.string.server_edit_error_reset_fingerprint,
                            listOf(e.message.orEmpty()),
                        ),
                    )
                }
            }
        }

        fun generateAndAssociate(onGenerated: (String) -> Unit) {
            viewModelScope.launch {
                try {
                    val newAlias = newServerKeyAlias()
                    val useBiometric = settingsDataStore.biometricUnlock.first()
                    withContext(Dispatchers.IO) {
                        keyManager.generateKeyPair(newAlias, SshKeyManager.DEFAULT_ALGORITHM, useBiometric)
                    }
                    refreshKeysNow()
                    onGenerated(newAlias)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(
                        UiMessage.Res(R.string.server_edit_error_generate_key, listOf(e.message.orEmpty())),
                    )
                }
            }
        }

        fun load(
            serverId: Long,
            onLoaded: (ServerConfig) -> Unit,
        ) {
            if (serverId == -1L) return
            viewModelScope.launch {
                try {
                    val config = serverRepository.getServerById(serverId)
                    config?.let { onLoaded(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 读失败 (Room 关闭/迁移异常/Keystore 解密失败) 只提示, 不让页面崩
                    _error.tryEmit(
                        e.message?.let { UiMessage.Text(it) } ?: UiMessage.Res(R.string.server_edit_error_load),
                    )
                }
            }
        }

        fun save(
            serverId: Long,
            config: ServerConfig,
            onDone: () -> Unit,
            setAsDefault: Boolean = false,
        ) {
            viewModelScope.launch {
                try {
                    serverRepository.saveServerEdit(serverId, config, setAsDefault)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // I-7/R9: 异常文案已是人话 ("服务器已被删除" / 加密失败的具体原因),
                    // 统一提示原文; 不再固定套"加密失败"前缀 (会把并发删除说成加密问题)。
                    // 无论哪种异常都中止保存 —— 加密失败绝不降级为明文落库。
                    _error.tryEmit(
                        e.message?.let { UiMessage.Text(it) } ?: UiMessage.Res(R.string.server_edit_error_save),
                    )
                    return@launch
                }
                _saved.value = true
                onDone()
            }
        }

        fun delete(
            serverId: Long,
            onDone: () -> Unit,
        ) {
            viewModelScope.launch {
                try {
                    serverDeleter.delete(serverId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Room/Keystore 失败时不能让异常逃出 viewModelScope (进程崩溃 +
                    // onDone 永不触发 → 列表页一直停在"删除中")。与 save() 同口径:
                    // 提示原因并中止, 只有真正删掉才回调。
                    _error.tryEmit(
                        e.message?.let { UiMessage.Text(it) } ?: UiMessage.Res(R.string.server_edit_error_delete),
                    )
                    return@launch
                }
                onDone()
            }
        }
    }
