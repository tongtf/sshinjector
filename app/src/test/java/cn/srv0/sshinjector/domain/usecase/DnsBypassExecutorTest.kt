package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.obs.AppLogHub
import cn.srv0.sshinjector.domain.obs.AppMetrics
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.vpn.PacketProcessor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * dns-bypass 有界池的饱和策略 (资源泄漏流 L172, 审计 R1:
 * `docs/specs/next-phase/2026-12-23-scope-executor-audit.md` §5)。
 *
 * 旧实现 `Executors.newCachedThreadPool`: 无上限, 上游不应答时每条查询 (最长 5s socket
 * 超时) 各占一条默认栈线程。新实现固定 [VpnPacketRouting.DNS_BYPASS_THREADS] 条 daemon
 * 线程 + 有界队列, 满时拒绝并计数/告警。这里钉死:
 * - 正常提交照常执行, 线程名/daemon 属性不变, 不产生拒绝;
 * - 池 + 队列填满后, 再提交**立即返回** (调用方是 packetLoop, 绝不阻塞),
 *   计数 +1, 任务不执行;
 * - 同一节流窗口内只允许一条 WARNING, 窗口过后才放行下一条 (静态 key);
 * - 排空后池恢复, 新任务照常执行且不再计数。
 *
 * 全部有界等待 (闩锁 + `await(timeout)`), 不用 sleep 赌时序。任务被闩锁门住,
 * 所以"提交返回了"本身就证明它没有等待线程。
 */
class DnsBypassExecutorTest {
    @Before
    fun setUp() {
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    @After
    fun tearDown() {
        AppLogHub.resetForTest()
        AppMetrics.resetSession()
    }

    private fun newRouting(): VpnPacketRouting =
        VpnPacketRouting(
            packetProcessor = mock<PacketProcessor>(),
            writeToTun = { true },
            currentGeneration = { 0L },
            protectDatagramChannel = { null },
            log = { _, _ -> },
        )

    /** 占住一条 dns-bypass 线程直到 [release]; [started] 只在需要确认"已进入运行态"时传入。 */
    private class GatedTask(
        private val started: CountDownLatch?,
        private val release: CountDownLatch,
        private val finished: CountDownLatch,
    ) : Runnable {
        override fun run() {
            try {
                started?.countDown()
                release.await(AWAIT_SECONDS, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                finished.countDown()
            }
        }
    }

    /** 审计环里的 dns-bypass 拒绝告警数 (静态前缀)。 */
    private fun rejectionWarnings(): Int = AppLogHub.auditSnapshot().count { it.message.startsWith(REJECT_PREFIX) }

    @Test
    fun `normal submissions run on a daemon dns-bypass thread and are not counted`() {
        val routing = newRouting()
        val ran = CountDownLatch(1)
        val runner = AtomicReference<Thread?>()

        routing.submitDnsBypassTask {
            runner.set(Thread.currentThread())
            ran.countDown()
        }

        assertTrue("正常任务必须被执行", ran.await(5, TimeUnit.SECONDS))
        assertEquals("线程名必须保持 dns-bypass", "dns-bypass", runner.get()?.name)
        assertTrue("线程必须是 daemon (进程退出不被 DNS 绕过挂住)", runner.get()?.isDaemon == true)
        assertEquals("正常路径不得产生拒绝", 0L, routing.rejectedDnsBypassCount())
    }

    @Test(timeout = 30_000)
    fun `a full pool rejects immediately without blocking and recovers after drain`() {
        // 假时钟: 节流窗口的断言不依赖真实耗时
        var now = 1_000_000L
        AppLogHub.resetForTest { now }
        val routing = newRouting()
        val threads = VpnPacketRouting.DNS_BYPASS_THREADS
        val capacity = threads + VpnPacketRouting.DNS_BYPASS_QUEUE_CAPACITY
        val release = CountDownLatch(1)
        val started = CountDownLatch(threads)
        val done = CountDownLatch(capacity)
        val rejectedRan = CountDownLatch(1)
        try {
            // 全部任务被 [release] 门住: 填满 线程 + 队列 之前不允许任何一条完成。
            var accepted = 0
            while (routing.rejectedDnsBypassCount() == 0L && accepted <= capacity) {
                routing.submitDnsBypassTask(GatedTask(started, release, done))
                if (routing.rejectedDnsBypassCount() == 0L) accepted++
            }
            assertEquals("线程 + 队列全满之后才允许拒绝", capacity, accepted)
            assertTrue("全部工作线程必须已开始执行", started.await(5, TimeUnit.SECONDS))
            assertEquals("第一次拒绝必须计数", 1L, routing.rejectedDnsBypassCount())
            assertEquals("同一节流窗口内只允许一条 WARNING", 1, rejectionWarnings())

            // 池仍全满: 再提交。若实现阻塞 (或内联执行), 这里就是现场。
            val rejectStartNanos = System.nanoTime()
            routing.submitDnsBypassTask { rejectedRan.countDown() }
            val rejectElapsedMs = (System.nanoTime() - rejectStartNanos) / 1_000_000
            assertTrue(
                "拒绝必须立即返回 (packetLoop 不得被 DNS 饱和拖住), 实际 ${rejectElapsedMs}ms",
                rejectElapsedMs < 1_000,
            )
            assertEquals("第二次拒绝必须继续计数", 2L, routing.rejectedDnsBypassCount())
            assertEquals("窗口内不得重复告警", 1, rejectionWarnings())

            now += AppLogHub.APP_LOG_THROTTLE_MS
            routing.submitDnsBypassTask { rejectedRan.countDown() }
            assertEquals("窗口过后必须继续计数", 3L, routing.rejectedDnsBypassCount())
            assertEquals("窗口过后必须放行下一条告警", 2, rejectionWarnings())
        } finally {
            release.countDown()
        }

        assertTrue("已接受的任务必须全部完成", done.await(10, TimeUnit.SECONDS))
        assertEquals("被拒绝的任务绝不能执行 (更不得内联在调用方线程)", 1L, rejectedRan.count)
        assertTrue(
            "拒绝告警必须是 WARNING",
            AppLogHub
                .auditSnapshot()
                .filter { it.message.startsWith(REJECT_PREFIX) }
                .all { it.level == LogLevel.WARNING },
        )

        val afterRan = CountDownLatch(1)
        routing.submitDnsBypassTask { afterRan.countDown() }
        assertTrue("排空后池必须恢复", afterRan.await(5, TimeUnit.SECONDS))
        assertEquals("恢复后不得再计数", 3L, routing.rejectedDnsBypassCount())
    }

    private companion object {
        const val REJECT_PREFIX = "DNS 绕过任务被拒"

        /** 有界等待: 失败时最多等这么久, 不会挂住测试。 */
        const val AWAIT_SECONDS = 30L
    }
}
