package cn.srv0.sshinjector.domain.vpn

import android.net.NetworkCapabilities

/**
 * 物理网络 → [PhysicalNetworkSnapshot] 的唯一映射实现。
 *
 * 为什么只有这一处: VPN 起来后 `activeNetwork` 就是本 VPN 的 TUN, 任何调用点都必须先读
 * `TRANSPORT_VPN` 才能把它排除; Wi-Fi/蜂窝/INTERNET/VALIDATED 同样是选择器的输入。曾经
 * `VpnNetworkMonitor` 与 `VpnRoutePlanner` 各写一套组装, 漏一个字段就会让 2026-10-19 的
 * 真机黑洞 (受保护 socket 把 DNS 发到物理链路上的 `10.0.0.2`) 重新出现。
 *
 * 这里只做字段映射, **不做排序/选择** (那是 [PhysicalNetworkSelector] 的职责)。
 *
 * @param networkHandle `Network.networkHandle`
 * @param caps 回调自带或 `getNetworkCapabilities` 取得的 capabilities; null = 未知网络,
 *   只带 id (与旧 fallback 一致), DNS 列表仍原样保留
 * @param dnsServers 该网络的 DNS 服务器地址 (`LinkProperties.dnsServers` 物化后的字符串)
 */
internal fun physicalNetworkSnapshot(
    networkHandle: Long,
    caps: NetworkCapabilities?,
    dnsServers: List<String> = emptyList(),
): PhysicalNetworkSnapshot {
    if (caps == null) return NetworkFacts().toSnapshot(networkHandle, dnsServers)
    return NetworkFacts(
        isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
        isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
        hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
    ).toSnapshot(networkHandle, dnsServers)
}

/**
 * 与 Android 无关的纯事实: 映射的可测核心 (JVM 单测不需要构造 `NetworkCapabilities`)。
 *
 * 上面的 [physicalNetworkSnapshot] 只负责把这五个布尔值从 `NetworkCapabilities` 读出来,
 * 语义全部由 [toSnapshot] 决定。
 */
internal data class NetworkFacts(
    val isVpn: Boolean = false,
    val isWifi: Boolean = false,
    val isCellular: Boolean = false,
    val hasInternet: Boolean = false,
    val isValidated: Boolean = false,
) {
    fun toSnapshot(
        networkHandle: Long,
        dnsServers: List<String> = emptyList(),
    ): PhysicalNetworkSnapshot =
        PhysicalNetworkSnapshot(
            id = networkHandle,
            isVpn = isVpn,
            isWifi = isWifi,
            isCellular = isCellular,
            hasInternet = hasInternet,
            isValidated = isValidated,
            // 防御性拷贝: 快照一旦发布就不能被调用方后续修改源列表而追溯改变 (只在此边界拷一次)。
            dnsServers = dnsServers.toList(),
        )
}
