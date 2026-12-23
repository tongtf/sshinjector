package cn.srv0.sshinjector.data.remote.ssh

import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * `PooledSession` 的相等性/复制契约 (AGENTS.md「可变的构造参数会让 `pool.indexOf` 失配」的回归防线)。
 *
 * - 身份 = `session` + `scope`: 只有这两个主构造参数进入 equals/hashCode/copy。
 * - 全部可变状态 ([PooledSession.keepAliveJob] / [PooledSession.healthy] /
 *   [PooledSession.reconnecting] / [PooledSession.suspect] /
 *   [PooledSession.lastOpenStallAtMs] / [PooledSession.activeChannels]) 是 body 属性,
 *   在**每个字段变化后** `pool.indexOf` 都必须仍能定位正确槽位。
 * - `copy()` 只复制身份, 可变状态全部独立 (stall 回到 0、计数器是全新实例、健康标记回默认);
 *   [PooledSession.copyPreservingStall] 是保留迟滞时间的显式替代。
 * - 每条条目的 [PooledSession.activeChannels] 互相独立, 不因构造/copy 而共享。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PooledSessionIdentityTest {
    private val sshSession: Session = mock()
    private val scope = TestScope()

    /**
     * 构造一个条目。[entryScope] 需要显式区分时条目才互不相等: activeChannels 已不参与
     * equals, 同参条目会相等, 而 `ConcurrentLinkedQueue.indexOf` 只认第一个匹配项。
     */
    private fun pooled(
        entryScope: CoroutineScope = scope,
        healthy: Boolean = true,
        suspect: Boolean = false,
    ): PooledSession =
        PooledSession(
            session = sshSession,
            scope = entryScope,
            healthy = healthy,
            suspect = suspect,
        )

    @Test
    fun `body properties are excluded from equals and hashCode`() {
        val first = pooled()
        val second = pooled()

        first.lastOpenStallAtMs = 1_234L
        second.lastOpenStallAtMs = 9_999L
        first.activeChannels.set(3)
        second.activeChannels.set(7)
        first.keepAliveJob = Job()
        second.keepAliveJob = Job()
        first.healthy = false
        second.reconnecting = true
        first.suspect = true

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
    }

    @Test
    fun `pool indexOf still finds the slot after every mutable field changes`() {
        val pool = ConcurrentLinkedQueue<PooledSession>()
        val entry = pooled()
        pool.add(entry)
        // 判别性探针: 身份字段 (session/scope) 相同、可变字段全默认。
        // 任一可变字段若回到构造参数, 它变化后探针就不再相等 → indexOf 返回 -1。
        val probe = pooled()

        fun assertStillFound(field: String) {
            assertEquals("after $field: entry", 0, pool.indexOf(entry))
            assertEquals("after $field: probe", 0, pool.indexOf(probe))
        }

        entry.keepAliveJob = Job()
        assertStillFound("keepAliveJob")
        entry.healthy = false
        assertStillFound("healthy")
        entry.reconnecting = true
        assertStillFound("reconnecting")
        entry.suspect = true
        assertStillFound("suspect")
        entry.lastOpenStallAtMs = 5_000L
        assertStillFound("lastOpenStallAtMs")
        entry.activeChannels.set(9)
        assertStillFound("activeChannels")
    }

    @Test
    fun `pool indexOf still finds the slot after a stall is recorded`() {
        val pool = ConcurrentLinkedQueue<PooledSession>()
        val first = pooled(entryScope = TestScope())
        val second = pooled(entryScope = TestScope())
        pool.add(first)
        pool.add(second)

        second.lastOpenStallAtMs = 5_000L
        second.activeChannels.set(2)

        assertEquals(1, pool.indexOf(second))
        assertEquals(0, pool.indexOf(first))
    }

    @Test
    fun `pool indexOf matches on constructor identity, not on body properties`() {
        val pool = ConcurrentLinkedQueue<PooledSession>()
        val entry = pooled()
        pool.add(entry)
        entry.lastOpenStallAtMs = 5_000L
        entry.activeChannels.set(3)

        assertEquals(0, pool.indexOf(entry))

        // 判别性探针: 与 entry 构造参数完全一致, 只有 stall 时间和计数器不同。
        // 若 lastOpenStallAtMs 是构造参数 → indexOf 返回 -1 → coerceAtLeast(0) 吞成 0
        // → 重建打到错误的槽位。
        val probe =
            pooled().also {
                it.lastOpenStallAtMs = 9_999L
                it.activeChannels.set(9)
            }
        assertEquals(0, pool.indexOf(probe))
    }

    @Test
    fun `constructor fields still participate in equality`() {
        val base = pooled()

        assertEquals(base, pooled())
        // 身份字段 (session/scope) 仍参与 equals: 不同 scope 的条目必须可区分。
        assertNotEquals(base, pooled(entryScope = TestScope()))
    }

    @Test
    fun `mutable state does not participate in equality`() {
        val base = pooled()

        // 兼容构造器把旧构造参数写进 body 属性后, 它们与直接赋值一样不参与 equals。
        assertEquals(base, pooled(healthy = false))
        assertEquals(base, pooled(suspect = true))
        assertEquals(base, pooled().also { it.reconnecting = true })
        assertEquals(base, pooled().also { it.keepAliveJob = Job() })
    }

    @Test
    fun `active channel counters are independent per entry`() {
        val first = pooled()
        val second = pooled()

        assertNotSame(first.activeChannels, second.activeChannels)
        first.activeChannels.incrementAndGet()
        first.activeChannels.incrementAndGet()

        assertEquals(2, first.activeChannels.get())
        assertEquals(0, second.activeChannels.get())
    }

    @Test
    fun `copy resets body properties and does not share the counter`() {
        val original = pooled()
        original.lastOpenStallAtMs = 7_777L
        original.activeChannels.set(4)
        original.healthy = false
        original.reconnecting = true
        original.suspect = true
        original.keepAliveJob = Job()

        val copied = original.copy()

        // copy() 只复制身份 (session/scope): 全部可变状态回到字段初始值。
        assertEquals(0L, copied.lastOpenStallAtMs)
        assertEquals(0, copied.activeChannels.get())
        assertNotSame(original.activeChannels, copied.activeChannels)
        assertTrue(copied.healthy)
        assertFalse(copied.reconnecting)
        assertFalse(copied.suspect)
        assertNull(copied.keepAliveJob)
        copied.activeChannels.incrementAndGet()
        assertEquals(4, original.activeChannels.get())
        // 原对象不受 copy 影响; 两者又因可变状态不参与 equals 而相等。
        assertEquals(7_777L, original.lastOpenStallAtMs)
        assertFalse(original.healthy)
        assertEquals(original, copied)
    }

    @Test
    fun `copyPreservingStall keeps the stall time but still gets a fresh counter`() {
        val original = pooled()
        original.lastOpenStallAtMs = 8_888L
        original.activeChannels.set(2)

        val copied = original.copyPreservingStall()

        assertEquals(8_888L, copied.lastOpenStallAtMs)
        assertNotSame(original.activeChannels, copied.activeChannels)
        assertEquals(0, copied.activeChannels.get())
        copied.activeChannels.incrementAndGet()
        assertEquals(2, original.activeChannels.get())
    }

    @Test
    fun `compatibility constructor adopts an injected counter`() {
        val injected = AtomicInteger(5)
        val keepAlive = Job()

        val entry =
            PooledSession(
                session = sshSession,
                scope = scope,
                keepAliveJob = keepAlive,
                healthy = false,
                suspect = true,
                activeChannels = injected,
            )

        assertSame(injected, entry.activeChannels)
        assertSame(keepAlive, entry.keepAliveJob)
        assertFalse(entry.healthy)
        assertTrue(entry.suspect)
        injected.incrementAndGet()
        assertEquals(6, entry.activeChannels.get())
        // 注入的计数器同样不参与 equals: 与主构造器建出的同参条目相等。
        assertEquals(pooled(), entry)
    }

    @Test
    fun `mutating body properties does not break hash based lookup`() {
        val entry = pooled()
        val hashBefore = entry.hashCode()
        val set = hashSetOf(entry)
        val map = hashMapOf(entry to "slot-0")

        entry.lastOpenStallAtMs = 42_000L
        entry.activeChannels.set(9)

        assertEquals(hashBefore, entry.hashCode())
        assertTrue(set.contains(entry))
        assertEquals("slot-0", map[entry])
    }
}
