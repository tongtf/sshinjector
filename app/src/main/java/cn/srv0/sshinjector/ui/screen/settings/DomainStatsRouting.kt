package cn.srv0.sshinjector.ui.screen.settings

import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.domain.vpn.DomainStatSnapshot
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.routing.RoutingApplyDecision
import cn.srv0.sshinjector.domain.vpn.routing.RoutingApplyOutcome
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSnapshot
import cn.srv0.sshinjector.domain.vpn.routing.RoutingSuggestions
import cn.srv0.sshinjector.domain.vpn.routing.SimpleRoutingPolicyCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 行内 / 建议卡片选出口: 写规则文本 → 刷新 → 弹「已保存 (可撤销)」。
 *
 * `routingMessage` 只放**语言无关的哨兵** (ViewModel 没有 `Context`), 页面映射成 stringResource。
 * 保存失败不写 undo 文本 (撤销一个没成功的写入只会把规则改坏)。
 */
internal fun DomainStatsViewModel.setDomainExit(
    domain: String,
    exitId: String,
) = applyDomainExit(domain, exitId, DomainStatsViewModel.MSG_ROUTING_FAILED)

/** 路由建议卡片里的「应用」: 与行内保存同一条写入路径, 只是失败文案区分来源。 */
internal fun DomainStatsViewModel.applySuggestion(
    domain: String,
    exitId: String,
) = applyDomainExit(domain, exitId, DomainStatsViewModel.MSG_ROUTING_FAILED_APPLY)

/** Snackbar「撤销」: 原样回写保存前的规则文本 (不做反向操作 —— 反向操作会越撤越乱)。 */
internal fun DomainStatsViewModel.undoRouting() {
    val previous = routingUndoText ?: return
    viewModelScope.launch {
        try {
            routingRuleEditor.undo(previous)
            routingUndoText = null
            mutableState.update { it.copy(routingCanUndo = false) }
            refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            mutableState.update { it.copy(routingMessage = DomainStatsViewModel.MSG_ROUTING_FAILED) }
        }
    }
}

/** 消费一次性路由消息 (页面弹完 Snackbar 后调用)。 */
internal fun DomainStatsViewModel.consumeRoutingMessage() {
    mutableState.update { it.copy(routingMessage = null) }
}

internal fun DomainStatsViewModel.applyDomainExit(
    domain: String,
    exitId: String,
    failureMessage: String,
) {
    val key = domain.trim()
    if (key.isEmpty()) return
    // 统计行里可能有单标签主机名/IP: 写不成域名规则, 不能弹"已保存"
    if (SimpleRoutingPolicyCodec.normalizeDomain(key) == null) {
        mutableState.update { it.copy(routingMessage = failureMessage, routingCanUndo = false) }
        return
    }
    viewModelScope.launch {
        try {
            val result = routingRuleEditor.upsertDomain(key, exitId)
            val feedback = RoutingApplyDecision.from(result.changed, result.enabled)
            if (feedback.canUndo) routingUndoText = result.previousText
            val code =
                when (feedback.outcome) {
                    RoutingApplyOutcome.APPLIED -> DomainStatsViewModel.MSG_ROUTING_APPLIED
                    RoutingApplyOutcome.APPLIED_DISABLED -> DomainStatsViewModel.MSG_ROUTING_APPLIED_DISABLED
                    RoutingApplyOutcome.UNCHANGED -> DomainStatsViewModel.MSG_ROUTING_UNCHANGED
                }
            mutableState.update { it.copy(routingCanUndo = feedback.canUndo, routingMessage = code) }
            if (feedback.canUndo) refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            mutableState.update { it.copy(routingMessage = failureMessage, routingCanUndo = false) }
        }
    }
}

/**
 * 重算「域名 → 有效出口」与「路由建议」; **只在 Default 线程调用** (20000 行遍历)。
 *
 * `canRoute` 要求多出口已启用且主出口之外还有出口 —— 否则建议卡片的「应用」只会写出
 * 规则却永远不生效 (保存本身仍允许, 由 `routingMessage` 提示"多出口未启用")。
 *
 * [generation] 非空时必须仍是最新一次**数据请求**才会写入 —— 否则一次慢的旧刷新会用旧的
 * 建议/出口表覆盖新结果 (与 [replaceAllRowsIfCurrent] 同一个数据代际)。
 */
internal fun DomainStatsViewModel.applyRoutingState(
    rows: List<DomainStatSnapshot>,
    snapshot: RoutingSnapshot,
    generation: Long? = null,
) {
    val table = snapshot.table
    val exitCount = mutableState.value.routingExits.size
    val domainExits = HashMap<String, String>(rows.size)
    for (row in rows) {
        if (row.isIpLiteral) continue
        domainExits[row.domain] = table.domainExitFor(row.domain) ?: ExitId.DEFAULT
    }
    val suggestions =
        RoutingSuggestions.pick(
            rows = rows,
            hasDomainRule = table::hasDomainRule,
            canRoute = snapshot.enabled && exitCount > 1,
        )
    mutableState.update { latest ->
        if (generation != null && dataGeneration.get() != generation) {
            latest
        } else {
            latest.copy(
                routingEnabled = snapshot.enabled,
                domainExits = domainExits,
                routingSuggestions = suggestions,
            )
        }
    }
}
