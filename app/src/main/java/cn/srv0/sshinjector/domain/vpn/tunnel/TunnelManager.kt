package cn.srv0.sshinjector.domain.vpn.tunnel

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.exit.ExitHealth
import cn.srv0.sshinjector.domain.vpn.exit.ExitId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 出口 (exit) 注册表: 一个出口 = 一个插件实例 = 一个 `Socks5ProxyServer` + 一个 `JschSshClient`。
 *
 * 键是**出口 id** (`default` / 用户命名), 不是协议名 —— 旧实现按协议名分键,
 * 第二个 socks5 实例会把第一个覆盖掉且不 `disconnect()` (端口/会话泄漏, 附录 C-4)。
 */
@Singleton
class TunnelManager
    @Inject
    constructor(
        private val factories: Map<String, @JvmSuppressWildcards TunnelPluginProvider>,
    ) {
        companion object {
            private const val TAG = "TunnelManager"
        }

        /** 一个已启动的出口。 */
        data class ActiveExit(
            val id: String,
            /** 展示名 (日志前缀); 主出口为空串。 */
            val label: String,
            /** 服务器地址, 只进快照/UI (`hk(hk2.example.com)`); 别塞进 label。 */
            val serverHost: String,
            val plugin: TunnelPlugin,
            val startedAt: Long,
            @Volatile var health: ExitHealth = ExitHealth.Ready,
            @Volatile var degradedSince: Long = 0,
            @Volatile var lastProbeOkAt: Long = 0,
            @Volatile var connTotal: Long = 0,
            @Volatile var failTotal: Long = 0,
            @Volatile var degradeTotal: Long = 0,
            @Volatile var lastError: String = "",
            // 活跃连接数**不在这里记账**: 单一来源是 `plugin.activeConnections`
            // (= `Socks5ProxyServer.connections.size`), 软上限直接读它 (I-19)。
            // 另记一份 = 两处增减不同步 → 软上限要么永不触发要么永久触发。
        )

        /**
         * 出口运行态**不可变快照** (UI / 只读消费方专用)。
         *
         * 与 [ActiveExit] 的差别只有一条: **不含 `plugin` 引用**。UI 拿不到插件就不会顺手去读
         * 插件内部状态 (连接数/健康), 那正是 chip 显示"永远 Ready / 连接数恒 0"的根源 (P0-2)。
         * 所有字段在发布时取值并冻结; 每次 [publishExits] 都是新实例, `StateFlow` 按值比较
         * 才会真的发射 (复用旧实例 = 变化永远看不到)。
         */
        data class ExitSnapshot(
            val id: String,
            /** 展示名 (日志前缀); 主出口为空串。 */
            val label: String,
            val serverHost: String,
            val health: ExitHealth,
            /** 发布瞬间的活跃连接数 (单一来源 = `plugin.activeConnections`)。 */
            val activeConnections: Int,
            val connTotal: Long,
            val failTotal: Long,
            val degradeTotal: Long,
            val lastError: String,
            val startedAt: Long,
            /**
             * 发布瞬间的会话累计流量 (诊断段渲染的 `↑↓`); null = 插件不提供 (失败记录/测试替身)。
             *
             * 放进快照而不是让渲染方回头读插件: 消费方拿到的就是一份冻结值, 出口在读取与渲染
             * 之间被摘除也不会让整条诊断行跟着丢字段 (P0-2 同一纪律)。
             */
            val sessionTraffic: SessionTraffic? = null,
        )

        private val exits = ConcurrentHashMap<String, ActiveExit>()

        /**
         * 启动失败的出口留下的**轻量记录**: 只保留展示/诊断字段, **不持有 `plugin`**。
         *
         * 失败插件由失败分支当场 `disconnect()`; 这条记录只保留几个值, 同 id 重建或
         * [stopAll] 时整条消失。旧实现把 `ActiveExit` (含插件) 留在表里, 那套已断开的插件
         * 与其引用一直活到重建/全停。
         */
        private data class FailedExit(
            val id: String,
            /** 展示名 (日志前缀); 主出口为空串。 */
            val label: String,
            val serverHost: String,
            val lastError: String,
            val failTotal: Long,
            val startedAt: Long,
            val failedAt: Long,
        ) {
            fun toSnapshot(): ExitSnapshot =
                ExitSnapshot(
                    id = id,
                    label = label,
                    serverHost = serverHost,
                    health = ExitHealth.Failed,
                    // 失败出口没有插件: 没有连接, 也没有累计连接/降级
                    activeConnections = 0,
                    connTotal = 0,
                    failTotal = failTotal,
                    degradeTotal = 0,
                    lastError = lastError,
                    startedAt = startedAt,
                )
        }

        /**
         * 启动失败的出口 (无插件)。与 [exits] **互斥**: 同一个 id 最多出现在一边。
         *
         * 只进快照 ([publishExits] 合并为 `health = Failed`), [exit]/[exitsSnapshot] 看不到它 ——
         * 选路 (`selectExit` 经 [exit]) 与健康巡检因此天然不会碰失败出口。
         */
        private val failedExits = ConcurrentHashMap<String, FailedExit>()

        /**
         * 出口状态锁: **所有**计数写 (conn/fail/degrade) 与"改状态 + 发布快照"都经它串行。
         *
         * `publishExits()` 本身是"读全表 → 造新列表 → 赋值"的多步操作, 不串行的话
         * `noteDegraded` 与 `startExit`/`stopExit` 交错, 旧快照可能后落地 (chip 停在上一帧)。
         * 锁只覆盖内存短操作, **不得**跨 `plugin.connect()`/`disconnect()` 持有。
         */
        private val stateLock = Any()

        /** 主出口的插件 (兼容既有 `getActiveOrFallback` 语义)。 */
        private val activePlugin = MutableStateFlow<TunnelPlugin?>(null)

        /**
         * 会话内出口运行态 (UI chip / 排障): 每次启停或健康变化后重新发布。
         * 只发布**不可变**快照列表, UI 不接触 map/plugin 内部。
         *
         * 发布时机**刻意不含** `noteConnection`/`noteHandshakeFailure` (每次连接一次 →
         * 高频分配, 见方案 R2): 连接数/失败数在两次发布之间是冻结值, 下一次启停/健康变化
         * 会用最新值重算整份快照。
         */
        private val mutableExitsState = MutableStateFlow<List<ExitSnapshot>>(emptyList())
        val exitsState: StateFlow<List<ExitSnapshot>> = mutableExitsState.asStateFlow()

        private fun publishExits() {
            // 每次 map 出新实例 (不可变副本): 只发布出口的**值**, 不发布可变对象本身。
            // 计算与赋值必须同锁: 否则后算出的旧快照可能覆盖先发布的新快照。
            // 失败记录 (无插件) 合并进同一份快照, 按失败时间稳定排序后追加在活动出口之后。
            synchronized(stateLock) {
                val failed =
                    failedExits.values
                        .sortedWith(compareBy({ it.failedAt }, { it.id }))
                        .map { it.toSnapshot() }
                mutableExitsState.value = exits.values.map { it.toSnapshot() } + failed
            }
        }

        /** 摘掉某个 id 的失败记录 (若有) 并发布: 同 id 重建开始时调用。 */
        private fun dropFailedExit(id: String) {
            synchronized(stateLock) {
                if (failedExits.remove(id) != null) publishExits()
            }
        }

        /**
         * 只有主出口**健康 (Ready)** 才对外发布它的插件; Starting/Failed/Degraded 一律返回 null
         * (启动失败的主出口只留下不持插件的 `FailedExit` 记录, [exits] 里没有条目, 死插件
         * 不会经 `getActiveOrFallback()` 交给消费方)。
         */
        private fun readyDefaultPlugin(): TunnelPlugin? {
            val entry = exits[ExitId.DEFAULT] ?: return null
            return entry.takeIf { it.health == ExitHealth.Ready }?.plugin
        }

        /**
         * 立即重新发布出口快照。
         *
         * 供**绕过** [noteDegraded]/[noteRecovered] 直接改 `ActiveExit.health` 的路径调用
         * (健康巡检先改状态再记账): 不补这一下, chip / 统计页会停在上一帧。
         */
        fun publishExitsNow() = publishExits()

        private fun ActiveExit.toSnapshot(): ExitSnapshot =
            ExitSnapshot(
                id = id,
                label = label,
                serverHost = serverHost,
                health = health,
                // 连接数不在此记账: 单一来源是插件的连接表, 发布时取一次瞬时值
                activeConnections = plugin.activeConnections,
                connTotal = connTotal,
                failTotal = failTotal,
                degradeTotal = degradeTotal,
                lastError = lastError,
                startedAt = startedAt,
                sessionTraffic = plugin.sessionTraffic,
            )

        /**
         * 会话代际: `stopAll()` 自增。`startExit` 在每个挂起点之后复查 ——
         * 断开之后才完成的启动必须立刻回收, 否则会出现"断开后端口/会话复活" (I-5/I-7)。
         */
        @Volatile private var sessionGeneration = 0L

        init {
            Log.d(TAG, "Registered tunnel factories: ${factories.keys}")
        }

        /**
         * 启动一个出口。
         *
         * - 幂等: 同 id 已在运行直接返回 success (重复启动不重建池);
         * - 失败**不**移除旧的可用实例 (设计 §8.4); 失败本身只登记一条不持插件的 `FailedExit`
         *   记录 (快照显示 Failed), 插件当场断开, 同 id 下次启动先摘掉该记录再重建;
         * - 每个挂起点之后复查 [sessionGeneration], 断开后完成的启动立即 disconnect 并失败。
         *
         * **不持锁跨 `connect()`**: `connect()` 是阻塞式 SSH 建池 (可达数秒), 持锁会让
         * `forceReset()` 的 `stopAll()` 卡在它后面 (用户点断开却要等 10s)。
         * 启动/停止的串行化由 `VpnController.connectMutex` 保证; 绕过它的 `forceReset`
         * 由 [sessionGeneration] 兜底 (启动完成时发现代际变了就自我回收)。
         *
         * @param label 只进日志前缀; 主出口必须传空串 (关闭多出口时日志逐字不变)
         * @param serverHost 只进快照/UI
         */
        suspend fun startExit(
            id: String,
            protocolId: String,
            label: String,
            serverHost: String,
            config: TunnelConfig,
        ): Result<Unit> {
            exits[id]?.let { existing ->
                when (existing.health) {
                    // 已经**在启动中**: 不能回 "success"(调用方会以为出口可用), 也不能再起一个池
                    ExitHealth.Starting -> return Result.failure(IllegalStateException("Exit $id is still starting"))
                    // 防御: 失败条目本应在失败分支就摘除并入 failedExits (见下); 旧形态若还在表里,
                    // 同样先摘除再重建, 否则会静默假成功, 出口永远不恢复
                    ExitHealth.Failed -> {
                        exits.remove(id, existing)
                        runCatching { existing.plugin.disconnect() }
                        publishExits()
                    }
                    // Ready/Degraded/Stopped(已 remove): 已在运行, 幂等成功
                    else -> return Result.success(Unit)
                }
            }
            // 同 id 重建: 上一次失败只剩轻量记录 (无 plugin), 摘掉; 本次再失败会重新登记。
            dropFailedExit(id)

            val factory =
                factories[protocolId]
                    ?: return Result.failure(IllegalArgumentException("Unknown tunnel: $protocolId"))

            val gen = sessionGeneration
            Log.d(TAG, "Starting plugin: $protocolId (exit=$id)")
            val plugin = factory.create(id, label)
            // **先登记 (health=Starting) 再 connect**: 否则 `stopAll()`/`stopExit()` 看不到
            // "正在建池"的出口, 中途断开时那套 SSH 会话池会残留到进程结束 (sessionGeneration
            // 只兜住"启动完成之后"的那一半)。Starting 也让快照能区分"起来了"和"还在连"。
            val entry =
                ActiveExit(
                    id = id,
                    label = label,
                    serverHost = serverHost,
                    plugin = plugin,
                    startedAt = System.currentTimeMillis(),
                    health = ExitHealth.Starting,
                )
            synchronized(stateLock) {
                exits[id] = entry
                publishExits()
            }

            return try {
                val result = plugin.connect(config)
                when {
                    gen != sessionGeneration -> {
                        // 断开已经发生 (stopAll 可能已经把它摘掉并 disconnect 过了)
                        exits.remove(id, entry)
                        runCatching { plugin.disconnect() }
                        Log.d(TAG, "Discarding exit $id started after session change")
                        Result.failure(IllegalStateException("Session changed while starting exit $id"))
                    }
                    exits[id] !== entry -> {
                        // 启动期间被 `stopExit(id)` 摘掉 (用户禁用/降级回收): 立刻回收刚建好的池。
                        // **不能**递增全局 `sessionGeneration` 来覆盖这一情形 —— 那会把其它正在
                        // 启动的出口一并判成过期 ("禁用 A, B 也启动失败", P1-13)。
                        exits.remove(id, entry)
                        runCatching { plugin.disconnect() }
                        Log.d(TAG, "Discarding exit $id stopped while starting")
                        Result.failure(IllegalStateException("Exit $id stopped while starting"))
                    }
                    result.isSuccess -> {
                        synchronized(stateLock) {
                            entry.health = ExitHealth.Ready
                            entry.lastError = ""
                            activePlugin.value = readyDefaultPlugin()
                            publishExits()
                        }
                        Result.success(Unit)
                    }
                    else -> {
                        // 方案 A 的轻量化: 失败出口仍出现在快照/UI (health=Failed), 但活动表里只摘不留 ——
                        // 记录不持有 plugin, 已断开的插件不会被本类引用到重建/stopAll 之后。
                        // 不参与选路 (exit() 看不到它), 本会话不自动复活, 下次 connect 重建。
                        synchronized(stateLock) {
                            if (exits.remove(id, entry)) {
                                failedExits[id] =
                                    FailedExit(
                                        id = id,
                                        label = label,
                                        serverHost = serverHost,
                                        lastError = result.exceptionOrNull()?.message ?: "启动失败",
                                        failTotal = entry.failTotal + 1,
                                        startedAt = entry.startedAt,
                                        failedAt = System.currentTimeMillis(),
                                    )
                            }
                            publishExits()
                        }
                        runCatching { plugin.disconnect() }
                        Log.e(TAG, "Failed to start $protocolId: ${result.exceptionOrNull()?.message}")
                        if (id == ExitId.DEFAULT) {
                            // 主出口失败 = 整个会话不可用, 进全局归因
                            VpnController.appLogThrottled(
                                "隧道插件启动失败 · $protocolId — ${result.exceptionOrNull()?.message}",
                                level = LogLevel.ERROR,
                                throttleKey = "隧道插件启动失败",
                            )
                        }
                        // 附加出口: 由调用方按出口名打一条 WARNING (E-3: 不进全局故障归因),
                        // 这里只留 logcat, 避免同一失败产生两条可见日志。
                        result
                    }
                }
            } catch (e: CancellationException) {
                // 启动被取消 (连接中途断开): 必须自己把池收掉, 否则没人再看得见它
                exits.remove(id, entry)
                runCatching { plugin.disconnect() }
                publishExits()
                throw e
            } catch (e: Exception) {
                exits.remove(id, entry)
                runCatching { plugin.disconnect() }
                publishExits()
                throw e
            }
        }

        /**
         * 停止并移除单个出口 (断开/禁用/降级后回收)。不存在的 id 是 no-op。
         * 只有失败记录 (无插件) 的 id 也会被清掉并发布快照。
         *
         * **只动自己的条目**: 不递增 [sessionGeneration] —— 那是 `stopAll()` 的全局语义,
         * 用在这里会让其它正在启动的出口全部作废 (P1-13)。启动中的出口由 `startExit`
         * 的 `exits[id] === entry` 身份复查兜住 (late success 自我回收)。
         *
         * 失败语义 (刻意如此): 条目**先**摘除 (标 [ExitHealth.Stopped] 并发布快照)
         * **再**断开插件, 所以插件断开失败不会把条目留在表里等重试
         * (再次 `stopExit` 只会是 no-op)。失败不再静默: 记一条带出口 id 的 WARNING
         * (`出口 <id> 断开失败 · <原因>`), 因为端口/SSH 池可能仍在泄漏。
         * [CancellationException] 原样上抛
         * (调用方协程被取消时必须继续取消, 不能折叠成"断开失败")。
         */
        suspend fun stopExit(id: String) {
            val exit =
                synchronized(stateLock) {
                    // 失败记录没有插件: 摘掉即完成 (无需 disconnect); 但表真的变化了就必须发布。
                    val failedRemoved = failedExits.remove(id) != null
                    val removed = exits.remove(id)
                    if (removed == null) {
                        if (failedRemoved) publishExits()
                        return
                    }
                    removed.health = ExitHealth.Stopped
                    activePlugin.value = readyDefaultPlugin()
                    publishExits()
                    removed
                }
            try {
                exit.plugin.disconnect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 条目已摘除, 不能假装插件一定停了: 用静态 throttleKey
                // (动态 id 当 key 会让节流失效)。
                val reason = e.message ?: e.javaClass.simpleName
                VpnController.appLogThrottled(
                    "出口 $id 断开失败 · $reason",
                    level = LogLevel.WARNING,
                    throttleKey = "出口断开失败",
                )
            }
        }

        /** 活动出口; 启动失败的 id 返回 null (失败记录不持插件, 只出现在 [exitsState] 快照里)。 */
        fun exit(id: String): ActiveExit? = exits[id]

        /** 该出口又接了一条新连接 (快照 `累计` 口径); 出口不存在时静默忽略。 */
        fun noteConnection(exitId: String) {
            synchronized(stateLock) {
                exits[exitId]?.let { it.connTotal++ }
            }
        }

        /** 握手阶段失败 (§9.5 快速重试的判据来源); 出口不存在时静默忽略。 */
        fun noteHandshakeFailure(
            exitId: String,
            detail: String,
        ) {
            // 同样不发布 (失败可能成批出现); 失败计数随下一次健康节拍进 UI
            synchronized(stateLock) {
                exits[exitId]?.let {
                    it.failTotal++
                    it.lastError = detail
                }
            }
        }

        /** 健康巡检判定降级。 */
        fun noteDegraded(
            exitId: String,
            reason: String,
        ) {
            synchronized(stateLock) {
                exits[exitId]?.let {
                    it.degradeTotal++
                    it.lastError = reason
                    publishExits()
                }
            }
        }

        /** 健康巡检判定恢复 (清掉最后一次失败原因)。 */
        fun noteRecovered(exitId: String) {
            synchronized(stateLock) {
                exits[exitId]?.let {
                    it.lastError = ""
                    publishExits()
                }
            }
        }

        /**
         * 可变条目列表 (含 `plugin`): **只给诊断/健康巡检用** (要读插件端口、探测、改 health)。
         * UI 层一律消费 [exitsState] 的 [ExitSnapshot], 不要拿这条路径去渲染。
         * 启动失败的出口不在其中 (它们只有快照里的轻量 Failed 记录)。
         */
        fun exitsSnapshot(): List<ActiveExit> = exits.values.toList()

        /**
         * 启动失败出口的**只读快照** (按出口 id 稳定排序): 不可变数据, **不含 `plugin`**。
         *
         * 与 [exitsSnapshot] 互补 —— 那个只含运行中的出口 (带插件), 这个只含失败记录
         * ([FailedExit] 在失败分支已当场 `disconnect()` 插件, 只剩展示/诊断字段)。
         * 同一 id 不会同时出现在两边 ([failedExits] 与 [exits] 互斥); 同 id 重建、
         * [stopExit] 或 [stopAll] 之后记录消失。
         *
         * 给数据面快照的多出口段用 (失败出口的原因必须可见), **不要**拿它做选路。
         */
        fun failedExitsSnapshot(): List<ExitSnapshot> = failedExits.values.sortedBy { it.id }.map { it.toSnapshot() }

        /**
         * 活动 + 失败出口的**单次读取**合并快照 (诊断专用): 两张表在同一把 [stateLock] 内读出,
         * 调用方拿到的必然是**某一瞬间**的一致视图。
         *
         * 为什么需要它: [exitsSnapshot] 与 [failedExitsSnapshot] 是两次独立读取, 两次之间出口
         * 可能在两张表之间搬动 ([startExit] 的"摘失败记录 → 登记活动条目", 失败分支的反向两步),
         * 诊断段就会把同一个 id 列两次 (活动 + 失败各一条), 或者一次都不列 ("消失": 先读的那张
         * 表已摘、后读的那张表还没登记)。
         *
         * 顺序与去重: 活动出口在前 ([ExitSnapshot] 由插件实时值冻结), 失败记录按 id 稳定排序
         * 追加并映射为 `health = Failed`; 最后按 id 去重 (**活动优先**), 兜住任何遗留的重叠。
         * 纯只读诊断, 不参与选路; 不要拿它替换 [exitsSnapshot] (后者要给出可读插件的条目)。
         */
        fun diagnosticsExitsSnapshot(): List<ExitSnapshot> =
            synchronized(stateLock) {
                val active = exits.values.map { it.toSnapshot() }
                val failed = failedExits.values.sortedBy { it.id }.map { it.toSnapshot() }
                (active + failed).distinctBy { it.id }
            }

        /** 当前主出口的插件; null = 隧道未就绪/已拆除 (插件不再有"未连接实例"兜底)。 */
        fun getActiveOrFallback(): TunnelPlugin? = activePlugin.value

        /**
         * 停止全部出口。**必须先自增代际**再 disconnect: 反了的话, 正在 `connect()` 里的
         * 附加出口会在断开之后登记成功 → 端口/SSH 会话跨会话泄漏。
         *
         * 单个出口断开失败**不中断**其余出口: 条目在断开前已整表摘除 (与 [stopExit] 同一终态契约),
         * 失败只让"端口/SSH 池可能仍在泄漏"可见 (一条带出口 id 与原因的 WARNING, 静态 throttleKey),
         * 然后继续停下一个。[CancellationException] 也**不中断**其余出口: 记下第一个, 全部断完后
         * 原样上抛 (取消不是单个出口的失败, 与 [stopExit] 的单出口契约一致; 立即上抛会让剩下的插件
         * 再也没人可达, 因为条目此刻已整表摘除)。
         *
         * 断开顺序按出口 id 字典序: 断开顺序本身没有语义 (每个出口相互独立, 排序前后断开的集合
         * 与次数完全相同), 但静态 throttleKey 意味着窗口内只有**第一条**失败 WARNING 可见 ——
         * 不排序的话归到哪个出口取决于 `ConcurrentHashMap` 的遍历顺序 (未定义), 日志不可复现,
         * 用例也无法断言具体 id。
         */
        suspend fun stopAll() {
            sessionGeneration++
            val snapshot =
                synchronized(stateLock) {
                    // 排序只影响日志归因/用例可复现性, 不改变"全部断开、各自恰好一次"的语义
                    val current = exits.values.sortedBy { it.id }
                    exits.clear()
                    // 失败记录一并清空: 断开后快照必须为空, 不能让上一会话的 Failed 留到新会话
                    failedExits.clear()
                    activePlugin.value = null
                    publishExits()
                    current
                }
            var firstCancellation: CancellationException? = null
            for (exit in snapshot) {
                exit.health = ExitHealth.Stopped
                try {
                    exit.plugin.disconnect()
                } catch (e: CancellationException) {
                    // 条目已整表摘除: 这里一走了之, 剩下的插件就再也没人可达 (端口/SSH 池泄漏)。
                    // 只记首个取消, 继续断开其余出口, 循环结束后原样上抛 (与 SessionTeardown 同语义)。
                    if (firstCancellation == null) firstCancellation = e
                } catch (e: Exception) {
                    // 条目已整表摘除, 但不能假装插件一定停了 (端口/SSH 池可能仍在):
                    // 继续停其它出口, 把这一条记成 WARNING。throttleKey 必须是静态前缀,
                    // 用动态出口 id 当 key 会让每个出口各占一个窗口 = 节流失效。
                    val reason = e.message ?: e.javaClass.simpleName
                    VpnController.appLogThrottled(
                        "出口 ${exit.id} 断开失败 · $reason",
                        level = LogLevel.WARNING,
                        throttleKey = "出口断开失败",
                    )
                }
            }
            firstCancellation?.let { throw it }
        }
    }
