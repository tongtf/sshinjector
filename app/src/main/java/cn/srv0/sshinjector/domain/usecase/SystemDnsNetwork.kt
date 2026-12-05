package cn.srv0.sshinjector.domain.usecase

/**
 * 上游 DNS 候选网络 (纯数据, 与 Android `ConnectivityManager` 解耦以便单测)。
 *
 * @param id 网络标识 (`Network.networkHandle`), 只用于去重
 * @param isVpn 是否本 VPN 的 TUN —— **必须排除**, 它的 DNS 恒为 `10.0.0.2`, 受保护 socket
 *   会把查询发到物理链路上的本机 TUN 地址 (无人应答, 静默超时)
 * @param isValidated 是否通过系统校验 (排序用)
 * @param dnsHosts 该网络下发的 DNS 服务器地址
 */
internal data class SystemDnsNetwork(
    val id: Long,
    val isVpn: Boolean,
    val isValidated: Boolean,
    val dnsHosts: List<String>,
)

/**
 * 选出可用的上游 DNS, 供受保护 socket 绕过 VPN 直查 (SYSTEM / DOMAIN_SPLIT / 非 A/AAAA 回退)。
 *
 * 纪律 (2026-10-19 真机定位的黑洞, 改动前先读 [SystemDnsNetwork.isVpn]):
 * 1. **排除 VPN 网络** —— 白名单模式下 `activeNetwork` 就是本 VPN, 拿它的 DNS 必然失败;
 * 2. App 实际会用的那条物理网络排第一, 其余按"已通过系统校验"排前;
 * 3. 过滤环回 / 链路本地, 去重, v4 先于 v6。
 */
internal fun orderSystemDnsServers(
    activeNetwork: SystemDnsNetwork?,
    allNetworks: List<SystemDnsNetwork>,
): List<String> {
    val active = activeNetwork?.takeIf { !it.isVpn }
    val ordered =
        buildList {
            active?.let { add(it) }
            allNetworks
                .filter { it.id != active?.id && !it.isVpn }
                .sortedByDescending { it.isValidated }
                .forEach { add(it) }
        }
    val (v6, v4) =
        ordered
            .flatMap { it.dnsHosts }
            .filter { host ->
                !host.startsWith("fe80") && !host.startsWith("::1") && !host.startsWith("127.")
            }.distinct()
            .partition { it.contains(':') }
    // 上游只取 firstOrNull() 的那条 (非 A/AAAA 回退), 所以 v4 必须真的排在前:
    // 旧实现把 IPv6 那一半命名成 `v4` 并先 add, 文档写"v4 先于 v6"、行为却相反。
    return v4 + v6
}
