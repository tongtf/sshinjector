package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * TUN 单写者: 把"谁产生了包"和"谁写 TUN"解耦。
 *
 * 旧实现是 `@Synchronized fun writeToTun(data)` —— packetLoop 的 ACK、DNS 投递协程、每条 SSH 回程
 * 线程抢同一把 monitor, TUN 一慢就**跨连接**排队 (head-of-line), 被拖慢的是与那条连接无关的所有人。
 *
 * 这里改成: 调用方只入队 ([write] 满了丢、[writeBlocking] 满了等), 一个守护线程按 FIFO 真写。于是
 * - **顺序由结构保证** (同一时刻只有一个线程在写), 不再依赖调用方之间的互斥协议;
 * - packetLoop 写控制包**永不阻塞**;
 * - 回程数据只阻塞它自己所在的那条连接线程 (本来就是每连接独占一条), 不波及其它连接。
 *
 * **注意**: 本类**不声称** `OutputStream.write(byte[])` 的整包原子性已被证明 —— 那需要真机/驱动
 * 实测 (见 `AGENTS.md` 的 T-20 遗留项)。它只保证"同一时刻只有一个线程在写"这件事不再需要
 * 调用方配合, 因此不再需要一把跨所有调用方的锁。
 *
 * 生命周期: `connect` 时 [attach] 输出流, `disconnect` 时 [close] (先排空再退出)。关闭后不可复用,
 * 必须新建实例。
 *
 * @param capacity 队列容量 (条目数; 单包控制包/关闭包算 1, 回程批量条目算 1)。满时控制包被丢并计数,
 *   数据包阻塞等待 —— 有界, 不会无限堆积。
 * @param joinTimeoutMs [close] 等待写线程退出的上限 (写线程可能正卡在 TUN 写上)。
 * @param settleTimeoutMs 数据写入等待"写线程给出结果"的复查间隔, 也是**有界放弃的总预算**: 到点后
 *   若 [close] 已开始且条目仍能被摘下 (从未被取走), 就自我结算为失败; 若条目已被写线程取走
 *   (摘不下) 且超过本预算仍未结算, 等待者放弃等待并计一次失败, 而不是永久等待 (见 [awaitSettled])。
 * @param onWritten 成功写入回调 (字节数) —— 计数必须在这里做, 保证"只有真写出去才算"。
 * @param onWriteFailed 写入失败回调 (null = 尚未挂载输出流; 否则为写入抛出的异常)。
 * @param onControlDropped 控制包因队列满被丢弃回调 (字节数)。
 * @param sessionTag 本写出口所属会话的 DNS 代际 (不可变, 由 `startTunWriter` 创建时从
 *   `dnsSessionGeneration` 取样)。带标签的写入 ([writeBlockingTagged]) 只在标签完全
 *   相等时入队 —— 检查对象就是写入对象本身, 因此不需要任何锁, 旧会话的应答在结构上不可能
 *   进入新会话的出口。null = 不参与代际校验 (非会话用途/测试), 带标签写入一律 fail-closed。
 */
