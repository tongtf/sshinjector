package cn.srv0.sshinjector.domain.obs

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * 应用内日志出口 (从 `VpnController` 抽出, 行为逐字保留)。
 *
 * 为什么单独成对象: 数据面 (TcpStateMachine/UdpRelay/DNS…) 由 DI 独立提供, 拿不到 VpnController
 * 实例, 却要写应用内诊断日志 (机器无 adb, 这是唯一可见的诊断面); VpnController 只是调用方之一
 * (它保留同名转发壳, 调用点 0 改动)。抽出后"日志出口"与"VPN 编排"解耦, 也是 VpnController
 * 拆分的前置。
 *
 * 三条不变量 (破坏必回归):
 * 1. [AppMetrics] 只在 [addLog] 计数 —— **全仓唯一的落盘出口**; [appLogThrottled] 经 [appLog]
 *    转调它, 两处都记会重复计数。
 * 2. 时间戳在**写入侧**生成 (注入的时钟) —— LogViewModel 打开界面回放 replay 缓存时不会把历史
 *    条目全部伪造成"现在"; clear 也能按 cutoff 精确剔除存量。
 * 3. 节流表溢出**只淘汰过期条目** (见 [appLogThrottled] 的注释), 绝不整表 clear 除非到硬上限。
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
     * 写入侧时钟 (生产 = 系统墙钟; 单测注入假时钟)。
     *
     * 时间戳与节流窗口都必须能被确定性测试, 所以不直接调 `System.currentTimeMillis()`。
     */
    @Volatile
    private var clock: () -> Long = { System.currentTimeMillis() }

    /**
     * 单测用: 复位时钟并清空节流表 (replay 缓存用 [clearLogs] 单独清)。
     *
     * 本对象是进程级单例, 节流表会跨用例残留 (前一个用例写下的窗口会吞掉后一个用例的写入),
     * 所以每个用例的 @Before/@After 都必须调它做隔离。
     */
    internal fun resetForTest(newClock: () -> Long = { System.currentTimeMillis() }) {
        clock = newClock
        appLogThrottleMap.clear()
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
        _logFlow.tryEmit(
            LogLine(clock(), level, message),
        )
    }

    /** 清空日志 (replay 缓存 + 订阅方各自的列表由 LogViewModel 同步清理)。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun clearLogs() {
        _logFlow.resetReplayCache()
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
        val last = appLogThrottleMap[throttleKey]
        if (last != null && now - last < windowMs) return
        // 溢出时**只淘汰过期条目**, 不能整表 clear: 那会一次性解除所有节流窗口,
        // 让积压的高频文案同时放行, 正好刷穿 replay=500 缓存
        if (appLogThrottleMap.size > 512) {
            appLogThrottleMap.entries.removeIf { now - it.value > APP_LOG_THROTTLE_PRUNE_MS }
        }
        if (appLogThrottleMap.size > 2048) appLogThrottleMap.clear()
        appLogThrottleMap[throttleKey] = now
        appLog(message, level)
    }
}
