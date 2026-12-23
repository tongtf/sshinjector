package cn.srv0.sshinjector.data.remote.ssh

/** 纳秒 → 毫秒: `System.nanoTime()` 是纳秒, 预算/超时全部是毫秒。 */
private const val NANOS_PER_MILLI = 1_000_000L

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
        private val clock: () -> Long = DEFAULT_PLANNER_CLOCK,
    ) {
        private val startedAtMs = clock()
        private val deadlineAtMs = startedAtMs + totalBudgetMs

        /**
         * 单调视图: 已见过的最大 now, **只**用于预算算术。
         *
         * 生产默认时钟本身就是单调的 [DEFAULT_PLANNER_CLOCK] (`System.nanoTime`), 墙钟前跳/回跳
         * 已不可能影响预算; 这里的夹取保留为**注入时钟的防御** (测试或未来的调用方仍可
         * 传入非单调的 `clock`): 回跳不产生任何新预算; **前跳仍按真实流逝处理**,
         * 预算照常耗尽 (保守方向 —— 宁可提前停止, 不可超期)。
         * 迟滞判据 [ChannelOpenBudget.isRecentlyStalled] 用的是另一套**墙钟**语义
         * ("最近 30s 内是否迟滞过", 写入与比较都走 `System.currentTimeMillis`),
         * 与本时钟无关, 刻意不在这里夹。
         */
        private var maxSeenNowMs = startedAtMs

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
            // 时钟回跳 (只可能来自注入的非单调时钟) 不得放宽总预算: now 只前进不后退
            // (前跳照常耗尽预算)。
            maxSeenNowMs = maxOf(maxSeenNowMs, clock())
            val attemptMs =
                ChannelOpenBudget.attemptTimeoutMs(
                    deadlineAtMs = deadlineAtMs,
                    nowMs = maxSeenNowMs,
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

        internal companion object {
            /**
             * 生产默认时钟 (毫秒) = 构造参数 `clock` 的默认值。
             *
             * 单独命名而不是把 lambda 内联在构造参数上, 是为了让"生产默认值"可被单测直接调用:
             * `ChannelOpenPlannerTest` 断言它的读数落在 `System.nanoTime()` 的毫秒区间内且不减,
             * 谁把默认值改回墙钟都会立刻红。
             */
            internal val DEFAULT_PLANNER_CLOCK: () -> Long = { monotonicNowMs() }

            /**
             * 单调时钟读数 (毫秒) = `System.nanoTime()/1_000_000`, 即 [DEFAULT_PLANNER_CLOCK] 的实现。
             *
             * 不用墙钟 `System.currentTimeMillis()`: NTP 校时 / 手动改时间会前跳或回跳。
             * 前跳会直接耗尽总预算 (剩下的健康候选一次都试不到), 回跳会凭空延长总预算
             * (代理 10s 关连接的前提失效)。`nanoTime` 与墙钟无关、只保证单调, 正好满足
             * "只做差值" 的预算算术。
             *
             * 注意: [ChannelOpenBudget.isRecentlyStalled] 的 `lastOpenStallAtMs` 仍是
             * **墙钟**语义 (调用方用 `System.currentTimeMillis()` 写入并比较), 那是另一条
             * "最近 30s 内是否迟滞过" 的判据, 是刻意的, 不随本默认时钟改变。
             */
            fun monotonicNowMs(): Long = System.nanoTime() / NANOS_PER_MILLI
        }
    }
