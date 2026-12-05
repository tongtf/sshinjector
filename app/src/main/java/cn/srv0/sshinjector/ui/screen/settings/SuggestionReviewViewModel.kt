package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.domain.usecase.StatsListApplier
import cn.srv0.sshinjector.domain.vpn.StatsListOps
import cn.srv0.sshinjector.domain.vpn.StatsSuggestionStore
import cn.srv0.sshinjector.domain.vpn.Suggestion
import cn.srv0.sshinjector.domain.vpn.SuggestionKey
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

/** 复核页状态。 */
data class SuggestionReviewUiState(
    val items: List<Suggestion> = emptyList(),
    /** 已勾选 (新出现的条目默认勾选); 元素是 [SuggestionKey]。 */
    val selected: Set<SuggestionKey> = emptySet(),
    val applying: Boolean = false,
    /** 最近一次应用条数; 页面据此弹带「撤销」的 Snackbar, 消费后置 null。 */
    val appliedCount: Int? = null,
    /** 撤销成功 (一次性)。 */
    val undone: Boolean = false,
    /** 应用 / 撤销失败 (一次性; 页面对应 Snackbar)。 */
    val failed: Boolean = false,
)

/**
 * 「待确认建议」复核页 (设计 §9.3)。
 *
 * 页面只做三件事: 勾选 (默认全选)、删单条 / 全部丢弃、应用勾选项。应用后把**已应用**的条目从
 * 待确认列表移除, 未勾选的留在列表里; 撤销用 [StatsListApplier] 返回的"应用前快照"精确回写,
 * 并把应用时移除的条目重新放回待确认列表 (否则撤销后列表空掉、这些建议再也无法被重新应用)。
 *
 * 状态映射 (i18n) 全部交给页面: 这里只有 `count` / 三个一次性布尔, 没有任何用户可见文案。
 */
@HiltViewModel
class SuggestionReviewViewModel
    @Inject
    constructor(
        private val suggestionStore: StatsSuggestionStore,
        private val applier: StatsListApplier,
    ) : ViewModel() {
        private val _state = MutableStateFlow(SuggestionReviewUiState())
        val state: StateFlow<SuggestionReviewUiState> = _state.asStateFlow()

        /**
         * 最近一次应用的撤销记录。
         *
         * @param token "应用前快照" —— 撤销就是原样写回它。
         * @param items 应用时从待确认列表移除的条目 —— 撤销成功后必须重新入列, 否则条目既不在
         *   名单 (已被快照回写) 也不在待确认列表 ([applySelected] 已删), 永久丢失。
         */
        private data class UndoRecord(
            val token: StatsListOps.State,
            val items: List<Suggestion>,
        )

        /** 非空即可撤销; 只在撤销**成功**后清空 (失败要让用户重试)。 */
        private var undoRecord: UndoRecord? = null

        /**
         * 应用 / 撤销串行: 两次回写交错时, 后一次会拿**同一个旧快照**覆盖前一次刚写入的结果
         * (双点撤销 = 把用户撤回后的新编辑再撤回一次)。[SuggestionReviewUiState.applying] 是
         * 面向 UI 的闸门, 这把锁保证即使闸门被绕过也只有一个写入在飞。
         */
        private val opMutex = Mutex()

        /** 上一次看到的键集合: 用来判定"新出现的条目"并默认勾选。 */
        private var seenKeys: Set<SuggestionKey> = emptySet()

        init {
            viewModelScope.launch {
                suggestionStore.state.collect { items ->
                    val keys = items.map { it.key }.toSet()
                    val fresh = keys - seenKeys
                    seenKeys = keys
                    _state.update { cur ->
                        cur.copy(items = items, selected = (cur.selected intersect keys) + fresh)
                    }
                }
            }
        }

        fun setSelected(
            key: SuggestionKey,
            checked: Boolean,
        ) {
            _state.update { cur ->
                cur.copy(selected = if (checked) cur.selected + key else cur.selected - key)
            }
        }

        fun selectAll() {
            _state.update { it.copy(selected = it.items.map { item -> item.key }.toSet()) }
        }

        fun deselectAll() {
            _state.update { it.copy(selected = emptySet()) }
        }

        /** 删单条 (只出待确认列表, 不动任何名单)。 */
        fun discard(key: SuggestionKey) {
            suggestionStore.remove(key.domain, key.target)
        }

        fun discardAll() {
            suggestionStore.clear()
        }

        fun applySelected() {
            val cur = _state.value
            if (cur.applying) return
            val chosen = cur.items.filter { it.key in cur.selected }
            if (chosen.isEmpty()) return
            _state.update { it.copy(applying = true) }
            viewModelScope.launch {
                try {
                    opMutex.withLock {
                        val token = applier.apply(chosen)
                        // 只在写成功后移除 (失败则条目留在列表里让用户重试)
                        chosen.forEach { suggestionStore.remove(it.domain, it.target) }
                        // 记录本次移除的条目, 撤销时按原样放回 (见 UndoRecord.items)
                        undoRecord = UndoRecord(token, chosen)
                    }
                    _state.update { it.copy(applying = false, appliedCount = chosen.size, undone = false) }
                } catch (e: CancellationException) {
                    _state.update { it.copy(applying = false) }
                    throw e
                } catch (_: Exception) {
                    _state.update { it.copy(applying = false, failed = true) }
                }
            }
        }

        /**
         * 撤销最近一次应用 (精确回写应用前快照), 并把应用时移除的条目放回待确认列表。
         * 成功后记录作废, 不会再次回写; 失败则保留记录供重试。
         */
        fun undo() {
            val record = undoRecord ?: return
            if (_state.value.applying) return
            _state.update { it.copy(applying = true) }
            viewModelScope.launch {
                try {
                    opMutex.withLock {
                        applier.restore(record.token)
                        // 名单已回写, 待确认列表也要复原: 应用时移除的条目重新入列, 否则撤销后列表空掉、
                        // 这些建议再也无法被重新应用。store 按 (domain, target) 去重, 重复入列无副作用。
                        record.items.forEach { item ->
                            suggestionStore.put(item.domain, item.target, item.direction, item.note)
                        }
                        undoRecord = null
                    }
                    _state.update { it.copy(applying = false, appliedCount = null, undone = true) }
                } catch (e: CancellationException) {
                    _state.update { it.copy(applying = false) }
                    throw e
                } catch (_: Exception) {
                    _state.update { it.copy(applying = false, appliedCount = null, failed = true) }
                }
            }
        }

        /** 一次性状态消费 (页面弹出 Snackbar 后调用)。 */
        fun consumeTransient() {
            _state.update { it.copy(appliedCount = null, undone = false, failed = false) }
        }
    }
