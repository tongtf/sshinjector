package cn.srv0.sshinjector.domain.usecase

/**
 * 「统计生成的名单」三键的窄端口 (B2 分层收敛)。
 *
 * domain 只声明 [StatsListApplier] 实际用到的那几个操作: 读广告规则文本、读加入/移出集合、
 * 三键一次写完。DataStore 键名、"空白 = 删除键 / 空集 = 删除键"的写入语义与编码全部留在 data 层
 * (实现 `data/local/SettingsStatsListStore`), Hilt 绑定见 `di/StatsModule`。
 *
 * 与用户手写规则 (`ad_block_rules`) 和基础清单分键存放的纪律由实现保证, 本端口只暴露统计三键。
 */
interface StatsListStore {
    /** 当前统计广告规则文本; null = 无该键。 */
    suspend fun adBlockRulesFromStats(): String?

    /** 统计写入的域名加入集合; 无键 = 空集。 */
    suspend fun domainListAddedFromStats(): Set<String>

    /** 统计写入的域名移出集合; 无键 = 空集。 */
    suspend fun domainListRemovedFromStats(): Set<String>

    /**
     * 三个键一次原子写完 (I-9)。
     *
     * @param ad 空白 = 删除该键
     * @param added 空集 = 删除该键
     * @param removed 空集 = 删除该键
     */
    suspend fun setStatsState(
        ad: String,
        added: Set<String>,
        removed: Set<String>,
    )
}
