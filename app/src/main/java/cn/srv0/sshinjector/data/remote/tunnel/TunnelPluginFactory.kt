package cn.srv0.sshinjector.data.remote.tunnel

import androidx.annotation.VisibleForTesting
import cn.srv0.sshinjector.data.local.dao.ServerDao
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinator
import cn.srv0.sshinjector.data.remote.ssh.JschSshClient
import cn.srv0.sshinjector.data.remote.ssh.KnownHostsManager
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.domain.vpn.ConnectionBudgetHolder
import cn.srv0.sshinjector.domain.vpn.DnsInterceptor
import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPluginProvider
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 隧道插件工厂: **每出口一个实例**。
 *
 * 为什么需要工厂 (而不是 DI 单例):
 * - 插件持有 `Socks5ProxyServer` (一个监听端口) 与 `JschSshClient` (一个 3 会话的池),
 *   这两者都是**每出口一份**的可变状态 —— 单例做不到多出口;
 * - 主出口也走工厂, 不存在"主出口专用类" (`PrimarySocks5Plugin` 是 v1 设计的虚构类)。
 *
 * `protocolId` 用于按协议分派 (P3 的外部 SOCKS5/HTTP 出口只要再绑一个工厂)。
 */
interface TunnelPluginFactory : TunnelPluginProvider {
    val protocolId: String

    /**
     * @param exitId 出口身份 (`"default"` / 用户命名), 见 [TunnelPlugin.exitId]
     * @param label  展示名 (只进日志前缀); 主出口传空串
     */
    override fun create(
        exitId: String,
        label: String,
    ): TunnelPlugin
}

@Singleton
class Socks5TunnelPluginFactory
    @Inject
    constructor(
        /** 主出口复用 Hilt 单例 (它的池/状态本来就是全局唯一的那个)。 */
        private val primaryClient: JschSshClient,
        private val keyManager: SshKeyManager,
        private val knownHosts: KnownHostsManager,
        private val serverDao: ServerDao,
        private val dnsInterceptor: DnsInterceptor,
        private val sshIoDispatcher: SshIoDispatcher,
        private val budgetHolder: ConnectionBudgetHolder,
        private val resourceLimits: cn.srv0.sshinjector.domain.vpn.ResourceLimits,
        /**
         * 首次主机密钥信任协调器 (进程级单例, 由 `HostKeyTrustModule` 提供)。
         *
         * 附加出口也必须拿到**同一个**实例: 每个出口各建一个会让同一台服务器按出口重复弹窗,
         * 并发 KEX 的两把不同主机密钥也会被分别确认, 而不是判成 CONFLICT。
         * 默认 null 只服务单测; null 时行为与接线前完全一致 (未知主机 fail closed)。
         */
        private val hostKeyTrust: HostKeyTrustCoordinator? = null,
    ) : TunnelPluginFactory {
        override val protocolId = "socks5"

        override fun create(
            exitId: String,
            label: String,
        ): TunnelPlugin {
            val client = clientFor(exitId)
            return Socks5TunnelPlugin(
                client = client,
                dnsInterceptor = dnsInterceptor,
                sshIoDispatcher = sshIoDispatcher,
                budgetHolder = budgetHolder,
                resourceLimits = resourceLimits,
                exitId = exitId,
                label = label,
            )
        }

        /**
         * 按出口选择 SSH 客户端: 主出口复用 Hilt 单例, 附加出口新建独立池。
         *
         * `@VisibleForTesting internal` 是最小可测缝隙: `Socks5TunnelPlugin.client` 是私有的,
         * 单测只能经这里断言"附加出口的客户端拿到了同一个 [hostKeyTrust]" ([create] 也走它)。
         */
        @VisibleForTesting
        internal fun clientFor(exitId: String): JschSshClient =
            if (exitId == DEFAULT_EXIT_ID) {
                primaryClient
            } else {
                // 附加出口必须有自己的池 (3 条会话), 否则出口之间没有任何隔离。
                // `exitLabel` 让它的池失败日志降 WARNING 并指明出口 (C-5)。
                // hostKeyTrust 透传进程级单例: 各出口各建一个会让确认与 CONFLICT 判定都按出口分裂。
                JschSshClient(keyManager, knownHosts, serverDao, resourceLimits, hostKeyTrust)
                    .also { it.exitLabel = exitId }
            }

        private companion object {
            const val DEFAULT_EXIT_ID = "default"
        }
    }
