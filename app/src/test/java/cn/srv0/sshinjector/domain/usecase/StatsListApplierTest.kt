package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.data.local.DomainListManager
import cn.srv0.sshinjector.data.local.SettingsStatsListStore
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.vpn.StatsListOps
import cn.srv0.sshinjector.domain.vpn.Suggestion
import cn.srv0.sshinjector.domain.vpn.SuggestionDirection
import cn.srv0.sshinjector.domain.vpn.SuggestionNote
import cn.srv0.sshinjector.domain.vpn.SuggestionTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import kotlin.time.Duration.Companion.seconds

/**
 * 只覆盖 [StatsListApplier] 的接线与串行 (纯变换的语义在 `StatsListOpsTest`):
 * ① 写的是"统计生成"的三个键; ② 写完立刻 reload 两边 (广告名单才需要重编译 matcher);
 * ③ 返回的 token 是**应用前**快照, restore 原样写回。
 */
class StatsListApplierTest {
    /** 三个键的内存替身。 */
    private class FakeKeys {
        var adRules: String? = null
        var added: Set<String> = emptySet()
        var removed: Set<String> = emptySet()
    }

    private fun newSettings(f: FakeKeys): SettingsDataStore =
        mock {
            onBlocking { getAdBlockRulesFromStats() } doSuspendableAnswer { f.adRules }
            onBlocking { getDomainListAddedFromStats() } doSuspendableAnswer { f.added }
            onBlocking { getDomainListRemovedFromStats() } doSuspendableAnswer { f.removed }
            // I-9: 三个键一次写完 (writeState 只调这一个入口)
            onBlocking { setStatsState(any(), any(), any()) } doSuspendableAnswer { inv ->
                val ad = inv.getArgument<String>(0)
                f.adRules = if (ad.isBlank()) null else ad
                f.added = inv.getArgument(1)
                f.removed = inv.getArgument(2)
            }
        }

    private fun suggestion(
        domain: String,
        target: SuggestionTarget,
        direction: SuggestionDirection,
    ) = Suggestion(domain, target, direction, note = SuggestionNote(0, 0L, 0), createdAt = 0L)

    @Test
    fun `apply writes all three stats keys and reloads both sides`() =
        runTest(timeout = 30.seconds) {
            val fake = FakeKeys()
            val settings = newSettings(fake)
            val domainList = mock<DomainListManager>()
            val vpn = mock<VpnController>()
            val applier = StatsListApplier(SettingsStatsListStore(settings), domainList, vpn)

            val token =
                applier.apply(
                    listOf(
                        suggestion("ad.com", SuggestionTarget.AD_BLOCK, SuggestionDirection.ADD),
                        suggestion("proxy.com", SuggestionTarget.DOMAIN_LIST, SuggestionDirection.ADD),
                    ),
                )

            assertEquals("||ad.com^", fake.adRules)
            assertEquals(setOf("proxy.com"), fake.added)
            assertEquals(setOf<String>(), fake.removed)
            verify(domainList).reloadOverlay()
            verify(vpn).reloadAdBlockRules()
            // token = 应用前 (全空)
            assertEquals(StatsListOps.State(null, emptySet(), emptySet()), token)
        }

    @Test
    fun `domain-list-only apply does not recompile the ad matcher`() =
        runTest(timeout = 30.seconds) {
            val fake = FakeKeys()
            val domainList = mock<DomainListManager>()
            val vpn = mock<VpnController>()
            val applier = StatsListApplier(SettingsStatsListStore(newSettings(fake)), domainList, vpn)

            applier.apply(listOf(suggestion("proxy.com", SuggestionTarget.DOMAIN_LIST, SuggestionDirection.ADD)))

            verify(domainList).reloadOverlay()
            verify(vpn, never()).reloadAdBlockRules()
        }

    @Test
    fun `restore writes the token back and reloads both sides`() =
        runTest(timeout = 30.seconds) {
            val fake = FakeKeys()
            val domainList = mock<DomainListManager>()
            val vpn = mock<VpnController>()
            val applier = StatsListApplier(SettingsStatsListStore(newSettings(fake)), domainList, vpn)

            val token = applier.apply(listOf(suggestion("ad.com", SuggestionTarget.AD_BLOCK, SuggestionDirection.ADD)))
            applier.restore(token)

            assertEquals(null, fake.adRules)
            assertTrue(fake.added.isEmpty())
            assertTrue(fake.removed.isEmpty())
            verify(vpn, atLeastOnce()).reloadAdBlockRules()
        }

