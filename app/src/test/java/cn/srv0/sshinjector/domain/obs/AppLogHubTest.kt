package cn.srv0.sshinjector.domain.obs

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 应用日志出口 (AppLogHub) 的纯 JVM 单测: 假时钟注入, 不 sleep、不赌时序。
 *
 * 锁五件事: 节流窗口/键语义 (默认键 = 整条 message); replay 上限 500; clear 语义;
 * 级别与写入侧时间戳原样保留; AppMetrics 只在唯一出口计数。
 *
 * 并发用例: 固定线程池 + CountDownLatch 起跑门 + 有界 `Future.get(5s)`, 线程异常汇总成
 * AssertionError。它们都依赖一个前提: **测试期间没有订阅者** (无订阅者时 tryEmit 恒成功,
 * replay 缓存是唯一副本) —— 将来若在测试里加 collector, 这些用例必须重新设计。
 */
class AppLogHubTest {
    private var now = 0L

    @Before
    fun setUp() {
        now = 0L
        AppLogHub.resetForTest { now }
        AppLogHub.clearLogs()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        AppLogHub.clearLogs()
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    private fun cached(): List<LogLine> = AppLogHub.logFlow.replayCache

    private fun lastMessage(): String? = cached().lastOrNull()?.message

    @Test
    fun `addLog stamps the injected clock, keeps the level and counts at the single sink`() {
        now = 1_234L
        AppLogHub.addLog("组包失败 · ACK", LogLevel.ERROR)
        assertEquals(listOf(LogLine(1_234L, LogLevel.ERROR, "组包失败 · ACK")), cached())
        assertEquals(mapOf("组包失败" to 1L), AppMetrics.countsForTest())
    }

    @Test
    fun `appLog defaults to INFO and preserves an explicit level`() {
        AppLogHub.appLog("默认级别")
        AppLogHub.appLog("显式错误", LogLevel.ERROR)
        assertEquals(listOf(LogLevel.INFO, LogLevel.ERROR), cached().map { it.level })
    }

    @Test
    fun `throttle drops inside the window and lets the exact boundary through`() {
        now = 1_000L
        AppLogHub.appLogThrottled("上行背压丢段")
        now = 10_999L
        AppLogHub.appLogThrottled("上行背压丢段")
        assertEquals("窗口内 (9999ms) 必须只留一条", 1, cached().size)
        now = 11_000L
        AppLogHub.appLogThrottled("上行背压丢段")
        assertEquals("恰好等于窗口时放行 (判据是 now - last < windowMs)", 2, cached().size)
    }

    @Test
    fun `the default throttle key is the full message`() {
        AppLogHub.appLogThrottled("第一条")
        AppLogHub.appLogThrottled("第二条")
        AppLogHub.appLogThrottled("第一条")
        assertEquals(listOf("第一条", "第二条"), cached().map { it.message })
    }

    @Test
    fun `an explicit throttle key isolates windows with the same message`() {
        AppLogHub.appLogThrottled("同一文案", throttleKey = "k1")
        AppLogHub.appLogThrottled("同一文案", throttleKey = "k2")
        AppLogHub.appLogThrottled("同一文案", throttleKey = "k1")
        assertEquals(2, cached().size)
    }

    @Test
    fun `windowMs overrides the default window`() {
        AppLogHub.appLogThrottled("短窗口", windowMs = 1_000L)
        now = 999L
        AppLogHub.appLogThrottled("短窗口", windowMs = 1_000L)
        assertEquals(1, cached().size)
        now = 1_000L
        AppLogHub.appLogThrottled("短窗口", windowMs = 1_000L)
        assertEquals(2, cached().size)
    }

    @Test
    fun `throttled duplicates are attributed once`() {
        AppLogHub.appLogThrottled("回程窗口耗尽", level = LogLevel.WARNING)
        AppLogHub.appLogThrottled("回程窗口耗尽", level = LogLevel.WARNING)
        assertEquals(1L, AppMetrics.countsForTest()["回程窗口耗尽"])
    }

    @Test
    fun `replay keeps only the newest 500 lines`() {
        repeat(505) { i ->
            now = i.toLong()
            AppLogHub.addLog("m$i", LogLevel.INFO)
        }
        val cached = cached()
        assertEquals(500, cached.size)
        assertEquals("m5", cached.first().message)
        assertEquals("m504", cached.last().message)
    }

    @Test
    fun `clearLogs resets the replay cache but not failure attribution`() {
        AppLogHub.addLog("组包失败", LogLevel.ERROR)
        AppLogHub.clearLogs()
        assertTrue(cached().isEmpty())
        assertEquals("AppMetrics 由会话生命周期 reset, 不随日志 clear", 1L, AppMetrics.countsForTest()["组包失败"])
        AppLogHub.addLog("之后", LogLevel.INFO)
        assertEquals(listOf("之后"), cached().map { it.message })
    }

    @Test
    fun `overflow prunes expired windows and keeps fresh ones`() {
        // 每个键一个不同时刻, 窗口 = Long.MAX_VALUE: 正常节流永不过期, 只有淘汰能删除它们。
        repeat(513) { i ->
            now = i * 1_000L
            AppLogHub.appLogThrottled("m$i", windowMs = Long.MAX_VALUE, throttleKey = "k$i")
        }
        // 插入第 514 条时 now=520_000, 表内 513 条 > 512 → 淘汰 now-value>60s 的键 (k0..k459);
        // k460..k512 保留 (最老的 k460 差值恰好 60s, 不满足 >)。
        now = 520_000L
        AppLogHub.appLogThrottled("trigger", windowMs = Long.MAX_VALUE, throttleKey = "trigger")
        AppLogHub.appLogThrottled("未过期仍需节流", windowMs = Long.MAX_VALUE, throttleKey = "k511")
        assertEquals("未过期窗口必须被保留 (整表 clear 的话这里会放行)", "trigger", lastMessage())
        AppLogHub.appLogThrottled("已过期重新放行", windowMs = Long.MAX_VALUE, throttleKey = "k459")
        assertEquals("过期窗口必须被淘汰 (不淘汰的话这里仍被节流)", "已过期重新放行", lastMessage())
    }

    @Test
    fun `the hard cap clears the table only past 2048 entries`() {
        repeat(2048) { i ->
            AppLogHub.appLogThrottled("m$i", windowMs = Long.MAX_VALUE, throttleKey = "k$i")
        }
        // 恰好 2048 条时 +1 个新键 = 2049 条: 触发 prune 检查, 但还没超过硬上限 → 不得 clear
        AppLogHub.appLogThrottled("probe", windowMs = Long.MAX_VALUE, throttleKey = "probe")
        AppLogHub.appLogThrottled("仍在窗口内", windowMs = Long.MAX_VALUE, throttleKey = "k0")
        assertEquals("2049 条时不得清表", "probe", lastMessage())
        // 2050 条 > 2048 → 下一次放行的写入整表 clear
        AppLogHub.appLogThrottled("overflow", windowMs = Long.MAX_VALUE, throttleKey = "overflow")
        AppLogHub.appLogThrottled("清表后放行", windowMs = Long.MAX_VALUE, throttleKey = "k1")
        assertEquals("超过 2048 必须整表清空, 老键重新放行", "清表后放行", lastMessage())
    }

    @Test
    fun `concurrent addLog keeps exactly the replay cap with only produced messages`() {
        val threads = 8
        val perThread = 50
        val prefill = 200
        // 8 × 50 = 400 条并发写入低于 replay=500, 不预填就永远够不到上限;
        // 200 + 400 = 600 越过上限, 才能同时断言"恰好 500 条"与"最旧的 100 条被逐出"。
        repeat(prefill) { i -> AppLogHub.addLog("prefill-$i", LogLevel.INFO) }
        val concurrent = (0 until threads).flatMap { t -> (0 until perThread).map { i -> "t$t-$i" } }.toSet()
        val produced = concurrent + (0 until prefill).map { i -> "prefill-$i" }

        runConcurrently(threads) { t ->
            repeat(perThread) { i -> AppLogHub.addLog("t$t-$i", LogLevel.INFO) }
        }

        val messages = cached().map { it.message }
        assertEquals("replay 上限固定 500", 500, messages.size)
        assertEquals("每条只写一次, 缓存里不得有重复", 500, messages.toSet().size)
        assertTrue("全部 400 条并发消息都必须留在缓存里", messages.containsAll(concurrent))
        assertTrue("缓存里不得出现未生产过的消息", messages.all { it in produced })
        val evicted = (0 until 100).map { i -> "prefill-$i" }.toSet()
        assertTrue("最旧的 100 条预填必须被逐出 (600 - 500)", messages.none { it in evicted })
    }

    @Test
    fun `concurrent throttled writes with distinct keys all get through once`() {
        now = 5_000L
        val threads = 8

        runConcurrently(threads) { index ->
            AppLogHub.appLogThrottled("节流-$index", throttleKey = "key-$index")
        }

        // 固定时钟 + 每线程独占一个键: 首写必须全部放行。
        // 同键竞争有意不断言: 那是 get/put 的检查-写入窗口, 不是这里要锁的契约。
        val messages = cached().map { it.message }
        assertEquals((0 until threads).map { "节流-$it" }.toSet(), messages.toSet())
        assertEquals("每个键只写一次", threads, messages.size)
    }

    @Test
    fun `concurrent addLog and clearLogs stays bounded and leaves the hub usable`() {
        val threads = 8
        val rounds = 50

        runConcurrently(threads) { index ->
            repeat(rounds) {
                if (index == 0) {
                    AppLogHub.clearLogs()
                } else {
                    AppLogHub.addLog("race-$index-$it", LogLevel.INFO)
                }
            }
        }

        assertTrue("replay 缓存永远不得超过 500 (实际 ${cached().size})", cached().size <= 500)
        AppLogHub.addLog("并发之后", LogLevel.INFO)
        assertEquals("并发阶段结束后 hub 必须仍可用", "并发之后", lastMessage())
    }

    /**
     * 固定线程池 + CountDownLatch 起跑门: 所有线程就位后同时开跑, 逐个有界 join。
     *
     * 线程异常不吞: 汇总后以 [AssertionError] (首个原因作 cause) 让用例失败;
     * 超时任务被取消, 线程池在 finally 里 `shutdownNow`, 不泄漏非守护线程。
     */
    private fun runConcurrently(
        threads: Int,
        task: (Int) -> Unit,
    ) {
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        try {
            val futures =
                (0 until threads).map { index ->
                    pool.submit(
                        Runnable {
                            start.await()
                            task(index)
                        },
                    )
                }
            start.countDown()
            val failures = futures.mapNotNull { it.failureOrNull() }
            if (failures.isNotEmpty()) {
                val first = failures.first()
                throw AssertionError("并发任务失败 ${failures.size}/$threads 条: ${first.message}", first)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** 有界 join: null = 正常完成; 任务异常返回其原因; 超时先取消再返回 TimeoutException。 */
    private fun Future<*>.failureOrNull(): Throwable? =
        try {
            get(5, TimeUnit.SECONDS)
            null
        } catch (e: ExecutionException) {
            e.cause ?: e
        } catch (e: TimeoutException) {
            cancel(true)
            e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            e
        }
}
