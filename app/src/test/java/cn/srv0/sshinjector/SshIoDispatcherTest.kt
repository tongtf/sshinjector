package cn.srv0.sshinjector

import cn.srv0.sshinjector.domain.vpn.SshIoDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 验证 ssh-io 动态线程池在并发阻塞任务(模拟每个连接的回向阻塞读)下能增长覆盖,
 * 不会因固定小池而排队导致无响应。
 *
 * **两段式闩锁**: 每个任务先 `started.countDown()` 再 `release.await()` —— 单线程池下
 * 只有 1 个任务能进入 await, `started` 永远到不了 40 → 用例在 5s 内有界失败, 而不是
 * "任务都在排队但 done 也会到齐"的假绿 (旧写法只有一个 startLatch, 排队同样能绿灯)。
 */
class SshIoDispatcherTest {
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
}
