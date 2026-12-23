package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.repository.LastServerStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 删除服务器的**唯一入口** (三个 UI 入口共用)。
 *
 * 旧实现的三个入口各写一遍: 仪表盘只删行、列表页删完提升默认、编辑页删完提升默认 ——
 * 没有任何一处清 `lastServerId`, 删除"最后连接的那台"后开机自启会去连一个不存在的 id,
 * 表现为"开机连不上 + 永久 Connecting"。
 *
 * 出口回收由 [VpnController] 订阅 `ProxyExitRepository.allExitsFlow` 完成 —— 不能放在这里:
 * `ServerRepository` 已被 `VpnController` 依赖, 反向依赖会形成 Hilt 循环。
 *
 * **执行顺序 (唯一权威描述, 改代码前先读这里)**:
 * 1. 锁内读取: 被删行 (`getServerById`)、剩余行 (`getAllServers`)、当前 `lastServerId`;
 *    由 [serverDeletionPlan] 一次算出"要不要提升默认"与"要不要清 last";
 * 2. 删行 ([ServerStore.deleteServer]);
 * 3. 提升默认 ([ServerStore.setActiveServer], 仅当被删的是默认服务器);
 * 4. 清 `lastServerId` (仅当被删的正是它), 放在 `finally` 里执行, 失败再有界重试一次。
 *
 * 为什么是这个顺序:
 * - **删行是唯一不可逆的一步, 也是失败闸门**: 它抛异常时行还在, `lastServerId` 仍指向一个
 *   存在的 id, 所以不做提升、也不清 last, 异常原样上抛;
 * - **行一旦删掉, 指向它的 `lastServerId` 就已悬空**, 与提升成功与否无关。所以清理放在
 *   `finally` 而不是提升之后的一行顺序代码: 提升失败/被取消时也必须清, 否则开机自启会去连
 *   一个不存在的 id。清理本身包在 [NonCancellable] 里, 取消也跳不过;
 * - **清理排在提升之后而不是之前**: 成功路径语义不变; 若清理失败 (DataStore 写失败), last
 *   无论先后都只能保持悬空, 先清只会额外丢掉"提升"这一步。清理失败先**有界重试一次**
 *   (写失败多为瞬时), 两次都失败才归因上抛, 悬空的 last 仍是残余风险
 *   —— 下一次成功连接会覆盖它; 上抛的是**第二次**的异常, **第一次作 suppressed 附带**
 *   (同一个实例不重复 suppress, 否则 addSuppressed 会用参数异常盖住真正的失败);
 * - **失败归因: 主异常优先**: 提升失败/被取消时, 清理失败只作 `addSuppressed` 附带, 绝不
 *   覆盖主异常; 只有没有主异常时才上抛清理异常。清理异常不在 `finally` 里直接抛出
 *   (detekt `ThrowingExceptionFromFinally`), 而是暂存到 finally 之后统一处理。
 *
 * **删除必须串行**: "读剩余行 → 删行 → 提升默认 → 清 lastServerId" 是一个读-改-写序列。
 * 两个入口 (列表页连点 / 编辑页与仪表盘并发) 交错执行时, 后一个会拿着**先删除前**读到的
 * 剩余行去提升默认 —— 可能把刚被另一个删除操作删掉的行 (或即将被删的行) 设成默认, 也可能
 * 让 `lastServerId` 指向已删除的 id。锁内**重新读取**状态, 不能用调用前的快照。
 */
@Singleton
class ServerDeleter
    @Inject
    constructor(
        private val serverRepository: ServerRepository,
        private val lastServerStore: LastServerStore,
    ) {
        /** 串行化所有删除 (进程内唯一入口, 单例持有即可)。 */
        private val deleteMutex = Mutex()

        suspend fun delete(id: Long) {
            withContext(Dispatchers.IO) {
                deleteMutex.withLock {
                    // 全部读取都在锁内完成, 否则提升依据 (remainingIds) 与 lastServerId 可能已过期
                    val wasActive = serverRepository.getServerById(id)?.isActive == true
                    val remaining = serverRepository.getAllServers().map { it.id }.filter { it != id }
                    val plan =
                        serverDeletionPlan(
                            wasActive = wasActive,
                            remainingIds = remaining,
                            lastServerId = lastServerStore.lastServerId.first(),
                            deletedId = id,
                        )
                    // 删行失败 = 行还在 = lastServerId 仍有效: 异常直接上抛, 不提升也不清 last。
                    serverRepository.deleteServer(id)
                    var promotionFailure: Throwable? = null
                    var clearFailure: Throwable? = null
                    try {
                        plan.nextActiveId?.let { serverRepository.setActiveServer(it) }
                    } catch (failure: Throwable) {
                        // 先暂存, 等 finally 清完 last 再上抛: 清理失败要作 suppressed 附在它上面。
                        promotionFailure = failure
                    } finally {
                        // 行已删: lastServerId 指向它就已悬空, 提升失败/取消也必须清。
                        if (plan.clearLastServerId) {
                            withContext(NonCancellable) {
                                suspend fun clearOnce(): Throwable? =
                                    try {
                                        lastServerStore.clearLastServerId()
                                        null
                                    } catch (failure: Throwable) {
                                        failure
                                    }

                                // 有界重试恰好一次: 两次都失败才归因上抛。
                                val firstFailure = clearOnce()
                                clearFailure =
                                    if (firstFailure == null) {
                                        null
                                    } else {
                                        // 第二次也失败时上抛它, 但第一次不能丢: 作 suppressed 附带。
                                        // 同一个实例被重复抛出时 addSuppressed 会抛 IllegalArgumentException,
                                        // 那反而会用参数异常盖住真正的清理失败, 所以先判 identity。
                                        clearOnce()?.also { retry ->
                                            if (retry !== firstFailure) retry.addSuppressed(firstFailure)
                                        }
                                    }
                            }
                        }
                    }
                    // 主异常优先: 清理失败只作 suppressed 附带, 绝不覆盖提升/取消。
                    mergeDeleteFailures(promotionFailure, clearFailure)?.let { throw it }
                }
            }
        }
    }

/**
 * 删除收尾的失败合并 (纯函数, 单测直接锁 suppressed 链):
 * - 有提升/取消主异常时返回它, 并把清理失败作 suppressed 附上 (同实例不重复附);
 * - 没有主异常时返回清理失败 (它自己可能已带第一次清理失败);
 * - 两者都空返回 null。
 *
 * 抽出来是因为 `withContext` 协程边界会对异常做 stack-trace recovery (复制实例,
 * 且不保证复制 suppressed), 测试无法在外层按身份断言内部链。
 */
internal fun mergeDeleteFailures(
    promotion: Throwable?,
    clear: Throwable?,
): Throwable? {
    if (promotion != null) {
        clear?.let { if (promotion !== it) promotion.addSuppressed(it) }
        return promotion
    }
    return clear
}
