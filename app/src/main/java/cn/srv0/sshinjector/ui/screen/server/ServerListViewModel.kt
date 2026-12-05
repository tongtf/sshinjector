package cn.srv0.sshinjector.ui.screen.server

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.vpn.SshVpnService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** T-14: 「连接中」转圈的兜底收起时间。成功由 `isActive` 提前结束, 失败靠它超时收起。 */
private const val CONNECTING_CLEAR_TIMEOUT_MS = 30_000L

@HiltViewModel
class ServerListViewModel
    @Inject
    constructor(
        application: Application,
        private val serverRepository: ServerRepository,
        private val serverDeleter: ServerDeleter,
        private val vpnController: VpnController,
    ) : AndroidViewModel(application) {
        private val _servers = MutableStateFlow<List<ServerConfig>>(emptyList())
        val servers = _servers.asStateFlow()

        /**
         * 首次 [ServerRepository.allServersFlow] 发射 (或加载失败) 之前为 true。
         * `servers` 的初值就是空列表, 没有这个标志时首帧会误显示"没有服务器"空态。
         */
        private val _loading = MutableStateFlow(true)
        val loading = _loading.asStateFlow()

        private val _connectingServerId = MutableStateFlow<Long?>(null)
        val connectingServerId = _connectingServerId.asStateFlow()

        /**
         * 真正"已连接"的服务器 id (来自 VPN 状态机), 与 `isActive` (默认服务器标志) 严格区分。
         * 断开后 `isActive` 仍是 1, 旧 UI 因此永远显示"当前/断开"且无法重连。
         */
        private val _connectedServerId = MutableStateFlow<Long?>(null)
        val connectedServerId = _connectedServerId.asStateFlow()

        private val _error = MutableSharedFlow<String>(extraBufferCapacity = 1)
        val error = _error.asSharedFlow()

        /**
         * 串行化「设为默认 / 取消默认」的读-改-写。
         *
         * 两处都必须进锁: 连点时第二次点击若在第一次写回之前读到旧的 `isActive`, 就会把
         * "取消默认"再算成"设为默认" —— 表现为开关卡住不动。
         */
        private val defaultToggleMutex = Mutex()

        init {
            viewModelScope.launch {
                try {
                    serverRepository.allServersFlow.collect {
                        _servers.value = it
                        _loading.value = false
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("ServerListViewModel", "Failed to load servers: ${e.message}", e)
                    _error.tryEmit("加载服务器列表失败: ${e.message}")
                } finally {
                    // 正常结束 / 失败 / 取消都不会让 UI 永远停在转圈状态
                    _loading.value = false
                }
            }
            viewModelScope.launch {
                vpnController.vpnState.collect { state ->
                    _connectedServerId.value =
                        state.server?.id?.takeIf {
                            state.status == VpnState.VpnStatus.Connected ||
                                state.status == VpnState.VpnStatus.Disconnecting
                        }
                }
            }
        }

        fun delete(id: Long) {
            viewModelScope.launch {
                try {
                    serverDeleter.delete(id)
                } catch (e: Exception) {
                    _error.tryEmit("删除失败: ${e.message}")
                }
            }
        }

        fun setActive(id: Long) {
            viewModelScope.launch {
                try {
                    serverRepository.setActiveServer(id)
                } catch (e: Exception) {
                    _error.tryEmit("设为默认失败: ${e.message}")
                }
            }
        }

        /**
         * 快速设为默认 / 取消默认。已是默认则清空, 否则设为默认(其他全部取消)。
         */
        fun toggleDefault(id: Long) {
            viewModelScope.launch {
                try {
                    defaultToggleMutex.withLock {
                        val server = serverRepository.getServerById(id)
                        if (server?.isActive == true) {
                            serverRepository.deactivateAllServers()
                        } else {
                            serverRepository.setActiveServer(id)
                        }
                    }
                } catch (e: Exception) {
                    _error.tryEmit("切换默认服务器失败: ${e.message}")
                }
            }
        }

        fun connect(id: Long) {
            try {
                val server = _servers.value.find { it.id == id }
                if (server == null) {
                    _error.tryEmit("服务器不存在")
                    return
                }

                _connectingServerId.value = id
                val context = getApplication<Application>()
                val intent =
                    Intent(context, SshVpnService::class.java).apply {
                        action = SshVpnService.ACTION_CONNECT
                        putExtra(SshVpnService.EXTRA_SERVER_ID, id)
                    }
                context.startForegroundService(intent)
                watchConnecting(id)
            } catch (e: Exception) {
                Log.e("ServerListViewModel", "Failed to start VPN service: ${e.message}", e)
                clearConnecting()
                _error.tryEmit("启动 VPN 服务失败: ${e.message}")
            }
        }

        /**
         * 收起「连接中」转圈 (T-14)。
         *
         * 连接是异步的, 且失败不会回写 `isActive` (那是"默认服务器"标志, 与连通性无关) ——
         * 只等 `isActive` 会让失败后卡片永久转圈。这里直接看 VPN 状态机的终态
         * (`Connected` / `Failed` / 用户取消时的 `Disconnecting`), 外加超时兜底。
         * 起始态是 `Disconnected`, 不会被误判成"已结束"。
         */
        private fun watchConnecting(id: Long) {
            viewModelScope.launch {
                try {
                    withTimeoutOrNull(CONNECTING_CLEAR_TIMEOUT_MS) {
                        vpnController.vpnState.first {
                            it.status == VpnState.VpnStatus.Connected ||
                                it.status == VpnState.VpnStatus.Failed ||
                                it.status == VpnState.VpnStatus.Disconnecting
                        }
                    }
                } finally {
                    // 仅收起本连接自己的转圈, 避免旧 watchdog 误清后续连接的状态
                    if (_connectingServerId.value == id) clearConnecting()
                }
            }
        }

        fun disconnect() {
            try {
                clearConnecting()
                val context = getApplication<Application>()
                val intent =
                    Intent(context, SshVpnService::class.java).apply {
                        action = SshVpnService.ACTION_DISCONNECT
                    }
                context.startService(intent)
            } catch (e: Exception) {
                Log.e("ServerListViewModel", "Failed to disconnect VPN service: ${e.message}", e)
                _error.tryEmit("断开 VPN 服务失败: ${e.message}")
            }
        }

        fun clearConnecting() {
            _connectingServerId.value = null
        }
    }
