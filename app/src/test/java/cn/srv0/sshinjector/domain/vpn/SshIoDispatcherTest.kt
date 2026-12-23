package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.AppLogHub
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext

/**
 * SSH IO 线程池的两类不变量: 池必须随并发阻塞读真实增长 (不会因固定小池而排队),
 * 以及饱和准入策略 (2026-12-23): 关键循环线程绝不内联跑阻塞 SSH, 溢出执行器有界且计数,
 * 溢出也满时抛 [RejectedExecutionException] (让协程失败而不是永久挂起), 非关键线程行为不变。
 *
 * 真实饱和必须占满主池的全部 [SshIoDispatcher.MAX_THREADS] 条线程 (SynchronousQueue
 * 没有队列, 少一条都不会拒绝); 所有等待都是闩锁 + 有界超时, 没有 sleep。
 */
class SshIoDispatcherTest {
    @Test
    fun `critical caller classification covers loop threads only`() {
        assertTrue(isCriticalCallerThread("main"))
        assertTrue(isCriticalCallerThread("tun-writer"))
        assertTrue(isCriticalCallerThread("DefaultDispatcher-worker-1"))
        assertFalse(isCriticalCallerThread("ssh-io"))
        assertFalse(isCriticalCallerThread("ssh-io-overflow"))
        assertFalse(isCriticalCallerThread("Test worker"))
        assertFalse("main 只做精确匹配, 不能误伤普通后台线程", isCriticalCallerThread("maintenance"))
    }

