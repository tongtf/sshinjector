package cn.srv0.sshinjector.data.remote.ssh

import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** 首次信任确认的默认有界等待: 设计 §2「有 UI 时最长 120s, 绝不无限占线程」。 */
private const val DEFAULT_PROMPT_TIMEOUT_MS = 120_000L

/** 进程内合并键 (`host:port`)。 */
private fun HostKeyPresentation.hostPortKey(): String = "$host:$port"

/**
 * 同一呈现 = 同一 host:port 且同一把密钥 (类型 + 指纹)。
 * 显式比较而不是整体 `==`: 该类型由判定核心共享, 日后新增纯展示字段不应拆开合并组。
 */
private fun HostKeyPresentation.sameKeyAs(other: HostKeyPresentation): Boolean =
    host == other.host &&
        port == other.port &&
        keyType == other.keyType &&
        fingerprintSha256 == other.fingerprintSha256

/** 拒绝原因: 用户拒绝 / 没有可用 UI / 同键异指纹冲突 / 等待超时。 */
enum class HostKeyRejectReason {
    USER,
    UI_UNAVAILABLE,
    CONFLICT,
    TIMEOUT,
}

/**
 * 一次 [HostKeyTrustCoordinator.request] 的结果。
 *
 * [presentation] 是**该组的那个呈现** (合并组里先到的那个), 不是每个等待者自己的入参;
 * 调用方按 `host:port` 把结果映射回自己的服务器行。接线层映射:
 * [Approved] → `HostKeyConfirmation.APPROVED`, 其余 → `HostKeyConfirmation.REJECTED`。
 */
sealed interface HostKeyTrustOutcome {
    val presentation: HostKeyPresentation

    /** 用户明确信任: 调用方可以落盘并把 KEX 继续下去。 */
    data class Approved(
        override val presentation: HostKeyPresentation,
    ) : HostKeyTrustOutcome

    /** 未信任 (用户拒绝/无 UI/冲突/超时): 调用方必须 fail closed 且零写入。 */
    data class Rejected(
        override val presentation: HostKeyPresentation,
        val reason: HostKeyRejectReason,
    ) : HostKeyTrustOutcome

    /** 会话被断开 ([HostKeyTrustCoordinator.cancelAll]): 同样零写入, 单列一态便于日志区分。 */
    data class Cancelled(
        override val presentation: HostKeyPresentation,
    ) : HostKeyTrustOutcome
}

/**
 * 确认界面端口 (纯 JVM, 不依赖 Android/Compose)。
 *
 * 返回 [HostKeyTrustAnswer.APPROVED] = 用户信任该密钥; [HostKeyTrustAnswer.REJECTED] = 用户取消/拒绝;
 * [HostKeyTrustAnswer.UI_UNAVAILABLE] = 根本没问到用户 (UI 不可见/请求已作废)。实现必须可取消
 * (调用方协程会因断开或超时被取消), 并应在 pending 被 [HostKeyTrustCoordinator.cancelAll] 清空后
 * 自行返回 (弹窗随之消失), 而不是继续等一个已经失效的决定。
 *
 * 注意: 它不是 `fun interface` —— lambda 构造统一走下面的兼容工厂, 以便旧式布尔答案
 * (`HostKeyTrustUi { true }`) 与三态答案 (`HostKeyTrustUi { gate.confirm(p) }`) 同时可用。
 */
interface HostKeyTrustUi {
    suspend fun confirm(presentation: HostKeyPresentation): HostKeyTrustAnswer
}

