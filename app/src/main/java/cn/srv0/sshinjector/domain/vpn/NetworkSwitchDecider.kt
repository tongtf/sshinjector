package cn.srv0.sshinjector.domain.vpn

/**
 * 物理网络切换判定 (纯逻辑, 可 JVM 单测)。
 *
 * 为什么需要独立一层: 之前把"事件是否算切换"写在 `SshVpnService` 里, 并且用
 * `activeNetwork.networkHandle` 做过滤 —— **VPN 起来后 `activeNetwork` 就是本 VPN 的 TUN**,
 * 于是"打开 Wi-Fi(Wi-Fi 成为默认、蜂窝仍在)"这种**只有新增、没有丢失**的切换会被整条过滤掉,
 * 表现为"切到 Wi-Fi 不自动重连"。
 *
 * 现在的判据只有两条: 只看物理网络事件 (调用方用 `NET_CAPABILITY_NOT_VPN` 的
 * `registerDefaultNetworkCallback`), 以及 (网络 id, 事件类型) 去重。
 * 同一网络的重复事件 (注册时的首个 onAvailable) 由 [reset] 预置抑制。
 */
class NetworkSwitchDecider {
    private var lastId: Long = -1L
    private var lastLost: Boolean = false

    /** 预置当前网络 (注册回调时调用), 抑制注册瞬间的自触发事件。 */
    @Synchronized
    fun reset(id: Long = -1L) {
        lastId = id
        lastLost = false
    }

    /**
     * @return true = 这是一次新的物理网络变化, 调用方应触发 (去抖后的) 重连
     */
    @Synchronized
    fun shouldTrigger(
        id: Long,
        isLost: Boolean,
    ): Boolean {
        if (id <= 0) return false
        if (id == lastId && isLost == lastLost) return false
        lastId = id
        lastLost = isLost
        return true
    }

    @Synchronized
    fun snapshot(): Pair<Long, Boolean> = lastId to lastLost
}
