package cn.srv0.sshinjector.data.remote.ssh

import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 当前展示在对话框里的待确认请求。
 *
 * [requestId] 单调递增且永不复用: [HostKeyTrustGate.approve] / [HostKeyTrustGate.reject]
 * 只接受与当前请求匹配的 id, 上一轮弹窗的迟到答案一律返回 false。
 */
data class PendingHostKeyTrust(
    val presentation: HostKeyPresentation,
    val requestId: Long,
)

/**
 * [HostKeyTrustCoordinator] 与 Compose 对话框之间的桥 (纯 JVM, 不依赖 Android/Compose)。
 *
 * 本类实现 [HostKeyTrustUi]: coordinator 在 KEX 线程上调用 [confirm], 它把请求发布到
 * [pending] 供 UI 渲染, 并挂起等待 [approve] / [reject] / [cancelAll]。生产接线是
 * 「先建本对象, 再以它作为 coordinator 的 UI」, 所以构造参数是 coordinator 的**惰性提供者**
 * (只在 [cancelAll] 里取值): 两者之间的构造环由提供者打破, 而不是先建一半再回填。
 *
 * ## 并发不变量
 * - **单对话框**: [promptMutex] 串行化提示, 不同 host 排队, 同一时刻 [pending] 最多一个值。
 * - **同 host 合并**: 由 coordinator 完成 (同 `host:port` 同密钥只调一次 [confirm]),
 *   本类不再去重。
 * - **答案只生效一次**: [approve] / [reject] 校验 requestId 并依赖 [CompletableDeferred]
 *   的一次性完成语义, 重复/迟到作答返回 false 且不改变已定结果。
 * - **取消不可翻转**: [cancelAll] 先在 [lock] 内递增代际并摘走当前提示, 再 (锁外) 让协调器把组
 *   收尾为 [HostKeyTrustOutcome.Cancelled], 最后才完成闸门的答案; 排队者在拿到 [promptMutex] 后
 *   发现代际变化直接失败, 不会为已取消的组再弹一次; 迟到的 approve 也无法把结果翻回「信任」。
 * - **UI 不可见 = 快速失败**: 初始即不可见 (fail closed, 由 MainActivity 的 `onStart` 打开);
 *   [setUiAvailable] 为 false 时新请求不排队、不发布 [pending], 当前与排队请求一并按
 *   [HostKeyTrustAnswer.UI_UNAVAILABLE] 收尾 (同一代际机制); 后台/开机自连绝不挂着等满超时。
 * - **无泄漏**: 每条终止路径 (作答/取消/超时/UI 不可见/调用方被取消) 都会把 [pending] 复位为 null。
 */