    @Test
    fun `saturated pool hands a critical caller's task to the overflow instead of running it inline`() =
        withSaturatedPool { dispatcher ->
            val ranOn = AtomicReference<String>()
            val ran = CountDownLatch(1)
            val caller =
                Thread({
                    dispatcher.dispatcher.dispatch(
                        EmptyCoroutineContext,
                        Runnable {
                            ranOn.set(Thread.currentThread().name)
                            ran.countDown()
                        },
                    )
                }, "tun-writer")
            caller.start()
            caller.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
            assertFalse("派发只是转交, 调用线程不得被任务阻塞", caller.isAlive)
            assertTrue("溢出执行器必须跑掉这个任务", ran.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(
                "关键线程上绝不能内联执行, 实际线程: ${ranOn.get()}",
                ranOn.get().startsWith("ssh-io-overflow"),
            )
            assertEquals("关键线程的拒绝不计入内联回执", 0L, dispatcher.callerRunsTotal())
            assertEquals(1L, dispatcher.overflowRunsTotal())
            assertEquals(0L, dispatcher.overflowDroppedTotal())
        }

    @Test
    fun `overflow runs both workers concurrently before the queue fills`() =
        withSaturatedPool { dispatcher ->
            // OCR #29 回归: core=0 + ArrayBlockingQueue 时 ThreadPoolExecutor 只在**队列满后**
            // 才越过 core 加线程, 而溢出服务的正是长时间阻塞的中继任务 → 第二条线程永不创建。
            // 两个任务各自先 countDown 再阻塞在 release 上: 单线程溢出下只有 1 个能进入 await,
            // started 永远到不了 2 → 5s 内有界失败, 不是 sleep 赌时序。
            val started = CountDownLatch(SshIoDispatcher.OVERFLOW_THREADS)
            val release = CountDownLatch(1)
            try {
                val caller =
                    Thread({
                        repeat(SshIoDispatcher.OVERFLOW_THREADS) {
                            dispatcher.dispatcher.dispatch(
                                EmptyCoroutineContext,
                                Runnable {
                                    started.countDown()
                                    release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                },
                            )
                        }
                    }, "tun-writer")
                caller.start()
                caller.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
                assertFalse("派发不得阻塞调用线程", caller.isAlive)
                assertTrue(
                    "两条溢出线程必须同时接活 (core=0 时第二次派发只会入队): ${dispatcher.diagnostics()}",
                    started.await(5, TimeUnit.SECONDS),
                )
                assertEquals(SshIoDispatcher.OVERFLOW_THREADS.toLong(), dispatcher.overflowRunsTotal())
                assertEquals(0L, dispatcher.overflowDroppedTotal())
                assertTrue(
                    "两条任务都在跑时队列必须是空的: ${dispatcher.diagnostics()}",
                    dispatcher.diagnostics().contains("溢出队列 0/"),
                )
            } finally {
                release.countDown()
            }
        }

    @Test
    fun `saturated pool still runs a non-critical caller's task inline`() =
        withSaturatedPool { dispatcher ->
            val ranOn = AtomicReference<String>()
            val caller =
                Thread({
                    dispatcher.dispatcher.dispatch(
                        EmptyCoroutineContext,
                        Runnable { ranOn.set(Thread.currentThread().name) },
                    )
                }, "background-caller")
            caller.start()
            caller.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
            assertFalse("内联执行在派发返回前就跑完, 调用线程必须已结束", caller.isAlive)
            assertEquals("非关键线程保持旧的 CallerRuns 语义", "background-caller", ranOn.get())
            assertEquals(1L, dispatcher.callerRunsTotal())
            assertEquals(0L, dispatcher.overflowRunsTotal())
        }

    @Test
    fun `overflow is bounded and counts the tasks it drops`() =
        withSaturatedPool { dispatcher ->
            val release = CountDownLatch(1)
            val accepted = SshIoDispatcher.OVERFLOW_THREADS + SshIoDispatcher.OVERFLOW_QUEUE_CAPACITY
            val flood = accepted + 8
            try {
                // 语义变化 (2026-12-23): 溢出满后的派发不再静默返回, 而是抛
                // RejectedExecutionException。洪泛线程逐次捕获并计数, 保持 flood 次尝试不变。
                val rejections = AtomicLong(0)
                val caller =
                    Thread({
                        repeat(flood) {
                            try {
                                dispatcher.dispatcher.dispatch(
                                    EmptyCoroutineContext,
                                    Runnable { release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) },
                                )
                            } catch (_: RejectedExecutionException) {
                                rejections.incrementAndGet()
                            }
                        }
                    }, "tun-writer")
                caller.start()
                caller.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
                assertFalse("溢出队列满时必须立刻返回, 不能阻塞派发线程", caller.isAlive)
                assertEquals(
                    "溢出执行器最多只能接 $accepted 个 (线程 + 队列)",
                    accepted.toLong(),
                    dispatcher.overflowRunsTotal(),
                )
                assertEquals(
                    "每次超出容量的派发都必须以拒绝异常失败",
                    (flood - accepted).toLong(),
                    rejections.get(),
                )
                assertEquals((flood - accepted).toLong(), dispatcher.overflowDroppedTotal())
                assertEquals("关键线程的拒绝不计入内联回执", 0L, dispatcher.callerRunsTotal())
                assertTrue(
                    "诊断串必须暴露累计丢弃数 (排障时只看得到日志): ${dispatcher.diagnostics()}",
                    dispatcher.diagnostics().contains("溢出丢弃 ${flood - accepted} ·"),
                )
            } finally {
                release.countDown()
                // 丢弃路径会写一条节流 WARNING: 不把节流窗口与 replay 缓存留给后续用例
                AppLogHub.resetForTest()
                AppLogHub.clearLogs()
            }
        }

