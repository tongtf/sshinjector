package cn.srv0.sshinjector.vpn

import android.util.Log
import cn.srv0.sshinjector.domain.model.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 重连调度的状态与去抖 (从 `SshVpnService` 原样迁出, 行为零变化):
 * 重连 CAS 占位、排队中的切换请求、自适应去抖 (`reconnectDeadline` 只提前不推后)、
 * 池失败退避补跑。真正的会话拆除/重建仍由 [autoReconnect] 回调执行, 本类只做调度与记账。
 *
 * 锁纪律: [reconnectLock] 同时守护"置 `reconnecting`/清 `poolFailReconnectPending`/排空
 * [pendingSwitch]"这一收尾临界区与 [switchServer] 的入队 —— 所有读写入口都在本类内,
 * 调用方不要再自己拿锁。
 */
internal class VpnReconnectScheduler(
    private val scope: CoroutineScope,
    private val canReconnect: (allowFailed: Boolean) -> Boolean,
    private val autoReconnect: suspend (ServerConfig?) -> Boolean,
    private val currentConfig: () -> ServerConfig?,
    private val isVpnRunning: () -> Boolean,
) {
    /**
     * 重连在途时到达的"切换服务器"请求: 由 autoReconnect 收尾 (见 [finishReconnect]) 时消费,
     * 避免静默丢弃。**生产者 ([queuePendingSwitch]) 与消费者 ([finishReconnect]) 都必须在
     * [reconnectLock] 内读写** —— 否则"读到 reconnecting=true → 收尾置 false 并排空 →
     * 生产者随后才入队"会让切换请求永久滞留 (旧实现的 TOCTOU)。
     */
    @Volatile private var pendingSwitch: ServerConfig? = null

    private var reconnectJob: Job? = null

    private val reconnectLock = Any()

    /** 已排定的重连时刻 (0 = 无); 用于"只提前不推后"的去抖合并。 */
    @Volatile private var reconnectDeadline = 0L

    // 重连互斥标志: compareAndSet 原子占位 (旧版 @Volatile check-then-set 有竞态,
    // 池失败/网络切换/解锁三个触发源可同时通过检查), 读取仍走 isReconnecting 属性
    private val reconnecting = AtomicBoolean(false)
    val isReconnecting: Boolean get() = reconnecting.get()

    // 池失败触发的重连已排队/进行中: 该失败的收尾由重连负责, vpnState=Failed 的
    // 观察者据此跳过 disconnect — 否则两个协程竞态, disconnect 拆掉刚重建的会话
    @Volatile var poolFailReconnectPending = false

    @Volatile var lastPoolFailReconnectAt = 0L

    // 退避窗口内被挡下的池失败重连补跑任务 (去重: 只允许一个在排)
    private var poolFailRetryJob: Job? = null

    /** 重连 CAS 占位: true = 本次抢到, 之后必须配对调用 [finishReconnect] 收尾。 */
    fun tryBeginReconnect(): Boolean = reconnecting.compareAndSet(false, true)

    /**
     * 重连收尾: 置 false + 复位池失败标志 + 排空 [pendingSwitch], 全部在同一 [reconnectLock]
     * 临界区 (与 [queuePendingSwitch] 的入队互斥, 否则排在"置 false 之后、入队之前"的切换
     * 请求永远没人消费)。返回排到的切换请求, 由调用方出锁后补跑。
     */
    fun finishReconnect(): ServerConfig? =
        synchronized(reconnectLock) {
            reconnecting.set(false)
            poolFailReconnectPending = false
            val pending = pendingSwitch
            pendingSwitch = null
            pending
        }

    /** 切换请求入队 (仅当重连在途): 返回 true = 已排队等重连收尾, false = 当前无重连在跑。 */
    fun queuePendingSwitch(config: ServerConfig): Boolean =
        synchronized(reconnectLock) {
            if (isReconnecting) {
                pendingSwitch = config
                true
            } else {
                false
            }
        }

    /** 用户主动断开: 排队中的切换请求作废 (非用户路径不能清, 见 disconnectInternal 注释)。 */
    fun clearPendingSwitch() {
        synchronized(reconnectLock) { pendingSwitch = null }
    }

    /**
     * 调度一次去抖重连。**只允许把计划提前, 不允许推后**:
     * "Wi-Fi 掉线(onLost, 0.5s) + 蜂窝可用(onAvailable, 2s)" 接连到达时,
     * 后者不能把已经排好的快速重连推到 2s 之后。
     */
    fun scheduleReconnect(delayMs: Long) {
        val deadline = System.currentTimeMillis() + delayMs
        synchronized(reconnectLock) {
            val current = reconnectDeadline
            if (current > 0 && current <= deadline) return
            reconnectDeadline = deadline
            reconnectJob?.cancel()
            reconnectJob =
                scope.launch {
                    val wait = deadline - System.currentTimeMillis()
                    if (wait > 0) delay(wait)
                    synchronized(reconnectLock) {
                        if (reconnectDeadline == deadline) reconnectDeadline = 0
                    }
                    if (canReconnect(true)) {
                        Log.d("SshVpnService", "Triggering auto reconnect after debounce")
                        autoReconnect(null)
                    }
                }
        }
    }

    /** 取消未执行的重连并把截止时间清零 (断开/重建/服务销毁必须调用, 否则会把新会话拆掉)。 */
    fun cancelPendingReconnect() {
        synchronized(reconnectLock) {
            reconnectDeadline = 0
            reconnectJob?.cancel()
            reconnectJob = null
        }
    }

    /**
     * 退避窗口内被挡下的池失败重连, 排一次窗口结束时刻的补跑。已有补跑在排时跳过
     * (StateFlow 不会重发 Failed, 无需为同一失败多次排队); 执行前重查 canReconnect,
     * 条件已失效 (已断开/已在重连) 则静默退出。
     */
    fun schedulePoolFailReconnectRetry(delayMs: Long) {
        if (poolFailRetryJob?.isActive == true) return
        poolFailRetryJob =
            scope.launch {
                delay(delayMs)
                val server = currentConfig() ?: return@launch
                if (!isVpnRunning() || isReconnecting) return@launch
                lastPoolFailReconnectAt = System.currentTimeMillis()
                Log.w("SshVpnService", "SSH session pool failed (backoff deferred), retrying now")
                poolFailReconnectPending = true
                autoReconnect(server)
            }
    }

    /** 取消池失败退避补跑 (断开/服务销毁: 执行前重查条件会短路, 这里直接取消不留悬空任务)。 */
    fun cancelPoolFailRetry() {
        poolFailRetryJob?.cancel()
        poolFailRetryJob = null
    }
}
