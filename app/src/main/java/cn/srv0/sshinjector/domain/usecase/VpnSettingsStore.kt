package cn.srv0.sshinjector.domain.usecase

import kotlinx.coroutines.flow.Flow

/**
 * VPN 会话装配所需的偏好键窄端口 (B2 分层收敛)。
 *
 * domain 只声明 [VpnController] 及其同包协作者实际读写的成员: 资源档位与分类配额
 * (`VpnResourceController`)、DNS 模式 (`VpnRoutePlanner` / `VpnSessionLifecycle`)、
 * 探测端点 (`VpnExitCoordinator`)、广告拦截开关与规则 (`VpnSessionLifecycle`)。
 * DataStore 键名与"无键"默认值全部留在 data 层
 * (实现 `data/local/SettingsVpnSettingsStore`), Hilt 绑定见 `di/VpnSettingsModule`。
 */
interface VpnSettingsStore {
    /** 用户**显式选过**的资源档位; null = 没选过 (首次连接按设备能力自动推荐)。 */
    val resourceTierOrNull: Flow<String?>

    /** 自定义档的连接上限; null = 跟 DAY。 */
    val customMaxConnections: Flow<Int?>

    /** 分类配额百分比 CSV (AppCategory 顺序); 空 = 用档位默认。 */
    val categoryPercents: Flow<String>

    /** 自动优化总开关 (无键 = 开)。 */
    val autoOptimize: Flow<Boolean>

    /** 分类配额是否被用户手动固定 (任一滑块改动即置位)。 */
    val categoryPercentsManual: Flow<Boolean>

    /** 写入分类配额 CSV。 */
    suspend fun setCategoryPercents(csv: String)

    /** DNS 传输模式 (无键 = 远程代理模式)。 */
    val dnsMode: Flow<Int>

    /** 连通性探测端点; null/未设置 = 使用内置默认端点。 */
    val probeUrl: Flow<String?>

    /** 广告过滤总开关 (无键 = 开启)。 */
    val adBlockEnabled: Flow<Boolean>

    /** 本地编辑的广告规则文本 (每行一条); 空串 = 未编辑, 回退内置清单。 */
    val adBlockRules: Flow<String>

    /** 统计生成的广告规则行 (`||d^` / `@@||d^`); 空串 = 无。 */
    val adBlockRulesFromStats: Flow<String>
}
