package cn.srv0.sshinjector.testing

import cn.srv0.sshinjector.domain.vpn.TunSink
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [TunSink] 的可编程替身: 按写入顺序捕获包, 可切换成功/失败, 可堵住阻塞写。
 *
 * 与 `domain/vpn/TunSink.kt` 里的 `tunSinkOf { }` 互补: 那个适配器只把包转给 lambda
 * (既有测试一行替换用), 这里额外提供**可观测的计数与失败/阻塞开关**, 供
 * "写失败不计下行"、"队列满丢控制包"、"锁外关闭"、"批量部分成功" 这类断言使用。
 *
 * 两类写入语义保持生产接口的区分:
 * - [write] (控制包) 失败只计入 [dropped], 调用方继续跑; [failWritesWhen] 可只让
 *   命中的包失败 (模拟队列满丢某个控制包), 失败计入 [failedWrites] 而不是 [dropped];
 * - [writeBlocking] / [writeBlockingBatch] (回程数据) 返回真实结果, 可被
 *   [gateBlockingWrites] 卡住以测并发收尾。
 *
 * 线程安全: 捕获表是同步列表, 开关字段都是 `@Volatile`; 数据面线程写、测试线程读。
 * 所有阻塞都有上界 ([GATE_TIMEOUT_MS]), 超时计入 [gateTimeouts] 而不是永久挂起。
 */
class FakeTunSink(
    /** 捕获时是否复制数组: TUN 回程包本身是新数组, 默认不拷贝; 复用缓冲区的用例打开它。 */
    private val copyOnCapture: Boolean = false,
) : TunSink {
    private val captured: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

    /** true = 写入成功并被捕获; false = 写入按失败结算 (不捕获, 计入 [dropped])。 */
    @Volatile
    var acceptWrites: Boolean = true

    /**
     * true = 只有 [writeBlockingBatch] 整体失败 (模拟 TUN 写线程会话关闭/写失败), 不捕获任何包;
     * [write] / [writeBlocking] 照常成功。
     *
     * 与 [acceptWrites] 的区别: 后者是全局开关, 连关闭包 (RST/FIN) 也会一起失败, 表达不了
     * "批量写失败 → 锁外关闭连接" 这类用例 (旧本地替身 `TcpWindowGateTest.FailingBatchSink`)。
     * 批量失败只计入 [failedBatches], 不计入 [dropped] (那不是队列丢弃)。
     */
    @Volatile
    var failBatchWrites: Boolean = false

    /**
     * 非阻塞 [write] 的逐包失败谓词 (模拟 TunWriter 队列满只丢某个控制包):
     * 返回 true 的包按失败结算 (返回 false 且不捕获), 其余包照常捕获。
     *
     * 只作用于 [write]。 [writeBlocking] / [writeBlockingBatch] **不受影响** —— 这是刻意的:
     * 回程数据写失败已由 [acceptWrites] / [failBatchWrites] 表达, 而 "SYN-ACK 非阻塞写失败、
     * 阻塞写仍成功" 正是 F3 用例的判据 (若实现错误地在失败后仍 flush 回程, banner 只能从
     * 阻塞写冒出来, 于是必须能区分)。谓词在写线程上执行, 必须无副作用且线程安全。
     * null = 不启用 (默认, 行为与引入前完全一致)。
     */
    @Volatile
    var failWritesWhen: ((ByteArray) -> Boolean)? = null

    /** 非 null 时 [writeBlocking]/[writeBlockingBatch] 先等这道闸门 (有界), 由测试 countDown 放开。 */
    @Volatile
    var blockingGate: CountDownLatch? = null
        private set

    /** 写线程首次进入 [blockingGate] 时归零。一次性: 每个 sink 实例只用于一次闸门场景。 */
    val blockingWriteEntered = CountDownLatch(1)

    /** 非阻塞 [write] 的调用次数 (含被 [failWritesWhen] / [acceptWrites] 拒绝的)。 */
    val writeAttempts = AtomicInteger()

    /** [writeAttempts] 的旧名 (同一计数器), 保留给既有调用点。 */
    val writeCalls: AtomicInteger get() = writeAttempts

    val blockingWriteCalls = AtomicInteger()

    /** 因 [failWritesWhen] 命中而未写出的包数 (不计入 [dropped]: 那不是队列丢弃)。 */
    val failedWrites = AtomicInteger()

    /** [writeBlockingBatch] 的调用次数 (含失败)。 */
    val batchAttempts = AtomicInteger()

    /** [writeBlockingBatch] 返回 false 的次数 ([failBatchWrites] / [acceptWrites] 失败 / 闸门超时)。 */
    val failedBatches = AtomicInteger()

    /** 因 [acceptWrites] = false (或闸门超时) 而未写出的包数。 */
    val dropped = AtomicInteger()

    /** 闸门等待超过 [GATE_TIMEOUT_MS] 的次数 (测试忘了释放闸门时可见, 不静默挂起)。 */
    val gateTimeouts = AtomicInteger()

    /** 已捕获的包数 (含 [write] 与阻塞写)。 */
    val packetCount: Int get() = captured.size

    /**
     * 堵住后续阻塞写: 返回的 latch 由测试 `countDown()` 放开。
     * 再次调用会替换旧闸门 (旧闸门不会被自动放开, 只允许一个在用)。
     */
    fun gateBlockingWrites(): CountDownLatch = CountDownLatch(1).also { blockingGate = it }

    /** 放开当前闸门 (没有闸门时无操作)。 */
    fun releaseBlockingWrites() {
        blockingGate?.countDown()
    }

    override fun write(data: ByteArray): Boolean {
        writeAttempts.incrementAndGet()
        if (!acceptWrites) {
            dropped.incrementAndGet()
            return false
        }
        if (failWritesWhen?.invoke(data) == true) {
            failedWrites.incrementAndGet()
            return false
        }
        record(data)
        return true
    }

    override fun writeBlocking(data: ByteArray): Boolean {
        blockingWriteCalls.incrementAndGet()
        if (!awaitGate()) return false
        if (!acceptWrites) {
            dropped.incrementAndGet()
            return false
        }
        record(data)
        return true
    }

    /** 与生产语义一致: 顺序保持、逐包结算; 闸门只等一次 (批量是一次入队)。 */
    override fun writeBlockingBatch(packets: List<ByteArray>): Boolean {
        batchAttempts.incrementAndGet()
        if (!awaitGate()) {
            failedBatches.incrementAndGet()
            return false
        }
        if (failBatchWrites) {
            failedBatches.incrementAndGet()
            return false
        }
        if (!acceptWrites) {
            dropped.addAndGet(packets.size)
            failedBatches.incrementAndGet()
            return false
        }
        packets.forEach(::record)
        return true
    }

    /** 捕获顺序的快照 (副本, 调用方可安全遍历)。 */
    fun packets(): List<ByteArray> = synchronized(captured) { captured.toList() }

    /** 所有已捕获包按 UTF-8 拼成的文本, 只适合 ASCII 断言。 */
    fun text(): String = packets().joinToString("") { String(it, Charsets.UTF_8) }

    fun clear() {
        synchronized(captured) { captured.clear() }
    }

    private fun record(data: ByteArray) {
        captured += if (copyOnCapture) data.copyOf() else data
    }

    private fun awaitGate(): Boolean {
        val gate = blockingGate ?: return true
        blockingWriteEntered.countDown()
        if (gate.await(GATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return true
        gateTimeouts.incrementAndGet()
        return false
    }

    private companion object {
        /** 闸门等待上界: 与仓库其它并发用例的 5s 纪律一致。 */
        const val GATE_TIMEOUT_MS = 5_000L
    }
}
