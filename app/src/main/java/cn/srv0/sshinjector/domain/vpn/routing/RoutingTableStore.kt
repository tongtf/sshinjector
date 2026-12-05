package cn.srv0.sshinjector.domain.vpn.routing

import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.usecase.ProxyExitRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.exit.ProxyExit
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 路由表快照 (规则 + 当前出口集合)。
 *
 * `table` 不可变、`@Volatile` 交换: 数据面每次新建连接只读一次引用, 不在 SYN 路径上加锁/解析。
 */
data class RoutingSnapshot(
    val enabled: Boolean = false,
    val failoverEnabled: Boolean = true,
    /** 当前启用的附加出口 (priority 升序)。主出口 `default` 不在此列 (它恒等于当前连接的服务器)。 */
    val exits: List<ProxyExit> = emptyList(),
    val table: RoutingTable = RoutingTable.EMPTY,
) {
    /** 出口名集合 (`default` 由 [RoutingTable] 内部恒视为可用, 不需要放进来)。 */
    val knownExitNames: Set<String> get() = exits.mapTo(HashSet()) { it.name }

    companion object {
        /** 关闭态的规范快照: 数据面必须逐字节等同改造前。 */
        val DISABLED =
            RoutingSnapshot(
                enabled = false,
                failoverEnabled = true,
                exits = emptyList(),
                table = RoutingTable.EMPTY,
            )

        /**
         * 纯构造 (可单测, 不碰 DataStore/Room)。
         *
         * `enabled=false` 时**不解析规则文本** —— 关闭状态下连解析成本与解析告警都不该出现,
         * 这是 P0/P1 "零行为变化" 的具体含义。
         */
        fun build(
            enabled: Boolean,
            failoverEnabled: Boolean,
            rulesText: String,
            enabledExits: List<ProxyExit>,
        ): RoutingSnapshot {
            if (!enabled) return DISABLED
            val names = enabledExits.mapTo(HashSet()) { it.name }
            return RoutingSnapshot(
                enabled = true,
                failoverEnabled = failoverEnabled,
                exits = enabledExits,
                table = RoutingTable.fromText(rulesText, names),
            )
        }
    }
}

/**
 * 路由快照的唯一持有者 (设计 §8.10)。
 *
 * 谁会读它: P2 之后 `TcpStateMachine.forwardSynToTunnel` 每次新建连接读一次
 * [current] 的 `table`; 探活/快照读 [current] 的 `exits`。
 *
 * 谁会写它: `VpnController.connect` (会话开始) 与规则/出口变更后的 [refresh]。
 * **P1 阶段只读不生效**: `resolveExit` 尚未接线, 配置可在 UI 里改、能在测试框里验证。
 */
@Singleton
class RoutingTableStore
    @Inject
    constructor(
        private val settingsDataStore: SettingsDataStore,
        private val proxyExitRepository: ProxyExitRepository,
    ) : RoutingSnapshotSource {
        @Volatile
        private var current: RoutingSnapshot = RoutingSnapshot.DISABLED

        /** 并发 refresh (UI 开关 + connect) 串行化: 两次写 (`current` / StateFlow) 必须成对完成。 */
        private val refreshMutex = Mutex()

        /** 数据面无锁读入口 (每次新建连接调一次)。 */
        override fun current(): RoutingSnapshot = current

        /**
         * 从 DataStore + Room 重新解析。连接前/规则变更后调用。
         *
         * 读取失败 (DataStore 文件损坏/磁盘错误、Room 异常) 时**保留上一份快照**并返回它:
         * 调用方 `VpnController` 的出口对账 collector 直接跑在 `refresh()` 上, 异常逃出去会
         * 取消整个 collector —— 之后运行中的出口再也不会被回收 (stale exit 永久泄漏),
         * 比"这一次没刷到新配置"严重得多。取消必须原样上抛, 否则退出会话时协程不再可取消。
         * 读取失败只记一条 INFO (静态节流键): 这是无害降级, 用 WARNING 会让"故障归因"
         * 把一次 DataStore/Room 抖动归成一类故障。
         */
        suspend fun refresh(): RoutingSnapshot =
            refreshMutex.withLock {
                val previous = current
                val snapshot =
                    try {
                        val enabled = settingsDataStore.multiExitEnabled.first()
                        val failover = settingsDataStore.multiExitFailoverEnabled.first()
                        val rules = settingsDataStore.multiExitRules.first()
                        val exits = proxyExitRepository.getEnabled()
                        RoutingSnapshot.build(enabled, failover, rules, exits)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        VpnController.appLogThrottled(
                            "路由配置读取失败 — 保留上一份快照 (下次刷新重试)",
                            level = LogLevel.INFO,
                            throttleKey = "路由配置读取失败",
                        )
                        return@withLock previous
                    }
                current = snapshot
                snapshot
            }

        /**
         * 断开/回滚到关闭态 (之后所有连接走 default, 与改造前一致)。
         * 必须与 [refresh] 共用 refreshMutex: 否则"断开时的 reset"与"UI toggle 触发的 refresh"
         * 并发时, 旧 refresh 可能在 reset 之后把 enabled 快照写回去 (跨会话残留)。
         */
        suspend fun reset() {
            refreshMutex.withLock { current = RoutingSnapshot.DISABLED }
        }
    }