class TunWriter(
    private val capacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val joinTimeoutMs: Long = DEFAULT_JOIN_TIMEOUT_MS,
    private val queueWaitTimeoutMs: Long = DEFAULT_QUEUE_WAIT_TIMEOUT_MS,
    private val settleTimeoutMs: Long = DEFAULT_SETTLE_TIMEOUT_MS,
    private val onWritten: (Int) -> Unit = {},
    private val onWriteFailed: (Throwable?) -> Unit = {},
    private val onControlDropped: (Int) -> Unit = {},
    private val sessionTag: Long? = null,
) : TunSink,
    AutoCloseable {
    /**
     * 队列元素: 单包 (控制包/关闭包) 或一批回程数据。
     * 单包路径不建 List —— packetLoop 的 ACK 是逐包热路径, 多一次分配就是多一次 GC 压力。
     */
    private class Pending(
        val data: ByteArray?,
        val batch: List<ByteArray>? = null,
        val done: CountDownLatch? = null,
    ) {
        @Volatile var written: Boolean = false

        /**
         * 结算所有权 (只有带等待者的条目才分配): 恰好一个参与者报告本条目的结果。
         *
         * 正常路径的所有者由队列的原子操作决定, 不需要额外协商:
         * - 被写线程 `poll` 取走的条目归写线程 ([writeOne] 的收尾);
         * - 仍在队列里的条目归 [failRemaining] 的 `poll` 或 [awaitSettled] 的 `queue.remove`
         *   (两者原子互斥, 只有一方拿得到)。
         *
         * 唯一的例外是有界放弃 ([abandonWait]): 写线程已取走条目、出口已关闭且超过
         * [settleTimeoutMs] 仍未结算时, 等待者抢占结算权并计一次失败。写线程之后才醒来时,
         * 它的完成不再重复报告 —— 宁可少报, 不可双报。
         */
        val settled: AtomicBoolean? = done?.let { AtomicBoolean(false) }

        /** 抢占结算权; true = 本次调用负责报告结果 (无等待者的控制包恒为 true, 保持旧行为)。 */
        fun claimSettlement(): Boolean = settled?.compareAndSet(false, true) ?: true
    }

    private val queue = ArrayBlockingQueue<Pending>(capacity)

    /** false = 不再接收新写入 (close 已开始)。写线程据此判断"排空后即可退出"。 */
    private val accepting = AtomicBoolean(true)

    /**
     * "接受新写入"与"开始关闭"的线性化点。
     *
     * [write] 的 `accepting` 检查与 `queue.offer` 必须在同一临界区, 而 [close] 占位的
     * `compareAndSet` 也在这把锁内, 于是只有两种顺序:
     * - offer 先 → 条目已在队列里, 写线程的排空 (队列非空就不会退出) 或 [failRemaining] 必然覆盖它;
     * - CAS 先 → [write] 看到 false 直接拒绝, 条目根本不会入队。
     *
     * 分开做 (检查、offer 各一步) 会留下一个窗口: 检查时还在接收, offer 时写线程已排空退出且
     * [failRemaining] 已跑完 → 这条控制包永远没人处理, 而 [write] 返回 true 会让 `writeSynAck`
     * 发布 `synAckWritten` → 回程闸门放行 → 客户端在 SYN_SENT 丢弃 = 永久洞。
     *
     * 锁序: 持本锁后只取队列内部锁 (offer), 绝不反向 —— 写线程与 [failRemaining] 只碰队列,
     * 不再来拿本锁, 所以不存在锁序倒置。锁内也只做非阻塞操作。
     */
    private val acceptLock = Any()

    /** attach 只能成功一次: 出口一旦挂上流就不允许被重定向到别的会话的流。 */
    private val attached = AtomicBoolean(false)

    /**
     * 带标签写入因代际不符被拒绝的次数。
     *
     * **生产上必须恒为 0**: 非 0 = `DnsResponse.generation` 没有正确标识来源会话 (P1 被违反)
     * 或 `startTunWriter` 取样标签晚于代际发布 (O1 被破坏)。只作诊断, 不参与任何决策。
     */
    private val tagRejected = AtomicLong(0)

    /**
     * 第一次有界 join 超时**或被中断**而写线程仍存活 (卡在 TUN 写上) 的次数。诊断用, 正常会话恒为 0;
     * 每次 [close] 最多计一次 (第二次 join 不重复计)。按写出口实例计数 (会话级), 与 [tagRejected] 同口径。
     */
    private val stuckJoins = AtomicLong(0)

    /**
     * [awaitSettled] 有界放弃的累计次数 (诊断用, 正常会话恒为 0)。
     *
     * 与 [stuckJoins] 是两个观测点: 后者是 [close] 等待写线程退出的 join 超时, 本项是
     * **等待写入结果**的线程在出口关闭后超过预算仍未拿到结果而放弃。按写出口实例计数 (会话级)。
     */
    private val abandonedSettles = AtomicLong(0)

    /** 有界放弃预算: 一个 [settleTimeoutMs], 只在出口已关闭且条目已被写线程取走后起算。 */
    private val settleAbandonBudgetNanos = TimeUnit.MILLISECONDS.toNanos(settleTimeoutMs)

    @Volatile private var stream: OutputStream? = null

    private val writer =
        Thread(::drainLoop, THREAD_NAME).apply {
            isDaemon = true
            // 略高于普通线程: 它是所有回程数据的公共出口, 排队越短整体延迟越低
            priority = Thread.NORM_PRIORITY + 1
        }

    init {
        writer.start()
    }

    /**
     * 挂上本次会话的 TUN 输出流。必须在 [close] 之前调用; 未挂载时的写入按失败结算。
     *
     * 只允许挂载一次: 写出口的身份 (`sessionTag`) 与它写的流是一对不可变的绑定, 允许重挂
     * 就等于允许把旧会话的出口重定向到新会话的流, 代际标签也就失去意义。
     */
    fun attach(stream: OutputStream) {
        check(attached.compareAndSet(false, true)) {
            "TUN 写出口只能挂载一次 (出口不可重定向)"
        }
        this.stream = stream
    }

    /**
     * 当前队列深度 (包数), 诊断用。
     * 贴近 [capacity] = 持续背压; **长期大于 0 且不下降** = 写线程卡在 TUN 写上 (回程数据正在堆积)。
     */
    fun depth(): Int = queue.size

    /**
     * 测试钩子: 写线程是否仍存活。
     *
     * `close()` 的语义是"排空 + 退出写线程", 但 `join(joinTimeoutMs)` 超时后线程可能仍在跑
     * (卡在 TUN 写上) —— 没有这个查询, 单测只能靠"close 没抛异常"来假装验证了退出。
     * 只读, 不影响任何行为。
     */
    internal fun isWriterThreadAliveForTest(): Boolean = writer.isAlive

    /** 测试钩子: 本出口绑定的会话标签 (null = 不参与代际校验)。 */
    internal fun sessionTagForTest(): Long? = sessionTag

    /**
     * 因代际不符被拒绝的带标签写入累计次数 (生产上必须恒为 0)。
     *
     * **按写出口实例计数 (会话级)**: 每个 `startTunWriter` 新建一个 [TunWriter], 计数从 0 开始;
     * 换出口时旧实例连同它的累计值一起丢弃, 新出口重新从 0 计。数据面快照读的是**当前**出口,
     * 所以断开重连后自然归零 —— 与进程级、跨会话累计的日志丢弃/审计环计数口径不同。
     * 只作诊断, 不参与任何决策。
     */
    fun tagRejectedCount(): Long = tagRejected.get()

    /** 测试钩子: [tagRejectedCount] 的内部别名 (旧调用点保留)。 */
    internal fun tagRejectedForTest(): Long = tagRejectedCount()

    /** 测试钩子: [close] 因写线程卡住而 join 超时的次数 (正常会话恒为 0)。 */
    internal fun stuckJoinCountForTest(): Long = stuckJoins.get()

    /** 测试钩子: [awaitSettled] 有界放弃的累计次数 (正常会话恒为 0)。 */
    internal fun abandonedSettleCountForTest(): Long = abandonedSettles.get()

    /** 测试钩子: 是否仍在接收新写入 (false = [close] 已开始)。只读, 不影响任何行为。 */
    internal fun isAcceptingForTest(): Boolean = accepting.get()

    /**
     * 测试钩子: 在 [enqueue] 通过 `accepting` 检查之后、真正 `offer` 之前执行 (生产恒为 null)。
     *
     * 存在的理由只有一个: 复现"通过检查时还在接收, 但等 `offer` 成功时 [close] 已经跑完整条收尾链
     * (写线程排空退出 + [failRemaining])"这个竞态 —— 那条数据此后再没人处理, 无超时等待就会把
     * 回程线程永久搁浅 (见 [awaitSettled])。没有这个钩子, 单测只能靠 sleep 赌时序。
     */
    @Volatile internal var onBeforeOfferForTest: (() -> Unit)? = null

    override fun write(data: ByteArray): Boolean {
        // 关闭后的写入不计数: 会话已结束, 这不是数据面故障 (计进去会污染快照/健康窗口)。
        // 检查与 offer 在同一临界区 (见 acceptLock): 接受与否必须和 close 的占位一次性决定,
        // 否则可能出现"接受了却再没人处理"的控制包。
        synchronized(acceptLock) {
            if (!accepting.get()) return false
            if (queue.offer(Pending(data))) return true
        }
        onControlDropped(data.size)
        Log.w(TAG, "TUN 写队列已满, 丢弃控制包 ${data.size}B (客户端会重传, 不影响数据面)")
        return false
    }

    override fun writeBlocking(data: ByteArray): Boolean {
        if (!accepting.get()) return false
        val pending = Pending(data, done = CountDownLatch(1))
        if (!enqueue(pending, data.size)) return false
        // 入队成功不等于"有人接管": 与 close() 的竞态下这条可能再也没人处理, 因此必须带自结算
        // 的等待 (见 awaitSettled), 不能裸 await()。
        return awaitSettled(pending)
    }

    /**
     * 带会话代际的阻塞写 (DNS 应答专用): 只有 [tag] 等于本出口创建时绑定的 [sessionTag] 才入队。
     *
     * 标签不符时**不入队**、立即返回 false, 只累计 [tagRejected] 并节流记一条 WARNING:
     * 这不是数据面故障, 不调 [onWriteFailed] (否则会把 TUN 分段健康拉降级)。标签相符时
     * 完全走 [writeBlocking] 的既有语义 (队列满有界等待 10s, close 时自我结算)。
     *
     * 为什么不比对"当前全局代际" (选项 A): 那样检查的是可变量、写入的却是另一个可被换掉的对象,
     * check-then-act 在两者都可能变化时不成立。这里检查的就是写入对象自身的不可变身份。
     */
    fun writeBlockingTagged(
        data: ByteArray,
        tag: Long,
    ): Boolean {
        val ownTag = sessionTag
        if (ownTag == null || tag != ownTag) {
            val rejected = tagRejected.incrementAndGet()
            VpnController.appLogThrottled(
                "DNS 应答代际不符, 已丢弃 · 应答代际 $tag / 出口代际 ${ownTag ?: "未绑定"} (累计 $rejected)",
                level = LogLevel.WARNING,
                throttleKey = "DNS 应答代际不符",
            )
            return false
        }
        return writeBlocking(data)
    }

    override fun writeBlockingBatch(packets: List<ByteArray>): Boolean {
        if (packets.isEmpty()) return true
        // 单包批次的退化路径: 别为 1 个包多套一层 List (flush 尾部常见)
        if (packets.size == 1) return writeBlocking(packets[0])
        if (!accepting.get()) return false
        val bytes = packets.sumOf { it.size }
        val pending = Pending(null, packets, CountDownLatch(1))
        if (!enqueue(pending, bytes)) return false
        return awaitSettled(pending)
    }

    /**
     * 有界等待入队。队列长时间腾不出空间 = 数据面已故障 (写线程卡死或 TUN 完全不消费):
     * 既不能无限等 (回程线程搁浅), 也不能丢 (回程丢了是永久洞), 只能计一次失败返回 false
     * —— 这是唯一可观测且不破坏数据的选择。
     */
    private fun enqueue(
        pending: Pending,
        size: Int,
    ): Boolean {
        val deadline = System.currentTimeMillis() + queueWaitTimeoutMs
        while (accepting.get()) {
            // 测试钩子 (生产为 null): 让本线程停在这里, 由测试去触发 close() 收尾
            onBeforeOfferForTest?.invoke()
            try {
                if (queue.offer(pending, POLL_MS, TimeUnit.MILLISECONDS)) return true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            if (System.currentTimeMillis() > deadline) {
                onWriteFailed(null)
                Log.e(TAG, "TUN 写队列 ${queueWaitTimeoutMs}ms 未腾出空间, 回程数据写入失败 (${size}B)")
                return false
            }
        }
        return false // 会话已关闭: 静默返回 (不是数据面故障, 不计数)
    }

    /**
     * 等写线程给出结果, **带自结算与有界放弃**。
     *
     * 竞态: [enqueue] 通过 `accepting` 检查之后、`offer` 成功之前, [close] 可能已经跑完整条收尾链
     * (写线程把队列排空后退出 + [failRemaining] 排空)。此时这一条**再也没人处理**, 裸 `await()`
     * 会把回程线程永久搁浅 (SshIoDispatcher 上限耗尽后新连接全拒)。
     *
     * 结算所有权 (见 [Pending.settled]):
     * - 仍在队列里的条目 (从未被取走) 由等待者 `queue.remove` 摘下后自我结算为失败;
     * - 被写线程 `poll` 取走的条目归写线程, 等待者**绝不**再尝试摘除 (摘不下来; 强行结算就是双结算),
     *   只等它的 `countDown` ([writeOne] 的 finally);
     * - 出口已关闭且写线程从首次被观察到"持有条目却不结算"起又过了 [settleTimeoutMs] (卡在内核写里,
     *   close 关流也可能解不了阻塞) 时, 等待者放弃等待、计一次失败并返回 false。这是最后手段:
     *   正常结算由闩锁立即唤醒, 永远走不到这里。
     *
     * 出口仍健康 (`accepting && writer.isAlive`) 时**绝不**放弃: 慢写只是 TUN 背压, 判失败就是丢
     * 回程数据。每 [settleTimeoutMs] 复查一次, 不忙等。
     */
    private fun awaitSettled(pending: Pending): Boolean {
        val done = pending.done ?: return pending.written
        // 快路径: 入队完成后写线程已经不在 (close 的排空早于这次 offer) → 立刻结算, 不必等满复查间隔
        if (!accepting.get() && !writer.isAlive && queue.remove(pending)) return settleAsFailed(pending)
        var ownedSinceNanos: Long? = null
        while (true) {
            try {
                if (done.await(settleTimeoutMs, TimeUnit.MILLISECONDS)) return pending.written
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                // 被中断: 能摘下来说明确实没被写过, 按失败结算; 摘不下来说明已被接管, 用它的结果
                return if (queue.remove(pending)) settleAsFailed(pending) else pending.written
            }
            if (accepting.get() && writer.isAlive) continue
            if (queue.remove(pending)) return settleAsFailed(pending)
            // 摘不下来 = 写线程已取走。出口已关闭且超过一个预算仍未结算 (写线程可能永久卡在内核写里,
            // close 关流也不保证解阻塞) → 放弃等待, 不再无限循环。
            val now = System.nanoTime()
            val since = ownedSinceNanos
            if (since == null) {
                ownedSinceNanos = now
            } else if (now - since >= settleAbandonBudgetNanos) {
                return abandonWait(pending)
            }
        }
    }

    /** 把"入队后再没人处理"的条目按失败结算 (不静默: 必须计数, 否则现场看到的就是数据凭空消失)。 */
    private fun settleAsFailed(pending: Pending): Boolean {
        if (!pending.claimSettlement()) return pending.written
        pending.written = false
        onWriteFailed(null)
        val items = if (pending.data != null) 1 else pending.batch?.size ?: 0
        Log.e(TAG, "TUN 写入无人结算 (会话已关闭), 回程数据按失败处理 ($items 项)")
        return false
    }

    /**
     * 有界放弃: 条目已被写线程取走、出口已关闭, 且超过 [settleTimeoutMs] 仍未结算。
     *
     * 最后手段, 只在写线程可能永久卡在内核写里时触发。放弃只结算**这次等待**, 不改变写线程对
     * 条目的所有权: 不再尝试 `queue.remove` (条目本来就不在队列里), 也不 `countDown` 它的闩锁。
     */
    private fun abandonWait(pending: Pending): Boolean {
        if (pending.written) return true
        if (!pending.claimSettlement()) return pending.written
        abandonedSettles.incrementAndGet()
        onWriteFailed(null)
        Log.e(TAG, "TUN 写入等待超过 ${settleTimeoutMs}ms 仍未结算 (写线程疑似永久卡在 TUN 写), 放弃等待并按失败处理")
        return false
    }

    /**
     * 停止接收 + 排空 + 退出写线程。幂等。
     *
     * 排空语义: 写线程只有在"队列已空 **且** 不再接收"时才退出, 因此 close 之前入队的数据
     * (包括与 close 竞争的那几包) 一定会被写出或按失败结算 —— 不会静默滞留。
     *
     * 写线程卡在 TUN 写上时, 只 [failRemaining] 只能释放等待者, 线程本身仍持着流与队列
     * (醒来后还会继续写)。所以第一次有界 join 超时**或被中断**后, 只要写线程仍存活, 就由
     * close 调用方关闭已挂载的输出流让阻塞的 write 抛错返回, 再做第二次有界 join;
     * 仍退不出才按失败结算残留数据。被中断时中断位在返回前恢复, 总等待不超过两次 [joinTimeoutMs]。
     */
    override fun close() {
        // 占位与 write 的"检查 + offer"互斥 (见 acceptLock): CAS 一旦成功, 之后不可能再有条目被接受;
        // CAS 之前被接受的条目则一定已在队列里, 后续排空/结算必然覆盖它。并发 close 的输家直接返回。
        synchronized(acceptLock) {
            if (!accepting.compareAndSet(true, false)) return
        }
        if (joinTimedOut()) {
            // 只记一次: 计的是"没等到写线程退出"这个事件, 不是队列条目, 第二次 join 不重复计。
            stuckJoins.incrementAndGet()
            Log.w(TAG, "tun-writer 未在 ${joinTimeoutMs}ms 内退出 (TUN 写疑似卡住); 关闭输出流解阻塞")
            closeAttachedStream()
            joinAfterStuckClose()
        }
        // 无论写线程是否退出, 队列里残留的等待者一律释放 (写线程卡在 TUN 写时这是唯一出路,
        // 否则回程线程会一起搁浅)
        failRemaining()
        if (writer.isAlive) {
            Log.w(TAG, "tun-writer 关闭输出流后仍未退出; 剩余数据按失败结算")
        }
        stream = null
    }

    /**
     * 有界等待写线程退出。
     *
     * 不吞中断: 被中断时恢复中断位 (与旧行为一致), 但**仍如实返回写线程是否存活**。旧实现
     * 中断后返回 false, 于是 [close] 跳过"关流 + 二次 join", 把卡在 TUN 写上的线程连同输出流
     * 一起留在原地 (调用方若不再关流, 写线程就永久滞留)。是否继续收尾由 [close] 决定。
     *
     * @return true = 等待结束 (正常返回或超时) 后写线程仍存活。
     */
    private fun joinTimedOut(): Boolean {
        try {
            writer.join(joinTimeoutMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return writer.isAlive
    }

    /**
     * 关流之后的第二次有界 join。
     *
     * 走到这里时调用者通常带着已恢复的中断位 (第一次 join 被中断过), 而 `Thread.join` 底层是
     * `Object.wait` —— 一见中断位就立刻抛异常, 直接 join 等于没等。于是先摘掉标志、等完再恢复:
     * 这次等待仍有界 ([joinTimeoutMs]), 但真的会等。
     */
    private fun joinAfterStuckClose() {
        var interrupted = Thread.interrupted()
        try {
            writer.join(joinTimeoutMs)
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /**
     * 关闭已挂载的输出流 (解阻塞卡住的写), 并先摘掉引用使后续条目直接按失败结算。
     *
     * 只关本出口自己的引用: 流的所有者 (`VpnController.outputStream`) 随后仍会关它一次,
     * `FileOutputStream.close` 幂等。
     */
    private fun closeAttachedStream() {
        val out = stream ?: return
        stream = null
        try {
            out.close()
        } catch (e: InterruptedException) {
            // 关流也可能被中断 (自定义流): 吞掉中断位会让调用者永远看不到它, 与 join 同口径恢复。
            Thread.currentThread().interrupt()
            Log.w(TAG, "关闭 TUN 输出流被中断: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "关闭 TUN 输出流失败: ${e::class.simpleName}: ${e.message}")
        }
    }

    private fun drainLoop() {
        while (true) {
            val item =
                try {
                    queue.poll(POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    accepting.set(false)
                    failRemaining()
                    return
                }
            if (item == null) {
                // 队列空 + 不再接收 → 退出。反过来说, close 之前入队的包一定被处理过。
                if (!accepting.get()) return
                continue
            }
            try {
                writeOne(item)
            } catch (t: Throwable) {
                // 回调 (计数/日志) 抛异常也绝不能让写线程死掉 —— 死了就是所有回程数据永久堆积
                item.written = false
                item.done?.countDown()
                Log.e(TAG, "tun-writer 处理异常: ${t::class.simpleName}: ${t.message}", t)
            }
        }
    }

    private fun writeOne(item: Pending) {
        val single = item.data
        // 记录已真正写进流的前缀长度: 批量中途失败时, 前面的包已经在 TUN 上,
        // 不计数会让"下行字节/包数"低于实际 (逐包口径是旧行为)。
        var writtenItems = 0
        var success = false
        try {
            val out = stream
            if (out == null) {
                if (item.claimSettlement()) onWriteFailed(null)
                return
            }
            if (single != null) {
                out.write(single)
                writtenItems = 1
            } else {
                // 批量: 顺序写; 回调移到 try 外, 避免计数回调抛异常把已写成功的包判成失败
                for (packet in item.batch.orEmpty()) {
                    out.write(packet)
                    writtenItems++
                }
            }
            item.written = true
            success = true
        } catch (e: Exception) {
            item.written = false
            // 先把已写出的前缀计入成功, 再报失败 —— 两者互斥, 不会重复计数。
            // 结算权可能已被有界放弃的等待者拿走: 此时不再重复报告。
            if (item.claimSettlement()) {
                countWrittenPrefix(item, writtenItems)
                onWriteFailed(e)
            }
            Log.e(TAG, "TUN 写入失败: ${e::class.simpleName}: ${e.message}", e)
        } finally {
            item.done?.countDown()
        }
        if (success && item.claimSettlement()) {
            // 数据已在 TUN 上: 回调 (计数/日志) 抛异常只能记 logcat, 不能二次触发失败
            countWrittenPrefix(item, if (single != null) 1 else item.batch.orEmpty().size)
        }
    }

    /** 对已成功写出的前 [count] 个条目逐项回调 (单包路径也走这里, 便于统一口径)。 */
    private fun countWrittenPrefix(
        item: Pending,
        count: Int,
    ) {
        if (count <= 0) return
        val single = item.data
        if (single != null) {
            safeOnWritten(single.size)
            return
        }
        val batch = item.batch.orEmpty()
        for (i in 0 until minOf(count, batch.size)) safeOnWritten(batch[i].size)
    }

    private fun safeOnWritten(size: Int) {
        try {
            onWritten(size)
        } catch (e: Exception) {
            Log.e(TAG, "TUN 写入回调异常: ${e::class.simpleName}: ${e.message}", e)
        }
    }

    /** 释放所有仍在队列里的等待者 (只在写线程卡死时调用)。 */
    private fun failRemaining() {
        while (true) {
            val item = queue.poll() ?: return
            item.written = false
            item.done?.countDown()
            if (item.claimSettlement()) onWriteFailed(null)
        }
    }

    companion object {
        private const val TAG = "TunWriter"
        private const val THREAD_NAME = "tun-writer"

        /** 队列容量 (条目数)。单包是控制包/关闭包; 回程批量条目 ≤64 段 (≈93KB)。 */
        private const val DEFAULT_QUEUE_CAPACITY = 256

        /** close 等待写线程退出的上限。 */
        private const val DEFAULT_JOIN_TIMEOUT_MS = 2000L

        /** 数据写入等待"队列腾出空间"的上限 (超过即判数据面故障)。 */
        private const val DEFAULT_QUEUE_WAIT_TIMEOUT_MS = 10_000L

        /**
         * 数据写入等待"写线程给出结果"的复查间隔。
         *
         * 正常路径由写线程的 countDown 立即唤醒, 只有"入队后无人接管"的竞态才会真等满这个值;
         * 取值要远大于 TUN 单次写的正常耗时, 避免把健康但慢的写入误判失败。
         */
        private const val DEFAULT_SETTLE_TIMEOUT_MS = 30_000L

        /** 写线程空闲轮询间隔 (也是"队列空 + 已关闭"的退出检查粒度)。 */
        private const val POLL_MS = 100L
    }
}
