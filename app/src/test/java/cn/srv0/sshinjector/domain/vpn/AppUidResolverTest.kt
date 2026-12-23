package cn.srv0.sshinjector.domain.vpn

import android.content.Context
import android.net.ConnectivityManager
import cn.srv0.sshinjector.testing.awaitUntil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ④ 按应用归属的反查器纪律 (不需要真机也不需要真 VPN):
 *
 * - **降级**: 拿不到系统服务 / 平台不给归属时静默返回 null, 绝不抛 (数据面每连接一次调用,
 *   一次抛异常就会顺着 `closeTcpConnection` 冒到 packetLoop);
 * - **有界**: `lookup` 只入队 + 计数, 队列满了丢弃而不是堆积;
 * - **NONE**: 测试替身完全不产生工作。
 *
 * 真机上的"到底能不能拿到 uid"由 `AppUidProbe` (统计页顶栏 `i`) 回答, 这里只锁本地不变量。
 */
class AppUidResolverTest {
    private val src = InetAddress.getByName("10.0.0.2").address
    private val dst = InetAddress.getByName("93.184.216.34").address

    @Test
    fun `resolveOnce returns null when the platform service is unavailable`() {
        // mock Context 的 getSystemService 返回 null → 平台能力缺失的等价形态
        val resolver = ConnectivityAppUidResolver(mock())
        assertNull("无服务时必须静默返回 null", resolver.resolveOnce(src, 41000, dst, 443))
    }

    @Test
    fun `lookup without a platform service never throws and counts the query`() {
        val resolver = ConnectivityAppUidResolver(mock())

        resolver.lookup(src, 41000, dst, 443) { fail("拿不到归属时不得回调") }

        assertTrue("查询必须同步计数: ${resolver.diagnostics()}", resolver.diagnostics().contains("/1 查询"))
        awaitDiagnostics(resolver, "无归属 1")
    }

    @Test
    fun `NONE resolver is a silent no-op`() {
        AppUidResolver.NONE.lookup(src, 41000, dst, 443) { fail("NONE 不得回调") }
        assertEquals("NONE 不产出诊断段", "", AppUidResolver.NONE.diagnostics())
    }

    @Test
    fun `a platform SecurityException is counted and pauses instead of crashing`() {
        val cm = mock<ConnectivityManager>()
        whenever(cm.getConnectionOwnerUid(anyInt(), any(), any()))
            .thenThrow(SecurityException("not the active VpnService"))
        val resolver = ConnectivityAppUidResolver(contextWith(cm))

        resolver.lookup(src, 41000, dst, 443) { fail("被拒时不得回调") }

        awaitDiagnostics(resolver, "被拒 1")
        assertTrue(
            "拒绝必须是\"暂停窗口\"而不是永久停用: ${resolver.diagnostics()}",
            resolver.diagnostics().contains("暂停"),
        )
    }

    @Test
    fun `the deny window reopens so a disconnect cannot kill the feature forever`() {
        // 时钟注入 → 完全确定性 (不 sleep 30s)
        var now = 1_000L
        val window = DisableWindow(windowMs = 30_000L) { now }

        assertEquals("初始未暂停", false, window.isActive())
        assertTrue("窗口内第一次拒绝必须报告 (调用方据此只打一条日志)", window.trip("SecurityException"))
        assertFalse("同窗口内后续拒绝静默", window.trip("SecurityException"))
        assertTrue(window.isActive())

        now += 29_999L
        assertTrue("窗口未到仍然暂停", window.isActive())

        now += 1L
        assertFalse("窗口到期必须自动恢复: 断开瞬间的 SecurityException 不能杀死功能", window.isActive())
        assertEquals(0L, window.remainingMs())
        assertTrue("恢复后再次被拒要能重新报告", window.trip("SecurityException"))
    }

    @Test
    fun `a request always completes even without platform capability`() =
        runBlocking {
            val resolver = ConnectivityAppUidResolver(mock())
            val done = CountDownLatch(1)
            var received: Int? = null

            val handle = resolver.request(src, 41000, dst, 443)
            handle.onComplete {
                received = it
                done.countDown()
            }

            assertTrue(
                "句柄必须完成 (无能力也给 NO_UID), 否则统计侧永远等不到回调",
                done.await(2, TimeUnit.SECONDS),
            )
            assertEquals("未命中必须是 NO_UID", AppUidResolver.NO_UID, received)
            assertEquals("await 与 onComplete 必须给同一个值", AppUidResolver.NO_UID, handle.await(1_000))
        }

    @Test
    fun `onComplete receives the resolved uid when the platform answers`() {
        val cm = mock<ConnectivityManager>()
        whenever(cm.getConnectionOwnerUid(anyInt(), any(), any())).thenReturn(10123)
        val resolver = ConnectivityAppUidResolver(contextWith(cm))
        val done = CountDownLatch(1)
        var received: Int? = null

        resolver.request(src, 41000, dst, 443).onComplete {
            received = it
            done.countDown()
        }

        assertTrue("平台可用时必须真的回调 (统计侧靠 onComplete 拿结果)", done.await(2, TimeUnit.SECONDS))
        assertEquals(10123, received)
        // 命中计数在 complete 之前累加, 所以回调已触发 = 诊断已落账
        assertTrue("命中必须计数: ${resolver.diagnostics()}", resolver.diagnostics().contains("命中 1/1 查询"))
    }

    @Test
    fun `await returns the resolved uid once completed`() =
        runBlocking {
            val handle = ConnectivityAppUidResolver.PendingUidRequest()
            handle.complete(10123)

            assertEquals(10123, handle.await(1_000))
        }

    @Test
    fun `await is bounded and yields NO_UID on timeout`() =
        runBlocking {
            val handle = ConnectivityAppUidResolver.PendingUidRequest()
            val startedAt = System.currentTimeMillis()

            val uid = handle.await(30)

            assertEquals(AppUidResolver.NO_UID, uid)
            val elapsed = System.currentTimeMillis() - startedAt
            assertTrue("超时必须真的有界返回 (实际 ${elapsed}ms)", elapsed < 2_000)
        }

    @Test
    fun `onComplete fires when the request completes later`() {
        val handle = ConnectivityAppUidResolver.PendingUidRequest()
        var received: Int? = null

        handle.onComplete { received = it }
        assertNull("未完成时不得回调", received)

        handle.complete(10100)
        assertEquals(10100, received)
    }

    @Test
    fun `onComplete fires immediately when already completed`() {
        val handle = ConnectivityAppUidResolver.PendingUidRequest()
        handle.complete(10101)

        var received: Int? = null
        handle.onComplete { received = it }

        assertEquals("先完成再注册也必须回调 (统计侧依赖这条)", 10101, received)
    }

    private fun contextWith(cm: ConnectivityManager): Context {
        val context = mock<Context>()
        whenever(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(cm)
        return context
    }

    /**
     * 有界等待异步那一半落账 (查询在单线程池里跑, 计数不是同步的)。
     * 等待走 harness 的 [awaitUntil] (deadline + 条件驱动, 禁止无界 while / sleep, 见 AGENTS「Tests」);
     * 超时仍保留原信息里的最终诊断串, 否则只知道"没等到"、不知道当时记了什么。
     */
    private fun awaitDiagnostics(
        resolver: AppUidResolver,
        needle: String,
    ) {
        try {
            awaitUntil(5_000, "$needle 必须在 5s 内出现") { resolver.diagnostics().contains(needle) }
        } catch (e: AssertionError) {
            throw AssertionError("$needle 必须在 5s 内出现: ${resolver.diagnostics()}", e)
        }
    }
}
