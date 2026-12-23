package cn.srv0.sshinjector.ui.screen.whitelist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * [iconCacheKey] 的纯 JVM 用例 (不构造任何 Android 对象)。
 *
 * 该键同时是 LRU 缓存键与 single-flight 键: 两个不同的 (包名, 尺寸) 折叠成同一个键, 会把
 * 一个应用的图标显示成另一个应用的, 或把 48px 的位图当成 192px 的复用。函数只做字符串
 * 拼接, 不触碰任何 Android 类型。
 */
class AppIconCacheKeyTest {
    @Test
    fun sameInputProducesSameKey() {
        val first = iconCacheKey("com.example.app", 144)
        val second = iconCacheKey("com.example.app", 144)
        assertEquals(first, second)
        assertEquals("com.example.app@144", first)
    }

    @Test
    fun differentPackageProducesDifferentKey() {
        assertNotEquals(iconCacheKey("com.example.a", 144), iconCacheKey("com.example.b", 144))
    }

    @Test
    fun differentSizeProducesDifferentKey() {
        assertNotEquals(iconCacheKey("com.example.app", 144), iconCacheKey("com.example.app", 145))
    }

    @Test
    fun keyIsStableAcrossRepeatedCalls() {
        val keys = List(5) { iconCacheKey("com.example.app", 96) }
        assertEquals(1, keys.toSet().size)
    }

    @Test
    fun packageContainingSeparatorKeepsKeyRoundTrippable() {
        val key = iconCacheKey("a@b", 144)
        assertNotEquals(iconCacheKey("a", 144), key)
        // 按末位 '@' 切分仍能还原两个组成部分: 分隔符出现在包名里也不会让键产生歧义
        assertEquals("a@b", key.substringBeforeLast('@'))
        assertEquals("144", key.substringAfterLast('@'))
    }

    @Test
    fun sizeDigitsCannotBeConfusedWithPackageSuffix() {
        assertNotEquals(iconCacheKey("a@1", 2), iconCacheKey("a", 12))
    }

    @Test
    fun nonPositiveSizesAreEncodedVerbatim() {
        // 生产调用方已 coerceIn(48, 192); 函数本身不校验、不抛异常, 原样编码
        assertEquals("p@0", iconCacheKey("p", 0))
        assertEquals("p@-1", iconCacheKey("p", -1))
    }

    @Test
    fun emptyPackageStillProducesKey() {
        assertEquals("@144", iconCacheKey("", 144))
    }
}