    @Test
    fun `empty batch is a no-op that still returns the current state as token`() =
        runTest(timeout = 30.seconds) {
            val fake = FakeKeys()
            fake.adRules = "||keep.com^"
            val domainList = mock<DomainListManager>()
            val vpn = mock<VpnController>()
            val applier = StatsListApplier(SettingsStatsListStore(newSettings(fake)), domainList, vpn)

            val token = applier.apply(emptyList())

            assertEquals("||keep.com^", fake.adRules)
            assertEquals(StatsListOps.State("||keep.com^", emptySet(), emptySet()), token)
            verify(vpn, never()).reloadAdBlockRules()
        }

    /**
     * 类的 KDoc 声称覆盖"读-改-写串行"(`applyMutex`) —— 这条用例是**唯一**的验证点。
     *
     * 两个 apply 并发跑在两条真实线程上, 假 store 在"读"和"三个键的三次落盘之间"都让出线程:
     * 没有 `applyMutex` 时两边都会读到"应用前"的空状态, 各自只写自己那一半 —— 最终丢掉一半建议
     * (广告规则只剩一行 / 域名集合只剩一个), 这正是设计 §8.2 要防的"两个并发 apply 互相覆盖"。
     */
    @Test
    fun `concurrent applies are serialized so no key is left half written`() =
        runBlocking {
            val fake = FakeKeys()
            val settings =
                mock<SettingsDataStore> {
                    onBlocking { getAdBlockRulesFromStats() } doSuspendableAnswer {
                        delay(READ_DELAY_MS)
                        fake.adRules
                    }
                    onBlocking { getDomainListAddedFromStats() } doSuspendableAnswer { fake.added }
                    onBlocking { getDomainListRemovedFromStats() } doSuspendableAnswer { fake.removed }
                    // 三个键分三步落盘, 每步之间让出线程: 没有互斥时会出现
                    // "A 的广告规则 + B 的域名集合"这种半写状态
                    onBlocking { setStatsState(any(), any(), any()) } doSuspendableAnswer { inv ->
                        val ad = inv.getArgument<String>(0)
                        val added = inv.getArgument<Set<String>>(1)
                        val removed = inv.getArgument<Set<String>>(2)
                        fake.adRules = if (ad.isBlank()) null else ad
                        delay(WRITE_GAP_MS)
                        fake.added = added
                        delay(WRITE_GAP_MS)
                        fake.removed = removed
                    }
                }
            val applier =
                StatsListApplier(
                    SettingsStatsListStore(settings),
                    mock<DomainListManager>(),
                    mock<VpnController>(),
                )

            val first =
                async(Dispatchers.IO) {
                    applier.apply(
                        listOf(
                            suggestion("a.com", SuggestionTarget.AD_BLOCK, SuggestionDirection.ADD),
                            suggestion("list-a.com", SuggestionTarget.DOMAIN_LIST, SuggestionDirection.ADD),
                        ),
                    )
                }
            val second =
                async(Dispatchers.IO) {
                    applier.apply(
                        listOf(
                            suggestion("b.com", SuggestionTarget.AD_BLOCK, SuggestionDirection.ADD),
                            suggestion("list-b.com", SuggestionTarget.DOMAIN_LIST, SuggestionDirection.ADD),
                        ),
                    )
                }
            withTimeout(20_000) {
                first.await()
                second.await()
            }

            // 串行化后无论谁先谁后, 结果都是两份完整建议的并集 (文本两行都在, 集合两个都在)
            assertEquals(
                setOf("||a.com^", "||b.com^"),
                fake.adRules?.lines()?.toSet(),
            )
            assertEquals(setOf("list-a.com", "list-b.com"), fake.added)
            assertTrue("没有移出建议, removed 必须为空", fake.removed.isEmpty())
        }

    private companion object {
        /** 读时让出线程: 保证没有互斥时两个 apply 都读到同一份"应用前"状态。 */
        const val READ_DELAY_MS = 10L

        /** 三次落盘之间的间隙: 让出线程, 使半写状态成为可观测结果。 */
        const val WRITE_GAP_MS = 10L
    }
}
