package cn.srv0.sshinjector.testing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * JUnit4 规则: 用例前 `Dispatchers.setMain(testDispatcher)`, 用例后 `resetMain()`。
 *
 * 替代全仓 4+ 个文件里手写的 `@Before setMain` / `@After resetMain` 样板
 * (`LogViewModelTest`、`WhitelistViewModelTest`、`ServerEditViewModelTest` …)。
 *
 * 用法:
 * ```
 * @get:Rule
 * val mainRule = MainDispatcherRule()
 *
 * @Test
 * fun x() = mainRule.runRuleTest { ... }
 * ```
 *
 * 与 `runTest` 的配合: `runTest` 在 `Dispatchers.Main` 已换成 `TestDispatcher` 时
 * **自动复用它的 scheduler**, 所以通常直接 `runTest { }` 即可; 但一旦 Main 不是这个
 * dispatcher (规则未生效/被换掉, 或用例里另建了 `TestDispatcher`), 两边 scheduler
 * 不一致时 `runTest` 会报 "Detected use of different schedulers"。需要显式共享时传
 * `runTest(mainRule.testDispatcher)`, 或直接用 [runRuleTest] (它不依赖 Main 的当前状态)。
 *
 * 默认 [StandardTestDispatcher] (新协程不会自动执行, 需 `advanceUntilIdle`/`runCurrent`)。
 * 需要"启动即跑到挂起点"的用例用 [unconfined]。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val testDispatcher: TestDispatcher = StandardTestDispatcher(),
) : TestWatcher() {
    /** 规则使用的虚拟时钟 (供 [advanceUntilIdle] 与自建 `TestDispatcher` 共享)。 */
    val scheduler: TestCoroutineScheduler get() = testDispatcher.scheduler

    /** 推进虚拟时间到没有待执行任务 (非 `runTest` 用例的驱动入口)。 */
    fun advanceUntilIdle() {
        scheduler.advanceUntilIdle()
    }

    /**
     * 在规则自己的 [testDispatcher] 上执行 [block] (等价于 `runTest(testDispatcher, timeout, block)`)。
     *
     * 用它代替裸 `runTest { }` 消掉"忘记传 dispatcher"的坑: 裸 `runTest` 只在
     * `Dispatchers.Main` 恰好是 `TestDispatcher` 时才复用它背后的 scheduler, 否则自建一个,
     * 与 Main 不一致时用例直接报 "Detected use of different schedulers"。
     * 名字刻意避开顶层 `runTest`, 内部走全限定名, 不会递归。
     *
     * [timeout] 是**墙钟**看门狗 (默认 60s, 即 `runTest` 未设 `kotlinx.coroutines.test.default_timeout` 时的默认值),
     * **不是虚拟时间预算**: 用例体里的 `delay(10.seconds)` 由虚拟时钟瞬间推进完, `timeout = 50.milliseconds`
     * 也不会触发; 只有**真实耗时**超过 [timeout] (典型: 挂在永不完成的挂起点上) 才会判失败。
     * 限制: 超时靠协程取消实现, 只在**挂起点**生效 —— 不挂起的死循环或阻塞调用无法被抢占,
     * 那种用例仍要靠 JUnit `Timeout` 规则或 CI 超时兜底。
     */
    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式: 两条规则互斥
    fun runRuleTest(timeout: Duration = 60.seconds, block: suspend TestScope.() -> Unit): TestResult =
        kotlinx.coroutines.test.runTest(testDispatcher, timeout = timeout, testBody = block)

    override fun starting(description: Description) {
        Dispatchers.setMain(testDispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }

    companion object {
        /** eager 版: 协程启动即跑到挂起点, 适合只断言最终状态、不想手动 `advanceUntilIdle` 的用例。 */
        fun unconfined(scheduler: TestCoroutineScheduler = TestCoroutineScheduler()): MainDispatcherRule =
            MainDispatcherRule(UnconfinedTestDispatcher(scheduler))
    }
}