    @Test
    fun `saturated overflow rejects the critical caller and never runs the task inline`() =
        withSaturatedPool { dispatcher ->
            val release = CountDownLatch(1)
            val accepted = SshIoDispatcher.OVERFLOW_THREADS + SshIoDispatcher.OVERFLOW_QUEUE_CAPACITY
            try {
                // 先真正占满溢出: 2 条线程 + 64 个排队位全部被阻塞任务占住
                val filler =
                    Thread({
                        repeat(accepted) {
                            dispatcher.dispatcher.dispatch(
                                EmptyCoroutineContext,
                                Runnable { release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) },
                            )
                        }
                    }, "tun-writer")
                filler.start()
                filler.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
                assertFalse("填满溢出不应阻塞派发线程", filler.isAlive)
                assertEquals(accepted.toLong(), dispatcher.overflowRunsTotal())
                assertEquals(0L, dispatcher.overflowDroppedTotal())

                // 主池 + 溢出都满: 关键线程的派发必须抛, 且任务绝不能内联到调用线程
                val ranOn = AtomicReference<String>()
                val thrown = AtomicReference<Throwable>()
                val probe =
                    Thread({
                        try {
                            dispatcher.dispatcher.dispatch(
                                EmptyCoroutineContext,
                                Runnable { ranOn.set(Thread.currentThread().name) },
                            )
                        } catch (t: Throwable) {
                            thrown.set(t)
                        }
                    }, "tun-writer")
                probe.start()
                probe.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
                assertFalse("拒绝必须立刻返回, 不能阻塞派发线程", probe.isAlive)
                assertTrue(
                    "溢出满时派发必须抛 RejectedExecutionException 让协程失败, 实际: ${thrown.get()}",
                    thrown.get() is RejectedExecutionException,
                )
                assertNull("被拒绝的任务绝不能在关键线程上内联执行", ranOn.get())
                assertEquals(1L, dispatcher.overflowDroppedTotal())
                assertEquals("关键线程的拒绝不计入内联回执", 0L, dispatcher.callerRunsTotal())

                // 同一饱和状态下, 非关键线程仍是旧的 CallerRuns 语义 (不受本次语义变化影响)
                val inlineRanOn = AtomicReference<String>()
                val background =
                    Thread({
                        dispatcher.dispatcher.dispatch(
                            EmptyCoroutineContext,
                            Runnable { inlineRanOn.set(Thread.currentThread().name) },
                        )
                    }, "background-caller")
                background.start()
                background.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
                assertEquals("background-caller", inlineRanOn.get())
                assertEquals(1L, dispatcher.callerRunsTotal())
            } finally {
                release.countDown()
                // 拒绝路径会写一条节流 WARNING: 不把节流窗口与 replay 缓存留给后续用例
                AppLogHub.resetForTest()
                AppLogHub.clearLogs()
            }
        }

    @Test
    fun `launch helper runs the task on the pool and never invokes cleanup`() =
        runBlocking {
            val dispatcher = SshIoDispatcher()
            val scope = CoroutineScope(SupervisorJob())
            val cleanup = AtomicInteger(0)
            val ranOn = AtomicReference<String>()
            val started = CountDownLatch(1)
            try {
                val job =
                    dispatcher.launchSshTask(scope, onDispatchRejected = { cleanup.incrementAndGet() }) {
                        ranOn.set(Thread.currentThread().name)
                        started.countDown()
                    }
                assertTrue("任务必须被派发执行", started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                job.join()
                assertTrue(
                    "任务必须跑在 ssh-io 池线程上, 实际: ${ranOn.get()}",
                    ranOn.get().startsWith("ssh-io"),
                )
                assertEquals("派发成功时绝不执行收尾", 0, cleanup.get())
            } finally {
                scope.cancel()
                (dispatcher.dispatcher as ExecutorCoroutineDispatcher).close()
            }
        }

    @Test
    fun `launch helper contains the rejection and cleans up exactly once when pool and overflow are full`() =
        withSaturatedPool { dispatcher ->
            val release = CountDownLatch(1)
            val cleanup = AtomicInteger(0)
            val blockRan = AtomicBoolean(false)
            val escaped = AtomicReference<Throwable>()
            val scope = CoroutineScope(SupervisorJob())
            try {
                fillOverflow(dispatcher, release)
                val caller =
                    Thread({
                        try {
                            dispatcher.launchSshTask(
                                scope,
                                onDispatchRejected = { cleanup.incrementAndGet() },
                            ) {
                                blockRan.set(true)
                            }
                        } catch (t: Throwable) {
                            escaped.set(t)
                        }
                    }, "tun-writer")
                caller.start()
                caller.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
                assertFalse("拒绝路径不得阻塞派发线程", caller.isAlive)
                assertNull("拒绝异常绝不能逃出 helper: ${escaped.get()}", escaped.get())
                assertFalse("被拒绝的任务绝不能运行", blockRan.get())
                assertEquals("收尾必须恰好执行一次", 1, cleanup.get())
                assertEquals(1L, dispatcher.overflowDroppedTotal())
            } finally {
                scope.cancel()
                release.countDown()
                // 拒绝路径会写一条节流 WARNING: 不把节流窗口与 replay 缓存留给后续用例
                AppLogHub.resetForTest()
                AppLogHub.clearLogs()
            }
        }

    @Test
    fun `launch helper keeps non-rejection failures on the outer handler`() =
        runBlocking {
            val dispatcher = SshIoDispatcher()
            val seen = AtomicReference<Throwable>()
            val outer = CoroutineExceptionHandler { _, t -> seen.set(t) }
            val scope = CoroutineScope(SupervisorJob() + outer)
            val cleanup = AtomicInteger(0)
            val started = CountDownLatch(1)
            val failure = IllegalStateException("boom")
            try {
                val job =
                    dispatcher.launchSshTask(scope, onDispatchRejected = { cleanup.incrementAndGet() }) {
                        started.countDown()
                        throw failure
                    }
                assertTrue("任务必须被派发执行", started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                job.join()
                assertTrue("普通失败必须仍交给外层 handler: ${seen.get()}", seen.get() === failure)
                assertEquals("普通失败不得触发派发拒绝收尾", 0, cleanup.get())
            } finally {
                scope.cancel()
                (dispatcher.dispatcher as ExecutorCoroutineDispatcher).close()
            }
        }

    @Test
    fun `ssh scope cleans up a rejected child dispatch without reaching the uncaught handler`() =
        withSaturatedPool { dispatcher ->
            val release = CountDownLatch(1)
            val cleanup = AtomicInteger(0)
            val blockRan = AtomicBoolean(false)
            val uncaught = AtomicReference<Throwable>()
            val rethrown = AtomicReference<Throwable>()
            val scope = dispatcher.sshScope { cleanup.incrementAndGet() }
            try {
                fillOverflow(dispatcher, release)
                val caller =
                    Thread({
                        try {
                            scope.launch { blockRan.set(true) }
                        } catch (t: Throwable) {
                            // kotlinx 1.10.1: runSafely 在把异常交给 handler 之后仍会向调用点重抛
                            rethrown.set(t)
                        }
                    }, "tun-writer")
                caller.setUncaughtExceptionHandler { _, t -> uncaught.set(t) }
                caller.start()
                caller.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
                assertFalse("拒绝路径不得阻塞派发线程", caller.isAlive)
                assertFalse("被拒绝的任务绝不能运行", blockRan.get())
                assertEquals("收尾必须恰好执行一次", 1, cleanup.get())
                assertNull("不得再落到线程 uncaught handler: ${uncaught.get()}", uncaught.get())
                assertTrue(
                    "同步重抛是 kotlinx 1.10.1 的既有语义, 由调用点 try/catch 兜住, 实际: ${rethrown.get()}",
                    rethrown.get() is RejectedExecutionException,
                )
                assertEquals(1L, dispatcher.overflowDroppedTotal())
            } finally {
                scope.cancel()
                release.countDown()
                // 拒绝路径会写一条节流 WARNING: 不把节流窗口与 replay 缓存留给后续用例
                AppLogHub.resetForTest()
                AppLogHub.clearLogs()
            }
        }

    @Test
    fun `closed dispatcher drops silently instead of running inline`() {
        val dispatcher = SshIoDispatcher()
        (dispatcher.dispatcher as ExecutorCoroutineDispatcher).close()
        val ran = AtomicBoolean(false)
        val caller =
            Thread({
                dispatcher.dispatcher.dispatch(EmptyCoroutineContext, Runnable { ran.set(true) })
            }, "tun-writer")
        caller.start()
        caller.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
        assertFalse("关闭后的任务既不执行也不内联", ran.get())
        assertEquals(0L, dispatcher.callerRunsTotal())
        assertEquals(0L, dispatcher.overflowRunsTotal())
        assertEquals(0L, dispatcher.overflowDroppedTotal())
    }

    /**
     * 验证 ssh-io 动态线程池在并发阻塞任务(模拟每个连接的回向阻塞读)下能增长覆盖,
     * 不会因固定小池而排队导致无响应。
     *
     * **两段式闩锁**: 每个任务先 `started.countDown()` 再 `release.await()` —— 单线程池下
     * 只有 1 个任务能进入 await, `started` 永远到不了 40 → 用例在 5s 内有界失败, 而不是
     * "任务都在排队但 done 也会到齐"的假绿 (旧写法只有一个 startLatch, 排队同样能绿灯)。
     */
    @Test
    fun `pool grows to cover 40 concurrent blocking readers`() =
        runBlocking {
            val dispatcher = SshIoDispatcher()
            val tasks = 40
            val started = CountDownLatch(tasks)
            val release = CountDownLatch(1)
            val done = CountDownLatch(tasks)

            val jobs =
                (0 until tasks).map {
                    launch(dispatcher.dispatcher) {
                        started.countDown()
                        // 模拟回向阻塞读: 全部 40 条必须同时进入这里, 池子才会扩到 40
                        release.await(5, TimeUnit.SECONDS)
                        done.countDown()
                    }
                }
            try {
                assertTrue(
                    "40 concurrent blocking tasks must all start (fixed pool would queue them): " +
                        dispatcher.diagnostics(),
                    started.await(5, TimeUnit.SECONDS),
                )
                assertTrue(
                    "pool must report >= 40 live worker threads: ${dispatcher.diagnostics()}",
                    poolSizeOf(dispatcher) >= tasks,
                )
            } finally {
                release.countDown()
            }
            assertTrue("all tasks must finish after release", done.await(5, TimeUnit.SECONDS))
            // done 已归零 → 协程体都已跑完; join 只是回收 Job (不会阻塞)
            jobs.forEach { it.join() }
        }

    /** 从 `SSH IO 线程 活跃/池线程` 里取池线程数; 文案解析失败直接 fail (别让断言静默失效)。 */
    private fun poolSizeOf(dispatcher: SshIoDispatcher): Int {
        val text = dispatcher.diagnostics()
        val match = Regex("SSH IO 线程 \\d+/(\\d+)").find(text)
        return requireNotNull(match) { "unparsable diagnostics: $text" }.groupValues[1].toInt()
    }

    /**
     * 在主池已饱和的前提下把溢出执行器也占满 (2 条线程 + 64 个排队位), 全部阻塞到 [release]。
     *
     * 派发必须发生在关键线程名下 (`tun-writer`), 否则主池拒绝时会走 CallerRuns 而不是溢出。
     */
    private fun fillOverflow(
        dispatcher: SshIoDispatcher,
        release: CountDownLatch,
    ) {
        val accepted = SshIoDispatcher.OVERFLOW_THREADS + SshIoDispatcher.OVERFLOW_QUEUE_CAPACITY
        val filler =
            Thread({
                repeat(accepted) {
                    dispatcher.dispatcher.dispatch(
                        EmptyCoroutineContext,
                        Runnable { release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) },
                    )
                }
            }, "tun-writer")
        filler.start()
        filler.join(TIMEOUT_SECONDS * MILLIS_PER_SECOND)
        assertFalse("填满溢出不应阻塞派发线程", filler.isAlive)
        assertEquals(accepted.toLong(), dispatcher.overflowRunsTotal())
        assertEquals(0L, dispatcher.overflowDroppedTotal())
    }

    /**
     * 把主池真正占满 (每条线程一个阻塞任务), 再执行 [block]; 结束时释放全部任务并关闭池。
     *
     * 占满的判据是 [SshIoDispatcher.MAX_THREADS] 个任务**都已开始**: SynchronousQueue 逐个
     * 交接给新线程, 所以"已开始"即"线程数已达上限", 后续派发必然被拒绝。
     */
    private fun <T> withSaturatedPool(block: (SshIoDispatcher) -> T): T {
        val dispatcher = SshIoDispatcher()
        val started = CountDownLatch(SshIoDispatcher.MAX_THREADS)
        val release = CountDownLatch(1)
        try {
            repeat(SshIoDispatcher.MAX_THREADS) {
                dispatcher.dispatcher.dispatch(
                    EmptyCoroutineContext,
                    Runnable {
                        started.countDown()
                        release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    },
                )
            }
            assertTrue(
                "主池必须先真正占满 ${SshIoDispatcher.MAX_THREADS} 条线程: ${dispatcher.diagnostics()}",
                started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
            assertTrue("占满后 isSaturated 必须为 true", dispatcher.isSaturated())
            return block(dispatcher)
        } finally {
            release.countDown()
            (dispatcher.dispatcher as ExecutorCoroutineDispatcher).close()
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 20L
        const val MILLIS_PER_SECOND = 1000L
    }
}
