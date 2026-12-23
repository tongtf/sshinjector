package cn.srv0.sshinjector.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.NetworkReconnectPolicy
import cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSelector
import cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSnapshot
import cn.srv0.sshinjector.domain.vpn.physicalNetworkSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * 物理网络回调的只读快照 (首页网络信息刷新用, **不参与**任何隧道/重连决策)。
 *
 * @param revision 每次回调自增。`StateFlow` 按 equals 去重, 同一网络反复上下线时内容
 *   可能完全相同, 没有序号就会漏掉一次刷新。
 * @param primaryNetworkId 承载 VPN 的物理网络 id (由 [PhysicalNetworkSelector] 选出, -1 = 无)。
 * @param networks 最近一次回调时可见的物理网络 (NOT_VPN 请求范围内, 已排除 VPN 网络)。
 */
internal data class PhysicalNetworkState(
    val revision: Long = 0L,
    val primaryNetworkId: Long = -1L,
    val networks: List<PhysicalNetworkSnapshot> = emptyList(),
)

/**
 * 物理网络切换监听 (WiFi ↔ 5G): 只负责"回调 → 判定 → 排一次重连", 不持有会话状态。
 *
 * 语义与原 `SshVpnService` 内实现逐字一致 (NOT_VPN + VALIDATED 首次才算、回调自带的
 * capabilities 优先、闸门在去重之前、注册时预置当前物理网络)。重连的实际调度由
 * [VpnReconnectScheduler] 完成, 会话闸门由 [canReconnect] 提供。
 *
 * 同一份回调还把物理网络视图发布成 [companion] 的只读 [physicalNetworkState] 供 UI 消费
 * (Q4-3a: 全进程只保留这一份网络监听, MainViewModel 不再自注册第二份)。
 */
