package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.data.local.dao.ProxyExitDao
import cn.srv0.sshinjector.data.local.entity.ProxyExitEntity
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/** `runCatching` 连 `CancellationException` 一起吞; 仓储层必须把取消原样交回调用方。 */
private fun <T> Result<T>.rethrowCancellation(): Result<T> {
    val error = exceptionOrNull()
    if (error is CancellationException) throw error
    return this
}

/**
 * 附加出口读写 (设计 §7.1 / §8.11)。
 *
 * 与 `ServerRepository` 同分层: UI 只构造/读取领域模型 [ProxyExit], 不碰 Entity。
 *
 * 三条纪律:
 * 1. **名字即规则里的引用** —— 所有写入先 [ExitId.normalize] 规范化, 唯一性由 DB 唯一索引兜底
 *    (并发写时 ABORT 抛异常, 这里翻译成 [Result.failure] 交给 UI 提示, 不静默吞掉);
 * 2. 主出口 `default` **不能**建成附加出口 (名字是保留字, [ExitId.normalize] 直接返回 null);
 * 3. 删除是外键级联的相反方向: 删 `servers` 行会自动删出口; 删出口**不影响**规则文本
 *    (规则里的引用变成 unresolved, 由 UI 提示用户决定清理, 绝不自动改写用户的文本);
 * 4. **写入必须核对 DAO 的受影响行数** —— `UPDATE/DELETE ... WHERE id = :id` 命中 0 行
 *    只说明"该 id 已不存在" (通常是并发删除), 旧实现丢弃返回值当作成功, 让 UI 以为改动生效。
 *    现在统一返回 [Result.failure] 并写一条应用内日志 (WARNING); 现有调用点仍可只当副作用调用
 *    (Kotlin 允许丢弃返回值), 不会改变既有行为。
 */
@Singleton
class ProxyExitRepository
    @Inject
    constructor(
        private val dao: ProxyExitDao,
    ) {
        val allExitsFlow: Flow<List<ProxyExit>> =
            dao
                .observeAll()
                .map { list -> list.map { it.toDomain() } }
                .flowOn(Dispatchers.IO)

        /** 连接时启动哪些出口的唯一依据 (只取启用项, priority 升序)。 */
        suspend fun getEnabled(): List<ProxyExit> =
            withContext(Dispatchers.IO) {
                dao.getEnabledBlocking().map { it.toDomain() }
            }

        /**
         * 新建出口。
         * @return 新 id; 失败 = 名字非法/重复/服务器不存在 (外键)
         */
        suspend fun create(
            rawName: String,
            serverId: Long,
            priority: Int = DEFAULT_PRIORITY,
        ): Result<Long> {
            val name =
                ExitId.normalize(rawName)
                    ?: return Result.failure(IllegalArgumentException("出口名非法"))
            return withContext(Dispatchers.IO) {
                runCatching {
                    val now = Date()
                    dao.insert(
                        ProxyExitEntity(
                            name = name,
                            serverId = serverId,
                            priority = priority,
                            createdAt = now,
                            updatedAt = now,
                        ),
                    )
                }.rethrowCancellation()
            }
        }

        /**
         * 改名。规则文本**不会**被改写 —— 调用方必须先用 [countRulesReferencing] 提示用户
         * "有 N 条规则引用旧名", 由用户决定是否同步修改规则文本。
         */
        suspend fun rename(
            id: Long,
            rawName: String,
        ): Result<Unit> {
            val name =
                ExitId.normalize(rawName)
                    ?: return Result.failure(IllegalArgumentException("出口名非法"))
            return withContext(Dispatchers.IO) {
                runCatching {
                    val existing = dao.getByName(name)
                    require(existing == null || existing.id == id) { "出口名已存在" }
                    // 定点 UPDATE: 不再先读整行再整行写回, 避免覆盖并发的 enabled/priority 修改
                    val affected = dao.rename(id, name, Date())
                    if (affected == 0) error("出口不存在")
                    Unit
                }.rethrowCancellation()
            }
        }

        /**
         * 启用/禁用出口。
         *
         * @return 失败 = 该 id 已不存在 (并发删除) 或写入异常。旧实现丢弃 DAO 影响行数,
         *   陈旧 id 会"静默成功"; 现在失败同时写应用内日志 (`出口启用/禁用失败 · id=N`)。
         *   现有 UI 调用点按返回值忽略处理, 行为不变。
         */
        suspend fun setEnabled(
            id: Long,
            enabled: Boolean,
        ): Result<Unit> =
            withContext(Dispatchers.IO) {
                runCatching {
                    if (dao.setEnabled(id, enabled, Date()) == 0) error("出口不存在")
                }.rethrowCancellation()
            }.onFailure { reportExitMutationFailure("启用/禁用", id, it) }

        /**
         * 删除出口。
         *
         * @return 失败 = 该 id 已不存在 (通常是并发删除/连带删服务器) 或写入异常。
         *   删除是幂等语义上"目标状态已达成"的场景, 但仍必须让**调用方可以看见**陈旧 id:
         *   `删除出口失败 · id=N` 进应用内日志, 并返回 [Result.failure]。
         */
        suspend fun delete(id: Long): Result<Unit> =
            withContext(Dispatchers.IO) {
                runCatching {
                    if (dao.delete(id) == 0) error("出口不存在")
                }.rethrowCancellation()
            }.onFailure { reportExitMutationFailure("删除", id, it) }

        /**
         * 出口写操作失败的可观测出口: 无 adb 现场只有应用内日志可见; 动态内容 (id/异常消息) 拼进
         * message, 节流键用静态前缀 (`出口<动作>失败`), 否则每条 id 都不同 → 节流完全失效。
         */
        private fun reportExitMutationFailure(
            action: String,
            id: Long,
            error: Throwable,
        ) {
            val reason = error.message ?: error::class.simpleName ?: "未知原因"
            VpnController.appLogThrottled(
                message = "出口${action}失败 · id=$id — $reason (目标可能已被删除)",
                level = LogLevel.WARNING,
                throttleKey = "出口${action}失败",
            )
        }

        companion object {
            const val DEFAULT_PRIORITY = 100

            /** 规则文本里引用该出口的行数 (改名/删除前的提示用; 纯文本匹配, 不做完整解析)。 */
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

private fun ProxyExitEntity.toDomain(): ProxyExit =
    ProxyExit(
        id = id,
        name = name,
        serverId = serverId,
        enabled = enabled,
        priority = priority,
    )
