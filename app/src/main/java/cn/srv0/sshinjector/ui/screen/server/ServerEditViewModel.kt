package cn.srv0.sshinjector.ui.screen.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.data.remote.ssh.KnownHostsManager
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.data.remote.ssh.StoredFingerprint
import cn.srv0.sshinjector.data.remote.ssh.listKeyAliases
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.usecase.ServerDeleter
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.ui.component.UiMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

        /** 当前 known_hosts 与 DB 的主机指纹状态 (T-11 可见化; trustStatus = NONE 才是尚未信任)。 */
        private val _storedFingerprint = MutableStateFlow(StoredFingerprintUi())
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

        /**
         * 当前服务器行在 DB 中固定的主机密钥指纹 (`servers.hostKeyFingerprint`)。
         *
         * 由 [load] 读到配置时写入、[resetHostKey] 成功后清空; 只用于展示 DB 与 known_hosts
         * 两份记录的组合状态 ([TrustRecordStatus]), 不参与任何信任判定。只在主线程读写。
         */
        private var dbHostKeyFingerprint: String? = null

        /** [dbHostKeyFingerprint] 是否已有结论 (含"确实没有"); 防止每次刷新都查一次 DB。 */
        private var dbFingerprintLoaded = false

        /**
         * DB 指纹快照的代际, [load] 与 [ensureDbFingerprintLoaded] 共享。
         *
         * 两个读取点都会在挂起期间被 [resetHostKey] 抢先给出"已清空"的结论 (用户在 Room 读取
         * 完成前点了重置): 读回后只有代际未变才允许落值, 否则旧快照会把刚清掉的指纹复活。
         * 与 [fingerprintRequestId] 分工: 后者管 known_hosts 读取与 UI 落值, 前者只管
         * [dbHostKeyFingerprint] 这一份 DB 快照。只在主线程读写。
         */
        private var dbFingerprintGeneration = 0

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

        /**
         * 刷新指纹展示 (服务器编辑页; host 为空/端口非法时 known_hosts 侧视为没有记录)。
         *
         * 结果会与 [load] 记下的 DB 指纹合并成 [TrustRecordStatus]; 只读, 不写任何存储。
         * [serverId] 只用于补读 DB 快照 (进程死亡恢复时 [load] 被页面守卫跳过, 见
         * [ensureDbFingerprintLoaded]); 每个页面实例至多读一次。
         * 返回 [Job] 只为让单测能确定性等待真实 [Dispatchers.IO] 读取完成; UI 侧忽略返回值。
         */
        fun refreshStoredFingerprint(
            host: String,
            port: Int,
            serverId: Long = -1,
        ): Job {
            val h = host.trim()
            val requestId = ++fingerprintRequestId
            return viewModelScope.launch {
                val stored =
                    try {
                        withContext(Dispatchers.IO) {
                            if (h.isEmpty() || port <= 0) {
                                StoredFingerprint.Absent
                            } else {
                                knownHostsManager.getStoredFingerprintState(h, port)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 只有仍是最新请求才提示/落值: 过期请求讲的是旧 host/port, 会误导当前输入。
                        // 读失败 = 文件侧未知, 但 DB 快照是权威源, 不能跟着一起清 (见
                        // fingerprintReadFailureUi); 且 resetHostKey 已把在途请求作废。
                        if (requestId == fingerprintRequestId) {
                            _error.tryEmit(
                                UiMessage.Res(
                                    R.string.server_edit_error_load_fingerprint,
                                    listOf(e.message.orEmpty()),
                                ),
                            )
                            // 读失败也要补读 DB 快照 (进程恢复时 load 被页面守卫跳过),
                            // 否则"保留 DB 钉"只在 load 跑过的页面成立。
                            ensureDbFingerprintLoaded(serverId)
                            if (requestId == fingerprintRequestId) {
                                _storedFingerprint.value = fingerprintReadFailureUi(e.message.orEmpty())
                            }
                        }
                        return@launch
                    }
                // 只有仍是最新一次请求才落值: 重叠读取 / 重置后的在途读取都不能覆盖当前状态
                if (requestId != fingerprintRequestId) return@launch
                ensureDbFingerprintLoaded(serverId)
                // 补读 DB 期间 resetHostKey/新的刷新可能已发生: 再查一次代号再落值
                if (requestId != fingerprintRequestId) return@launch
                _storedFingerprint.value = stored.toUiState(dbHostKeyFingerprint)
            }
        }

        /**
         * 进程死亡恢复时页面用 rememberSaveable 还原了表单与 detailLoaded 守卫, [load] 不会重跑,
         * DB 快照就会是空的 —— 此时冲突记录会被错误地显示成 [TrustRecordStatus.FILE_ONLY]。
         * 首次刷新补读一次 (成功即置 [dbFingerprintLoaded], 后续刷新直接用快照; 读失败留待下次重试)。
         */
        private suspend fun ensureDbFingerprintLoaded(serverId: Long) {
            if (dbFingerprintLoaded || serverId <= 0) return
            val generation = dbFingerprintGeneration
            val db =
                try {
                    serverRepository.getServerById(serverId)?.hostKeyFingerprint
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 读失败只影响这一列展示; known_hosts 侧照常, 不误报成"已信任"
                    return
                }
            // 读取期间 load/resetHostKey 可能已给出更新的结论 (置 loaded / 推进代际): 不得覆盖
            if (dbFingerprintLoaded || generation != dbFingerprintGeneration) return
            dbHostKeyFingerprint = db
            dbFingerprintLoaded = true
        }

        /**
         * known_hosts 读取失败时的展示状态: fail closed, 但保留 DB 钉。
         *
         * 旧实现直接写 [StoredFingerprintUi] 默认值, 连 DB 快照一起抹掉; 而 UI 只在
         * trustStatus == [TrustRecordStatus.NONE] 时才显示"尚未信任", 于是一次瞬时读失败就把
         * 已固定的服务器显示成未信任。现在文件侧记为未知 ([FingerprintStatus.MALFORMED],
         * 原因进错误行): 有 DB 钉 → [TrustRecordStatus.CONFLICT], 无钉 → [TrustRecordStatus.MALFORMED],
         * 两者都不会落到 NONE。
         */
        private fun fingerprintReadFailureUi(reason: String): StoredFingerprintUi {
            val db = normalizedFingerprint(dbHostKeyFingerprint)
            return StoredFingerprintUi(
                status = FingerprintStatus.MALFORMED,
                malformedReason = reason,
                dbFingerprint = db,
                trustStatus = if (db == null) TrustRecordStatus.MALFORMED else TrustRecordStatus.CONFLICT,
            )
        }

        /**
         * 数据层存储状态 → 展示状态: Present 保留指纹原文, Malformed 保留原因供 UI 套错误文案;
         * 同时带上 DB 指纹与两份记录的组合状态 ([trustRecordStatus])。
         */
        private fun StoredFingerprint.toUiState(dbFingerprint: String?): StoredFingerprintUi {
            val fileState =
                when (this) {
                    StoredFingerprint.Absent -> StoredFingerprintUi()
                    is StoredFingerprint.Present ->
                        StoredFingerprintUi(FingerprintStatus.PRESENT, fingerprint = fingerprint)
                    is StoredFingerprint.Malformed ->
                        StoredFingerprintUi(FingerprintStatus.MALFORMED, malformedReason = reason)
                }
            return fileState.copy(
                dbFingerprint = normalizedFingerprint(dbFingerprint),
                trustStatus = trustRecordStatus(dbFingerprint, this),
            )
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
                    // 两处都清完后, VM 里的 DB 快照也必须同步清空, 否则下一次刷新会从旧值复活 DB_ONLY。
                    // 先推进代际再写结论: 在途的 load/补读读回的是重置前的旧值, 不得覆盖这里。
                    ++dbFingerprintGeneration
                    dbHostKeyFingerprint = null
                    dbFingerprintLoaded = true
                    // T-11: 重置后 UI 立即回到「尚未信任」, 无需等下次进页
                    _storedFingerprint.value = StoredFingerprintUi()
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
                    // 读取前记代际: 挂起期间 resetHostKey 可能已完成, 旧配置不得覆盖它的结论
                    val generation = dbFingerprintGeneration
                    val config = serverRepository.getServerById(serverId)
                    config?.let {
                        if (generation == dbFingerprintGeneration) {
                            // DB 指纹是 check() 的权威源, 先记进 VM 再回调页面 (刷新指纹时要用到它)
                            dbHostKeyFingerprint = it.hostKeyFingerprint
                            dbFingerprintLoaded = true
                        }
                        onLoaded(it)
                    }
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

/** 已信任主机指纹的展示状态。 */
enum class FingerprintStatus {
    /** 没有记录: 首次连接会自动记录并信任。 */
    NONE,

    /** 有合法指纹。 */
    PRESENT,

    /** 记录存在但指纹字段损坏: fail closed, 只能由用户显式重置。 */
    MALFORMED,
}

/**
 * DB 指纹 (`servers.hostKeyFingerprint`) 与 known_hosts 记录的组合状态 (纯展示, 不参与信任判定)。
 *
 * 与 [cn.srv0.sshinjector.domain.vpn.decideHostKeyTrust] 同口径: 任一来源有记录就不再是"未知";
 * 两份记录不一致、或文件记录损坏而 DB 仍有钉时一律 [CONFLICT] (fail closed, UI 绝不显示成"已信任")。
 */
enum class TrustRecordStatus {
    /** 两处都没有记录: 首次连接会走 TOFU 确认。 */
    NONE,

    /** 只有 known_hosts 有记录。 */
    FILE_ONLY,

    /** 只有 DB 有指纹 (known_hosts 行缺失): 信任以 DB 为准。 */
    DB_ONLY,

    /** 两处都有且指向同一指纹 (兼容旧版带填充 token)。 */
    BOTH_MATCH,

    /** 两处都有但不同, 或文件记录损坏而 DB 仍有钉: 必须人工核对后重置。 */
    CONFLICT,

    /** 只有文件记录且损坏 (无 DB 钉): fail closed, 只能显式重置。 */
    MALFORMED,
}

/** 指纹规范化: 去首尾空白, 空白串视为"没有记录"。比较时另去 base64 填充, 见 [sameFingerprint]。 */
internal fun normalizedFingerprint(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

/** 同一 digest 的 OpenSSH 标准 token (无填充) 与旧版非标 token (带 '=' 填充) 视为相等。 */
private fun sameFingerprint(
    a: String,
    b: String,
): Boolean = a.trimEnd('=') == b.trimEnd('=')

/**
 * DB 指纹 + known_hosts 记录 → 组合状态。判定矩阵 (行 = 文件记录, 列 = DB):
 *
 * | 文件 \ DB | 无 | 有 |
 * |---|---|---|
 * | Absent | [TrustRecordStatus.NONE] | [TrustRecordStatus.DB_ONLY] |
 * | Present 且相等 | [TrustRecordStatus.FILE_ONLY] | [TrustRecordStatus.BOTH_MATCH] |
 * | Present 但不等 | [TrustRecordStatus.FILE_ONLY] | [TrustRecordStatus.CONFLICT] |
 * | Malformed | [TrustRecordStatus.MALFORMED] | [TrustRecordStatus.CONFLICT] |
 *
 * 空/空白指纹按"没有记录"处理 (与 [cn.srv0.sshinjector.domain.vpn.decideHostKeyTrust] 一致),
 * 比较区分大小写 (base64 载荷大小写敏感), 只兼容旧版 token 的 '=' 填充。
 */
internal fun trustRecordStatus(
    dbFingerprint: String?,
    file: StoredFingerprint,
): TrustRecordStatus {
    val db = normalizedFingerprint(dbFingerprint)
    return when (file) {
        StoredFingerprint.Absent ->
            if (db == null) TrustRecordStatus.NONE else TrustRecordStatus.DB_ONLY
        is StoredFingerprint.Present -> {
            val fileFingerprint = normalizedFingerprint(file.fingerprint)
            when {
                // 防御: Present 却带不出合法 token 等同于损坏行, fail closed 而不是当成"已信任"
                fileFingerprint == null ->
                    if (db == null) TrustRecordStatus.MALFORMED else TrustRecordStatus.CONFLICT
                db == null -> TrustRecordStatus.FILE_ONLY
                sameFingerprint(db, fileFingerprint) -> TrustRecordStatus.BOTH_MATCH
                else -> TrustRecordStatus.CONFLICT
            }
        }
        is StoredFingerprint.Malformed ->
            if (db == null) TrustRecordStatus.MALFORMED else TrustRecordStatus.CONFLICT
    }
}

/**
 * 指纹区块的 UiState: [FingerprintStatus.PRESENT] 保留原始指纹串, [FingerprintStatus.MALFORMED] 带解析失败原因;
 * [dbFingerprint] / [trustStatus] 是 DB 与 known_hosts 两份记录的组合视图。
 */
data class StoredFingerprintUi(
    val status: FingerprintStatus = FingerprintStatus.NONE,
    val fingerprint: String? = null,
    /** 记录损坏或读取失败的原因 (错误行文案的参数); 与 [status] 一起决定主行内容。 */
    val malformedReason: String? = null,
    /** DB 中固定的指纹原文 (已 trim); null = DB 没有记录。 */
    val dbFingerprint: String? = null,
    /** 两份记录的组合状态; 只有它等于 [TrustRecordStatus.NONE] 才表示"尚未信任"。 */
    val trustStatus: TrustRecordStatus = TrustRecordStatus.NONE,
)
