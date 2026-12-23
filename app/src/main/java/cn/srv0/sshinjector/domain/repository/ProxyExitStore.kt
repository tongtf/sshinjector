package cn.srv0.sshinjector.domain.repository

import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import kotlinx.coroutines.flow.Flow

/**
 * 附加出口读写的领域端口 (B2)。
 *
 * UI 只构造/读取领域模型 [ProxyExit], 不碰 Entity; Room/DAO 映射由
 * `data/repository/ProxyExitRepositoryImpl` 负责。
 *
 * 兼容入口: 旧名 [cn.srv0.sshinjector.domain.usecase.ProxyExitRepository] 是本接口的 typealias,
 * 既有注入点与调用点无需改动。
 *
 * 三条纪律:
 * 1. **名字即规则里的引用**: 写入先规范化, 唯一性由 DB 唯一索引兜底
 *    (并发写时 ABORT 抛异常, 实现翻译成 [Result.failure] 交给 UI 提示, 不静默吞掉);
 * 2. 主出口 `default` **不能**建成附加出口 (名字是保留字);
 * 3. 删除是外键级联的相反方向: 删 `servers` 行会自动删出口; 删出口**不影响**规则文本
 *    (规则里的引用变成 unresolved, 由 UI 提示用户决定清理, 绝不自动改写用户的文本)。
 */
interface ProxyExitStore {
    val allExitsFlow: Flow<List<ProxyExit>>

    /** 连接时启动哪些出口的唯一依据 (只取启用项, priority 升序)。 */
    suspend fun getEnabled(): List<ProxyExit>

    /**
     * 新建出口。
     * @return 新 id; 失败 = 名字非法/重复/服务器不存在 (外键)
     */
    suspend fun create(
        rawName: String,
        serverId: Long,
        priority: Int = DEFAULT_PRIORITY,
    ): Result<Long>

    /**
     * 改名。规则文本**不会**被改写 —— 调用方必须先用 [countRulesReferencing] 提示用户
     * "有 N 条规则引用旧名", 由用户决定是否同步修改规则文本。
     */
    suspend fun rename(
        id: Long,
        rawName: String,
    ): Result<Unit>

    /** 启用/禁用出口; 失败 = 该 id 已不存在 (并发删除) 或写入异常。 */
    suspend fun setEnabled(
        id: Long,
        enabled: Boolean,
    ): Result<Unit>

    /** 删除出口; 失败 = 该 id 已不存在 (通常是并发删除/连带删服务器) 或写入异常。 */
    suspend fun delete(id: Long): Result<Unit>

    companion object {
        const val DEFAULT_PRIORITY = 100

        /** 规则文本里引用该出口的行数 (改名/删除前提示; 纯文本匹配, 不做完整解析)。 */
        fun countRulesReferencing(
            rulesText: String,
            exitName: String,
        ): Int {
            val target = exitName.trim().lowercase()
            if (target.isEmpty()) return 0
            return rulesText
                .lineSequence()
                .count { line ->
                    val body = line.substringBefore('#').trim()
                    val arrow = body.indexOf("->")
                    arrow > 0 && body.substring(arrow + 2).trim().lowercase() == target
                }
        }
    }
}
