package cn.srv0.sshinjector.domain.vpn

import androidx.annotation.VisibleForTesting
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStore
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 数据包处理器（协调器）：解析 IP 头，按协议分派到 TCP/UDP/ICMPv6 子模块。
 */
@Singleton
class PacketProcessor
    @Inject
    constructor(
        private val tunnelManager: TunnelManager,
        private val sshIoDispatcher: SshIoDispatcher,
        // 域名访问统计 (T-02)。**带默认值**: `PacketProcessorTest` 按 2 参构造; Hilt 场景下
        // Dagger 仍会注入真正的 @Singleton 单例 (默认值只服务测试, 这是刻意的)。
        private val domainStats: DomainStatsStore = DomainStatsStore(),
        // 「连接 → uid」反查 (④ 按应用归属); 同样只带默认值服务测试。
        private val appUidResolver: AppUidResolver = AppUidResolver.NONE,
        // 多出口路由快照 (P2)。null = 功能维度不存在 (测试/未接线), 决策路径与改造前一致。
        private val routingTableStore: RoutingTableStore? = null,
        // uid → 包名; null = 应用规则不参与匹配 (测试)。
        private val appIdentity: AppIdentity? = null,
        // 资源档位协作者 (P0-P3)。null = 测试/未接线, 所有上限回退到原常量。
        private val resource: ResourceContext? = null,
    ) {
        companion object {
            const val DEFAULT_CONNECTION_CLEANUP_TIMEOUT_MS = 300000L // 5 分钟默认值
            private const val STATS_FLUSH_INTERVAL_MS = 100L
        }

        private val stats = PacketStats()
        private val statsScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

        /**
         * 当前线程的**复用解析目标**: 正常路径每包 0 分配 (ParsedPacket 不再每包 new)。
         *
         * 用 [ThreadLocal] 而不是普通字段: [processIpv4Packet]/[processIpv6Packet] 的 API 没有线程
         * 约束, 而 ParsedPacket 是可变目标, 两个线程共享会让一个线程看到另一个线程的包。生产上只有
         * packetLoop 一条线程在调, 所以实际只有一个实例; 首次调用时建, 之后恒定复用。
         */
        private val parseTarget: ThreadLocal<IpPacketParser.ParsedPacket> =
            ThreadLocal.withInitial { IpPacketParser.newParseTarget() }

        @Volatile private var tunSink: TunSink? = null

        @Volatile private var dnsInterceptor: DnsInterceptor? = null

        private val tcpStateMachine =
            TcpStateMachine(
                tunnelManager,
                { tunSink },
                stats,
                sshIoDispatcher,
                domainStats,
                appUidResolver,
                routingTableStore,
                appIdentity,
                resource,
            )
        private val udpRelay = UdpRelay()
        private val icmpv6Responder = Icmpv6Responder({ tunSink })

        /** 多出口按应用分流的计数 (`等待` / `拿到 uid`), 进数据面快照。 */
        fun routingDiagnostics(): String = tcpStateMachine.routingDiagnostics()

        val errors: StateFlow<Long> = stats.errors

        init {
            // 节流发布统计: 热点路径只累加 AtomicLong, 避免每包 StateFlow 发射
            statsScope.launch {
                while (isActive) {
                    delay(STATS_FLUSH_INTERVAL_MS)
                    // 单轮异常**绝不能**打死整个心跳: 否则统计与域名淘汰从此永久停更, 而隧道仍显示
                    // "已连接" —— 无 adb 现场只表现为"页面数字不动", 没有任何可见迹象。
                    // delay 留在 try 外: 取消必须原样传播, 不能被这里吞成"跳过一轮"。
                    try {
                        stats.syncToFlows()
                        // 域名统计的低频维护: 清超窗 + 超限淘汰 (maybeTrim 内部按 30s 门控, 这里每 100ms
                        // 调一次几乎全是 no-op)。**绝不**放进任何逐包路径 —— 淘汰含 O(n log n) 排序。
                        domainStats.maybeTrim(System.currentTimeMillis())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 静态 throttleKey: 动态文案 (含 message) 会让每条都成为新键, 节流失效。
                        VpnController.appLogThrottled(
                            "统计心跳异常 · 已跳过本轮 — ${e.javaClass.simpleName}: ${e.message}",
                            level = LogLevel.WARNING,
                            throttleKey = "统计心跳异常",
                        )
                    }
                }
            }
        }

        /**
         * 接上/摘掉 TUN 写出口。生产路径接 [cn.srv0.sshinjector.domain.vpn.TunWriter];
         * `null` = 无出口 (未连接/正在重建), 此时写入按失败结算 (分阶段健康的 TUN 段据此判)。
         */
        fun setTunSink(sink: TunSink?) {
            tunSink = sink
        }

        fun setDnsInterceptor(interceptor: DnsInterceptor) {
            dnsInterceptor = interceptor
            tcpStateMachine.setDnsInterceptor(interceptor)
            udpRelay.setDnsInterceptor(interceptor)
        }

        // S5: IPv6 关闭时 TUN 捕获到的 v6 包一律丢弃 —— 关闭 = 不用 IPv6, 而非让其逃逸物理网卡
        @Volatile private var enableIPv6 = true
        private val droppedIpv6Count =
            AtomicLong(0)

        fun setEnableIPv6(enable: Boolean) {
            enableIPv6 = enable
        }

        /** 会话 MTU: 由 VpnController 在 connect 时用合并后的全局/服务器设置下发。 */
        fun setMtu(mtu: Int) {
            tcpStateMachine.setMtu(mtu)
        }

        /** 会话断开时清空 TCP 连接表, 防止跨会话残留 (F6-4) */
        fun resetTcpState() {
            tcpStateMachine.reset()
        }

        /** F1: 注入 TCP 用户态直连策略 (VpnController 的排除路由/域名分流判定 + VpnService.protect)。 */
        fun setTcpBypass(
            shouldBypass: (java.net.InetAddress, Int) -> Boolean,
            protect: (java.net.Socket) -> Boolean,
        ) {
            tcpStateMachine.setBypass(shouldBypass, protect)
        }

        /**
         * 处理来自 TUN 的 IPv4 数据包。
         * 返回 false = 未处理（解析失败/不支持协议/DNS 拦截失败）→ 已计数，调用方丢弃即可，**不得回注 TUN**。
         */
        fun processIpv4Packet(buffer: ByteBuffer): Boolean {
            val parsed = IpPacketParser.parseIpv4Header(buffer, parseTarget.get()) ?: return dropUnhandled()
            val handled =
                when (parsed.protocol) {
                    0x06 -> tcpStateMachine.processTcpPacket(buffer, parsed)
                    0x11 ->
                        udpRelay.processUdpPacket(
                            buffer,
                            parsed.srcIp,
                            parsed.dstIp,
                            parsed.payloadStart,
                            parsed.payloadLength,
                        )
                    else -> false
                }
            return handled || dropUnhandled()
        }

        /**
         * 处理来自 TUN 的 IPv6 数据包。返回 false 语义同 [processIpv4Packet]。
         */
        fun processIpv6Packet(buffer: ByteBuffer): Boolean {
            if (!enableIPv6) {
                // S5: 丢弃而非处理 (含 ND/DNS 假 IP 路径), 不回注 TUN
                droppedIpv6Count.incrementAndGet()
                return false
            }
            val parsed = IpPacketParser.parseIpv6Header(buffer, parseTarget.get()) ?: return dropUnhandled()
            val handled =
                when (parsed.protocol) {
                    0x06 -> tcpStateMachine.processTcpPacket(buffer, parsed)
                    0x11 ->
                        udpRelay.processUdpPacket(
                            buffer,
                            parsed.srcIp,
                            parsed.dstIp,
                            parsed.payloadStart,
                            parsed.payloadLength,
                        )
                    0x3A ->
                        icmpv6Responder.processIcmpv6Packet(
                            buffer,
                            parsed.srcIp,
                            parsed.dstIp,
                            parsed.payloadStart,
                            parsed.payloadLength,
                        )
                    else -> false
                }
            return handled || dropUnhandled()
        }

        // F12-e: 未处理 → 丢弃计数; writeToTun 回注是 ip_forward 黑洞/读写死循环 (F1 同类)
        private fun dropUnhandled(): Boolean {
            stats.addError()
            return false
        }

        /**
         * 构建 UDP 响应包 (用于 DNS 回程)
         */
        fun buildUdpResponsePacket(
            srcIp: ByteArray,
            dstIp: ByteArray,
            srcPort: Int,
            dstPort: Int,
            payload: ByteArray,
        ): ByteArray = udpRelay.buildUdpResponsePacket(srcIp, dstIp, srcPort, dstPort, payload)

        fun cleanupStaleConnections(timeoutMs: Long = DEFAULT_CONNECTION_CLEANUP_TIMEOUT_MS) {
            tcpStateMachine.cleanupStaleConnections(timeoutMs)
        }

        /** TCP 数据面诊断快照 (周期日志): 活跃连接 / 背压丢段 / 回程闸门阻塞。 */
        fun tcpDiagnostics(): String = tcpStateMachine.diagnostics()

        /**
         * 域名访问统计快照 (60s 数据面快照的资源节): "域名统计 N/20000(淘汰 K)"。
         * O(1), 由 VpnController 的资源节拼接 (T-06)。
         */
        fun domainStatsDiagnostics(): String = domainStats.diagnostics()

        /**
         * ④ 按应用归属的反查命中率 (`命中 H/Q 查询`), 进 60s 数据面快照资源节 ——
         * 无 adb 现场时这是"uid 到底有没有拿到"的唯一判据。无平台能力时返回空串。
         */
        fun appUidDiagnostics(): String = appUidResolver.diagnostics()

        /**
         * UDP 非 DNS 丢弃量 (QUIC/游戏等)。UdpRelay 自己会按目标端口周期上报,
         * 但 60s 数据面快照是唯一一张"全局对账单", 少了它就无法一眼看出
         * 「下载慢」里有多少是 QUIC 一直在被丢弃后才回退 TCP。
         */
        fun udpDiagnostics(): String = "UDP 丢弃 ${udpRelay.droppedUdp} 个"

        /**
         * IPv6 关闭时的丢弃量 (S5)。进 60s 数据面快照: 非 0 说明客户端在持续尝试 v6
         * (路由没盖住或应用只发 AAAA), 是"某站点打不开"的一眼线索。
         */
        fun ipv6Diagnostics(): String = "IPv6 丢弃 ${droppedIpv6Count.get()} 个"

        /**
         * 仅供单测: 本线程的复用解析目标容器 ([parseTarget] 本身, 不是它当前持有的值)。
         *
         * `PacketProcessorParseTargetTest` 用它断言线程隔离契约 (同线程复用 / 跨线程互不相同),
         * 生产代码绝不调用。返回 [ThreadLocal] 而不是 `get()` 的值, 是为了保留"声明类型必须是
         * ThreadLocal"这条回归线: 一旦 [parseTarget] 退化成共享的普通字段, 本访问器直接编译失败,
         * 比原先经反射的运行期类型断言更早暴露。
         */
        @VisibleForTesting
        internal fun parseTargetThreadLocalForTest(): ThreadLocal<IpPacketParser.ParsedPacket> = parseTarget
    }