/**
 * `HostKeyTrustUi` 的 lambda 工厂, 兼容旧式布尔答案:
 * `true` → [HostKeyTrustAnswer.APPROVED], `false` → [HostKeyTrustAnswer.REJECTED],
 * 返回 [HostKeyTrustAnswer] 的 lambda 原样透传。
 *
 * 去掉 SAM 转换是为了让两种 lambda 都能解析: Kotlin 的 SAM 构造器在重载时总被优先选中,
 * 会拒绝返回类型不匹配的 lambda (旧布尔调用点因此编译失败)。新代码应直接实现
 * [HostKeyTrustUi.confirm]。布尔答案映射成 REJECTED (而不是 UI_UNAVAILABLE) 保持旧语义:
 * 旧实现返回 false 只表示"没批准", 归因成"用户拒绝"不会凭空多出一类 UI 不可用故障。
 */
@Suppress("FunctionNaming") // 与接口同名是刻意的: 调用点写作 `HostKeyTrustUi { ... }` (见 KDoc)
fun <T : Any> HostKeyTrustUi(legacy: suspend (HostKeyPresentation) -> T): HostKeyTrustUi =
    object : HostKeyTrustUi {
        override suspend fun confirm(presentation: HostKeyPresentation): HostKeyTrustAnswer =
            when (val value = legacy(presentation)) {
                is HostKeyTrustAnswer -> value
                is Boolean -> if (value) HostKeyTrustAnswer.APPROVED else HostKeyTrustAnswer.REJECTED
                // 未知答案类型按不可用处理 (fail closed): 兼容工厂不能变成新的崩溃点。
                else -> HostKeyTrustAnswer.UI_UNAVAILABLE
            }
    }

/**
 * 进程级首次信任闸门: 同一 `host:port` 最多一个 UI 提示, 并发请求合并等待同一决定。
 *
 * 呈现类型来自 `domain/vpn/HostKeyTrustDecision.kt` (判定核心), 本类只负责**并发与等待**,
 * 不读写 known_hosts/DB, 也不做信任判定。
 *
 * ## 并发不变量
 * - **同键合并**: 第一个请求成为提示者, 后续同 `(keyType, fingerprintSha256)` 请求只等待
 *   同一个 [CompletableDeferred] (3 条 SSH 会话并行 KEX 也只弹一次)。
 * - **冲突全拒**: 同 `host:port` 但密钥不同的请求到达时, 整组以
 *   [HostKeyRejectReason.CONFLICT] 失败 (同一轮给出两把不同主机密钥 = 负载均衡或 MITM,
 *   无法区分), 冲突请求自己也立即失败, 绝不把两种呈现混进一个提示。
 * - **首次完成者胜**: 结果用 [CompletableDeferred] 只完成一次, 所以 [cancelAll] 之后
 *   迟到的「信任」不能把 [HostKeyTrustOutcome.Cancelled] 翻回 Approved。
 * - **无泄漏**: 每个 pending 在完成/取消时都按身份从表里摘除 ([pendingCount] 必回 0)。
 *
 * ## 取消
 * [cancelAll] 由断开路径调用 (服务销毁 / 用户断开, 必须在等 `connectMutex` 之前):
 * 所有等待组的**结果**立即标记为 [HostKeyTrustOutcome.Cancelled] (排队等待者马上返回),
 * 同时每组的取消信号 ([Pending.cancelled]) 让**在途提示**尽快结束: 提示与信号竞速
 * (见 [prompt]), 可取消的 UI 实现 (端口契约要求) 会被立刻叫回来, 不再占着 KEX/IO 线程
 * 等满 [timeoutMillis]。迟到的 UI 答案由「首次完成者胜」丢弃。
 * 同键冲突判定也完成该组的取消信号 (组已从表里摘除, [cancelAll] 够不到它的在途提示)。
 *
 * 纯 JVM 类, 不持有 Android 资源; Hilt 接线与 JSch 集成不在此文件。
 */
