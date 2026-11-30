package cn.srv0.sshinjector.domain.vpn

/**
 * 网络事件 → "是否触发重连、多久之后" 的**顺序语义** (纯逻辑, 可 JVM 单测)。
 *
 * 为什么单独抽一层: 判定顺序曾经和 Android 回调、`vpnState` 读取搅在 `SshVpnService`
 * 里, 而顺序本身是有语义的 —— 审计 P1-6 的核心不变量是
 *
 *   1. **闸门 (`canReconnect`) 在去重之前**: 被闸掉的事件**不得消费** [NetworkSwitchDecider]
 *      状态。反过来的话, "连接中/重连在途时到达的这次切换" 会被记成已处理, 之后同一网络
 *      再上报就是 Duplicate, 用户卡在 `Failed` 时永远等不到新网络事件把会话救回来
 *      (Failed 恢复依赖 `allowFailed = true` 的闸门放行同一条网络的下一次事件)。
 *   2. 闸门之后才做 (网络 id, 事件类型) 去重 —— 同一网络的重复 `onAvailable` /
 *      `onCapabilitiesChanged` 只算一次切换。
 *   3. 只有真·新事件才决定延迟: 网络丢失**且**仍有其它 VALIDATED 物理网络 (典型: Wi-Fi 掉、
 *      蜂窝在) → 500ms 快速重连; 其余 (包括新网络可用) → 2s 让默认网络落定
 *      (500ms 常常赶在新默认网络之前, 会白失败一次)。
 *
 * 该类不依赖 Android: 调用方负责把 `canReconnect` / `hasOtherValidated` 算好传进来,
 * 并按 [Decision] 决定打日志、`noteNetworkSwitch()` 与 `scheduleReconnect()`。
 */
class NetworkReconnectPolicy(
    private val decider: NetworkSwitchDecider = NetworkSwitchDecider(),
) {
    sealed interface Decision {
        /**
         * 闸门拒绝 (未连接 / 重连在途 / 无服务器 / 非 Connected·Failed) 或非法网络 id。
         * **不消费**去重状态 —— 同一网络的下一个事件仍然会走到 [Schedule]。
         */
        data object Suppressed : Decision

        /** 同一网络的同类型事件重复到达: 去重键本来就指向它, 不重复调度。 */
        data object Duplicate : Decision

        /** 这是一次新的物理网络变化, 调用方应在 [delayMs] 后触发去抖重连。 */
        data class Schedule(
            val delayMs: Long,
        ) : Decision
    }

    /**
     * @param canReconnect 服务侧闸门 (见 `SshVpnService.canReconnectOnNetworkChange`):
     *   `false` = 这次事件不该触发重连, 且**不得**占用去重键
     * @param isLost 事件是 onLost (true) 还是 onAvailable/onCapabilitiesChanged (false)
     * @param hasOtherValidated 此刻是否仍有其它 VALIDATED 物理网络 (`validatedNetworks` 非空)
     * @param id `Network.networkHandle`; `<= 0` 不是合法网络
     */
    fun onEvent(
        canReconnect: Boolean,
        isLost: Boolean,
        hasOtherValidated: Boolean,
        id: Long,
    ): Decision {
        // ① 闸门必须在去重之前 (审计 P1-6): 被闸掉的事件不消费去重状态
        if (!canReconnect) return Decision.Suppressed

        // ② 非法 id 永远不是一次切换, 同样不消费去重状态
        if (id <= 0L) return Decision.Suppressed

        // ③ 去重: 同一网络的同类型重复事件 (含注册时的首个 onAvailable) 只算一次
        if (!decider.shouldTrigger(id, isLost)) return Decision.Duplicate

        // ④ 延迟: 丢失且还有其它可用网络 → 快速重连; 否则等新默认网络落定
        val delayMs =
            if (isLost && hasOtherValidated) {
                LOST_RECONNECT_DELAY_MS
            } else {
                RECONNECT_DEBOUNCE_MS
            }
        return Decision.Schedule(delayMs)
    }

    /** 预置当前物理网络 (注册回调时调用), 抑制注册瞬间的自触发事件。 */
    fun reset(id: Long = -1L) = decider.reset(id)

    /** 当前去重键 (网络 id, 是否丢失), 供诊断 / 测试断言 "闸门拒绝没有消费状态"。 */
    fun snapshot(): Pair<Long, Boolean> = decider.snapshot()

    companion object {
        /** 新事件 (新网络可用 / 无其它可用网络的丢失) 后的重连去抖。 */
        const val RECONNECT_DEBOUNCE_MS = 2000L

        /** 网络丢失后的快速重连延迟: 给系统切到新默认网络留 500ms。 */
        const val LOST_RECONNECT_DELAY_MS = 500L
    }
}
