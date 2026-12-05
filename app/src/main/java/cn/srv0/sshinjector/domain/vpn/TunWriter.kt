package cn.srv0.sshinjector.domain.vpn

import android.util.Log
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
 * @param settleTimeoutMs 数据写入等待"写线程给出结果"的复查间隔 —— 到点后若 [close] 已开始且条目
 *   仍能被摘下 (从未被取走), 就自我结算为失败, 而不是永久等待 (见 [awaitSettled])。
 * @param onWritten 成功写入回调 (字节数) —— 计数必须在这里做, 保证"只有真写出去才算"。
 * @param onWriteFailed 写入失败回调 (null = 尚未挂载输出流; 否则为写入抛出的异常)。
 * @param onControlDropped 控制包因队列满被丢弃回调 (字节数)。
 */
class TunWriter(
    private val capacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val joinTimeoutMs: Long = DEFAULT_JOIN_TIMEOUT_MS,
    private val queueWaitTimeoutMs: Long = DEFAULT_QUEUE_WAIT_TIMEOUT_MS,
    private val settleTimeoutMs: Long = DEFAULT_SETTLE_TIMEOUT_MS,
    private val onWritten: (Int) -> Unit = {},
    private val onWriteFailed: (Throwable?) -> Unit = {},
    private val onControlDropped: (Int) -> Unit = {},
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
    }

    private val queue = ArrayBlockingQueue<Pending>(capacity)

    /** false = 不再接收新写入 (close 已开始)。写线程据此判断"排空后即可退出"。 */
    private val accepting = AtomicBoolean(true)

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

    /** 挂上本次会话的 TUN 输出流。必须在 [close] 之前调用; 未挂载时的写入按失败结算。 */
    fun attach(stream: OutputStream) {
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

    /**
     * 测试钩子: 在 [enqueue] 通过 `accepting` 检查之后、真正 `offer` 之前执行 (生产恒为 null)。
     *
     * 存在的理由只有一个: 复现"通过检查时还在接收, 但等 `offer` 成功时 [close] 已经跑完整条收尾链
     * (写线程排空退出 + [failRemaining])"这个竞态 —— 那条数据此后再没人处理, 无超时等待就会把
     * 回程线程永久搁浅 (见 [awaitSettled])。没有这个钩子, 单测只能靠 sleep 赌时序。
     */
    @Volatile internal var onBeforeOfferForTest: (() -> Unit)? = null

    override fun write(data: ByteArray): Boolean {
        // 关闭后的写入不计数: 会话已结束, 这不是数据面故障 (计进去会污染快照/健康窗口)
        if (!accepting.get()) return false
        val queued = queue.offer(Pending(data))
        if (!queued) {
            onControlDropped(data.size)
            Log.w(TAG, "TUN 写队列已满, 丢弃控制包 ${data.size}B (客户端会重传, 不影响数据面)")
        }
        return queued
    }

    override fun writeBlocking(data: ByteArray): Boolean {
        if (!accepting.get()) return false
        val pending = Pending(data, done = CountDownLatch(1))
        if (!enqueue(pending, data.size)) return false
        // 入队成功不等于"有人接管": 与 close() 的竞态下这条可能再也没人处理, 因此必须带自结算
        // 的等待 (见 awaitSettled), 不能裸 await()。
        return awaitSettled(pending)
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
     * 等写线程给出结果, **带自结算**。
     *
     * 竞态: [enqueue] 通过 `accepting` 检查之后、`offer` 成功之前, [close] 可能已经跑完整条收尾链
     * (写线程把队列排空后退出 + [failRemaining] 排空)。此时这一条**再也没人处理**, 裸 `await()`
     * 会把回程线程永久搁浅 (SshIoDispatcher 上限耗尽后新连接全拒)。
     *
     * 所以每 [settleTimeoutMs] 复查一次:
     * - 仍在接收且写线程还活着 → 只是写线程慢 (TUN 背压), **继续等**, 绝不把健康的写入判失败
     *   (判失败 = 丢回程数据);
     * - 已不再接收 (close 已开始) 或写线程已退出, 且 [queue.remove] 能摘下它 (摘下 = 从未被取走)
     *   → 按失败结算返回 false;
     * - 摘不下来 = 写线程 / failRemaining 已接管, 它必定 `countDown` (writeOne 的 finally), 继续等即可。
     */
    private fun awaitSettled(pending: Pending): Boolean {
        val done = pending.done ?: return pending.written
        // 快路径: 入队完成后写线程已经不在 (close 的排空早于这次 offer) → 立刻结算, 不必等满复查间隔
        if (!accepting.get() && !writer.isAlive && queue.remove(pending)) return settleAsFailed(pending)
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
            // remove 失败 = 已被接管, 继续等它的 countDown
        }
    }

    /** 把"入队后再没人处理"的条目按失败结算 (不静默: 必须计数, 否则现场看到的就是数据凭空消失)。 */
    private fun settleAsFailed(pending: Pending): Boolean {
        pending.written = false
        onWriteFailed(null)
        val items = if (pending.data != null) 1 else pending.batch?.size ?: 0
        Log.e(TAG, "TUN 写入无人结算 (会话已关闭), 回程数据按失败处理 ($items 项)")
        return false
    }

    /**
     * 停止接收 + 排空 + 退出写线程。幂等。
     *
     * 排空语义: 写线程只有在"队列已空 **且** 不再接收"时才退出, 因此 close 之前入队的数据
     * (包括与 close 竞争的那几包) 一定会被写出或按失败结算 —— 不会静默滞留。
     */
    override fun close() {
        if (!accepting.compareAndSet(true, false)) return
        try {
            writer.join(joinTimeoutMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        // 无论写线程是否退出, 队列里残留的等待者一律释放 (写线程卡在 TUN 写时这是唯一出路,
        // 否则回程线程会一起搁浅)
        failRemaining()
        if (writer.isAlive) {
            Log.w(TAG, "tun-writer 未在 ${joinTimeoutMs}ms 内退出 (TUN 写疑似卡住); 剩余数据按失败结算")
        }
        stream = null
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
                onWriteFailed(null)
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
            // 先把已写出的前缀计入成功, 再报失败 —— 两者互斥, 不会重复计数
            countWrittenPrefix(item, writtenItems)
            onWriteFailed(e)
            Log.e(TAG, "TUN 写入失败: ${e::class.simpleName}: ${e.message}", e)
        } finally {
            item.done?.countDown()
        }
        if (success) {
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
            onWriteFailed(null)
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