class HostKeyTrustCoordinator(
    private val ui: HostKeyTrustUi?,
    private val timeoutMillis: Long = DEFAULT_PROMPT_TIMEOUT_MS,
) {
    private class Pending(
        val presentation: HostKeyPresentation,
    ) {
        val result = CompletableDeferred<HostKeyTrustOutcome>()

        /**
         * 取消信号: 由 [cancelAll] 与同键冲突路径完成。在途提示与它竞速, 不返回的 UI 实现
         * 不会把 KEX/IO 线程占到超时。组从 [pending] 摘除后随组一起回收
         * (正常完成时保持未完成状态, 不需要也不应该再完成它)。
         */
        val cancelled = CompletableDeferred<Unit>()

        /**
         * 已在 [lock] 内判定的结果; 真正完成 [result] 是出锁之后的事 (见 [finishLocked])。
         *
         * 它让「锁序 = 判定序」在完成动作移出锁后仍然成立: 后到的答案看到非空即放弃,
         * 不可能抢在更早的判定之前完成 deferred。
         */
        var decided: HostKeyTrustOutcome? = null
    }

    private val lock = Any()
    private val pending = HashMap<String, Pending>()

    /**
     * 请求确认 [presentation], 挂起直到: 用户作答 / 超时 / 同键冲突 / [cancelAll]。
     *
     * 所有「拒绝」都编码在 [HostKeyTrustOutcome] 里而不抛异常; 调用方自身被取消时
     * [CancellationException] 照常传播 (先把整组以 Cancelled 收尾再抛, 不留下等待者)。
     */
    suspend fun request(presentation: HostKeyPresentation): HostKeyTrustOutcome {
        val promptUi =
            ui
                ?: return HostKeyTrustOutcome.Rejected(presentation, HostKeyRejectReason.UI_UNAVAILABLE)
        var leader = false
        var conflicted: Pending? = null
        val group =
            synchronized(lock) {
                val existing = pending[presentation.hostPortKey()]
                when {
                    existing == null -> {
                        leader = true
                        Pending(presentation).also { pending[presentation.hostPortKey()] = it }
                    }
                    existing.presentation.sameKeyAs(presentation) -> existing
                    else -> {
                        finishLocked(
                            existing,
                            HostKeyTrustOutcome.Rejected(existing.presentation, HostKeyRejectReason.CONFLICT),
                        )
                        conflicted = existing
                        null
                    }
                }
            }
        if (group == null) {
            // 锁外完成, 结果先于取消信号。冲突组已从 pending 摘除, cancelAll 再也够不到它的
            // 在途提示; 不叫醒的话弹窗会一直留到用户作答或超时, 而答案注定被丢弃。
            conflicted?.let {
                it.result.complete(HostKeyTrustOutcome.Rejected(it.presentation, HostKeyRejectReason.CONFLICT))
                it.cancelled.complete(Unit)
            }
            return HostKeyTrustOutcome.Rejected(presentation, HostKeyRejectReason.CONFLICT)
        }
        if (leader && claimPrompt(group)) {
            try {
                deliver(group, prompt(group, promptUi))
            } finally {
                // 提示者被取消 (非 cancelAll 路径) 时不能把同组等待者永久挂住
                deliver(group, HostKeyTrustOutcome.Cancelled(group.presentation))
            }
        }
        return group.result.await()
    }

    /**
     * 提示前在锁内复查: 组已被冲突/取消判死就不再弹窗 (建组与提示之间没有挂起点,
     * 但冲突请求可以从别的线程插进来)。返回 true = 由本请求负责提示。
     */
    private fun claimPrompt(group: Pending): Boolean =
        synchronized(lock) {
            pending[group.presentation.hostPortKey()] === group && !group.result.isCompleted
        }

    /**
     * 断开路径的取消点: 清空全部 pending, 把每组 (含在途提示) 标记为
     * [HostKeyTrustOutcome.Cancelled], 并完成每组的取消信号让 [prompt] 立刻收尾。
     * 迟到的 UI 答案由「首次完成者胜」丢弃; 之后的请求是全新的一组, 会重新提示。
     *
     * 结果先于信号完成 (等待者先拿到 Cancelled), 两者都在锁外完成: 完成可能内联恢复
     * 等待者/提示者 (Unconfined), 持锁唤醒会把它的收尾代码带进锁里。
     */
    fun cancelAll() {
        val groups =
            synchronized(lock) {
                pending.values.toList().filter { group ->
                    finishLocked(group, HostKeyTrustOutcome.Cancelled(group.presentation)) != null
                }
            }
        groups.forEach { it.result.complete(HostKeyTrustOutcome.Cancelled(it.presentation)) }
        groups.forEach { it.cancelled.complete(Unit) }
    }

    /** 当前未决的主机数 (诊断/测试用): 完成或取消后必须回到 0。 */
    internal fun pendingCount(): Int = synchronized(lock) { pending.size }

    /** 当前线程是否持有内部锁 (测试探针): 结果完成必须在锁外, 见 [finishLocked]。 */
    internal fun holdsLockForTest(): Boolean = Thread.holdsLock(lock)

    /**
     * 有界等待 UI 答案; 超时 / UI 异常都折算成拒绝, 不把异常抛给 KEX 线程。
     *
     * [HostKeyTrustUi.confirm] 与 [Pending.cancelled] 竞速, 且取消子句在前: 两者同时就绪时
     * 取取消, 迟到答案不得复活已取消的组。取消胜出后显式 `cancel()` 掉 UI 协程; 端口契约
     * 要求实现可取消, 所以它会在下一个挂起点结束 (不合作的实现无法被强制打断,
     * 那部分残留由外层超时兜底, 与改动前一致)。
     */
    private suspend fun prompt(
        group: Pending,
        trustUi: HostKeyTrustUi,
    ): HostKeyTrustOutcome {
        val answer =
            try {
                withTimeoutOrNull(timeoutMillis) {
                    coroutineScope {
                        val uiAnswer = async { trustUi.confirm(group.presentation) }
                        val raced =
                            select<HostKeyTrustAnswer?> {
                                group.cancelled.onAwait { null }
                                uiAnswer.onAwait { it }
                            }
                        uiAnswer.cancel()
                        raced
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return HostKeyTrustOutcome.Rejected(group.presentation, HostKeyRejectReason.UI_UNAVAILABLE)
            }
        return when (answer) {
            HostKeyTrustAnswer.APPROVED -> HostKeyTrustOutcome.Approved(group.presentation)
            HostKeyTrustAnswer.REJECTED ->
                HostKeyTrustOutcome.Rejected(group.presentation, HostKeyRejectReason.USER)
            HostKeyTrustAnswer.UI_UNAVAILABLE ->
                HostKeyTrustOutcome.Rejected(group.presentation, HostKeyRejectReason.UI_UNAVAILABLE)
            null ->
                if (group.cancelled.isCompleted) {
                    HostKeyTrustOutcome.Cancelled(group.presentation)
                } else {
                    HostKeyTrustOutcome.Rejected(group.presentation, HostKeyRejectReason.TIMEOUT)
                }
        }
    }

    /**
     * 只在 [lock] 内调用: 按身份摘除 (绝不误删同键重建的新组), 且每组只判定一次。
     *
     * 返回待完成的 outcome (`null` = 已有更早的判定, 调用方不得再完成); **调用方必须在锁外
     * `result.complete`**: 完成 deferred 可能内联恢复等待者 (Unconfined), 持锁唤醒会把它的
     * 收尾代码带进协调器锁。
     */
    private fun finishLocked(
        group: Pending,
        outcome: HostKeyTrustOutcome,
    ): HostKeyTrustOutcome? {
        if (group.decided != null) return null
        group.decided = outcome
        if (pending[group.presentation.hostPortKey()] === group) pending.remove(group.presentation.hostPortKey())
        return outcome
    }

    private fun deliver(
        group: Pending,
        outcome: HostKeyTrustOutcome,
    ) {
        val decided = synchronized(lock) { finishLocked(group, outcome) }
        if (decided != null) group.result.complete(decided)
    }
}
