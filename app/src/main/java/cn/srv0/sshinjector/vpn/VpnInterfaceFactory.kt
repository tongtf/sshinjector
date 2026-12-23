package cn.srv0.sshinjector.vpn

import android.content.pm.PackageManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.domain.vpn.VpnNetwork
import cn.srv0.sshinjector.domain.vpn.effectiveWhitelist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.FileDescriptor

/**
 * TUN 接口的构建/重建与"全局设置 + 白名单"装配: 原 `SshVpnService` 的
 * `buildVpnBuilder`/`establishVpnInterface`/`rebuildVpnInterfaceInternal`/
 * `mergeGlobalSettings`/`whitelistSelection` 原样迁入, 并接管 `vpnInterface` 字段的所有权
 * (建立/关闭必须成对, 由同一个协作者负责才不会出现半应用态)。
 */
internal class VpnInterfaceFactory(
    private val service: VpnService,
    private val vpnController: VpnController,
    private val serverRepository: ServerRepository,
    private val settingsDataStore: SettingsDataStore,
    private val currentConfig: () -> ServerConfig?,
) {
    private var vpnInterface: ParcelFileDescriptor? = null

    /** 是否有活着的 TUN 接口 (Failed 观察者的"是否还有资源可清理"判据)。 */
    val isEstablished: Boolean get() = vpnInterface != null

    /**
     * 合并全局网络设置 (全局优先, 未设置回退 per-server 字段)。
     * mtu/keepAlive 以 0/null 表示未设置, enableIPv6 以 null 表示未设置。
     */
    suspend fun mergeGlobalSettings(config: ServerConfig): ServerConfig {
        val gMtu = settingsDataStore.mtu.first()
        val gKeepAlive = settingsDataStore.keepAlive.first()
        val gIpv6 = settingsDataStore.enableIPv6.first()
        return config.copy(
            mtu = gMtu ?: config.mtu,
            keepAliveInterval = gKeepAlive ?: config.keepAliveInterval,
            enableIPv6 = gIpv6 ?: config.enableIPv6,
        )
    }

    /**
     * 当前 dnsMode + 启用白名单应用 (WHITELIST 模式外恒为空)。
     * connect / rebuild / autoReconnect 三处共用; 调用方自行决定与 establish 的先后顺序
     * (rebuild 必须先 establish 再 setWhitelistPackages, 见 [rebuildVpnInterfaceInternal] 注释)。
     *
     * **F2**: 白名单在这里就过滤掉"自身包名 + 不可见/已卸载包"。不能留到 [buildVpnBuilder]
     * 逐条 catch —— 那边过滤时 `allowedPackages.isNotEmpty()` 已经为真, 全量路由照加,
     * 实际却一个应用都没放行 (整机断网)。过滤后为空 = 按"全部直连"退化, TUN 与 DNS 策略一致 (R4)。
     */
    suspend fun whitelistSelection(): Pair<Int, List<String>> {
        val dnsMode = settingsDataStore.dnsMode.first()
        if (dnsMode != DNS_MODE_WHITELIST) return dnsMode to emptyList()
        val configured = serverRepository.getEnabledPackageNames()
        val packages =
            effectiveWhitelist(configured, service.packageName) { pkg ->
                try {
                    service.packageManager.getApplicationInfo(pkg, 0)
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                }
            }
        if (packages.isEmpty() && configured.isNotEmpty()) {
            vpnController.addLog(
                "白名单应用均不可见 · 已按全部直连处理",
                LogLevel.WARNING,
            )
        }
        return dnsMode to packages
    }

    fun establishVpnInterface(
        config: ServerConfig,
        allowedPackages: List<String>,
        dnsMode: Int,
    ): FileDescriptor {
        val builder = buildVpnBuilder(config, allowedPackages, dnsMode)
        // F12-i: 先判 establish 结果再换 — 失败时旧 TUN 必须保留,
        // 否则 VpnController 的 inputStream 指向已关闭 fd → packetLoop 忙循环
        val newVpnInterface =
            builder.establish() ?: throw RuntimeException("Failed to establish VPN interface")
        val newFd =
            newVpnInterface.fileDescriptor
                ?: run {
                    try {
                        newVpnInterface.close()
                    } catch (_: Exception) {
                    }
                    throw RuntimeException("Failed to establish VPN interface")
                }
        // 成功才关闭旧接口 (重建场景), 避免 fd 泄漏
        closeInterface()
        vpnInterface = newVpnInterface
        return newFd
    }

    /**
     * 重建 VPN 接口 (白名单/连接模式热更新)
     * 重新读取白名单并重建 Builder, 仅替换 TUN 接口, SSH 隧道连接保持不断。
     *
     * **调用方必须已持 `connectMutex`** (与 connect/disconnect/autoReconnect 串行)。
     */
    suspend fun rebuildVpnInterfaceInternal() {
        val config =
            currentConfig() ?: run {
                return
            }
        try {
            val (dnsMode, allowedPackages) = whitelistSelection()
            // 先建新接口、成功后再套用 DNS 策略: 顺序反过来时若 establish 抛异常,
            // 策略已切到新状态而 TUN 还是旧的 —— 空名单翻成非空的瞬间假 IP 没有路由,
            // 正是 DnsTransportPolicy 注释里那个 "DNS_PROBE_FINISHED_NO_INTERNET" 黑洞。
            // establishVpnInterface 只依赖入参 (allowedPackages/dnsMode), 不读 controller 状态。
            val fd = establishVpnInterface(config, allowedPackages, dnsMode)
            // 旧 fd 已关闭: 从这一刻起安装新 fd 的流程不可被取消, 否则控制器会继续读已关闭的
            // descriptor (packetLoop 忙循环)。updateDnsMode() 是可挂起点, 必须 NonCancellable。
            withContext(NonCancellable) {
                vpnController.setWhitelistPackages(allowedPackages, whitelistEnabled = dnsMode == DNS_MODE_WHITELIST)
                vpnController.updateDnsMode()
                vpnController.rebuildTunInterface(fd)
            }
        } catch (e: CancellationException) {
            // 取消 ≠ 重建失败: 原样上抛, 不能误报 WARNING 或吞掉 collectLatest 的取消
            throw e
        } catch (e: Exception) {
            Log.e("SshVpnService", "rebuildVpnInterfaceInternal failed", e)
            // 只写 logcat 等于没报: 设备上没有 adb, 半应用状态必须进应用内日志
            VpnController.appLogThrottled(
                "VPN 接口重建失败 · ${e::class.simpleName}: ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "VPN 接口重建失败",
            )
        }
    }

    /** 关闭并丢弃当前 TUN 接口 (断开/重建/服务销毁的唯一出口, 吞掉 close 异常)。 */
    fun closeInterface() {
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
    }

    private fun buildVpnBuilder(
        config: ServerConfig,
        allowedPackages: List<String>,
        dnsMode: Int,
    ): VpnService.Builder {
        val builder =
            service
                .Builder()
                .setSession("SSHInjector VPN")
                .addAddress(VpnNetwork.TUN_GATEWAY, VpnNetwork.TUN_PREFIX_LEN)
                .addDnsServer(VpnNetwork.TUN_IP)
                .setMtu(config.mtu)
                .setBlocking(true)

        if (config.enableIPv6) {
            builder.addAddress(VpnNetwork.IPV6_GATEWAY, VpnNetwork.IPV6_PREFIX_LEN)
        }

        // 白名单模式使用 addAllowedApplication 限定允许应用, 与 addDisallowedApplication 互斥,
        // 因此该模式下不排除自身 (自身不在白名单内时自然走直连, 不进 TUN)。
        val isWhitelistMode = dnsMode == DNS_MODE_WHITELIST && allowedPackages.isNotEmpty()
        if (!isWhitelistMode) {
            builder.addDisallowedApplication(service.packageName)
        }

        Log.d("SshVpnService", "buildVpnBuilder: dnsMode=$dnsMode allowedPackages=${allowedPackages.size}")
        when (dnsMode) {
            DNS_MODE_REMOTE -> {
                // REMOTE 模式: 全部流量走 VPN 隧道
                builder.addRoute("0.0.0.0", 0)
                // S5: IPv6 关闭也捕获 ::/0 后在 TUN 内丢弃 —— 关闭 = 不用 IPv6, 而非逃逸物理网卡
                builder.addRoute("::", 0)
            }
            DNS_MODE_SYSTEM -> {
                // SYSTEM 模式: 不添加路由，所有流量走物理网卡
            }
            DNS_MODE_WHITELIST -> {
                // WHITELIST 模式: 白名单应用走 VPN，其余透传
                // 空名单时 VpnService 未设置 allowed list 会放行全部应用进 TUN,
                // 因此只有白名单非空时才添加全量路由。
                if (allowedPackages.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                    builder.addRoute("::", 0)
                }
            }
            DNS_MODE_DOMAIN_SPLIT -> {
                // DOMAIN_SPLIT 模式: 只捕获假 IP 段与 DNS, 真实 IP 流量直接走物理网卡, 避免 TUN 循环
                builder.addRoute(VpnNetwork.FAKE_V4_ROUTE, VpnNetwork.FAKE_V4_PREFIX_LEN)
                if (config.enableIPv6) {
                    builder.addRoute(VpnNetwork.FAKE_V6_ROUTE, VpnNetwork.FAKE_V6_PREFIX_LEN)
                } else {
                    // S5: 关闭 IPv6 → 捕获全部 v6 后丢弃 (无 fd00 假 IP 时真实 v6 不得逃逸)
                    builder.addRoute("::", 0)
                }
                builder.addRoute(VpnNetwork.TUN_IP, 32)
            }
        }

        if (dnsMode == DNS_MODE_WHITELIST && allowedPackages.isNotEmpty()) {
            for (pkg in allowedPackages) {
                // 自身应用加入白名单会走 TUN 形成回路, 跳过
                if (pkg == service.packageName) {
                    continue
                }
                try {
                    builder.addAllowedApplication(pkg)
                } catch (ignored: PackageManager.NameNotFoundException) {
                    VpnController.appLogThrottled(
                        "白名单应用添加失败 · $pkg — 未安装或对 VPN 不可见, 该应用将直连",
                        level = LogLevel.WARNING,
                        throttleKey = "白名单应用添加失败",
                    )
                } catch (ignored: UnsupportedOperationException) {
                    VpnController.appLogThrottled(
                        "白名单应用添加失败 · $pkg — 设备不支持, 该应用将直连",
                        level = LogLevel.WARNING,
                        throttleKey = "白名单应用添加失败",
                    )
                }
            }
        }

        return builder
    }
}
