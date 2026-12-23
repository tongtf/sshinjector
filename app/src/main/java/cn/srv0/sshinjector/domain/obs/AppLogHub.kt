package cn.srv0.sshinjector.domain.obs

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 应用内日志出口 (从 `VpnController` 抽出, 行为逐字保留)。
 *
 * 为什么单独成对象: 数据面 (TcpStateMachine/UdpRelay/DNS…) 由 DI 独立提供, 拿不到 VpnController
 * 实例, 却要写应用内诊断日志 (机器无 adb, 这是唯一可见的诊断面); VpnController 只是调用方之一
 * (它保留同名转发壳, 调用点 0 改动)。抽出后"日志出口"与"VPN 编排"解耦, 也是 VpnController
 * 拆分的前置。
 *
 * 四条不变量 (破坏必回归):
 * 1. [AppMetrics] 只在 [addLog] 计数 —— **全仓唯一的落盘出口**; [appLogThrottled] 经 [appLog]
 *    转调它, 两处都记会重复计数。
 * 2. 时间戳在**写入侧**生成 (注入的时钟) —— LogViewModel 打开界面回放 replay 缓存时不会把历史
 *    条目全部伪造成"现在"; clear 也能按 cutoff 精确剔除存量。
 * 3. 节流表溢出**只淘汰过期条目** (见 [appLogThrottled] 的注释), 绝不整表 clear 除非到硬上限。
 * 4. WARNING/ERROR 在普通流之外**另存**一份到有界审计环 ([auditSnapshot]): 慢订阅者占满
 *    replay(500)+extra(10) 时 `tryEmit` 会失败, 普通流里的行随之丢失, 但故障行仍留在审计环里
 *    (环满淘汰最旧并累加 [auditDroppedCount] —— 有界, 但绝不静默)。
 *
 * 并发约定: 单个 key 的"查旧值 → 决定是否放行 → 写新值"由 [ConcurrentHashMap.compute] 原子完成;
 * 表级操作 (修剪/硬清) 由 [appLogThrottlePruneLock] 串行, 审计环的读写由 [auditLock] 串行。
 * `tryEmit` 失败 (慢订阅者占满缓冲) 只累加 [emitFailureCount] 计数, **绝不**从失败路径再写日志 (递归)。
 *
 * 纯 JVM (无 Android/Context 依赖), 可单测。
 */
object AppLogHub {
    // replay=500: 日志界面未打开时保留最近 500 条 (无订阅者时 replay 缓存是唯一副本);
    // 界面打开时订阅者先收到 replay 批量, 再持续接收增量。
    private val _logFlow =
        MutableSharedFlow<LogLine>(
            replay = 500,
            extraBufferCapacity = 10,
        )
    val logFlow: SharedFlow<LogLine> = _logFlow.asSharedFlow()

    /**
     * 应用内日志节流窗口的默认值 (高频故障/重试风暴的默认窗口)。
     *
     * internal 而非 private: `VpnController.appLogThrottled` 转发壳的同名默认参数引用它,
     * 保证窗口只有一个来源 (别在别处再抄一个 10_000L)。
     */
    internal const val APP_LOG_THROTTLE_MS = 10_000L

    /** 节流表淘汰阈值: 取最大节流窗口 (SOCKS 失败/零回程等) 的 6 倍, 安全起见取 60s。 */
    private const val APP_LOG_THROTTLE_PRUNE_MS = 60_000L

    /**
     * `tryEmit` 失败次数: 慢订阅者把 replay(500)+extra(10) 的缓冲占满时, 日志行被丢弃。
     *
     * 失败路径**不能**再写日志 (会递归回本出口), 所以只计数; 诊断面/单测经 [emitFailureCount] 读取。
     */
    private val emitFailures = AtomicLong()

    internal fun emitFailureCount(): Long = emitFailures.get()

    /**
     * 审计环容量: WARNING/ERROR 的独立第二份副本, 与 SharedFlow 缓冲完全解耦。
     *
     * 普通通道在缓冲满时丢行 (只计数); 故障行 (WARNING/ERROR) 另存这里, 保证"缓冲满"永远
     * 丢不掉最近的故障证据。256 条有界, 且只收故障级别, 内存代价远小于 replay 缓存。
     */
    internal const val AUDIT_RING_CAPACITY = 256

