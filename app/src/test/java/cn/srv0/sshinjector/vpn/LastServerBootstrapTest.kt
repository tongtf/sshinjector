package cn.srv0.sshinjector.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 开机自启前的 lastServerId 校验 (纯策略护栏)。
 *
 * BootReceiver 的"清记录 + 跳过自连"由本策略决定; 真正的 I/O (读 lastServerId、查服务器列表、
 * 清记录、启动服务) 需要 Android runtime, JVM 单测覆盖不到 —— 本文件只锁决策本身:
 * - 没有记录 → NoOp (**不写盘**);
 * - 0/负数脏值 → Clear (不自连, 自愈成"无记录");
 * - id 存在 → Keep (原行为);
 * - id 不存在 → Clear (清一次后不再重复失败), 且绝不进入自连分支;
 * - **只判存在性**: id 被新服务器复用时照样 Keep。
 */
class LastServerBootstrapTest {
    @Test
    fun `null id is a no-op`() {
        assertEquals(
            "没有记录时不自连",
            LastServerResolution.NoOp,
            resolveLastServerId(null, emptySet()),
        )
        assertEquals(
            "没有记录时与服务列表无关",
            LastServerResolution.NoOp,
            resolveLastServerId(null, setOf(1L, 2L)),
        )
    }

    @Test
    fun `no-op carries no id to clear (caller performs no write)`() {
        val resolution = resolveLastServerId(null, setOf(1L))
        assertSame("NoOp 必须是单例对象", LastServerResolution.NoOp, resolution)
        assertNull(
            "NoOp 不得携带要清除的 id (只有 Clear 才写盘)",
            (resolution as? LastServerResolution.Clear)?.staleId,
        )
    }

    @Test
    fun `zero id is cleared without connecting`() {
        assertEquals(
            "0 不是合法服务器 id: 清脏值, 不自连",
            LastServerResolution.Clear(0L),
            resolveLastServerId(0L, setOf(1L, 2L)),
        )
    }

    @Test
    fun `negative id is cleared without connecting`() {
        assertEquals(
            "负数不是合法服务器 id: 清脏值, 不自连",
            LastServerResolution.Clear(-7L),
            resolveLastServerId(-7L, emptySet()),
        )
    }

    @Test
    fun `existing id is kept`() {
        assertEquals(
            "存在的 id 必须保持原行为",
            LastServerResolution.Keep(7L),
            resolveLastServerId(7L, setOf(3L, 7L, 9L)),
        )
    }

    @Test
    fun `missing id is cleared and skipped`() {
        val resolution = resolveLastServerId(7L, setOf(3L, 9L))
        assertEquals("悬空 id 必须被清除", LastServerResolution.Clear(7L), resolution)
        assertFalse("悬空 id 绝不能进入自连分支", resolution is LastServerResolution.Keep)
    }

    @Test
    fun `empty server list clears a positive id`() {
        assertEquals(
            "一台服务器都没有时, 任何正 id 都是悬空的",
            LastServerResolution.Clear(7L),
            resolveLastServerId(7L, emptySet()),
        )
    }

    @Test
    fun `reused id is kept because only existence matters`() {
        // 删除后 id 可能被新服务器复用: 策略只判存在性, 不关心它现在属于哪一台。
        assertEquals(
            "id 存在就 Keep, 不管是否被复用",
            LastServerResolution.Keep(7L),
            resolveLastServerId(7L, setOf(7L)),
        )
    }

    @Test
    fun `other ids in the set never keep a missing id`() {
        assertEquals(
            "集合里有别的 id 不代表 7 存在",
            LastServerResolution.Clear(7L),
            resolveLastServerId(7L, setOf(1L, 2L, 3L, 70L, 700L)),
        )
    }

    @Test
    fun `positive id is kept exactly when it exists`() {
        val existing = setOf(2L, 4L, 8L)
        (1L..10L).forEach { id ->
            val resolution = resolveLastServerId(id, existing)
            if (id in existing) {
                assertEquals("id=$id 存在时必须 Keep", LastServerResolution.Keep(id), resolution)
            } else {
                assertEquals("id=$id 不存在时必须 Clear", LastServerResolution.Clear(id), resolution)
            }
        }
    }
}
