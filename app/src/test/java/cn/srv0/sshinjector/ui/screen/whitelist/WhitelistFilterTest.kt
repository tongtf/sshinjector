package cn.srv0.sshinjector.ui.screen.whitelist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 白名单过滤/全选语义 (T-13 / T-19)。
 *
 * 覆盖: 搜索 (大小写不敏感, 按应用 name) / 系统应用滤器不被 hideSystemApps 吞掉 /
 * 搜索与滤器叠加 / 已选滤器的交集 / 「全选」由当前过滤集派生。
 * 两个被测函数都是纯函数 —— 过滤集决定了「全选」对哪些包生效, 一旦语义错了就是
 * 「点全选没反应」或「系统应用永远勾不上」。
 */
class WhitelistFilterTest {
    private val userApp = InstalledApp("com.example.user", "User", isSystem = false)
    private val otherUserApp = InstalledApp("com.example.user2", "User2", isSystem = false)
    private val systemApp = InstalledApp("android", "Android System", isSystem = true)

    private val all = listOf(userApp, otherUserApp, systemApp)

    @Test
    fun `system filter must not be emptied by hideSystemApps default`() {
        // T-19 回归: 默认 hideSystemApps=true 时选「系统应用」曾经恒空
        val filtered =
            filterWhitelistApps(
                allApps = all,
                searchQuery = "",
                hideSystemApps = true,
                filterMode = WHITELIST_FILTER_SYSTEM,
                enabledPackages = emptySet(),
            )
        assertEquals(listOf(systemApp), filtered)
    }

    @Test
    fun `all filter hides system apps when asked`() {
        val filtered =
            filterWhitelistApps(
                allApps = all,
                searchQuery = "",
                hideSystemApps = true,
                filterMode = WHITELIST_FILTER_ALL,
                enabledPackages = emptySet(),
            )
        assertEquals(listOf(userApp, otherUserApp), filtered)
    }

    @Test
    fun `all filter shows system apps when hideSystemApps is off`() {
        val filtered =
            filterWhitelistApps(
                allApps = all,
                searchQuery = "",
                hideSystemApps = false,
                filterMode = WHITELIST_FILTER_ALL,
                enabledPackages = emptySet(),
            )
        assertEquals(all, filtered)
    }

    @Test
    fun `search matches app names case insensitively`() {
        // `User` / `User2` 的 name 都含 "user" (小写查询), 系统应用的 "Android System" 不含
        val filtered =
            filterWhitelistApps(
                allApps = all,
                searchQuery = "user",
                hideSystemApps = false,
                filterMode = WHITELIST_FILTER_ALL,
                enabledPackages = emptySet(),
            )
        assertEquals(listOf(userApp, otherUserApp), filtered)

        val upper =
            filterWhitelistApps(
                allApps = all,
                searchQuery = "USER",
                hideSystemApps = false,
                filterMode = WHITELIST_FILTER_ALL,
                enabledPackages = emptySet(),
            )
        assertEquals("查询也必须大小写不敏感", listOf(userApp, otherUserApp), upper)
    }

    @Test
    fun `search combines with the system filter`() {
        // 命中: 系统滤器 + 搜索 "android"; hideSystemApps=true 不得把系统项滤掉
        val matchedSystem =
            filterWhitelistApps(
                allApps = all,
                searchQuery = "ANDROID",
                hideSystemApps = true,
                filterMode = WHITELIST_FILTER_SYSTEM,
                enabledPackages = emptySet(),
            )
        assertEquals(listOf(systemApp), matchedSystem)

        // 未命中: 系统滤器与用户查询取交集 → 空 (证明搜索不是被忽略的)
        val noMatch =
            filterWhitelistApps(
                allApps = all,
                searchQuery = "user",
                hideSystemApps = true,
                filterMode = WHITELIST_FILTER_SYSTEM,
                enabledPackages = emptySet(),
            )
        assertEquals(emptyList<InstalledApp>(), noMatch)
    }

    @Test
    fun `selected filter intersects with enabled packages`() {
        val filtered =
            filterWhitelistApps(
                allApps = all,
                searchQuery = "",
                hideSystemApps = false,
                filterMode = WHITELIST_FILTER_SELECTED,
                enabledPackages = setOf(userApp.packageName),
            )
        assertEquals(listOf(userApp), filtered)
    }

    @Test
    fun `all selected is derived from the filtered set`() {
        assertFalse(areAllSelected(emptyList(), emptySet()))
        assertFalse(areAllSelected(all, emptySet()))
        assertFalse(areAllSelected(all, setOf(userApp.packageName)))
        assertTrue(areAllSelected(all, all.map { it.packageName }.toSet()))
        // 过滤集之外的已选项不影响判定
        assertTrue(areAllSelected(listOf(userApp), setOf(userApp.packageName, systemApp.packageName)))
    }
}
