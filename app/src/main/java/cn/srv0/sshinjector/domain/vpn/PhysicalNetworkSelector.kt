package cn.srv0.sshinjector.domain.vpn

/**
 * 一条物理网络候选的不可变快照 (纯数据, 不含 Android 类型)。
 *
 * 调用点 (`VpnNetworkMonitor` / `VpnRoutePlanner`) 在边界处把 `NetworkCapabilities` /
 * `LinkProperties` 映射成它, 选择逻辑本身因此可以在 JVM 上确定性单测。
 *
 * @param id 网络标识 (`Network.networkHandle`), 只用于排序/去重
 * @param isVpn 是否本 VPN 的 TUN。**选物理网络时必须排除** —— 白名单模式下
 *   `activeNetwork` 就是它, 而它的 DNS 恒为 `VpnNetwork.TUN_IP` (物理链路上无人应答)
 * @param isWifi 是否 Wi-Fi 传输
 * @param isCellular 是否蜂窝传输
 * @param hasInternet 是否具备 INTERNET 能力
 * @param isValidated 是否通过系统校验 (排序用, 不是硬门槛)
 * @param dnsServers 该网络下发的 DNS 服务器地址
 */
internal data class PhysicalNetworkSnapshot(
    val id: Long,
    val isVpn: Boolean = false,
    val isWifi: Boolean = false,
    val isCellular: Boolean = false,
    val hasInternet: Boolean = false,
    val isValidated: Boolean = false,
    val dnsServers: List<String> = emptyList(),
)

/**
 * 物理网络选择 (纯逻辑, 可 JVM 单测): 从网络快照列表里挑出"承载 VPN 的那条物理网络"。
 *
 * 为什么必须有这一层: VPN 起来后 `activeNetwork` 就是本 VPN 的 TUN, 不能拿它当物理网络
 * (白名单模式下连 App 自己的流量都进隧道)。所有调用点都必须先排除 VPN 网络, 再按
 * VALIDATED 优先排序; 曾经每个调用点各写一遍, 语义已经漂移过一次 (2026-10-19 真机黑洞)。
 */
internal object PhysicalNetworkSelector {
    /**
     * DNS 上游候选的排序: App 实际使用的物理网络排第一, 其余按 VALIDATED 优先。
     *
     * 刻意**不**过滤传输类型 / INTERNET: 与历史实现一致, 这条路径只排除 VPN。
     */
    fun orderUpstreamNetworks(
        activeNetwork: PhysicalNetworkSnapshot?,
        allNetworks: List<PhysicalNetworkSnapshot>,
    ): List<PhysicalNetworkSnapshot> {
        val active = activeNetwork?.takeIf { !it.isVpn }
        return buildList {
            active?.let { add(it) }
            allNetworks
                .filter { it.id != active?.id && !it.isVpn }
                .sortedByDescending { it.isValidated }
                .forEach { add(it) }
        }
    }

    /**
     * 当前承载 VPN 的物理网络 id (网络切换判定用), 找不到返回 -1。
     *
     * 语义与旧 `VpnNetworkMonitor.currentPhysicalNetworkId` 逐字一致:
     * 1. `activeNetwork` 非 VPN 时直接用它 (不再检查传输类型 / INTERNET);
     * 2. 否则从全部网络里选非 VPN、具备 INTERNET、且是 Wi-Fi/蜂窝的一条, VALIDATED 优先,
     *    同优先级保持系统给出的顺序。
     */
    fun selectPhysicalNetworkId(
        activeNetwork: PhysicalNetworkSnapshot?,
        allNetworks: List<PhysicalNetworkSnapshot>,
    ): Long {
        if (activeNetwork != null && !activeNetwork.isVpn) return activeNetwork.id
        return allNetworks
            .asSequence()
            .filter { it.id > 0 }
            .filter { !it.isVpn }
            .filter { it.hasInternet }
            .filter { it.isWifi || it.isCellular }
            .sortedByDescending { it.isValidated }
            .firstOrNull()
            ?.id
            ?: -1L
    }

    /**
     * 上游 DNS 服务器: 按网络顺序展开, 过滤环回/链路本地, 去重, **IPv4 先于 IPv6**。
     *
     * 顺序重要: 非 A/AAAA 回退只取 `firstOrNull()` 的那条。
     */
    fun orderUpstreamDnsServers(networks: List<PhysicalNetworkSnapshot>): List<String> {
        val (v6, v4) =
            networks
                .flatMap { it.dnsServers }
                .filter { host ->
                    !host.startsWith("fe80") && !host.startsWith("::1") && !host.startsWith("127.")
                }.distinct()
                .partition { it.contains(':') }
        // partition 命中谓词的一半是 IPv6, 另一半才是 IPv4; 必须 v4 先拼:
        // 旧实现把 IPv6 那一半命名成 v4 并先 add, 文档写"v4 先于 v6"、行为却相反。
        return v4 + v6
    }
}
