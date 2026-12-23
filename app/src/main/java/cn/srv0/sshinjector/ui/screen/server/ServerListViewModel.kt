package cn.srv0.sshinjector.ui.screen.server

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.ui.component.UiMessage
import cn.srv0.sshinjector.vpn.SshVpnService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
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

        private val _error = MutableSharedFlow<UiMessage>(extraBufferCapacity = 1)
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
                    serverRepository.allServersFlow
                        .catch { e ->
                            // 上游映射会走 Keystore 解密 (toDomain): 一条坏行抛异常就会让整个流终止,
                            // 列表从此永久冻结在上一次快照。这里记录 + 提示并保留 last known list。
                            if (e is CancellationException) throw e
                            Log.e("ServerListViewModel", "Failed to load servers: ${e.message}", e)
                            _error.tryEmit(
                                UiMessage.Res(R.string.server_list_error_load, listOf(e.message.orEmpty())),
                            )
                            _loading.value = false
                        }.collect {
                            _servers.value = it
                            _loading.value = false
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 兜底: collect 回调本身抛出的异常不会被上面的 catch 运算符接住
                    Log.e("ServerListViewModel", "Failed to load servers: ${e.message}", e)
                    _error.tryEmit(
                        UiMessage.Res(R.string.server_list_error_load, listOf(e.message.orEmpty())),
                    )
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
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(UiMessage.Res(R.string.server_list_error_delete, listOf(e.message.orEmpty())))
                }
            }
        }

        fun setActive(id: Long) {
            viewModelScope.launch {
                try {
                    serverRepository.setActiveServer(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(UiMessage.Res(R.string.server_list_error_set_default, listOf(e.message.orEmpty())))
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
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.tryEmit(
                        UiMessage.Res(R.string.server_list_error_toggle_default, listOf(e.message.orEmpty())),
                    )
                }
            }
        }

        fun connect(id: Long) {
            try {
                val server = _servers.value.find { it.id == id }
                if (server == null) {
                    _error.tryEmit(UiMessage.Res(R.string.server_list_error_missing))
                    return
                }

                _connectingServerId.value = id
                // 基线必须在启动服务**之前**取样: vpnState 是 StateFlow, 当前值很可能还是上一次
                // 尝试留下的终态 (Connected/Failed), 直接等终态会让新转圈立刻被收起。
                val baseline = vpnController.vpnState.value
                val context = getApplication<Application>()
                val intent =
                    Intent(context, SshVpnService::class.java).apply {
                        action = SshVpnService.ACTION_CONNECT
                        putExtra(SshVpnService.EXTRA_SERVER_ID, id)
                    }
                context.startForegroundService(intent)
                watchConnecting(id, baseline)
            } catch (e: Exception) {
                Log.e("ServerListViewModel", "Failed to start VPN service: ${e.message}", e)
                clearConnecting()
                _error.tryEmit(UiMessage.Res(R.string.server_list_error_start_vpn, listOf(e.message.orEmpty())))
            }
        }

        /**
         * 收起「连接中」转圈 (T-14)。
         *
         * 连接是异步的, 且失败不会回写 `isActive` (那是"默认服务器"标志, 与连通性无关) ——
         * 只等 `isActive` 会让失败后卡片永久转圈。这里看 VPN 状态机的**新**终态
         * (`Connected` / `Failed` / 用户取消时的 `Disconnecting`), 外加超时兜底。
         *
         * [baseline] 是启动服务前的状态快照: StateFlow 的当前值可能已经是上一次尝试的终态,
         * 不排除它就会把这次刚亮起的转圈立刻收起。`Connected` 还要求 server id 匹配本次请求,
         * 避免把别的服务器的连接当成自己的结果。
         */
        private fun watchConnecting(
            id: Long,
            baseline: VpnState,
        ) {
            viewModelScope.launch {
                try {
                    withTimeoutOrNull(CONNECTING_CLEAR_TIMEOUT_MS) {
                        // 本次尝试是否已离开基线 (看到 Connecting 即视为新事件) —— 重试时失败帧
                        // 可能与上一次的 Failed 内容完全相同, 只靠 `state != baseline` 会等到超时。
                        var sawAttemptProgress = false

                        fun isNewTerminal(state: VpnState): Boolean {
                            if (state.status == VpnState.VpnStatus.Connecting) {
                                sawAttemptProgress = true
                                return false
                            }
                            // 启动服务前的旧终态 (StateFlow 当前值) 不是本次尝试的结果
                            if (!sawAttemptProgress && state == baseline) return false
                            return when (state.status) {
                                VpnState.VpnStatus.Connected -> state.server?.id == id
                                VpnState.VpnStatus.Failed -> true
                                VpnState.VpnStatus.Disconnecting -> true
                                else -> false
                            }
                        }
                        vpnController.vpnState.first { isNewTerminal(it) }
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
                _error.tryEmit(UiMessage.Res(R.string.server_list_error_disconnect_vpn, listOf(e.message.orEmpty())))
            }
        }

        fun clearConnecting() {
            _connectingServerId.value = null
        }
    }
