package cn.srv0.sshinjector.ui.screen.server

import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.GENERATED_KEY_ALIAS_MAX_LENGTH
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.data.remote.ssh.newGeneratedKeyAlias
import cn.srv0.sshinjector.domain.model.LoginCredential
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.ServerProvisionerContract
import cn.srv0.sshinjector.domain.model.ServerProvisioning
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import cn.srv0.sshinjector.ui.component.UiMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 向导步骤 */
enum class WizardStep {
    SERVER_INFO,
    LOGIN_CREDENTIALS,
    PROVISIONING,
    RESULT,
}

/** 向导结果状态 */
sealed class WizardResult {
    object None : WizardResult()

    data class Success(
        val account: String,
        val keyAlias: String,
        /** 本次 provisioning 一致接受的主机密钥; null = 未采集到, 首次连接仍会要求确认。 */
        val hostKey: HostKeyPresentation? = null,
    ) : WizardResult()

    data class LocalOnly(
        val reason: String,
        val keyAlias: String,
        /** 同 [Success.hostKey]: 本地保存的服务器行也会落库, 能钉就钉。 */
        val hostKey: HostKeyPresentation? = null,
    ) : WizardResult()

    data class Failed(
        val message: UiMessage,
    ) : WizardResult()

    data class Tampered(
        val message: UiMessage,
    ) : WizardResult()
}