    /**
     * 审计环全部状态 ([auditRing] + [auditDropped]) 的唯一互斥锁。
     *
     * 必须存在: [addLog] 来自数据面多个线程, [auditSnapshot] 来自任意线程, 而 `ArrayDeque`
     * 非线程安全 —— 无锁读 `isNotEmpty()`/`size` 会与淘汰交错, 拿到撕裂的快照。
     */
    private val auditLock = Any()

    /** WARNING/ERROR 的有界副本, 旧→新 (与写入顺序一致); 只在 [auditLock] 内访问。 */
    private val auditRing = ArrayDeque<LogLine>(AUDIT_RING_CAPACITY)

    /** 审计环满时被淘汰的行数; 只在 [auditLock] 内访问。有界不等于静默丢。 */
    private var auditDropped = 0L

    /**
     * 审计环快照 (旧→新): 与普通流是否丢行无关, 始终含最近 [AUDIT_RING_CAPACITY] 条故障行。
     *
     * 返回副本, 调用方改动它不影响环; 并发写入下每次快照都是锁内的一致切片。
     */
    fun auditSnapshot(): List<LogLine> = synchronized(auditLock) { auditRing.toList() }

    /** 自上次 [clearLogs]/[resetForTest] 起, 审计环因容量上限淘汰掉的 WARNING/ERROR 行数。 */
    fun auditDroppedCount(): Long = synchronized(auditLock) { auditDropped }

    /**
     * 写入侧时钟 (生产 = 系统墙钟; 单测注入假时钟)。
     *
     * 时间戳与节流窗口都必须能被确定性测试, 所以不直接调 `System.currentTimeMillis()`。
     */
    @Volatile
    private var clock: () -> Long = { System.currentTimeMillis() }

    /**
     * 单测用: 复位时钟, 清空节流表、`tryEmit` 失败计数与审计环 (replay 缓存用 [clearLogs] 单独清)。
     *
     * 本对象是进程级单例, 节流表/审计环会跨用例残留 (前一个用例写下的窗口会吞掉后一个用例的写入),
     * 所以每个用例的 @Before/@After 都必须调它做隔离。
     */
    internal fun resetForTest(newClock: () -> Long = { System.currentTimeMillis() }) {
        clock = newClock
        appLogThrottleMap.clear()
        emitFailures.set(0)
        synchronized(auditLock) {
            auditRing.clear()
            auditDropped = 0
        }
    }

    fun addLog(
        message: String,
        level: LogLevel,
    ) {
        // 故障归因: **全仓唯一的落盘出口**, WARNING/ERROR 按静态前缀计数 (见 AppMetrics)。
        // 放这里而不是 appLogThrottled: 后者经 appLog 转调本函数, 两处都记会重复计数。
        AppMetrics.record(level, message)
        // 时间戳在写入侧生成: LogViewModel 打开界面时回放 replay 缓存不会把历史条目
        // 全部伪造成 "现在"; clear 也能按 cutoff 精确剔除存量
        val line = LogLine(clock(), level, message)
        // 审计副本先于 tryEmit: 普通缓冲满导致的失败不得连带丢掉故障证据。
        recordAudit(line)
        val accepted = _logFlow.tryEmit(line)
        // 失败 = 缓冲已满 (慢订阅者), 本行从普通流丢弃; 只计数, 不写日志 (否则递归回本函数)。
        if (!accepted) emitFailures.incrementAndGet()
    }

    /**
     * 把故障级别 (WARNING/ERROR) 的行另存进审计环; 其它级别直接返回 (不取锁)。
     *
     * 环满时淘汰最旧一条并累加 [auditDropped] —— 内存有界, 但淘汰永远可数。
     */
    private fun recordAudit(line: LogLine) {
        if (line.level != LogLevel.WARNING && line.level != LogLevel.ERROR) return
        synchronized(auditLock) {
            if (auditRing.size >= AUDIT_RING_CAPACITY) {
                auditRing.removeFirst()
                auditDropped++
            }
            auditRing.addLast(line)
        }
    }

