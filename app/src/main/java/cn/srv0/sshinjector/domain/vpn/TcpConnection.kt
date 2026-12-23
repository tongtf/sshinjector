package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.model.AppCategory
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPlugin
import java.net.InetAddress
import java.nio.channels.SocketChannel

/*
 * 连接状态: 一条被本栈接管的客户端 TCP 连接的全部可变字段与锁 (2026-12-22 从
 * TcpStateMachine 迁出为顶层 internal 类型)。锁归属与拆分前一致:
 * pendingUpstreamLock / uplinkWriteLock / downlinkLock / pendingReturnLock / flowLock
 * 各自守护相邻字段, 同包协作者 (TcpDownlink/TcpUplink/TcpHandshake/TcpFakeIpLease)
 * 通过扩展函数访问, 锁序不变。
 */

internal data class TcpConnection(
    val id: Long,
    val srcIp: InetAddress,
    val dstIp: InetAddress,
    val srcPort: Int,
    val dstPort: Int,
    var socksChannel: SocketChannel? = null,
    @Volatile var state: TcpState = TcpState.SynSent,
    @Volatile var lastActivity: Long = System.currentTimeMillis(),
    @Volatile var browserSeq: Long = 0,
    @Volatile var serverSeq: Long = 0,
    /**
     * 已成功转发给隧道的**最高连续序号偏移** (相对 browserSeq+1), 是 ACK 号的基准。
     * 必须只按连续前缀推进: 若按"累计写入字节"推进, 乱序段会让中间缺口被跳过,
     * 缺口段重传时 seq < 该值 → 被 dup 分支误判为已转发 → 数据永久丢失、
     * 客户端无限重传 (实测 5.6MB 上行只送达 166KB)。
     */
    @Volatile var forwardedBytes: Long = 0,
    var socksLocalPort: Int = 0,
) {
    /**
     * T-21: 建连时缓存地址字节。`InetAddress.address` 每次调用都会克隆一个 ByteArray,
     * 回程每段组包各取一次 = 每包 2 次分配。缓存在连接上, 组包直接复用。
     * 放在类体内 (而非构造参数) 以免影响 data class 的 equals/hashCode/copy 语义。
     */
    val srcIpBytes: ByteArray = srcIp.address
    val dstIpBytes: ByteArray = dstIp.address

    /**
     * 五元组连接标识。建连时算一次并缓存: 关闭 / 黑洞 / 重传 / 陈旧清理等 6 处都要用它,
     * 每处重算都会克隆两个 `InetAddress.address`。同样放在类体内以免影响 data class 语义。
     */
    val key: Long = IpPacketParser.connectionKey(srcIp, dstIp, srcPort, dstPort)

    /**
     * 本连接是否已对假 IP 计数表 acquire 过 (只在 Established 且映射存在时置位)。
     *
     * 必须有这个标志: `closeTcpConnection` 会在**大量**从未走到 Established 的路径上被调
     * (SOCKS 各失败分支、SYN 期关闭、陈旧清理), 若无条件递减, 一条握手失败的同域名连接
     * 就会把活跃连接的计数扣掉 → 归零 → 误删仍在使用的 DNS 映射 → 后续 CONNECT 拿
     * SOCKS 0x03 (HTTP/2 多路复用下载卡"连接中")。
     */
    @Volatile var fakeIpAcquired: Boolean = false

    /**
     * ④ 这条连接归属的应用 uid (**建立时就反查**, [AppUidResolver.NO_UID] = 未拿到)。
     *
     * 为什么必须建立时查: `getConnectionOwnerUid` 查的是**内核里这条 socket 的归属**, 而连接
     * 关闭那一刻应用常已把 socket 销毁 —— 真机实测"关闭时才查"的命中率只有 `7/105`, 大量
     * `存活 0s` 的短连接 (HTTP/2 预热、探测请求) 一个都查不到。SYN 到达时这条 socket 必然存在。
     *
     * 放在类体内 (而非构造参数) 以免影响 data class 的 equals/hashCode/copy 语义 (池化/`indexOf`
     * 定位靠 equals, 可变构造参数会让定位返回 -1 —— 同类历史坑见 `PooledSession.lastOpenStallAtMs`)。
     */
    @Volatile var appUid: Int = AppUidResolver.NO_UID

    /** 分类配额 (P1): 建立时按 uid 分类并占用一个分类名额; [categoryHeld] = 是否真的占到了。 */
    @Volatile var appCategory: AppCategory? = null

    @Volatile var categoryHeld: Boolean = false

    /**
     * SYN 到达时发起的归属反查句柄 (设计 §8.5.1)。
     *
     * 路由与应用统计**共用同一个**句柄: 路由等 [UidRequest.await] (50ms 有界), 统计用
     * [UidRequest.onComplete] 回写。放类体内 (非构造参数) 以免影响 equals/hashCode。
     */
    @Volatile var uidRequest: UidRequest? = null

    /**
     * 本连接选定的出口 (`default` = 主出口)。只在 SYN 决策一次, 之后不再重算 (设计 §6.1)。
     *
     * 仅用于日志/快照归因; 真正的插件实例在 [tunnelPlugin] (回程回调按它摘除)。
     */
    @Volatile var exitId: String = ExitId.DEFAULT

    /**
     * 是否已经做过"建连前快速失败重试" (设计 §9.5: **只重试一次**)。
     * 放类体内以免影响 data class 的 equals/hashCode。
     */
    @Volatile var exitRetried: Boolean = false

    /**
     * 本连接回程回调注册到**哪个插件** (多出口后不能再用机器级字段, C-2)。
     *
     * 旧实现是 `TcpStateMachine` 上的一个 `tunCallbackPlugin`, 每次建连都覆盖 ——
     * 一旦第二条连接走另一个出口, 第一条连接关闭时会去**新出口**上摘回调:
     * 旧出口的回调永久泄漏 (该端口的下一次复用会把回程写进已死的连接),
     * 新出口的回调被误删 (那条连接的回程全丢, 表现为"零回程"直到超时)。
     * 放类体内 (非构造参数) 以免影响 data class 的 equals/hashCode/copy 语义。
     */
    @Volatile var tunnelPlugin: TunnelPlugin? = null

    /**
     * 已发出的 SYN-ACK 序列号 (ISN)。-1 = 尚未发出。
     * SYN-ACK 重传必须复用同一个 ISN (RFC 793): 客户端因丢包重传 SYN 时, 收到不同 seq 的
     * SYN-ACK 会当作冲突包丢弃 → 双方僵持到超时, 表现为"连接挂着但永远无数据"。
     */
    @Volatile var synAckSeq: Long = -1L

    /**
     * SYN-ACK 是否**已真正写入 TUN**。与 [synAckSeq] 分开: 后者在组包时就发布
     * (SYN 重传分支靠 `synAckSeq >= 0` 判断"已建过, 必须复用原 ISN", 提前发布才不会
     * 出现两次组包用两个 ISN); 而回程闸门 (writeTcpPayloadToTun) 要的是"客户端已经能
     * 收到数据" —— 组包到写 TUN 之间有窗口, 期间直写的数据会落在 SYN-ACK 之前,
     * 客户端在 SYN_SENT 丢弃, 而 serverSeq 已推进 → 本栈不重传 → 永久洞。
     * 见 flushPendingReturn KDoc "必须在 buildSynAckPacket 写 TUN 之后调用"。
     */
    @Volatile var synAckWritten: Boolean = false

    /** 建连时间戳 (生命周期日志用)。 */
    @Volatile var createdAt: Long = System.currentTimeMillis()

    /** 已写入 TUN 的下行字节 (生命周期日志用: "上行有 N 字节但下行 0" = 请求没等到响应)。 */
    @Volatile var downstreamBytes: Long = 0

    /** 已写入 TUN 但被丢弃(零窗口/已关闭/组包失败)的下行字节。 */
    @Volatile var droppedDownstreamBytes: Long = 0

    /**
     * 通道未就绪(SOCKS 握手/SSH 通道建立中)时到达的上行数据。
     * 与回程 [pendingReturn] 对称: 丢弃会让客户端无限重传 (实测 TUN 收到 5MB 而隧道只送出 147KB),
     * 缓存后通道就绪时统一 flush 并补 ACK, 数据不丢、ACK 记账一致。
     */
    val pendingUpstreamLock = Any()
    val pendingUpstream = ArrayDeque<ByteArray>()
    var pendingUpstreamBytes: Long = 0

    /**
     * 上行写出口互斥 (P1-8)。[TcpStateMachine.flushPendingUpstream] (建连协程排空缓存)
     * 与 [TcpStateMachine.forwardToSocks] (packetLoop 直写) 是两条线程, 都会对
     * `socksChannel` 做非阻塞写 —— 不串行化就会把两段字节**交错**写进隧道, 而本栈没有
     * 重排也没有隧道级重传, 一次交错 = 这条连接永久错位。
     *
     * 只包住 `write` 本身: 队列操作走 [pendingUpstreamLock], TUN 写严禁进这把锁
     * (回程/ACK 走单写者队列, 队列满时会阻塞)。
     */
    val uplinkWriteLock = Any()

    /**
     * 回程序列锁: `serverSeq` 分配与 TUN 写必须原子, 否则关闭包 (FIN/RST) 可能抢在
     * 已分配更早序号的数据段前面写出去 —— 客户端先看到 FIN 再收到数据。
     * 只允许 "downlinkLock → (无其它连接锁)" 的顺序, 不要反向嵌套。
     */
    val downlinkLock = Any()

    /**
     * 是否有路径正在排空 [pendingUpstream] (只在 [pendingUpstreamLock] 内读写)。
     *
     * 光看 [pendingUpstreamBytes] 不够: 队首是在**取出的同一临界区**里减计数的, 从"取出"
     * 到"写完"之间计数已经是 0 —— 这条缝隙里新数据若被放行, 就会抢在正在写的那块之前
     * 进入隧道 (字节序错乱)。所以排空期间必须整体置位, 新数据一律让路 (等待重传)。
     */
    var uplinkFlushing: Boolean = false

    /**
     * SYN-ACK 尚未发出时到达的回程数据 (服务端 banner 最典型): 排队等通道就绪后按序下发。
     *
     * [pendingReturn] 非线程安全, 一律只在 [pendingReturnLock] 内访问。
     * [pendingReturnFlushing] 标记 flush 正在排空队列: 中继线程据此把新到的数据**入队**
     * 而不是直接写 TUN —— 否则 flusher 手里那块更旧的数据会被后到的新数据抢在前面发出
     * (乱序)。本假 TCP 栈没有乱序缓存也没有重传, 一个洞 = 该连接永久卡死。
     * 只能在锁内置 false (队列空的那一次), 保证"发完最后一块"先于"允许直接写"发生。
     */
    val pendingReturnLock = Any()
    val pendingReturn = ArrayDeque<ByteArray>()
    var pendingReturnBytes: Long = 0
    var pendingReturnFlushing: Boolean = false

    /** 回程流控: 客户端确认位 (u32), 由 packetLoop 在每个 ACK 段更新。 */
    @Volatile var clientAck: Long = 0

    /**
     * 客户端已发 FIN (该序号已被 FIN 占用)。此后本端**每一个** ACK / 关闭包的 ack 号
     * 都必须再 +1 才能覆盖它 —— 否则客户端收不到对 FIN 的确认, 停在 FIN_WAIT_1 按
     * RTO 指数退避反复重传 FIN, 而重传段到达时条目早已被删 → 每帧都进孤儿桶且恒 0B。
     */
    @Volatile var clientFinSeen: Boolean = false

    /** 回程流控: 客户端通告窗口原值 (u16, 未缩放), 每包更新。默认放开 (解析失败时不劣于旧行为)。 */
    @Volatile var clientWindowRaw: Int = 65535

    /** 客户端 SYN 声明的 Window Scale shift (已 clamp 0..14); null = 未提供 (未协商缩放)。 */
    @Volatile var clientWscaleOffered: Int? = null

    /**
     * 窗口闸门的等待/唤醒监视器; 谓词与 wait 必须同持此锁, TUN 写入严禁在锁内 (见 awaitFlowCapacity)。
     * 必须保留 `java.lang.Object`: wait/notifyAll 是 monitor 方法, `kotlin.Any` 没有。
     */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    val flowLock = java.lang.Object()

    enum class TcpState {
        SynSent,
        Established,
        Closed,
    }
}
