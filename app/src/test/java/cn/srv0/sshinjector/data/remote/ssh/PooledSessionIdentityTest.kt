package cn.srv0.sshinjector.data.remote.ssh

import com.jcraft.jsch.Session
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * `PooledSession` 的相等性契约 (AGENTS.md「lastOpenStallAtMs 必须是 body 属性」的回归防线)。
 *
 * - [PooledSession.lastOpenStallAtMs] 不得进入 equals/hashCode/构造参数: `pool.indexOf(pooled)`
 *   靠 equals 定位重建槽位, 一个会变化的构造参数会让它返回 -1 (被 `coerceAtLeast(0)` 吞成 0)
 *   → 重建打到错误槽位。
 * - 构造参数 (healthy/suspect/activeChannels/keepAliveJob/...) 仍参与 data class 的机械相等性。
 * - `activeChannels` 是 [AtomicInteger]: equals 按引用, 同计数不同实例也不相等。
 * - `copy()` 只复制构造参数, **不复制** body 属性 (lastOpenStallAtMs 回到 0)。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PooledSessionIdentityTest {
    private val sshSession: Session = mock()
    private val scope = TestScope()

    /**
     * 构造一个条目。[channels] 必须由调用方共享同一实例: data class 逐字段比较,
     * 两个"同参"条目的 [AtomicInteger] 各自为政时 equals 必然为 false。
     */
    private fun pooled(
        channels: AtomicInteger = AtomicInteger(0),
        healthy: Boolean = true,
        suspect: Boolean = false,
    ): PooledSession =
        PooledSession(
            session = sshSession,
            scope = scope,
            healthy = healthy,
            suspect = suspect,
            activeChannels = channels,
        )

    @Test
    fun `lastOpenStallAtMs is excluded from equals and hashCode`() {
        val channels = AtomicInteger(0)
        val first = pooled(channels = channels)
        val second = pooled(channels = channels)

        first.lastOpenStallAtMs = 1_234L
        second.lastOpenStallAtMs = 9_999L

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
    }

    @Test
    fun `pool indexOf still finds the slot after a stall is recorded`() {
        val pool = ConcurrentLinkedQueue<PooledSession>()
        val first = pooled()
        val sharedChannels = AtomicInteger(0)
        val second = pooled(channels = sharedChannels)
        pool.add(first)
        pool.add(second)

        second.lastOpenStallAtMs = 5_000L

        assertEquals(1, pool.indexOf(second))
        assertEquals(0, pool.indexOf(first))
        // 判别性探针: 与 second 的构造参数完全一致 (共享同一 AtomicInteger), 只有 stall 时间不同。
        // 若 lastOpenStallAtMs 是构造参数 → indexOf 返回 -1 → coerceAtLeast(0) 吞成 0
        // → 重建打到 first 的槽位。
        val probe = pooled(channels = sharedChannels).also { it.lastOpenStallAtMs = 9_999L }
        assertEquals(1, pool.indexOf(probe).coerceAtLeast(0))
    }

    @Test
    fun `constructor fields still participate in equality`() {
        val channels = AtomicInteger(0)
        val base = pooled(channels = channels)

        assertEquals(base, pooled(channels = channels))
        assertNotEquals(base, pooled(channels = channels, healthy = false))
        assertNotEquals(base, pooled(channels = channels, suspect = true))
        // activeChannels 是 AtomicInteger: 同计数但不同实例 → 不相等 (data class 的机械语义)
        assertNotEquals(pooled(channels = AtomicInteger(0)), pooled(channels = AtomicInteger(0)))
    }

    @Test
    fun `copy does not carry the body property`() {
        val original = pooled()
        original.lastOpenStallAtMs = 7_777L

        val copied = original.copy()

        // 实际行为: copy() 只复制构造参数, body 属性回到字段初始值 (0) —— 它不是深拷贝。
        assertEquals(0L, copied.lastOpenStallAtMs)
        // 原对象不受 copy 影响; 两者又因 lastOpenStallAtMs 不参与 equals 而相等。
        assertEquals(7_777L, original.lastOpenStallAtMs)
        assertEquals(original, copied)
    }

    @Test
    fun `mutating the stall time does not break hash based lookup`() {
        val entry = pooled()
        val hashBefore = entry.hashCode()
        val set = hashSetOf(entry)
        val map = hashMapOf(entry to "slot-0")

        entry.lastOpenStallAtMs = 42_000L

        assertEquals(hashBefore, entry.hashCode())
        assertTrue(set.contains(entry))
        assertEquals("slot-0", map[entry])
    }
}
