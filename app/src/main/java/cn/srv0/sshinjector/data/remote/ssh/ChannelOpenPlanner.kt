package cn.srv0.sshinjector.data.remote.ssh

/** 一次 channel-open 失败的归因: 会话死了 → 重建会话; 只是目标连不上 → 跳过该候选。 */
internal enum class ChannelOpenFailureKind { SESSION_DEAD, TARGET }

/**
 * `createDirectChannel` 候选循环的**状态与判定** (纯逻辑, 可 JVM 单测)。
 *
 * 循环里原本混着四类决策, 其中三条出错都会直接变成"下载卡住 / 整池雪崩":
 *
 * 1. **预算**: 每次尝试的超时 = `min(候选份额, 剩余总预算, 硬上限)`; `<= 0` 必须停止。
 *    份额保证首个候选吃满就换人, 总预算保证所有候选加起来不超过 [totalBudgetMs]
 *    (代理 10s 关连接前必须收尾)。
 * 2. **迟滞**: 一次失败耗时达到 [stallThresholdMs] 才说明"等不到 OPEN_CONFIRMATION"
 *    (服务器没把目标连上), 该会话下次排到最后; RTT 级秒拒是**目标**不可达, 不怪会话。
 * 3. **秒拒归类**: 试满全部候选且没有一次拖到阈值 = 服务器立刻回 `CHANNEL_OPEN_FAILURE`
 *    (假 IP 模式下最常见的是目标域名不存在), 归 INFO 而不是 ERROR; 提前 break 不算。
 * 4. **失败归因** ([classifyFailure]): 只有确认会话死了 (`isConnected=false` /
 *    `session is down` / 往返心跳 suspect / 写心跳失败) 才触发重建; 否则只是目标层失败。
 *    旧实现把两者都当会话死亡并重建整池, 形成"重建 → 新连接全失败 → 再重建"的雪崩。
 */
internal class ChannelOpenPlanner
    @Suppress("LongParameterList") // 5 个配置 + 时钟; 抽 holder 只是把参数堆到别处
    constructor(
        private val candidateCount: Int,
        private val totalBudgetMs: Long,
        private val shareMs: Long,
        private val maxAttemptMs: Long,
        private val stallThresholdMs: Long,
        private val clock: () -> Long = System::currentTimeMillis,
    ) {
        private val deadlineAtMs = clock() + totalBudgetMs

        var attempted: Int = 0
            private set

        /** 最近一次失败耗时 (毫秒) —— 日志里区分"超时"与"服务器秒回"的唯一依据。 */
        var lastAttemptMs: Long = 0L
            private set

        /** 是否至少有一次失败拖到了迟滞阈值。 */
        var stalledAny: Boolean = false
            private set

        /**
         * 下一次尝试的超时; **`<= 0` = 总预算已耗尽, 调用方必须停止**。
         * 返回 `> 0` 时同时计入 [attempted] (与生产"先计数再发 I/O"一致)。
         */
        fun nextAttemptMs(): Long {
            val attemptMs =
                ChannelOpenBudget.attemptTimeoutMs(
                    deadlineAtMs = deadlineAtMs,
                    nowMs = clock(),
                    shareMs = shareMs,
                    maxMs = maxAttemptMs,
                )
            // 账本至多 = candidateCount: 秒拒判据是 `attempted == candidateCount` 的等式,
            // 多调 (重试/二次遍历) 只重算超时, 不得把 attempted 推过候选数。
            if (attemptMs > 0) attempted = (attempted + 1).coerceAtMost(candidateCount)
            return attemptMs
        }

        /**
         * 记录一次失败耗时。
         * @return true = 本次拖到了迟滞阈值, 调用方应把该会话的 `lastOpenStallAtMs` 置为当前时刻。
         */
        fun onFailure(elapsedMs: Long): Boolean {
            lastAttemptMs = elapsedMs
            val stalled = elapsedMs >= stallThresholdMs
            if (stalled) stalledAny = true
            return stalled
        }

        /** 试满全部候选且没有一次拖到阈值 → "目标不存在"类秒拒。 */
        fun isFastRejectOnAllCandidates(): Boolean {
            // 判据只有一份 (ChannelOpenBudget), 这里只补上本循环的账本。
            val fastReject = ChannelOpenBudget.isFastRejectOnAllCandidates(attempted, candidateCount, stalledAny)
            return fastReject
        }

        /** 会话死了 → 重建; 否则只是目标层失败 (不碰会话)。 */
        fun classifyFailure(
            sessionConnected: Boolean,
            message: String?,
            suspect: Boolean,
            sessionWritable: Boolean,
        ): ChannelOpenFailureKind {
            if (!sessionConnected || suspect || !sessionWritable) return ChannelOpenFailureKind.SESSION_DEAD
            val sessionDown = message?.contains("session is down") == true
            return if (sessionDown) ChannelOpenFailureKind.SESSION_DEAD else ChannelOpenFailureKind.TARGET
        }
    }
