package cn.srv0.sshinjector.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [LruStringMap.removeByValue] 按值删除的语义, 以及它与 LRU 顺序的交互。
 *
 * 假 IP 反向表 (ipToDomain) 的值是域名, 而正向表 (domainToIp) 的 key 含 qtype,
 * 只拿到域名无法还原出全部 key, 所以反向清理必须按值删。这些用例锁住:
 * 全量删除 / 大小写与子串不算命中 / 未命中不动 / 空表 no-op /
 * 幸存条目的 LRU 次序不变 / 重插即最新 / 删除后容量淘汰照常 /
 * 快照后被并发替换的 key 不得误删新条目。
 */
class LruStringMapRemoveByValueTest {
    @Test
    fun `removeByValue removes every entry with the exact value`() {
        val map = LruStringMap(8)
        map.put("198.18.0.1", "example.com")
        map.put("198.18.0.2", "example.com")
        map.put("fd00::2", "example.com")
        map.put("198.18.0.3", "other.com")
        map.put("198.18.0.4", "Example.com") // 大小写不同 = 不同值, 不得被删

        assertEquals(3, map.removeByValue("example.com"))

        assertEquals(2, map.size)
        assertNull(map.get("198.18.0.1"))
        assertNull(map.get("198.18.0.2"))
        assertNull(map.get("fd00::2"))
        assertEquals("other.com", map.get("198.18.0.3"))
        assertEquals("Example.com", map.get("198.18.0.4"))

        // 同值再删一次: 已无匹配, 返回 0 且不误删幸存条目
        assertEquals(0, map.removeByValue("example.com"))
        assertEquals(2, map.size)
    }

    @Test
    fun `removeByValue must not delete an entry replaced between snapshot and removal`() {
        val map = LruStringMap(8)
        map.put("198.18.0.1", "example.com")
        map.put("198.18.0.2", "example.com")

        // 在快照与逐条删除之间模拟并发 put 把首个 key 换成新 Entry (值不同)。
        // 单参 remove 会把这个**新**条目一并删掉; 两参 remove 只在映射仍指向
        // 快照里的旧 Entry 时才删除, 所以它必须存活。
        map.afterVictimSnapshot = {
            map.afterVictimSnapshot = null
            map.put("198.18.0.1", "new.com")
        }

        assertEquals(1, map.removeByValue("example.com"))

        assertEquals("new.com", map.get("198.18.0.1"))
        assertNull(map.get("198.18.0.2"))
        assertEquals(1, map.size)
    }

    @Test
    fun `removeByValue with a missing value leaves the map unchanged`() {
        val map = LruStringMap(4)
        map.put("a", "1")
        map.put("b", "2")

        assertEquals(0, map.removeByValue("3"))

        assertEquals(2, map.size)
        assertEquals("1", map.get("a"))
        assertEquals("2", map.get("b"))
    }

    @Test
    fun `removeByValue on an empty map is a no-op`() {
        val map = LruStringMap(4)

        assertEquals(0, map.size)
        assertEquals(0, map.removeByValue("anything"))
        assertEquals(0, map.size)
    }

    @Test
    fun `surviving entries keep their LRU order after removal`() {
        val map = LruStringMap(2)
        map.put("k0", "v0")
        map.put("k1", "v1")
        map.put("k2", "v2")
        map.put("k3", "v3")
        map.get("k0") // 刷新 k0 → 旧到新 = k1, k2, k3, k0

        assertEquals(1, map.removeByValue("v2"))
        assertEquals(3, map.size)

        map.trim() // 3 > 2 → 淘汰最旧的 k1

        assertNull(map.get("k1"))
        assertEquals("v0", map.get("k0"))
        assertEquals("v3", map.get("k3"))
        assertEquals(2, map.size)
    }

    @Test
    fun `a removed key can be re-inserted and becomes most recent`() {
        val map = LruStringMap(2)
        map.put("a", "1")
        map.put("b", "2")
        map.put("c", "3") // 旧到新 = a, b, c

        assertEquals(1, map.removeByValue("2"))
        map.put("b", "9") // 重插 = 新 Entry, 视为最新

        map.trim() // 3 > 2 → 淘汰最旧的 a

        assertNull(map.get("a"))
        assertEquals("9", map.get("b"))
        assertEquals("3", map.get("c"))
    }

    @Test
    fun `trim is a no-op when removal brings size to capacity, eviction resumes after refill`() {
        val map = LruStringMap(3)
        map.put("k0", "v0")
        map.put("k1", "v1")
        map.put("k2", "v2")

        assertEquals(1, map.removeByValue("v0"))
        map.trim() // 2 <= 3: 不淘汰
        assertEquals(2, map.size)
        assertEquals("v1", map.get("k1"))
        assertEquals("v2", map.get("k2"))

        map.put("k0", "v0b") // 重插
        map.put("k3", "v3") // 4 > 3; 旧到新 = k1, k2, k0, k3

        map.trim()

        assertNull(map.get("k1"))
        assertEquals("v0b", map.get("k0"))
        assertEquals("v2", map.get("k2"))
        assertEquals("v3", map.get("k3"))
        assertEquals(3, map.size)
    }
}
