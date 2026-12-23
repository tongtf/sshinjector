package cn.srv0.sshinjector.domain.obs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
 * 锁这些契约: 节流窗口/键语义 (默认键 = 整条 message); 同键并发只放行一次; 时钟回拨不缩短
 * 已建立的窗口; 修剪只删过期窗口、硬上限只在"插入前 > 2048"时清表; replay 上限 500; clear
 * 语义; 级别与写入侧时间戳原样保留; AppMetrics 只在唯一出口计数; 慢订阅者导致的 tryEmit
 * 失败被计数。
 *
 * 并发用例: 固定线程池 + CountDownLatch 起跑门 + 有界 `Future.get(5s)`, 线程异常汇总成
 * AssertionError。它们都依赖一个前提: **测试期间没有订阅者** (无订阅者时 tryEmit 恒成功,
 * replay 缓存是唯一副本) —— 例外只有 tryEmit 失败计数相关用例, 它们刻意挂一个卡住的
 * 订阅者并在用例内取消; 将来若在其它用例里加 collector, 那些用例必须重新设计。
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

    /**
     * 灌 [count] 条互不相同的新鲜节流窗口 (窗口 = Long.MAX_VALUE, 正常节流永不过期):
     * 只有修剪/硬上限清表能删除它们, 表大小的边界行为因此可以被单独观测。
     */
    private fun fillFreshThrottleEntries(count: Int) {
        repeat(count) { i ->
            AppLogHub.appLogThrottled("m$i", windowMs = Long.MAX_VALUE, throttleKey = "k$i")
        }
    }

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
    fun `a backwards clock jump never shortens an existing window`() {
        now = 100_000L
        AppLogHub.appLogThrottled("回拨")
        now = 1_000L
        AppLogHub.appLogThrottled("回拨")
        assertEquals("回拨期间不得放行", 1, cached().size)
        now = 105_000L
        AppLogHub.appLogThrottled("回拨")
        assertEquals("窗口仍从 100_000 起算 (起点若被回拨值覆盖, 这里距它已 104s, 会误放行)", 1, cached().size)
        now = 110_000L
        AppLogHub.appLogThrottled("回拨")
        assertEquals("恰好一个窗口后放行", 2, cached().size)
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
    fun `prune past 512 removes only entries older than the prune window`() {
        now = 0L
        fillFreshThrottleEntries(512)
        now = 1L
        AppLogHub.appLogThrottled("boundary", windowMs = Long.MAX_VALUE, throttleKey = "boundary")
        // 插入前 513 条 > 512: 下一次放行进修剪。old* 的 now-value = 60_001 (> 60s → 删),
        // boundary 恰好 60_000 (不满足严格 > → 保留)。
        now = 60_001L
        AppLogHub.appLogThrottled("trigger", windowMs = Long.MAX_VALUE, throttleKey = "trigger")
        AppLogHub.appLogThrottled("boundary 仍节流", windowMs = Long.MAX_VALUE, throttleKey = "boundary")
        assertEquals("恰好 60s 的新鲜窗口不得被修剪 (判据是严格大于)", "trigger", lastMessage())
        AppLogHub.appLogThrottled("old 重新放行", windowMs = Long.MAX_VALUE, throttleKey = "k0")
        assertEquals("过期窗口必须被修剪, 老键重新放行", "old 重新放行", lastMessage())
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
    fun `hard cap boundary - exactly 2048 entries never clears`() {
        // 文档口径 (appLogThrottled 内注释): 硬上限判据用"插入前"的表大小,
        // 只有插入前 > 2048 才清表。
        fillFreshThrottleEntries(2048)
        AppLogHub.appLogThrottled("probe", windowMs = Long.MAX_VALUE, throttleKey = "probe")
        AppLogHub.appLogThrottled("仍在窗口", windowMs = Long.MAX_VALUE, throttleKey = "k0")
        assertEquals("插入前恰好 2048 条时不得清表: 老键必须仍被节流", "probe", lastMessage())
    }

    @Test
    fun `hard cap clears at 2049 pre-insert entries and resets the triggering key's own window`() {
        fillFreshThrottleEntries(2049)
        // 插入前 2049 > 2048 → 本次放行的写入在落日志之前整表 clear (文档行为)。
        AppLogHub.appLogThrottled("trigger", windowMs = Long.MAX_VALUE, throttleKey = "trigger")
        assertEquals("trigger", lastMessage())
        // 关键语义: 刚写入的 trigger 自己的窗口也被清掉, 同一时钟再调一次必须再次放行。
        AppLogHub.appLogThrottled("trigger", windowMs = Long.MAX_VALUE, throttleKey = "trigger")
        assertEquals(
            "清表连刚建立的窗口一起清 (文档行为), 同键同钟第二次必须再放行",
            2,
            cached().count { it.message == "trigger" },
        )
        // 整表都空了: 更老的键同样放行。
        AppLogHub.appLogThrottled("k0 复活", windowMs = Long.MAX_VALUE, throttleKey = "k0")
        assertEquals("k0 复活", lastMessage())
    }

    @Test
    fun `windows written after a hard cap clear survive normally`() {
        fillFreshThrottleEntries(2049)
        AppLogHub.appLogThrottled("trigger", windowMs = Long.MAX_VALUE, throttleKey = "trigger")
        now = 1_000L
        AppLogHub.appLogThrottled("fresh")
        now = 10_999L
        AppLogHub.appLogThrottled("fresh")
        assertEquals("清表后新窗口照常生效 (默认窗口内不得放行)", 1, cached().count { it.message == "fresh" })
        now = 11_000L
        AppLogHub.appLogThrottled("fresh")
        assertEquals("恰好一个默认窗口后放行", 2, cached().count { it.message == "fresh" })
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
        // 同键竞争由 `concurrent throttled writes with the same key emit exactly once` 单独锁死。
        val messages = cached().map { it.message }
        assertEquals((0 until threads).map { "节流-$it" }.toSet(), messages.toSet())
        assertEquals("每个键只写一次", threads, messages.size)
    }

    @Test
    fun `concurrent throttled writes with the same key emit exactly once`() {
        now = 5_000L
        val threads = 8

        // 固定时钟 + 同一个键: compute 的读-判-写是原子的, 谁先到都只能放行一次。
        runConcurrently(threads) {
            AppLogHub.appLogThrottled("同键并发", throttleKey = "same-key")
        }

        assertEquals("同一 key 在同一窗口内只能放行一次", listOf("同键并发"), cached().map { it.message })
    }

    @Test
    fun `concurrent overflow pruning keeps fresh windows and the hard cap only clears past 2048 entries`() {
        now = 1_000L
        val threads = 8
        val perThread = 200

        runConcurrently(threads) { t ->
            repeat(perThread) { i ->
                AppLogHub.appLogThrottled("m-$t-$i", windowMs = Long.MAX_VALUE, throttleKey = "k-$t-$i")
            }
        }
        // 1600 条 > 512: 后续每次放行都会进修剪路径, 但全部同 now = 新鲜 → 一条都不许删。
        runConcurrently(threads) { t ->
            repeat(perThread) { i ->
                AppLogHub.appLogThrottled("dup-$t-$i", windowMs = Long.MAX_VALUE, throttleKey = "k-$t-$i")
            }
        }
        assertTrue("新鲜窗口被 prune 误删", cached().none { it.message.startsWith("dup-") })

        // 补齐到恰好 2048 条, 再插一条: 插入前 = 2048, 不满足 "> 2048" → 不得清表。
        repeat(448) { i ->
            AppLogHub.appLogThrottled("fill-$i", windowMs = Long.MAX_VALUE, throttleKey = "fill-$i")
        }
        AppLogHub.appLogThrottled("probe", windowMs = Long.MAX_VALUE, throttleKey = "probe")
        AppLogHub.appLogThrottled("仍在窗口", windowMs = Long.MAX_VALUE, throttleKey = "k-0-0")
        assertEquals("恰好 2048 条时不得清表", "probe", lastMessage())

        // 插入前 2049 条 > 2048 → 整表清空, 老键重新放行。
        AppLogHub.appLogThrottled("overflow", windowMs = Long.MAX_VALUE, throttleKey = "overflow")
        AppLogHub.appLogThrottled("清表后放行", windowMs = Long.MAX_VALUE, throttleKey = "k-0-0")
        assertEquals("超过 2048 必须整表清空", "清表后放行", lastMessage())
    }

    @Test
    fun `tryEmit failures are counted while a slow subscriber keeps the buffer full`() =
        runBlocking {
            val gate = CountDownLatch(1)
            val firstReceived = CountDownLatch(1)
            val subscriber =
                launch(Dispatchers.Default) {
                    AppLogHub.logFlow.collect {
                        firstReceived.countDown()
                        gate.await()
                    }
                }
            try {
                AppLogHub.addLog("首条", LogLevel.INFO)
                assertTrue("订阅者必须在 5s 内开始接收", firstReceived.await(5, TimeUnit.SECONDS))
                // 订阅者卡在 gate 上不再消费: replay(500)+extra(10) 的缓冲灌满后 tryEmit 必须失败。
                repeat(1_000) { i -> AppLogHub.addLog("积压-$i", LogLevel.INFO) }
                val failures = AppLogHub.emitFailureCount()
                assertTrue("缓冲满之后 tryEmit 失败必须被计数 (实际 $failures)", failures > 0)
                assertTrue("失败数不得超过总写入数", failures <= 1_000)
            } finally {
                gate.countDown()
                subscriber.cancelAndJoin()
            }
            // 订阅者退出后缓冲重新可写: 成功写入不得再增加失败计数。
            val before = AppLogHub.emitFailureCount()
            AppLogHub.addLog("恢复", LogLevel.INFO)
            assertEquals(before, AppLogHub.emitFailureCount())
            assertEquals("恢复", lastMessage())
        }

    @Test
    fun `a hard cap clear never resets the emit failure counter`() =
        runBlocking {
            val gate = CountDownLatch(1)
            val firstReceived = CountDownLatch(1)
            val subscriber =
                launch(Dispatchers.Default) {
                    AppLogHub.logFlow.collect {
                        firstReceived.countDown()
                        gate.await()
                    }
                }
            try {
                AppLogHub.addLog("首条", LogLevel.INFO)
                assertTrue("订阅者必须在 5s 内开始接收", firstReceived.await(5, TimeUnit.SECONDS))
                repeat(1_000) { i -> AppLogHub.addLog("积压-$i", LogLevel.INFO) }
                assertTrue("缓冲满之后必须有 tryEmit 失败计数", AppLogHub.emitFailureCount() > 0)
            } finally {
                gate.countDown()
                subscriber.cancelAndJoin()
            }
            // 订阅者退出后缓冲恢复可写: 成功写入不得再增加失败计数。
            val beforeRecovery = AppLogHub.emitFailureCount()
            AppLogHub.addLog("恢复", LogLevel.INFO)
            assertEquals("恢复后不得再增加失败计数", beforeRecovery, AppLogHub.emitFailureCount())
            val failuresBeforeClear = AppLogHub.emitFailureCount()
            fillFreshThrottleEntries(2049)
            AppLogHub.appLogThrottled("overflow", windowMs = Long.MAX_VALUE, throttleKey = "overflow")
            // 先证明硬上限 clear 真的发生了, 否则下面的计数断言没有意义。
            AppLogHub.appLogThrottled("k0 复活", windowMs = Long.MAX_VALUE, throttleKey = "k0")
            assertEquals("k0 复活", lastMessage())
            assertEquals(
                "整表 clear 只清节流表, 不得复位 tryEmit 失败计数",
                failuresBeforeClear,
                AppLogHub.emitFailureCount(),
            )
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

    @Test
    fun `audit keeps warning and error in addition to the normal flow`() {
        now = 1L
        AppLogHub.addLog("info", LogLevel.INFO)
        AppLogHub.addLog("warn-1", LogLevel.WARNING)
        AppLogHub.addLog("debug", LogLevel.DEBUG)
        AppLogHub.addLog("success", LogLevel.SUCCESS)
        now = 2L
        AppLogHub.addLog("error-1", LogLevel.ERROR)

        assertEquals(
            "审计环只收 WARNING/ERROR, 且保持写入顺序",
            listOf(
                LogLine(1L, LogLevel.WARNING, "warn-1"),
                LogLine(2L, LogLevel.ERROR, "error-1"),
            ),
            AppLogHub.auditSnapshot(),
        )
        assertEquals("普通流不受影响: 全部级别都进 replay", 5, cached().size)
        assertEquals(0L, AppLogHub.auditDroppedCount())
    }

    @Test
    fun `info debug and success never enter the audit ring`() {
        repeat(50) { i ->
            AppLogHub.addLog("i$i", LogLevel.INFO)
            AppLogHub.addLog("d$i", LogLevel.DEBUG)
            AppLogHub.addLog("s$i", LogLevel.SUCCESS)
        }
        assertTrue("非故障级别不得进审计环", AppLogHub.auditSnapshot().isEmpty())
        assertEquals(0L, AppLogHub.auditDroppedCount())
    }

    @Test
    fun `audit ring is capped, evicts oldest first and counts every eviction`() {
        val cap = AppLogHub.AUDIT_RING_CAPACITY
        val overflow = 10
        repeat(cap + overflow) { i ->
            now = i.toLong()
            AppLogHub.addLog("w$i", if (i % 2 == 0) LogLevel.WARNING else LogLevel.ERROR)
        }
        val snapshot = AppLogHub.auditSnapshot()
        assertEquals("审计环容量固定", cap, snapshot.size)
        assertEquals(
            "最旧的 $overflow 条被淘汰, 保留旧→新的连续后缀",
            (overflow until cap + overflow).map { "w$it" },
            snapshot.map { it.message },
        )
        assertEquals("淘汰必须可数", overflow.toLong(), AppLogHub.auditDroppedCount())

        now = 100_000L
        AppLogHub.addLog("newest", LogLevel.WARNING)
        assertEquals("再写一条又淘汰一条", overflow + 1L, AppLogHub.auditDroppedCount())
        assertEquals("newest", AppLogHub.auditSnapshot().last().message)
        assertEquals(cap, AppLogHub.auditSnapshot().size)
    }

    @Test
    fun `clearLogs clears the replay cache, the audit ring and the dropped counter`() {
        repeat(AppLogHub.AUDIT_RING_CAPACITY + 3) { i -> AppLogHub.addLog("w$i", LogLevel.WARNING) }
        assertEquals(3L, AppLogHub.auditDroppedCount())
        AppLogHub.clearLogs()
        assertTrue(cached().isEmpty())
        assertTrue("clearLogs 必须同时清审计环", AppLogHub.auditSnapshot().isEmpty())
        assertEquals("空环上不得残留淘汰计数", 0L, AppLogHub.auditDroppedCount())
        AppLogHub.addLog("after", LogLevel.ERROR)
        assertEquals(listOf("after"), AppLogHub.auditSnapshot().map { it.message })
    }

    @Test
    fun `resetForTest clears the audit ring and the dropped counter`() {
        repeat(AppLogHub.AUDIT_RING_CAPACITY + 1) { i -> AppLogHub.addLog("w$i", LogLevel.WARNING) }
        assertEquals(1L, AppLogHub.auditDroppedCount())
        AppLogHub.resetForTest { now }
        assertTrue(AppLogHub.auditSnapshot().isEmpty())
        assertEquals(0L, AppLogHub.auditDroppedCount())
    }

    @Test
    fun `warning and error survive the normal buffer being full behind a slow subscriber`() =
        runBlocking {
            val gate = CountDownLatch(1)
            val firstReceived = CountDownLatch(1)
            val subscriber =
                launch(Dispatchers.Default) {
                    AppLogHub.logFlow.collect {
                        firstReceived.countDown()
                        gate.await()
                    }
                }
            try {
                AppLogHub.addLog("首条", LogLevel.INFO)
                assertTrue("订阅者必须在 5s 内开始接收", firstReceived.await(5, TimeUnit.SECONDS))
                // 订阅者卡在 gate 上: replay(500)+extra(10) 灌满后普通流的 tryEmit 必然失败。
                repeat(1_000) { i -> AppLogHub.addLog("warn-$i", LogLevel.WARNING) }
                assertTrue("前提: 普通缓冲必须已满 (tryEmit 失败)", AppLogHub.emitFailureCount() > 0)
                val cap = AppLogHub.AUDIT_RING_CAPACITY
                assertEquals("审计环容量固定, 不随普通缓冲失败而丢", cap, AppLogHub.auditSnapshot().size)
                assertEquals(1_000L - cap, AppLogHub.auditDroppedCount())
                assertEquals(
                    "保留的是最新的 $cap 条 (旧→新)",
                    (1_000 - cap until 1_000).map { "warn-$it" },
                    AppLogHub.auditSnapshot().map { it.message },
                )
                val failuresBefore = AppLogHub.emitFailureCount()
                AppLogHub.addLog("隧道全丢", LogLevel.ERROR)
                assertEquals("前提: ERROR 同样被普通缓冲拒收", failuresBefore + 1, AppLogHub.emitFailureCount())
                assertEquals("缓冲满的 ERROR 仍必须进审计环", "隧道全丢", AppLogHub.auditSnapshot().last().message)
                assertEquals("ERROR 也挤掉一条最旧", 1_000L - cap + 1, AppLogHub.auditDroppedCount())
            } finally {
                gate.countDown()
                subscriber.cancelAndJoin()
            }
        }

    @Test
    fun `concurrent audit writes and snapshots stay consistent`() {
        val writers = 4
        val readers = 4
        val perThread = 200
        val total = writers * perThread
        val cap = AppLogHub.AUDIT_RING_CAPACITY
        val produced = (0 until writers).flatMap { t -> (0 until perThread).map { i -> "c-$t-$i" } }.toSet()

        runConcurrently(writers + readers) { index ->
            if (index < writers) {
                repeat(perThread) { i ->
                    AppLogHub.addLog("c-$index-$i", if (i % 4 == 0) LogLevel.ERROR else LogLevel.WARNING)
                }
            } else {
                var previousSize = 0
                repeat(perThread) {
                    val snapshot = AppLogHub.auditSnapshot()
                    assertTrue("容量必须被守住", snapshot.size <= cap)
                    assertTrue("无清空时环大小只增不减 (无锁读会看到回退)", snapshot.size >= previousSize)
                    assertTrue("只包含写过的故障行", snapshot.all { it.message in produced })
                    previousSize = snapshot.size
                }
            }
        }

        val snapshot = AppLogHub.auditSnapshot()
        assertEquals(cap, snapshot.size)
        assertEquals("每条要么在环里, 要么被计数淘汰", total.toLong(), snapshot.size + AppLogHub.auditDroppedCount())
        assertEquals("环内不得有重复", snapshot.size, snapshot.map { it.message }.toSet().size)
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
