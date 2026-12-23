package cn.srv0.sshinjector.domain.usecase

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.CidrRoute
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSelector
import cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSnapshot
import cn.srv0.sshinjector.domain.vpn.dnsTransportFor
import cn.srv0.sshinjector.domain.vpn.physicalNetworkSnapshot
import kotlinx.coroutines.flow.first
import java.net.Inet6Address
import java.net.InetAddress

/*
 * 路由规划与系统 DNS 发现 (从 [VpnController] 拆出的同包协作者)。
 *
 * 负责 connect / updateDnsMode 共用的那份逻辑: 基础排除路由、SYSTEM 模式下 DNS 服务器
 * 的 /32(/128) 绕行路由, 以及**从物理网络**枚举上游 DNS (必须排除本 VPN 的 TUN, 否则
 * 受保护 socket 会把查询发到物理链路上的本机 `10.0.0.2` → 静默超时, 2026-10-19 真机定位)。
 *
 * 全部是 [VpnController] 的扩展函数: 排除路由/传输模式仍是控制器的状态, 这里只搬逻辑,
 * 不改文案/阈值/网络选择顺序 (纯排序在 [PhysicalNetworkSelector])。
 */

/** 当前服务器配置的基础排除路由 (IP 字面量 CIDR, 无法解析的条目跳过)。 */
internal fun VpnController.baseExcludedRoutes(): List<CidrRoute> =
    currentServer?.excludedRoutes?.mapNotNull(CidrRoute::parse) ?: emptyList()

/**
 * 注入白名单模式的启用应用 (SshVpnService 在 establish 前 / 白名单增删重建时调用)。
 * 空名单 = 全部流量不走隧道, DNS 必须退化为本地直连解析 —— 否则假 IP 无路由会破坏直连。
 *
 * @param whitelistEnabled 是否处于白名单模式 (dnsMode==2)。非白名单模式下调用方**本来就传
 *   空列表** (它只代表"没有白名单"), 此时必须为 false —— 否则默认 REMOTE 模式每次连接都会
 *   打出「白名单为空 · 所有应用均直连 (DNS 退化为 SYSTEM)」这条**完全相反**的 WARNING,
 *   在"日志是唯一诊断面"的前提下等于主动误导排障。
 */
internal fun VpnController.applyWhitelistPackages(
    packages: List<String>,
    whitelistEnabled: Boolean,
) {
    whitelistPackages = packages
    if (!whitelistEnabled) {
        // 中性表述: 非白名单模式下"空列表"只代表没有白名单, 流量其实**全部走隧道**,
        // 说成"所有应用均直连"是反的 (这条曾是 WARNING, 会直接把排障带偏)
        addLog("白名单未启用 · 全部应用流量走隧道", LogLevel.INFO)
        return
    }
    // 记录名单本身 (连接/重建/白名单变更时): 无需口述即可核对某应用是否走隧道
    if (packages.isEmpty()) {
        addLog(
            "白名单为空 · 所有应用均直连 (DNS 退化为 SYSTEM 模式)",
            LogLevel.WARNING,
        )
    } else {
        addLog(
            "白名单生效 · ${packages.size} 个应用走隧道: ${packages.joinToString()}",
            LogLevel.INFO,
        )
    }
}

/** DNS 服务器 IP → 单主机排除路由 (/32 或 /128); 解析失败上报并返回 null。 */
private fun VpnController.dnsHostRouteOrNull(dnsIp: String): CidrRoute? =
    try {
        val addr = InetAddress.getByName(dnsIp)
        CidrRoute(addr, if (addr is Inet6Address) 128 else 32)
    } catch (e: Exception) {
        VpnController.appLogThrottled(
            "排除路由 DNS 解析失败 · $dnsIp — ${e.message}",
            level = LogLevel.WARNING,
            throttleKey = "排除路由 DNS 解析失败",
        )
        null
    }

/** SYSTEM 模式下把 DNS 服务器加入绕过列表; connect 与 updateDnsMode 共用同一份逻辑。 */
internal fun VpnController.addSystemDnsBypassRoutes(dnsServers: List<String>) {
    if (transportMode != DnsInterceptor.DnsTransport.SYSTEM) return
    if (dnsServers.isNotEmpty()) {
        for (dnsIp in dnsServers) dnsHostRouteOrNull(dnsIp)?.let { excludedRoutes += it }
        addLog(
            "SYSTEM 模式: 绕过 VPN 的 DNS 服务器: ${dnsServers.joinToString(", ")}",
            LogLevel.INFO,
        )
    } else {
        addLog("SYSTEM 模式: 未获取到系统 DNS，使用默认 8.8.8.8", LogLevel.WARNING)
        for (dnsIp in listOf("8.8.8.8", "1.1.1.1", "114.114.114.114")) {
            dnsHostRouteOrNull(dnsIp)?.let { excludedRoutes += it }
        }
    }
}

