package cn.srv0.sshinjector.domain.vpn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 单槽背压: 后来的数据不能越过/覆盖先挂起的数据 (否则 TCP 上行静默丢字节, 所有计数仍为 0)。 */
class BackpressureGateTest {
    @Test
    fun `queued data drains in arrival order without overwrite`() =
        runBlocking {
            var blocked = 0
            var resumed = 0
            val gate =
                BackpressureGate(
                    capacity = 1,
                    lock = Any(),
                    onBlocked = { blocked++ },
                    onResumed = { resumed++ },
                )

            val a = byteArrayOf(1)
            val b = byteArrayOf(2)
            val c = byteArrayOf(3)
            assertTrue("A 进 Channel", gate.enqueue(a))
            assertFalse("B 挂单槽", gate.enqueue(b))
            assertFalse("C 进后备队列 (旧实现在这里覆盖 B)", gate.enqueue(c))

            assertEquals(1, blocked)
            assertEquals(1.toByte(), gate.outgoing.tryReceive().getOrNull()!![0])
            gate.resumeIfSpace()
            assertEquals("B 必须先于 C 回填", 2.toByte(), gate.outgoing.tryReceive().getOrNull()!![0])
            gate.resumeIfSpace()
            assertEquals("C 随后回填", 3.toByte(), gate.outgoing.tryReceive().getOrNull()!![0])
            assertTrue("全部排空后必须恢复 OP_READ", gate.outgoing.tryReceive().isFailure)
            assertEquals(1, resumed)
        }

    @Test
    fun `does not resume reads while backlog still has data`() =
        runBlocking {
            var resumed = 0
            val gate =
                BackpressureGate(
                    capacity = 1,
                    lock = Any(),
                    onBlocked = {},
                    onResumed = { resumed++ },
                )
            gate.enqueue(byteArrayOf(1))
            gate.enqueue(byteArrayOf(2))
            gate.enqueue(byteArrayOf(3))
            gate.outgoing.tryReceive()
            // Channel 容量 1: 单槽回填后后备队列仍有一条, 不能提前解除背压
            gate.resumeIfSpace()
            assertEquals("后备队列还有数据时必须保持 OP_READ 暂停", 0, resumed)
            gate.outgoing.tryReceive()
            gate.resumeIfSpace()
            assertEquals(1, resumed)
        }
}
