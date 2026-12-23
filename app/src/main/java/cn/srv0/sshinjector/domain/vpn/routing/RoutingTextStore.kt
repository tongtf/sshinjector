package cn.srv0.sshinjector.domain.vpn.routing

import kotlinx.coroutines.flow.Flow

/**
 * 多出口规则文本键的窄端口 (B2 分层收敛)。
 *
 * domain 只声明 [RoutingRuleEditor] 实际用到的那几个操作: 读规则文本、读多出口总开关、写规则文本。
 * DataStore 键、默认值("无键 = 空串 / 关")与"null/空串 = 删除键"的写入语义全部留在 data 层
 * (实现 `data/local/SettingsRoutingTextStore`), Hilt 绑定见 `di/RoutingModule`。
 *
 * 撤销不单列操作: [RoutingRuleEditor.ApplyResult.previousText] 原样回写就是撤销,
 * 因此这里只需要一个写入口。
 */
interface RoutingTextStore {
    /** 多出口总开关 (无键 = false)。 */
    val multiExitEnabled: Flow<Boolean>

    /** 规则文本 (无键 = 空串)。 */
    val multiExitRules: Flow<String>

    /** 写入规则文本; null/空串 = 删除该键 (无规则), 与迁移前的 `SettingsDataStore` 语义一致。 */
    suspend fun setMultiExitRules(rules: String?)
}