/**
 * 实时更新 DNS 传输模式 (公开入口 [VpnController.updateDnsMode] 的实现)。
 */
internal suspend fun VpnController.updateDnsTransportMode() {
    if (!isRunning) return
    val dnsModeValue = settingsDataStore.dnsMode.first()
    transportMode = dnsTransportFor(dnsModeValue, whitelistPackages)
    dnsInterceptor.setTransportMode(transportMode)
    dnsInterceptor.setDomainListManager(domainListManager)

    // SYSTEM/DOMAIN_SPLIT 模式: 设置/更新 socket 保护函数，用于 DNS 查询绕过 VPN
    if (transportMode == DnsInterceptor.DnsTransport.SYSTEM ||
        transportMode == DnsInterceptor.DnsTransport.DOMAIN_SPLIT
    ) {
        addLog(
            ">>> [VpnController] updateDnsMode: 设置 DNS Interceptor 保护函数 ($transportMode)",
            LogLevel.DEBUG,
        )
        dnsInterceptor.setProtectFunction { socket ->
            if (IS_DEBUG) {
                addLog(
                    ">>> [VpnController] 保护函数被调用: socket=$socket",
                    LogLevel.DEBUG,
                )
            }
            val result = protectDatagramChannel?.invoke(socket) ?: false
            if (IS_DEBUG) {
                addLog(
                    ">>> [VpnController] 保护函数返回: $result",
                    LogLevel.DEBUG,
                )
            }
            result
        }
    }

    excludedRoutes = baseExcludedRoutes()
    // 切回 SYSTEM 时必须重新加上 DNS 服务器 /32(/128) 排除路由, 否则 protected socket
    // 的 DNS 查询会被本 VPN 路由接走 → SYSTEM 模式直到重连才能解析
    addSystemDnsBypassRoutes(getSystemDnsServers())
    addLog(
        "DNS 模式已切换: $transportMode, 排除路由: ${excludedRoutes.size} 条",
        LogLevel.INFO,
    )
}

/**
 * 获取系统配置的 DNS 服务器 (IPv4 优先), 作为**受保护 socket** 查询的上游。
 *
 * 必须显式跳过 VPN 网络 (2026-10-19 真机定位): 白名单模式 (dnsMode=2) 下 App 自己的流量
 * 也进隧道, `activeNetwork` 就是本 VPN, 而它的 DNS 恒为 [cn.srv0.sshinjector.domain.vpn.VpnNetwork.TUN_IP]
 * (`SshVpnService.buildVpnBuilder` 的 `addDnsServer(10.0.0.2)`)。受保护 socket 会把查询发到
 * **物理链路**上的 10.0.0.2 —— 那是本机 TUN 地址, 物理网上无人应答 → 3s×2 静默超时。
 * 表现: 「解析真实 IP」永远"解析不到"、MX/TXT 的直查回退同样哑掉 (两者都看不出原因)。
 * 非白名单模式 App 被 `addDisallowedApplication` 排除, 取到的本来就是物理网络 ——
 * 过滤对它是恒等变换, 无行为变化。
 */
@Suppress("DEPRECATION") // getAllNetworks 在 API 31+ 标记 deprecated, 但 VPN 活动时仍需枚举物理网络
internal fun VpnController.getSystemDnsServers(): List<String> =
    try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        fun candidate(net: Network): PhysicalNetworkSnapshot {
            val linkProps = cm.getLinkProperties(net)
            return physicalNetworkSnapshot(
                networkHandle = net.networkHandle,
                caps = cm.getNetworkCapabilities(net),
                dnsServers = linkProps?.dnsServers.orEmpty().mapNotNull { it.hostAddress },
            )
        }
        PhysicalNetworkSelector.orderUpstreamDnsServers(
            PhysicalNetworkSelector.orderUpstreamNetworks(
                activeNetwork = cm.activeNetwork?.let { candidate(it) },
                allNetworks = cm.allNetworks.map { candidate(it) },
            ),
        )
    } catch (e: Exception) {
        Log.w("VpnController", "获取系统 DNS 失败: ${e.message}")
        VpnController.appLogThrottled(
            "获取系统 DNS 失败 — ${e.message} · DNS 绕过路由将缺失",
            level = LogLevel.WARNING,
            throttleKey = "获取系统 DNS 失败",
        )
        emptyList()
    }
