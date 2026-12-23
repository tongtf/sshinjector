package cn.srv0.sshinjector.testing

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.fail
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * 有界等待工具: 全仓跨线程观测的唯一同步入口。
 *
 * 为什么统一: 每个测试文件都手抄过一份 `awaitUntil`/`awaitTrue` (有的超时后 `fail`,
 * 有的静默返回 false, 有的干脆无界循环)。失败的等待必须**带证据地失败**,
 * 否则 CI 只看到"用例红"却不知道在等什么。
 *
 * 纪律:
 * - 永远有 deadline, 超时 `fail` 并带上条件描述 (不返回 bool 让调用方忘了断言);
 * - 轮询间隔只让出 CPU, 不是时序假设; 等待本身由条件驱动, 慢 CI 只会更晚满足;
 * - 不等 `Thread.sleep`: 轮询用 [LockSupport.parkNanos], 被中断立即报错而不是静默吞掉。
 */
const val DEFAULT_WAIT_TIMEOUT_MS: Long = 5_000

/** 两次判定之间的让出间隔 (毫秒)。 */
const val DEFAULT_POLL_INTERVAL_MS: Long = 10

/**
 * 等到 [condition] 为 true, 最多等 [timeoutMs]; 超时 `fail` 而不是返回 false。
 *
 * @param description 失败信息里"在等什么"的人话描述。
 * @param pollMs 轮询间隔; 0 = 忙轮询 (只用于条件立即满足的场景)。
 */
fun awaitUntil(
    timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    description: String = "条件",
    pollMs: Long = DEFAULT_POLL_INTERVAL_MS,
    condition: () -> Boolean,
) {
    awaitUntilCore(timeoutMs, pollMs, condition) { "awaitUntil 超时 (${timeoutMs}ms): $description" }
}

/**
 * 懒描述版 [awaitUntil]: [description] 只在**超时**时求值一次, 成功路径永不调用。
 *
 * 用于失败信息需要"失败那一刻"才存在的状态 (最后一次观测值、队列深度、线程名…):
 * eager 版的 `description: String` 在调用点就固定下来, 只能写静态文案。
 *
 * 时钟语义与 [awaitUntil] 相同: 阻塞轮询按真实时间 ([System.nanoTime]) 计,
 * `runTest` 的虚拟时钟对它无效; 需要虚拟时间请用 [awaitValueLazy]。
 */
fun awaitUntilLazy(
    timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    description: () -> String = { "条件" },
    pollMs: Long = DEFAULT_POLL_INTERVAL_MS,
    condition: () -> Boolean,
) {
    awaitUntilCore(timeoutMs, pollMs, condition) { "awaitUntil 超时 (${timeoutMs}ms): ${description()}" }
}

/** [awaitUntil] / [awaitUntilLazy] 的唯一轮询与失败出口; [failure] 只在超时后求值。 */
private fun awaitUntilCore(
    timeoutMs: Long,
    pollMs: Long,
    condition: () -> Boolean,
    failure: () -> String,
) {
    require(timeoutMs > 0) { "timeoutMs 必须为正: $timeoutMs" }
    require(pollMs >= 0) { "pollMs 不能为负: $pollMs" }
    if (pollUntil(timeoutMs, pollMs, condition)) return
    fail(failure())
}

/**
 * 等到计数 [actual] 达到 [expected]; 超时 `fail`, 且失败信息带**最后观测值**。
 *
 * 用于 TUN 包数、隧道字节数、SSH 连接数这类"迟早会到"的跨线程计数。
 */
fun awaitCount(
    expected: Int,
    timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    description: String = "计数",
    actual: () -> Int,
) {
    require(timeoutMs > 0) { "timeoutMs 必须为正: $timeoutMs" }
    var last = 0
    val reached =
        pollUntil(timeoutMs, DEFAULT_POLL_INTERVAL_MS) {
            last = actual()
            last >= expected
        }
    if (!reached) fail("awaitCount 超时 (${timeoutMs}ms): $description 期望 >= $expected, 实际 $last")
}

/** 等 [latch] 归零; 超时 `fail`, 被中断转成 [AssertionError] 并保留中断标志。 */
fun awaitLatch(
    latch: CountDownLatch,
    timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    description: String = "latch",
) {
    val released =
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AssertionError("awaitLatch 被中断: $description", e)
        }
    if (!released) fail("awaitLatch 超时 (${timeoutMs}ms): $description")
}

/**
 * 有界**反向**等待: 在 [timeoutMs] 观察窗口内 [condition] 必须**始终不成立**。
 *
 * 用于"某事在 N ms 内不得发生"的断言 (旧写法是 `Thread.sleep(N)` 再事后断言):
 * - 窗口内始终不成立 → 正常返回;
 * - 一旦判定成立 → 立即 `fail` (不等窗口结束), 失败信息带 [description];
 * - [condition] 抛出的异常原样上抛 (不会被当成"没发生")。
 *
 * 时钟与轮询纪律与 [awaitUntil] 相同: 真实时间 ([System.nanoTime]) + [LockSupport.parkNanos],
 * 永远有 deadline, 不用 `Thread.sleep`; `runTest` 的虚拟时钟对它无效。
 * 判定只发生在窗口**内**: deadline 一到就返回, 不再做最后一次判定 (窗口外才成立的事件
 * 不会被误报成失败; 反过来, 恰好落在边界上的事件可能被算作窗口外)。
 *
 * @param timeoutMs 观察窗口, 必须为正; 0/负窗口没有意义, 直接 `IllegalArgumentException`
 *   (不会静默立即通过)。
 * @param description 失败信息里"在等什么不发生"的人话描述。
 * @param pollMs 轮询间隔; 0 = 忙轮询 (只用于极短窗口), 负值拒绝。
 */
