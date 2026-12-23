package cn.srv0.sshinjector.domain.vpn.routing

import kotlinx.coroutines.flow.Flow

/**
 * 路由快照所需的偏好键窄端口 (B2 分层收敛)。
 *
 * domain 只声明 [RoutingTableStore] 实际读到的三个键: 多出口总开关、附加出口降级回退开关、规则文本。
 * DataStore 键名与"无键"默认值 (false / true / 空串) 全部留在 data 层
 * (实现 `data/local/SettingsRoutingTableSource`), Hilt 绑定见 `di/RoutingTableModule`。
 *
 * 出口集合刻意不在这里: 它已由领域端口 `ProxyExitStore` 提供, 再包一层只是多一层转发。
 */
interface RoutingTableSource {
    /** 多出口总开关 (无键 = false)。 */
    val multiExitEnabled: Flow<Boolean>

    /** 附加出口降级时是否回退 default (无键 = true)。 */
    val multiExitFailoverEnabled: Flow<Boolean>

    /** 规则文本 (无键 = 空串)。 */
    val multiExitRules: Flow<String>
}
