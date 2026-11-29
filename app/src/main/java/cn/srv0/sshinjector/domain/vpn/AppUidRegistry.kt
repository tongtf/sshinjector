package cn.srv0.sshinjector.domain.vpn

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 端口 → 应用 uid 注册表 (P1)。
 *
 * 为什么需要: 分类配额在 `Socks5ProxyServer.handleAccept` 判定, 而 uid 归属是在
 * `TcpStateMachine` 的 SYN 阶段**异步**反查的。两边唯一的公共键是**客户端源端口**
 * (`tunCallbackKey` = 本地 SOCKS 连接的 `clientPort`, 两处一致)。
 *
 * 写入时机:
 * - `forwardThroughLocalSocks` 建立本地 SOCKS 连接前写当前值 (可能还是 [AppUidResolver.NO_UID]);
 * - 异步反查回来后**补写**一次 (覆盖为真实 uid);
 * - 连接关闭时由 `TcpStateMachine.closeTcpConnection` 移除。
 *
 * 读不到 = 未知: 分类归 OTHER (5% 份额, 不硬拒), 宁可少限也不错杀。
 */
@Singleton
class AppUidRegistry
    @Inject
    constructor() {
        private val byPort = ConcurrentHashMap<Int, Int>()

        fun register(
            port: Int,
            uid: Int,
        ) {
            if (port <= 0) return
            if (uid >= 0) {
                byPort[port] = uid
            } else {
                byPort.putIfAbsent(port, AppUidResolver.NO_UID)
            }
        }

        fun uidOf(port: Int): Int = byPort[port] ?: AppUidResolver.NO_UID

        fun remove(port: Int) {
            if (port > 0) byPort.remove(port)
        }

        fun clear() {
            byPort.clear()
        }

        fun size(): Int = byPort.size
    }