fun awaitNever(
    timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    description: String = "条件",
    pollMs: Long = DEFAULT_POLL_INTERVAL_MS,
    condition: () -> Boolean,
) {
    require(timeoutMs > 0) { "timeoutMs 必须为正: $timeoutMs" }
    require(pollMs >= 0) { "pollMs 不能为负: $pollMs" }
    val start = System.nanoTime()
    val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        val remaining = budget - (System.nanoTime() - start)
        if (remaining <= 0) return
        if (condition()) {
            fail("awaitNever 失败 (${timeoutMs}ms): $description 在观察窗口内成立了 (本应始终不成立)")
        }
        val parkMs =
            if (pollMs == 0L) {
                0L
            } else {
                minOf(pollMs, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
            }
        parkBetweenPolls(parkMs)
    }
}

/**
 * 挂起版有界等待: 轮询 [supplier], 返回**首个**满足 [predicate] 的值; 超时 `fail` 并带最后观测值。
 *
 * 与 [awaitUntil] 的分工: 后者是阻塞 API (parkNanos), 只能在普通线程上用; 本函数用
 * `delay` + `withTimeout`, 所以**时钟由调用方上下文决定**:
 * - 在 `runTest` / `TestDispatcher` 下: 走**虚拟时间**, 轮询与超时即时推进, 用例真实耗时约等于 0
 *   (可以精确断言轮询次数与 `testScheduler.currentTime`)。注意: 若被等待的值由**真实线程**更新,
 *   虚拟时间会瞬间耗尽超时预算而误报超时 —— 这种跨线程等待请放进 `withContext(Dispatchers.Default)`
 *   (真实时钟) 再调用, 与 `ResourceProfileViewModelTest.awaitState` 同形;
 * - 在真实调度器 (`Dispatchers.Default`/`IO`、真线程回调) 上: 走**真实时间**,
 *   [timeoutMs] 就是真实的毫秒上限 (与 `ResourceProfileViewModelTest.awaitState` 同语义)。
 *
 * 纪律: 必须有界; 不用 `Thread.sleep` / `runBlocking`; [predicate] 抛出的异常原样上抛
 * (不会被当成超时); 协程被取消时抛 `CancellationException` 而不是吞掉。
 *
 * @param description 失败信息里"在等什么"的人话描述。
 * @param pollMs 两次采样之间的挂起间隔; 必须为正 (0 在虚拟时间下不推进时间, 超时永远不会触发)。
 */
suspend fun <T> awaitValue(
    timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    description: String = "值",
    pollMs: Long = DEFAULT_POLL_INTERVAL_MS,
    supplier: () -> T,
    predicate: (T) -> Boolean,
): T =
    awaitValueCore(timeoutMs, pollMs, supplier, predicate) { last ->
        "awaitValue 超时 (${timeoutMs}ms): $description 最后观测值: $last"
    }

/**
 * 懒描述版 [awaitValue]: [description] 只在**超时**时求值一次, 成功路径永不调用。
 *
 * 失败信息仍会追加最后观测值; 描述 lambda 可以读调用方在 [supplier] 里更新的状态,
 * 从而表达"失败那一刻"的完整现场 (eager 版只能在调用点写死文案)。
 *
 * 时钟语义与 [awaitValue] 完全一致: 在 `runTest` / `TestDispatcher` 下走**虚拟时间**
 * (轮询与超时即时推进); 在 `Dispatchers.Default` / `IO` 等真实调度器上走**真实时间**,
 * [timeoutMs] 就是真实毫秒上限。被等待的值由真实线程更新时, 请放进
 * `withContext(Dispatchers.Default)` 再调用 (虚拟时间会瞬间耗尽预算而误报超时)。
 */
suspend fun <T> awaitValueLazy(
    timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    description: () -> String = { "值" },
    pollMs: Long = DEFAULT_POLL_INTERVAL_MS,
    supplier: () -> T,
    predicate: (T) -> Boolean,
): T =
    awaitValueCore(timeoutMs, pollMs, supplier, predicate) { last ->
        "awaitValue 超时 (${timeoutMs}ms): ${description()} 最后观测值: $last"
    }

/** [awaitValue] / [awaitValueLazy] 的唯一轮询与失败出口; [failure] 只在超时后求值。 */
private suspend fun <T> awaitValueCore(
    timeoutMs: Long,
    pollMs: Long,
    supplier: () -> T,
    predicate: (T) -> Boolean,
    failure: (T?) -> String,
): T {
    require(timeoutMs > 0) { "timeoutMs 必须为正: $timeoutMs" }
    require(pollMs > 0) { "pollMs 必须为正: $pollMs (0 在虚拟时间下不推进, 等于死循环)" }
    var last: T? = null
    try {
        return withTimeout(timeoutMs) {
            var value = supplier()
            last = value
            while (!predicate(value)) {
                delay(pollMs)
                value = supplier()
                last = value
            }
            value
        }
    } catch (e: TimeoutCancellationException) {
        fail(failure(last))
        throw e
    }
}

/** deadline 有界的条件轮询; 用运行时间差比较, 时钟回绕安全。 */
private fun pollUntil(
    timeoutMs: Long,
    pollMs: Long,
    condition: () -> Boolean,
): Boolean {
    val start = System.nanoTime()
    val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (System.nanoTime() - start < budget) {
        if (condition()) return true
        parkBetweenPolls(pollMs)
    }
    return condition()
}

private fun parkBetweenPolls(pollMs: Long) {
    if (pollMs > 0) LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(pollMs))
    if (Thread.currentThread().isInterrupted) {
        throw AssertionError("等待被中断: 正常用例不应中断等待线程 (interrupt 未被清除)")
    }
}