class HostKeyTrustGate(
    private val coordinatorProvider: () -> HostKeyTrustCoordinator,
) : HostKeyTrustUi {
    private class Prompt(
        val requestId: Long,
        val presentation: HostKeyPresentation,
    ) {
        val answer = CompletableDeferred<HostKeyTrustAnswer>()
    }

    /**
     * 保护 [current] / [nextRequestId] / [cancelGeneration] / [uiAvailable],
     * 以及 [pendingState] 的发布顺序。
     */
    private val lock = Any()

    /** 同一时刻只允许一个提示; 其它 host 在这里排队等待。 */
    private val promptMutex = Mutex()

    private var nextRequestId = 0L
    private var current: Prompt? = null

    /**
     * 取消/禁用代际: 排队者若在等锁期间经历过 [cancelAll] 或 [setUiAvailable]`(false)`,
     * 拿到锁后不再弹出已作废的提示 (即使 UI 随后又恢复可见)。
     */
    private var cancelGeneration = 0L

    /**
     * UI 是否可见: **默认 false (fail closed)**, 只在 [lock] 内读写。
     *
     * 唯一打开点是 MainActivity 的 `onStart` (关闭点是 `onStop`): Activity 尚未可见时
     * (后台/开机自连) 的确认请求必须立刻失败, 而不是占着 KEX 线程等满提示超时。
     */
    private var uiAvailable = false

    private val pendingState = MutableStateFlow<PendingHostKeyTrust?>(null)

    /** 当前待确认的请求; 没有弹窗时为 null。UI 只读该流。 */
    val pending: StateFlow<PendingHostKeyTrust?> = pendingState.asStateFlow()

    /**
     * [HostKeyTrustUi] 实现: 发布 [presentation] 并挂起, 直到用户作答或取消。
     *
     * 返回 [HostKeyTrustAnswer.APPROVED] = 用户信任该密钥;
     * [HostKeyTrustAnswer.REJECTED] = 用户拒绝;
     * [HostKeyTrustAnswer.UI_UNAVAILABLE] = 没问到用户 (UI 不可见 / 排队请求作废 / 提示被清掉)。
     * 调用方协程被取消时先复位 [pending] 再把 [kotlinx.coroutines.CancellationException] 原样抛出。
     */
    override suspend fun confirm(presentation: HostKeyPresentation): HostKeyTrustAnswer {
        // UI 不可见时在入口就失败: 不进队列, 也不发布 pending (后台/开机自连不占 KEX 线程)。
        val entryGeneration =
            synchronized(lock) {
                if (uiAvailable) cancelGeneration else null
            } ?: return HostKeyTrustAnswer.UI_UNAVAILABLE
        return promptMutex.withLock {
            val prompt =
                publish(presentation, entryGeneration)
                    ?: return@withLock HostKeyTrustAnswer.UI_UNAVAILABLE
            try {
                prompt.answer.await()
            } finally {
                clearIfCurrent(prompt)
            }
        }
    }

    /** 「信任并连接」: 只在 [requestId] 仍是当前请求时生效, 返回是否由本次调用释放。 */
    fun approve(requestId: Long): Boolean = answer(requestId, HostKeyTrustAnswer.APPROVED)

    /** 「取消连接」: 语义同 [approve], 答案换成 [HostKeyTrustAnswer.REJECTED]。 */
    fun reject(requestId: Long): Boolean = answer(requestId, HostKeyTrustAnswer.REJECTED)

    /**
     * 断开/销毁路径: 清空 [pending], 让排队者随代际失败, 并委托
     * [HostKeyTrustCoordinator.cancelAll] 把所有等待组标记为已取消。
     *
     * 顺序是语义的一部分: 先在 [lock] 内递增代际并摘走当前提示 (协调器调用**绝不持锁**),
     * 由 `coordinator.cancelAll()` **先**把组收尾为 [HostKeyTrustOutcome.Cancelled],
     * **之后**才完成闸门的答案。反过来的话, 完成答案可能立刻在另一线程恢复提示者并把
     * [HostKeyTrustAnswer.REJECTED] 投递给协调器, 与取消竞争组的首次完成, 结果取决于线程时序;
     * 现在组已是 Cancelled, 这个答案和任何迟到的作答都不会再被采用。
     *
     * 降级路径: 协调器 (或其提供者) 抛异常时只记一条 WARNING, 答案仍在 `finally` 里按
     * [HostKeyTrustAnswer.REJECTED] 收尾, 绝不让提示者挂到 120s 提示超时。此时组没有被标记为
     * Cancelled, 该答案通常会被协调器采用并归因为 `Rejected(USER)` (不是 Cancelled) ——
     * 归因不精确, 但既不挂起也不放行 (fail closed)。
     */
    fun cancelAll() {
        val cancelled =
            synchronized(lock) {
                cancelGeneration++
                val prompt = current
                current = null
                pendingState.value = null
                prompt
            }
        // 顺序不能反过来 (先完成 answer 再 cancelAll): 见上方 KDoc。
        // finally 保证协调器失败时答案也被收尾。
        try {
            coordinatorProvider().cancelAll()
        } catch (e: Exception) {
            VpnController.appLog(
                "主机密钥确认取消失败 · 协调器异常 — ${e.message ?: e.javaClass.simpleName}; " +
                    "提示按 REJECTED 收尾 (降级, 可能归因为用户拒绝)",
                LogLevel.WARNING,
            )
        } finally {
            cancelled?.answer?.complete(HostKeyTrustAnswer.REJECTED)
        }
    }

    /**
     * UI 可见性开关 (MainActivity `onStart`/`onStop` 维护; **默认 false**, Activity 可见之前一律不可见)。
     *
     * `false` 时:
     * - 新的 [confirm] 立即返回 [HostKeyTrustAnswer.UI_UNAVAILABLE], **不发布** [pending]
     *   (后台/开机自连不占着 KEX 线程等满超时);
     * - 当前提示以 [HostKeyTrustAnswer.UI_UNAVAILABLE] 收尾并清空, 排队者在拿到 [promptMutex]
     *   后同样失败: 代际递增, 即使随后立刻恢复可见, 旧请求也不会再弹一次;
     * - [approve] / [reject] 对已清掉的请求返回 false。
     *
     * `true` 只恢复后续请求的提示, 不复活已拒绝的请求。线程安全: 与提示发布共用 [lock]。
     */
    fun setUiAvailable(available: Boolean) {
        val rejected =
            synchronized(lock) {
                when {
                    available -> {
                        uiAvailable = true
                        null
                    }
                    // 已经不可见: 当前提示早已清空, 不重复递增代际。
                    !uiAvailable -> null
                    else -> {
                        uiAvailable = false
                        cancelGeneration++
                        val prompt = current
                        current = null
                        pendingState.value = null
                        prompt
                    }
                }
            }
        rejected?.answer?.complete(HostKeyTrustAnswer.UI_UNAVAILABLE)
    }

    private fun answer(
        requestId: Long,
        answer: HostKeyTrustAnswer,
    ): Boolean {
        val prompt = synchronized(lock) { current?.takeIf { it.requestId == requestId } } ?: return false
        return prompt.answer.complete(answer)
    }

    /** 只在 [lock] 内发布; UI 不可见或代际已变 (等待期间被取消/禁用) 时返回 null。 */
    private fun publish(
        presentation: HostKeyPresentation,
        entryGeneration: Long,
    ): Prompt? =
        synchronized(lock) {
            if (!uiAvailable || cancelGeneration != entryGeneration) return@synchronized null
            Prompt(++nextRequestId, presentation).also {
                current = it
                pendingState.value = PendingHostKeyTrust(it.presentation, it.requestId)
            }
        }

    /** 只在持有 [promptMutex] 时调用: 按身份清位, 绝不误清后来者的提示。 */
    private fun clearIfCurrent(prompt: Prompt) {
        synchronized(lock) {
            if (current === prompt) {
                current = null
                pendingState.value = null
            }
        }
        // 没有用户答案就退出 (调用方被取消): 归因为 UI_UNAVAILABLE;
        // 已作答的 deferred 已完成, 这里是无操作。
        prompt.answer.complete(HostKeyTrustAnswer.UI_UNAVAILABLE)
    }
}
