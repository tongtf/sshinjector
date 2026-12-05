package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import kotlinx.coroutines.Dispatchers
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
 * **删除必须串行**: "读剩余行 → 提升默认 → 删行 → 清 lastServerId" 是一个读-改-写序列。
 * 两个入口 (列表页连点 / 编辑页与仪表盘并发) 交错执行时, 后一个会拿着**先删除前**读到的
 * 剩余行去提升默认 —— 可能把刚被另一个删除操作删掉的行 (或即将被删的行) 设成默认, 也可能
 * 让 `lastServerId` 指向已删除的 id。锁内**重新读取**状态, 不能用调用前的快照。
 */
@Singleton
class ServerDeleter
    @Inject
    constructor(
        private val serverRepository: ServerRepository,
        private val settingsDataStore: SettingsDataStore,
    ) {
        /** 串行化所有删除 (进程内唯一入口, 单例持有即可)。 */
        private val deleteMutex = Mutex()

        suspend fun delete(id: Long) =
            withContext(Dispatchers.IO) {
                deleteMutex.withLock {
                    // 全部读取都在锁内完成, 否则提升依据 (remainingIds) 与 lastServerId 可能已过期
                    val wasActive = serverRepository.getServerById(id)?.isActive == true
                    val remaining = serverRepository.getAllServers().map { it.id }.filter { it != id }
                    val plan =
                        serverDeletionPlan(
                            wasActive = wasActive,
                            remainingIds = remaining,
                            lastServerId = settingsDataStore.lastServerId.first(),
                            deletedId = id,
                        )
                    serverRepository.deleteServer(id)
                    plan.nextActiveId?.let { serverRepository.setActiveServer(it) }
                    if (plan.clearLastServerId) settingsDataStore.clearLastServerId()
                }
            }
    }