internal class VpnNetworkMonitor(
    private val service: Context,
    private val vpnController: VpnController,
    private val serviceState: () -> VpnState,
    private val canReconnect: (allowFailed: Boolean) -> Boolean,
    private val isReconnecting: () -> Boolean,
    private val onScheduleReconnect: (delayMs: Long) -> Unit,
) {
    private var connectivityManager: ConnectivityManager? = null

    // 物理网络切换判定 (纯逻辑, 可单测): 顺序语义 = 闸门 → 去重 → 延迟,
    // **闸门必须在去重之前**, 被闸掉的事件不消费去重状态 (审计 P1-6 / Failed 恢复)。
    // **不要**再用 activeNetwork 过滤 —— VPN 起来后它就是本 VPN 的 TUN, 会把
    // "打开 Wi-Fi (新增默认, 蜂窝仍在)" 这类只有新增的切换全部丢掉 (真机回归)。
    private val networkReconnect = NetworkReconnectPolicy()

    /** 已经上过一次事件 (VALIDATED) 的物理网络 id —— 能力变化会反复回调, 只认第一次。 */
    private val validatedNetworks = ConcurrentHashMap.newKeySet<Long>()

    /** 回调线程维护、发布时拷贝的物理网络视图 (只喂 UI 快照, 不参与重连判定)。 */
    private val observedNetworks = ConcurrentHashMap<Long, PhysicalNetworkSnapshot>()

    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = capabilitiesOf(network)
                if (rememberNetwork(network, caps)) publishNetworkState()
                handleNetworkBecameUsable(network, caps)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                // 用回调自带的 capabilities (旧实现再查一次在部分 ROM 上会拿到未更新对象)
                if (rememberNetwork(network, networkCapabilities)) publishNetworkState()
                handleNetworkBecameUsable(network, networkCapabilities)
            }

            override fun onLost(network: Network) {
                if (forgetNetwork(network)) publishNetworkState()
                val id = networkIdOf(network)
                val known = validatedNetworks.remove(id)
                // 生命周期 INFO 用默认 key (= 整条 message): 静态 key 会让 onLost 与
                // onAvailable 在 10s 节流窗口内互相吞掉, 正好盖住要诊断的那次切换 (OCR 2026-12-09)
                VpnController.appLog(
                    "网络回调 · 物理网络断开 id=$id — validatedBefore=$known",
                    LogLevel.INFO,
                )
                // 从未 VALIDATED 过的网络掉了不算切换 (打开又关掉的 Wi-Fi 不该触发重连)
                if (known) handleNetworkEvent(network, isLost = true)
            }
        }

    /**
     * 监听底层物理网络的变化 (如 WiFi ↔ 5G 切换)。
     * 底层网络切换会中断 SSH TCP 连接, 需要自动重连。
     * 使用显式 NetworkRequest 且排除 VPN 网络 (NOT_VPN), 确保监听到物理网络切换
     * 而非 VPN 自身建立的 TUN 网络。
     *
     * 注意: 只监听 onLost/onAvailable (网络真正消失或新网络出现) 来判定切换,
     * 不监听 onCapabilitiesChanged, 因为同一网络的能力变化 (信号/带宽抖动) 会
     * 频繁回调, 导致无谓的反复重连, 严重拖慢网速。
     */
    fun register() {
        try {
            connectivityManager = service.getSystemService(ConnectivityManager::class.java)
            val request =
                NetworkRequest
                    .Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    // 只看物理网络: VPN 起来后系统默认网络是 TUN, 用 NOT_VPN 让回调跟踪
                    // "承载 VPN 的那条物理网络" (VPN 应用跟踪 underlay 的标准做法)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .build()
            // 注意: 该 SDK 的 registerDefaultNetworkCallback **没有** request 重载, 用
            // registerNetworkCallback(NOT_VPN) + "VALIDATED 才算数"来近似"物理网络切换":
            // 打开 Wi-Fi 时蜂窝仍在, 旧实现只按 activeNetwork 过滤会把这条事件整条丢掉。
            connectivityManager?.registerNetworkCallback(request, networkCallback)
            // 先发布一版: 系统回调到达前 UI 也能拿到一致的当前快照 (id 由同一选择器给出)
            publishNetworkState()
            // 注册瞬间会对当前网络回调一次 onAvailable — 预置去重键抑制自触发。
            // 同时把**当前承载 VPN 的物理网络**预置进 validatedNetworks: 注册时该网络可能还没
            // VALIDATED (系统校验/门户探测晚于 SSH 建连), 之后校验完成会再回调一次
            // onCapabilitiesChanged(VALIDATED) —— 旧实现把它当成"物理网络可用"触发整会话重连,
            // 现场表现为连上 10s 后无故自断重连 (真机 2026-12-06 07:40:02)。
            // 仅加当前物理网络 id: 新网络 (Wi-Fi/蜂窝切换) id 不同, 仍会正常触发。
            val initialPhysical = currentPhysicalNetworkId()
            networkReconnect.reset(initialPhysical)
            if (initialPhysical > 0) validatedNetworks.add(initialPhysical)
        } catch (e: Exception) {
            Log.e("SshVpnService", "Failed to register network callback: ${e.message}")
            VpnController.appLogThrottled(
                "网络切换监听注册失败 — 网络切换将不会触发重连 (${e.message})",
                level = LogLevel.WARNING,
                throttleKey = "网络回调注册失败",
            )
        }
    }

    /** 服务销毁: 注销回调 (注册阶段失败后注销会抛, 单独吞掉不影响后续清理)。 */
    fun unregister() {
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        // 不重置 [physicalNetworkState]: 最后一份快照仍是"已知的物理网络",
        // 下次 register() 会以新 revision 覆盖; 消费方在服务不存活时另有刷新兜底。
    }

    /**
     * 当前承载 VPN 的物理网络 id。
     *
     * VPN 起来后 `activeNetwork` 就是本 VPN 的 TUN, 不能直接拿它当"物理网络"；枚举在边界处
     * 映射成 [PhysicalNetworkSnapshot], 选择语义 (排除 VPN、INTERNET、Wi-Fi/蜂窝、VALIDATED
     * 优先) 全部收敛在纯策略 [PhysicalNetworkSelector] (与 DNS 上游选择共用)。
     * 找不到返回 -1。
     */
    @Suppress("DEPRECATION") // getAllNetworks 在 API 31+ 标记 deprecated, 但仍是在 VPN 活动时枚举物理网络的唯一途径
    private fun currentPhysicalNetworkId(): Long =
        try {
            val cm = connectivityManager ?: return -1L

            fun snapshot(network: Network): PhysicalNetworkSnapshot =
                physicalNetworkSnapshot(
                    network.networkHandle,
                    cm.getNetworkCapabilities(network),
                )

            PhysicalNetworkSelector.selectPhysicalNetworkId(
                activeNetwork = cm.activeNetwork?.let { snapshot(it) },
                allNetworks = cm.allNetworks.map { snapshot(it) },
            )
        } catch (_: Exception) {
            -1L
        }

    private fun capabilitiesOf(network: Network): NetworkCapabilities? =
        try {
            connectivityManager?.getNetworkCapabilities(network)
        } catch (_: Exception) {
            null
        }

    /**
     * 记下回调看到的网络。
     *
     * @return true = 视图确有变化 (新网络或能力字段变化)。信号强度这类不在快照里的能力
     *   变化不触发发布, 否则首页网络信息会被无谓地反复重读。
     */
    private fun rememberNetwork(
        network: Network,
        caps: NetworkCapabilities?,
    ): Boolean {
        val id = networkIdOf(network)
        if (id <= 0) return false
        val snapshot = physicalNetworkSnapshot(id, caps ?: capabilitiesOf(network))
        return observedNetworks.put(id, snapshot) != snapshot
    }

    /** @return true = 确实移除了一个已知网络 (需要发布)。 */
    private fun forgetNetwork(network: Network): Boolean {
        val id = networkIdOf(network)
        return id > 0 && observedNetworks.remove(id) != null
    }

    /** 发布一版不可变快照: revision 自增保证每次都区别于上一版 (见 [PhysicalNetworkState.revision])。 */
    private fun publishNetworkState() {
        val networks = observedNetworks.values.sortedBy { it.id }
        publishPhysicalNetworkState(networks, currentPhysicalNetworkId())
    }

    private fun networkIdOf(network: Network?): Long =
        try {
            network?.networkHandle ?: -1L
        } catch (_: Exception) {
            -1L
        }

    /**
     * 网络可用/能力变化: 只有拿到 VALIDATED 且首次出现才视为"切换"。
     *
     * `onCapabilitiesChanged` 自带当前 [NetworkCapabilities], 必须优先用它 —— 再查一次
     * `getNetworkCapabilities()` 在部分 ROM 上会拿到**未更新**的对象, 导致 5G→Wi-Fi 时
     * Wi-Fi 已 VALIDATED 却被判成未校验, 整条事件被丢掉 (现场: 不自动重连)。
     */
    private fun handleNetworkBecameUsable(
        network: Network,
        suppliedCaps: NetworkCapabilities?,
    ) {
        val id = networkIdOf(network)
        if (id <= 0) return
        val caps =
            suppliedCaps ?: try {
                connectivityManager?.getNetworkCapabilities(network)
            } catch (_: Exception) {
                null
            }
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        VpnController.appLog(
            "网络回调 · 物理网络可用 id=$id — validated=$validated 已记录=${validatedNetworks.contains(id)}",
            LogLevel.INFO,
        )
        if (!validated) return
        if (validatedNetworks.add(id)) handleNetworkEvent(network, isLost = false)
    }

    /**
     * 处理网络事件。去重以 (网络id, 事件类型) 为键:
     * 同一网络的 onAvailable/onLost 是不同事件, 必须都放行;
     * 仅对同一网络的相同类型重复事件去重 (如注册时对已存在网络的 onAvailable)。
     */
    private fun handleNetworkEvent(
        network: Network?,
        isLost: Boolean,
    ) {
        val id = networkIdOf(network)
        // 防御: 个别 ROM 的回调仍会带出 VPN 网络
        val caps =
            try {
                connectivityManager?.getNetworkCapabilities(network)
            } catch (_: Exception) {
                null
            }
        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return

        // **闸门在去重之前**: 被闸掉的事件不消费去重状态, 否则"这次切换"被记成已处理,
        // 之后同一网络不再上报 → 卡在 Failed 时等不到恢复 (审计 P1-6)。
        // 顺序语义全部收敛在 NetworkReconnectPolicy (纯类, 单测 NetworkReconnectPolicyTest)。
        val decision =
            networkReconnect.onEvent(
                canReconnect = canReconnect(true),
                isLost = isLost,
                hasOtherValidated = validatedNetworks.isNotEmpty(),
                id = id,
            )
        VpnController.appLog(
            "网络事件判定 · id=$id ${if (isLost) "断开" else "可用"} — $decision " +
                "(running=${vpnController.isVpnRunning()} reconnecting=${isReconnecting()} " +
                "status=${serviceState().status})",
            LogLevel.INFO,
        )
        if (decision !is NetworkReconnectPolicy.Decision.Schedule) return

        Log.d(
            "SshVpnService",
            "Network event: id=$id lost=$isLost running=${vpnController.isVpnRunning()}, " +
                "reconnecting=${isReconnecting()}",
        )
        VpnController.appLog(
            "网络切换 · 物理网络${if (isLost) "断开" else "可用"} — ${decision.delayMs}ms 后自动重连",
            LogLevel.INFO,
        )

        // 切换窗口内降噪: 旧会话必然死, "SSH 会话未连接" 不应当成故障计入归因
        VpnController.noteNetworkSwitch()
        onScheduleReconnect(decision.delayMs)
    }

    companion object {
        private val mutablePhysicalNetworkState = MutableStateFlow(PhysicalNetworkState())

        /**
         * 物理网络变化的只读流 (进程级, 供 UI 只读消费, Q4-3a)。
         *
         * 与本类重连判定使用**同一份** ConnectivityManager 回调 (NOT_VPN + VALIDATED
         * 语义), 全进程不再有第二份网络监听。服务未运行时不会更新 (没有回调):
         * 消费方用自身状态迁移/初始化刷新兜底。
         */
        val physicalNetworkState: StateFlow<PhysicalNetworkState> = mutablePhysicalNetworkState.asStateFlow()

        private fun publishPhysicalNetworkState(
            networks: List<PhysicalNetworkSnapshot>,
            primaryNetworkId: Long,
        ) {
            mutablePhysicalNetworkState.update { previous ->
                PhysicalNetworkState(
                    revision = previous.revision + 1,
                    primaryNetworkId = primaryNetworkId,
                    networks = networks,
                )
            }
        }
    }
}
