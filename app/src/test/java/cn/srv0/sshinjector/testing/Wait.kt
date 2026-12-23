package cn.srv0.sshinjector.testing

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
    require(timeoutMs > 0) { "timeoutMs 必须为正: $timeoutMs" }
    require(pollMs >= 0) { "pollMs 不能为负: $pollMs" }
    if (pollUntil(timeoutMs, pollMs, condition)) return
    fail("awaitUntil 超时 (${timeoutMs}ms): $description")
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
