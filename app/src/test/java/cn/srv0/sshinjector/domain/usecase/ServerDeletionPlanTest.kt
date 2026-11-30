package cn.srv0.sshinjector.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 删除服务器后的默认服务器提升与开机自启清理。 */
class ServerDeletionPlanTest {
    @Test
    fun `deleting the active server promotes the first remaining one`() {
        val plan = serverDeletionPlan(wasActive = true, remainingIds = listOf(3, 4), lastServerId = 2, deletedId = 2)
        assertEquals(3L, plan.nextActiveId)
        assertTrue(plan.clearLastServerId)
    }

    @Test
    fun `deleting a non active server keeps lastServerId`() {
        val plan = serverDeletionPlan(wasActive = false, remainingIds = listOf(1), lastServerId = 2, deletedId = 5)
        assertNull(plan.nextActiveId)
        assertFalse(plan.clearLastServerId)
    }

    @Test
    fun `clearing lastServerId keys off lastServerId, not on whether the row was active`() {
        // 被删的是 lastServerId 但**不是**默认服务器: 开机自启仍必须清掉, 否则会去连不存在的 id
        // (把判据写成 `wasActive && lastServerId == deletedId` 就会漏掉这一支)
        val plan = serverDeletionPlan(wasActive = false, remainingIds = listOf(1, 2), lastServerId = 7, deletedId = 7)
        assertTrue("按 lastServerId 清, 不按 active", plan.clearLastServerId)
        assertNull("非默认服务器被删不需要提升", plan.nextActiveId)
    }

    @Test
    fun `deleting the last remaining server clears lastServerId and has no successor`() {
        val plan = serverDeletionPlan(wasActive = true, remainingIds = emptyList(), lastServerId = 7, deletedId = 7)
        assertNull(plan.nextActiveId)
        assertTrue(plan.clearLastServerId)
    }
}
