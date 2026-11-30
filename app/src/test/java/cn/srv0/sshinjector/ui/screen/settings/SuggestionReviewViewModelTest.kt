package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.domain.usecase.StatsListApplier
import cn.srv0.sshinjector.domain.vpn.StatsListOps
import cn.srv0.sshinjector.domain.vpn.StatsSuggestionStore
import cn.srv0.sshinjector.domain.vpn.Suggestion
import cn.srv0.sshinjector.domain.vpn.SuggestionDirection
import cn.srv0.sshinjector.domain.vpn.SuggestionNote
import cn.srv0.sshinjector.domain.vpn.SuggestionTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * 复核页 (2026-11-30 覆盖补全; 此前无直接单测)。
 *
 * 关键语义: 新条目默认勾选、勾选集合与条目集合求交、只应用勾选项、只在写成功后移除、
 * 撤销用 `apply` 返回的"应用前快照"。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SuggestionReviewViewModelTest {
    private val s1 = suggestion("ad.com", SuggestionTarget.AD_BLOCK)
    private val s2 = suggestion("proxy.com", SuggestionTarget.DOMAIN_LIST)
    private val s3 = suggestion("new.com", SuggestionTarget.AD_BLOCK)

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `new suggestions are selected by default and selection ops stay consistent`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = mockStore(MutableStateFlow(listOf(s1, s2)))
            val vm = SuggestionReviewViewModel(store, mock())
            try {
                advanceUntilIdle()
                assertEquals(setOf(s1.key, s2.key), vm.state.value.selected)

                vm.setSelected(s1.key, false)
                assertEquals(setOf(s2.key), vm.state.value.selected)
                vm.setSelected(s1.key, true)
                vm.selectAll()
                assertEquals(setOf(s1.key, s2.key), vm.state.value.selected)
                vm.deselectAll()
                assertTrue(
                    vm.state.value.selected
                        .isEmpty(),
                )
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `fresh items are auto selected while existing choices are preserved`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val flow = MutableStateFlow(listOf(s1, s2))
            val store = mockStore(flow)
            val vm = SuggestionReviewViewModel(store, mock())
            try {
                advanceUntilIdle()
                vm.setSelected(s1.key, false)

                flow.value = listOf(s1, s2, s3)
                advanceUntilIdle()

                assertEquals("新条目默认勾选, 手动取消的保持取消", setOf(s2.key, s3.key), vm.state.value.selected)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `apply only checked items and only after a successful write`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val flow = MutableStateFlow(listOf(s1, s2))
            val store = mockStore(flow)
            val applier = mock<StatsListApplier>()
            val token = StatsListOps.State("old", emptySet(), emptySet())
            whenever(applier.apply(any())).thenReturn(token)
            val vm = SuggestionReviewViewModel(store, applier)
            try {
                advanceUntilIdle()
                vm.setSelected(s1.key, false)
                vm.applySelected()
                advanceUntilIdle()

                verify(applier).apply(listOf(s2))
                verify(store).remove(s2.domain, s2.target)
                verify(store, never()).remove(s1.domain, s1.target)
                assertEquals(1, vm.state.value.appliedCount)
                assertFalse(vm.state.value.applying)

                vm.undo()
                advanceUntilIdle()
                verify(applier).restore(token)
                assertTrue(vm.state.value.undone)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `apply failure keeps the items and reports failure`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val flow = MutableStateFlow(listOf(s1))
            val store = mockStore(flow)
            val applier = mock<StatsListApplier>()
            whenever(applier.apply(any())).thenThrow(RuntimeException("write failed"))
            val vm = SuggestionReviewViewModel(store, applier)
            try {
                advanceUntilIdle()
                vm.applySelected()
                advanceUntilIdle()

                assertFalse(vm.state.value.applying)
                assertTrue(vm.state.value.failed)
                assertEquals("失败时条目必须留在列表里供重试", 1, vm.state.value.items.size)
                verify(store, never()).remove(any(), any())
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    @Test
    fun `empty selection never calls the applier`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = mockStore(MutableStateFlow(listOf(s1)))
            val applier = mock<StatsListApplier>()
            val vm = SuggestionReviewViewModel(store, applier)
            try {
                advanceUntilIdle()
                vm.deselectAll()
                vm.applySelected()
                advanceUntilIdle()

                verify(applier, never()).apply(any())
                assertEquals(null, vm.state.value.appliedCount)
            } finally {
                vm.viewModelScope.cancel()
            }
        }

    private fun mockStore(flow: MutableStateFlow<List<Suggestion>>): StatsSuggestionStore {
        val store = mock<StatsSuggestionStore>()
        whenever(store.state).thenReturn(flow)
        return store
    }

    private fun suggestion(
        domain: String,
        target: SuggestionTarget,
    ) = Suggestion(
        domain = domain,
        target = target,
        direction = SuggestionDirection.ADD,
        note = SuggestionNote(0, 0L, 0),
        createdAt = 0L,
    )
}
