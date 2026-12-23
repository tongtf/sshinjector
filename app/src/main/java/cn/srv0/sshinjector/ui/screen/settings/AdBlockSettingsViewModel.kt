package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.AdBlockManager
import cn.srv0.sshinjector.data.local.AdBlockRemoteState
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AdBlockSettingsViewModel
    @Inject
    constructor(
        private val settingsDataStore: SettingsDataStore,
        private val adBlockManager: AdBlockManager,
    ) : ViewModel() {
        // 当前可见 / 可编辑的规则文本 (每行一条); 首次打开 = 运行时已保存内容, 否则内置清单
        private val _rulesText = MutableStateFlow("")
        val rulesText: StateFlow<String> = _rulesText.asStateFlow()

        // 持久化的远程缓存规则文本 (连接时与 rules 叠加生效); UI 仅用于计数, 不展示其内容。
        private val _remoteText = MutableStateFlow("")
        val remoteText: StateFlow<String> = _remoteText.asStateFlow()

        // 搜索关键字 (对规则做子串过滤, 仅影响展示与统计)
        private val _query = MutableStateFlow("")
        val query: StateFlow<String> = _query.asStateFlow()

        // 初始读取是否失败: 失败时草稿为空只代表"没读到", 不代表磁盘上没有规则;
        // 此时 setRules(空) 绝不能落库 null (会把用户已保存的规则抹掉)。
        private var initialLoadFailed = false

        // 过滤后的命中行数 (用于统计)
        val visibleRuleCount: StateFlow<Int> =
            combine(_rulesText.asStateFlow(), _query.asStateFlow(), ::Pair)
                .map { (text, q) -> countRules(text, q) }
                .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

        // 过滤后的规则行列表 (用于快速查看匹配项)
        val filteredLines: StateFlow<List<String>> =
            combine(_rulesText.asStateFlow(), _query.asStateFlow(), ::Pair)
                .map { (text, q) -> filterRules(text, q) }
                .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

        // 远程规则源配置与上次拉取状态
        val remoteUrl: StateFlow<String> =
            settingsDataStore.adBlockRemoteUrl.stateIn(viewModelScope, SharingStarted.Eagerly, "")

        val refreshInterval: StateFlow<Int> =
            settingsDataStore.adBlockRefreshInterval.stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                SettingsDataStore.DEFAULT_ADBLOCK_REFRESH_MINUTES,
            )

        val remoteState: StateFlow<AdBlockRemoteState> =
            adBlockManager.state.stateIn(viewModelScope, SharingStarted.Eagerly, AdBlockRemoteState.Idle)

        // 最近一次**启动**的写操作是否失败: 失败置位, 成功清除。
        // 写入口各自 launch 独立协程 (完成顺序与启动顺序无关), 所以只有最近一次启动的写能更新它
        // (见 launchWrite 的启动票据); 更早启动、更晚完成的写不会覆盖它的结果。
        // 写失败不会再从 viewModelScope 逃逸 (见 launchWrite), UI 可据此提示重试。
        private val _saveFailed = MutableStateFlow(false)
        val saveFailed: StateFlow<Boolean> = _saveFailed.asStateFlow()

        // 写操作启动序号 (启动票据)。由 launchWrite 在主线程递增, 协程体在主线程读取,
        // 与 initialLoadFailed 同样是 viewModelScope 主线程内的普通字段。
        private var writeSequence = 0L

        init {
            // 手动编辑的规则仅来自 adBlockRules, 与远程刷新互不影响; 远程规则在连接时作为基础清单静默生效, UI 不展示其内容。
            viewModelScope.launch { loadInitialRules() }
            // 持久化的远程缓存文本 (磁盘旧缓存 + 刷新成功的新内容); 供顶部计数使用。
            viewModelScope.launch {
                adBlockManager.state.collect { state ->
                    if (state is AdBlockRemoteState.Ready) _remoteText.value = state.text.orEmpty()
                }
            }
        }

        /** 读取运行时保存的规则; 未保存则加载内置清单作为可编辑起点。 */
        private suspend fun loadInitialRules() {
            val saved =
                try {
                    settingsDataStore.adBlockRules.first().takeIf { it.isNotBlank() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 读取失败: 保留空草案供编辑, 但记下"没读到"以免后续保存用空值覆盖磁盘内容。
                    initialLoadFailed = true
                    return
                }
            initialLoadFailed = false
            _rulesText.value = saved.orEmpty()
        }

        // 搜索框绑定原始输入 (大小写原样保留, 否则每次按键都会被改写成小写);
        // 匹配时在 countRules/filterRules 内部转小写做大小写不敏感比较。
        fun setQuery(query: String) {
            _query.value = query
        }

        /** 保存用户编辑; 空串 = 清空运行时覆盖, 界面回退内置清单以保持可见可继续编辑。 */
        fun setRules(text: String) {
            val trimmed = text.trimEnd('\n')
            launchWrite {
                if (initialLoadFailed && trimmed.isBlank()) {
                    // 初始加载失败时空草案是"没读到"而不是"用户清空": 落库 null 会抹掉磁盘上未知的规则。
                    // 保持草案 (仍可见可编辑), 等用户写入非空规则或点"恢复内置默认"再解除保护。
                    _rulesText.value = trimmed
                    return@launchWrite false
                }
                settingsDataStore.setAdBlockRules(trimmed.ifBlank { null })
                initialLoadFailed = false
                _rulesText.value = trimmed
                true
            }
        }

        /** 恢复内置默认并清除运行时覆盖标记。 */
        fun resetToDefault() {
            // 清空自定义查漏补缺规则, 回退到远程/内置基础清单 (显式重置, 允许抹掉未知内容)。
            launchWrite {
                settingsDataStore.setAdBlockRules(null)
                initialLoadFailed = false
                _rulesText.value = ""
                true
            }
        }

        /** 保存远程规则源 URL (空串 = 关闭远程加载) 并立即拉取一次。 */
        fun saveRemoteUrlAndRefresh(url: String) {
            launchWrite {
                settingsDataStore.setAdBlockRemoteUrl(url.trim())
                adBlockManager.update()
                true
            }
        }

        /** 把远程源重置为内置默认 URL (jsDelivr); 而非清空成空串导致输入框只剩 example.com 占位提示。 */
        fun resetRemoteUrlToDefault() {
            val url = SettingsDataStore.DEFAULT_ADBLOCK_REMOTE_URL
            launchWrite {
                settingsDataStore.setAdBlockRemoteUrl(url)
                true
            }
        }

        /** 自动刷新间隔(分钟); 约束在允许范围内。 */
        fun setRefreshInterval(minutes: Int) {
            val safe =
                minutes
                    .toLong()
                    .coerceIn(
                        SettingsDataStore.MIN_ADBLOCK_REFRESH_MINUTES,
                        SettingsDataStore.MAX_ADBLOCK_REFRESH_MINUTES,
                    ).toInt()
            launchWrite {
                settingsDataStore.setAdBlockRefreshInterval(safe)
                true
            }
        }

        /** 立即从配置的 URL 拉取一次。 */
        fun refreshNow() {
            launchWrite {
                adBlockManager.update()
                true
            }
        }

        /**
         * 执行一次写操作并兜住所有异常。
         *
         * 每次调用都 launch 一个独立协程 (写与写之间不串行, 慢写不阻塞快写), 因此完成顺序与启动顺序
         * 无关。启动时领一张票据 ([writeSequence]), **只有最近一次启动的写**能更新 [saveFailed]:
         * 否则先启动的慢写会在后启动的快写之后完成, 把"成功"覆盖成"失败" (或反之), 标志与实际相反。
         *
         * 不兜异常的后果: 异常从 `viewModelScope.launch` 逃逸 (单测里直接判失败; 真机上该协程以异常结束,
         * 用户只看到"点了没反应")。失败只置位 [saveFailed] (仅当它仍是最新写) 并记一条节流 WARNING
         * (无 adb 现场, 应用内日志是唯一诊断面); 取消不是失败, 原样上抛且不改变标志。
         *
         * @param block 返回 true = 确实写入成功 (清除 [saveFailed]); 返回 false = 没有写
         *   (如初始读取失败时的空白保存), 不改变失败标志。
         */
        private fun launchWrite(block: suspend () -> Boolean) {
            val ticket = ++writeSequence
            viewModelScope.launch {
                try {
                    if (block() && ticket == writeSequence) _saveFailed.value = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (ticket == writeSequence) _saveFailed.value = true
                    VpnController.appLogThrottled(
                        "广告过滤设置保存失败 · ${e.message ?: e::class.simpleName ?: "unknown"}",
                        level = LogLevel.WARNING,
                        // 动态细节不能进节流键: 否则每次失败都是新键, 节流失效且刷穿日志缓存。
                        throttleKey = "广告过滤设置保存失败",
                    )
                }
            }
        }

        private fun countRules(
            text: String,
            query: String,
        ): Int {
            val needle = query.lowercase()
            var n = 0
            for (line in text.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty() || isComment(t)) continue
                if (needle.isBlank() || t.lowercase().contains(needle)) n++
            }
            return n
        }

        private fun filterRules(
            text: String,
            query: String,
        ): List<String> {
            val needle = query.lowercase()
            // 只保留展示上限内的命中行: 本地规则可达上万条, 全量建表 + 逐条 compose 会明显卡顿。
            // 命中总数由 countRules 单独统计 (不建表), UI 据此提示"命中 N / 共 M"。
            return text
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !isComment(it) }
                .filter { needle.isBlank() || it.lowercase().contains(needle) }
                .take(MAX_FILTERED_LINES)
                .toList()
        }

        private fun isComment(line: String): Boolean = line.startsWith("!") || line.startsWith("[")

        private companion object {
            /** 搜索命中行的展示上限 (只截断预览, 计数仍为全量)。 */
            const val MAX_FILTERED_LINES = 200
        }
    }