@HiltViewModel
class ServerWizardViewModel
    @Inject
    constructor(
        private val serverRepository: ServerRepository,
        private val keyManager: SshKeyManager,
        private val provisioner: ServerProvisionerContract,
        private val settingsDataStore: cn.srv0.sshinjector.data.local.preferences.SettingsDataStore,
    ) : ViewModel() {
        private val _currentStep = MutableStateFlow(WizardStep.SERVER_INFO)
        val currentStep = _currentStep.asStateFlow()

        // Step 1: 服务器信息
        private val _serverName = MutableStateFlow("")
        val serverName = _serverName.asStateFlow()
        private val _host = MutableStateFlow("")
        val host = _host.asStateFlow()
        private val _port = MutableStateFlow("22")
        val port = _port.asStateFlow()

        // Step 2: 登录凭证（仅本次配置用，不入库）
        private val _loginUsername = MutableStateFlow("")
        val loginUsername = _loginUsername.asStateFlow()
        private val _loginPassword = MutableStateFlow("")
        val loginPassword = _loginPassword.asStateFlow()

        // Step 3: 进度
        private val _currentProvisionStep = MutableStateFlow<ServerProvisioning.Step?>(null)
        val currentProvisionStep = _currentProvisionStep.asStateFlow()

        // Step 4: 结果
        private val _result = MutableStateFlow<WizardResult>(WizardResult.None)
        val result = _result.asStateFlow()

        private val _saved = MutableStateFlow(false)
        val saved = _saved.asStateFlow()

        private val _error = MutableSharedFlow<UiMessage>(extraBufferCapacity = 1)
        val error = _error.asSharedFlow()

        /**
         * 保存编排状态。只服务 [onCleared] 的"能不能删向导密钥"判断:
         * - [SaveState.IN_FLIGHT]: 仓库写可能已经提交、只是 [_saved] 还没置位 (置位在写成功
         *   之后, 中间有窗口)。销毁时绝不能删别名 —— 删掉的可能是已落库服务器引用的私钥。
         * - [SaveState.FAILED]: 确定没提交, 可以回收。
         */
        private enum class SaveState { IDLE, IN_FLIGHT, COMMITTED, FAILED }

        @Volatile
        private var saveState = SaveState.IDLE

        /** onCleared 已执行: 在途 save 的失败分支据此补回收 (此后不会再有人重试)。 */
        @Volatile
        private var cleared = false

        fun setServerName(value: String) {
            _serverName.value = value
        }

        fun setHost(value: String) {
            _host.value = value
        }

        fun setPort(value: String) {
            _port.value = value
        }

        fun setLoginUsername(value: String) {
            _loginUsername.value = value
        }

        fun setLoginPassword(value: String) {
            _loginPassword.value = value
        }

        fun toLoginCredentials() {
            _currentStep.value = WizardStep.LOGIN_CREDENTIALS
        }

        fun toServerInfo() {
            _currentStep.value = WizardStep.SERVER_INFO
        }

        fun retry() {
            // 失败/篡改的密钥已经没用了: 下次 startProvision 生成新的
            if (_result.value is WizardResult.Failed || _result.value is WizardResult.Tampered) {
                discardProvisionAlias()
            }
            _currentStep.value = WizardStep.LOGIN_CREDENTIALS
            _result.value = WizardResult.None
        }

        /**
         * 删除向导生成但未落库的 key (幂等: 别名先摘除, 重复调用不会再删)。
         *
         * `deleteKey` 是阻塞的 Keystore + 文件 IO, 不能在主线程同步执行; 也不能挂
         * `viewModelScope` —— [onCleared] 时它已被取消, 清理会静默不执行。
         * 非主线程调用 (单元测试 / 已在线程池上) 就地执行, 便于观察结果。
         */
        private fun discardProvisionAlias() {
            val alias = provisionAlias ?: return
            provisionAlias = null
            val delete = { runCatching { keyManager.deleteKey(alias) } }
            if (isMainThread()) {
                keyCleanupScope.launch { delete() }
            } else {
                delete()
            }
        }

        private fun isMainThread(): Boolean {
            val looper = Looper.myLooper() ?: return false
            return looper == Looper.getMainLooper()
        }

        override fun onCleared() {
            cleared = true
            // 用户放弃向导 (未 save) 时不留无主密钥; 已保存 / 保存可能已提交 (IN_FLIGHT) 的
            // 绝不能删: 仓库写成功与 _saved 置位之间有窗口, 期间销毁会删掉已落库服务器
            // 引用的密钥 (该服务器此后永久无法认证)。
            if (!_saved.value && saveState != SaveState.IN_FLIGHT && saveState != SaveState.COMMITTED) {
                discardProvisionAlias()
            }
            // 登录密码只服务本次 provisioning: 不随 ViewModel 继续留在内存 (页面也在 collect)
            _loginPassword.value = ""
            super.onCleared()
        }

        /** 校验 Step1 输入，合法则进入 Step2 */
        fun submitServerInfo(onInvalid: (Int) -> Unit): Boolean {
            // 归一化首尾空白: 校验函数内部会 trim, 但后续拨号/写入用的是 state 原值 ——
            // " example.com " 能过校验却会让 JSch 连一个不存在的域名
            _serverName.value = _serverName.value.trim()
            _host.value = _host.value.trim()
            val nameError = ServerFormValidator.nameError(_serverName.value)
            val hostError = ServerFormValidator.hostError(_host.value)
            val portError = ServerFormValidator.portError(_port.value)
            return when {
                nameError == ServerFormError.NAME_REQUIRED || hostError == ServerFormError.HOST_REQUIRED -> {
                    onInvalid(R.string.wizard_require_fields)
                    false
                }
                nameError == ServerFormError.NAME_TOO_LONG -> {
                    onInvalid(R.string.server_error_name_too_long)
                    false
                }
                hostError != null -> {
                    onInvalid(R.string.server_error_host_invalid)
                    false
                }
                portError != null -> {
                    onInvalid(R.string.wizard_invalid_port)
                    false
                }
                else -> {
                    _currentStep.value = WizardStep.LOGIN_CREDENTIALS
                    true
                }
            }
        }

        /** 校验 Step2 输入，合法则启动 provisioning */
        fun submitCredentials(onInvalid: (Int) -> Unit): Boolean {
            val usernameError = ServerFormValidator.usernameError(_loginUsername.value)
            return when {
                usernameError == ServerFormError.USERNAME_REQUIRED -> {
                    onInvalid(R.string.wizard_require_login_username)
                    false
                }
                usernameError != null -> {
                    onInvalid(R.string.server_error_username_invalid)
                    false
                }
                else -> {
                    startProvision()
                    true
                }
            }
        }

        /** 向导生成的 key 别名: 重试时复用, 失败/放弃时删除 (否则 Keystore 累积无主密钥)。 */
        private var provisionAlias: String? = null

        private fun startProvision() {
            if (_currentStep.value == WizardStep.PROVISIONING) return
            _currentStep.value = WizardStep.PROVISIONING
            _result.value = WizardResult.None
            viewModelScope.launch {
                val alias = provisionAlias ?: newServerKeyAlias().also { provisionAlias = it }
                try {
                    // 与 KeyManager/ServerEdit 对齐: 生物识别解锁开关打开时, 向导生成的密钥
                    // 也必须 setUserAuthenticationRequired — 否则向导(密钥主入口)建的密钥
                    // 永远不带生物识别保护, 设置里的开关对这批服务器静默无效
                    val useBiometric = settingsDataStore.biometricUnlock.first()
                    keyManager.generateKeyPair(alias, SshKeyManager.DEFAULT_ALGORITHM, requireBiometric = useBiometric)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _currentStep.value = WizardStep.RESULT
                    _result.value =
                        WizardResult.Failed(
                            UiMessage.Res(R.string.wizard_error_key_generate, listOf(e.message.orEmpty())),
                        )
                    discardProvisionAlias()
                    return@launch
                }
                // getPublicKey 在证书缺失/生物识别失效时会 error(), 必须和 generateKeyPair 一样
                // 收进 try —— 否则异常逃出 viewModelScope, 向导永远卡在 PROVISIONING。
                val publicKey =
                    try {
                        keyManager.getPublicKey(alias)
                    } catch (e: Exception) {
                        _currentStep.value = WizardStep.RESULT
                        _result.value =
                            WizardResult.Failed(
                                UiMessage.Res(R.string.wizard_error_public_key, listOf(e.message.orEmpty())),
                            )
                        discardProvisionAlias()
                        return@launch
                    }
                val login =
                    LoginCredential(
                        host = _host.value,
                        port = _port.value.toIntOrNull() ?: 22,
                        username = _loginUsername.value,
                        password = _loginPassword.value,
                    )
                provisioner.provision(login, publicKey).collect { event ->
                    when (event) {
                        is ServerProvisioning.ProvisionEvent.StepStarted -> {
                            _currentProvisionStep.value = event.step
                        }
                        is ServerProvisioning.ProvisionEvent.StepCompleted -> {
                            _currentProvisionStep.value = event.step
                        }
                        is ServerProvisioning.ProvisionEvent.Finished -> {
                            _currentStep.value = WizardStep.RESULT
                            _currentProvisionStep.value = null
                            when (val outcome = event.outcome) {
                                is ServerProvisioning.Outcome.FullSuccess -> {
                                    _result.value = WizardResult.Success(outcome.account, alias, outcome.hostKey)
                                    // provisioning 已完成, 凭证不再需要: 立刻从内存里清掉
                                    _loginPassword.value = ""
                                }
                                is ServerProvisioning.Outcome.LocalOnly -> {
                                    _result.value = WizardResult.LocalOnly(outcome.reason, alias, outcome.hostKey)
                                    _loginPassword.value = ""
                                }
                                is ServerProvisioning.Outcome.TamperDetected -> {
                                    _result.value = WizardResult.Tampered(UiMessage.Res(R.string.wizard_error_tampered))
                                    discardProvisionAlias()
                                }
                                is ServerProvisioning.Outcome.Failed -> {
                                    _result.value = WizardResult.Failed(UiMessage.Text(outcome.message))
                                    discardProvisionAlias()
                                }
                            }
                        }
                    }
                }
            }
        }

        /** 保存服务器（username 固定为隧道账号，keyAlias 来自向导生成的密钥） */
        fun save(onDone: () -> Unit) {
            // 已保存, 或上一次写入仍在途: 不重复提交 (失败后允许重试)
            if (_saved.value || saveState == SaveState.IN_FLIGHT) return
            val alias =
                (_result.value as? WizardResult.Success)?.keyAlias
                    ?: (_result.value as? WizardResult.LocalOnly)?.keyAlias
                    ?: return
            val account =
                (_result.value as? WizardResult.Success)?.account
                    ?: ServerProvisioning.TUNNEL_ACCOUNT
            // 指纹与端点绑定: pin 是 provisioning 会话对 (host, port) 那把密钥的记录, 保存时
            // 端点已变就宁可不钉也不能钉错端点 (RESULT 期间流程上不允许改 host, 但这是
            // 结构不变量, 不该靠流程巧合)。
            val capturedHostKey =
                (_result.value as? WizardResult.Success)?.hostKey
                    ?: (_result.value as? WizardResult.LocalOnly)?.hostKey
            val pin =
                capturedHostKey?.takeIf {
                    it.host == _host.value.trim() && it.port == (_port.value.toIntOrNull() ?: 22)
                }
            saveState = SaveState.IN_FLIGHT
            viewModelScope.launch {
                try {
                    serverRepository.saveServerEdit(
                        -1L,
                        ServerConfig(
                            name = _serverName.value.trim(),
                            host = _host.value.trim(),
                            port = _port.value.toIntOrNull() ?: 22,
                            username = account,
                            keyAlias = alias,
                            keyAlgorithm = ServerConfig.KeyAlgorithm.ECDSA_P384,
                            isActive = false,
                            hostKeyFingerprint = pin?.fingerprintSha256,
                        ),
                        setAsDefault = false,
                    )
                } catch (e: CancellationException) {
                    // 页面销毁取消: 写是否已提交未知 → 状态留在 IN_FLIGHT, onCleared 保守不删别名
                    throw e
                } catch (e: Exception) {
                    // 加密失败不降级为明文——保存中止并提示重试，绝不落明文
                    saveState = SaveState.FAILED
                    _error.tryEmit(
                        UiMessage.Res(R.string.wizard_error_save, listOf(e.message.orEmpty())),
                    )
                    // 向导已关闭: 不会再有重试, 这个别名永远不会被引用 → 回收
                    if (cleared) discardProvisionAlias()
                    return@launch
                }
                saveState = SaveState.COMMITTED
                _saved.value = true
                // 保存成功后凭证使命结束, 不留在内存
                _loginPassword.value = ""
                onDone()
            }
        }

        private companion object {
            /**
             * 独立的清理 scope: onCleared 时 viewModelScope 已取消, 但未落库的向导密钥
             * 仍必须删掉。进程级、不随页面销毁取消, best-effort。
             */
            val keyCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
    }

/**
 * 新建服务器密钥的别名: 统一走 [newGeneratedKeyAlias] 的短名 + 唯一后缀口径
 * (`server_key_` + 12 hex, 总长 ≤ [GENERATED_KEY_ALIAS_MAX_LENGTH])。
 * 旧实现用 32 hex + take(64), 名字过长且没有统一上限。
 */
internal fun newServerKeyAlias(): String = newGeneratedKeyAlias("server_key_")
