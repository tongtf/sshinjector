package cn.srv0.sshinjector.testing

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

/**
 * [TestScope] 上"推进 Main 队列 + 有界等待"的唯一入口: 每次采样先 `runCurrent()`, 再判 [condition]。
 *
 * 场景: 被测代码里有一段真实的 `withContext(Dispatchers.IO)` (NetworkInterface / 系统服务查询),
 * 测试调度器管不到那条线程; IO 段结束后它把续体投回 Main 队列。共享 [awaitUntil] 是**阻塞**的
 * 真实时钟轮询, 它自己不会推进测试调度器, 所以把 `runCurrent()` 放进条件里: 每次采样先把 Main
 * 队列跑到当前虚拟时刻再判条件; 等待期间测试线程只是 park, 真实 IO 线程照常运行, 慢 CI 只会更晚
 * 满足条件 (不会因机器慢而假超时)。返回前再跑一次 `runCurrent()`, 保证退出时队列已排空到当前时刻。
 *
 * 为什么**不能**用挂起版 [awaitValue]: 它在 `runTest` 下用 `delay` + `withTimeout`, 走**虚拟时间**。
 * 测试体一旦挂起, 调度器会把虚拟时间自动推进到下一个延迟任务 —— 而 `MainViewModel` 的 init 里有
 * `while(true)` 轮询协程, 虚拟时间会被它们一路推光, 超时预算在真实 IO 线程投回续体之前就已耗尽,
 * 表现为必现的假超时 (挂起期间也不会主动回到测试线程执行 `runCurrent`)。同理**不能用
 * `advanceUntilIdle`**: `while(true)` 轮询让队列永不 idle。
 *
 * 纪律: 有界 ([timeoutMs] 到期由 [awaitUntil] 带描述 `fail`); 不 sleep; 只在 `runTest` 体内使用。
 *
 * @param description 失败信息里"在等什么"的人话描述。
 * @param condition 每次 `runCurrent()` 之后求值; 必须无副作用、可重复调用。
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.awaitMainQueueUntil(
    timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    description: String,
    condition: () -> Boolean,
) {
    awaitUntil(timeoutMs, description) {
        runCurrent()
        condition()
    }
    runCurrent()
}