    /**
     * 清空日志: replay 缓存 + 审计环 + 审计淘汰计数 (订阅方各自的列表由 LogViewModel 同步清理)。
     *
     * 审计环随 clear 一起清: 用户看到的"清空"必须是真的空, 且空环上不得残留淘汰计数。
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun clearLogs() {
        _logFlow.resetReplayCache()
        synchronized(auditLock) {
            auditRing.clear()
            auditDropped = 0
        }
    }

    /**
     * 应用内日志 (用户无 adb, 这是唯一可见的诊断面)。
     * 默认 INFO —— **异常必须显式声明级别**, 否则正常的生命周期/观测日志会被刷成警告,
     * 真正的故障反而淹没在噪声里 (曾把"隧道通道就绪/连接结束"全标成 WARNING)。
     */
    fun appLog(
        message: String,
        level: LogLevel = LogLevel.INFO,
    ) {
        addLog(message, level)
    }

    // 同文案节流表: Play 下载失败会按秒级重试, 不节流会把应用内日志刷穿
    private val appLogThrottleMap = ConcurrentHashMap<String, Long>()

    /**
     * 表级操作 (修剪过期窗口 / 硬上限整表清空) 的互斥锁。
     *
     * 没有它: 两个线程同时看到"超过硬上限"会先后 clear, 后一次 clear 会把前一次清空之后
     * 新写入的节流窗口整片抹掉 (窗口被提前解除 = 高频文案同时放行, 刷穿 replay=500 缓存)。
     * 锁内必须重新读取表大小 (双重检查), 不能凭锁外的过期快照 clear。
     */
    private val appLogThrottlePruneLock = Any()

    /**
     * 同 [appLog], 同文案节流窗口内只记一次 (高频故障/重试风暴会刷穿 replay 缓存)。
     *
     * @param throttleKey 节流表的键, 默认 = [message]。**文案里拼进了动态内容
     *   (域名/IP/异常信息/计数) 的失败类日志必须传静态前缀**: 默认键随每条动态内容变化,
     *   重试风暴 (Play 每秒重连、每条连接的异常文案都不同) 会同时造成两件事 ——
     *   节流形同虚设 (每条都放行), 以及节流表被不同键灌爆后触发整表 clear,
     *   把其它文案已建立的节流窗口一次性全部解除, 正好刷穿 replay=500 日志缓存。
     *   生命周期类 (每连接一条、需要看域名区分) 的 INFO 日志保持默认键即可。
     *   节流表只存 Long 时间戳, 键短而固定才安全; [message] 仍按原样输出 (含动态细节)。
     */
    fun appLogThrottled(
        message: String,
        windowMs: Long = APP_LOG_THROTTLE_MS,
        level: LogLevel = LogLevel.INFO,
        throttleKey: String = message,
    ) {
        val now = clock()
        // 硬上限判据用"插入前"的表大小 (与旧实现逐字一致): 插入后再判会让边界整体前移一条
        // (恰好 2049 条时就清表, 旧行为是插入前 > 2048 = 第 2050 条)。
        val sizeBefore = appLogThrottleMap.size
        var emit = false
        appLogThrottleMap.compute(throttleKey) { _, last ->
            if (last != null && now - last < windowMs) {
                // 窗口内: 原样保留已存时间戳。绝不能写 now: 时钟回拨时更旧的 now 会把窗口
                // 起点拉回去 = 缩短窗口, 同一 key 在本窗口内会被再次放行。
                last
            } else {
                emit = true
                // 时间戳单调推进: 并发的两次放行里, 更旧的 now 不得覆盖更新的时间戳。
                if (last != null && last > now) last else now
            }
        }
        if (!emit) return
        pruneThrottleTableIfNeeded(now, sizeBefore)
        appLog(message, level)
    }

    /**
     * 溢出时**只淘汰过期条目**, 不能整表 clear: 那会一次性解除所有节流窗口,
     * 让积压的高频文案同时放行, 正好刷穿 replay=500 缓存。
     *
     * [sizeBefore] 是本线程插入前的表大小 (硬上限沿用旧判据); 锁内再用当前大小确认一次,
     * 避免另一个线程刚清过表后, 本线程凭过期快照再清一遍把新窗口抹掉。
     */
    private fun pruneThrottleTableIfNeeded(
        now: Long,
        sizeBefore: Int,
    ) {
        if (sizeBefore <= 512) return
        synchronized(appLogThrottlePruneLock) {
            if (appLogThrottleMap.size > 512) {
                appLogThrottleMap.entries.removeIf { now - it.value > APP_LOG_THROTTLE_PRUNE_MS }
            }
            if (sizeBefore > 2048 && appLogThrottleMap.size > 2048) {
                appLogThrottleMap.clear()
            }
        }
    }
}
