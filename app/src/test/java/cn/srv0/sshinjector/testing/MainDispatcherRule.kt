package cn.srv0.sshinjector.testing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description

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
 * fun x() = runTest { ... }
 * ```
 *
 * 与 `runTest` 的配合: `runTest` 在 `Dispatchers.Main` 已换成 `TestDispatcher` 时
 * **自动复用它的 scheduler**, 所以通常直接 `runTest { }` 即可; 需要显式共享时传
 * `runTest(mainRule.testDispatcher)` (scheduler 不一致时 `runTest` 会报
 * "Detected use of different schedulers")。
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
