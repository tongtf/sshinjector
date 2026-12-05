package cn.srv0.sshinjector.domain.obs

import android.os.Build
import android.os.StrictMode
import android.os.strictmode.DiskReadViolation
import android.os.strictmode.DiskWriteViolation
import android.os.strictmode.NetworkViolation
import android.os.strictmode.Violation
import cn.srv0.sshinjector.BuildConfig
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * StrictMode 违规聚合 (仅 debug)。
 *
 * 为什么不能"每条违规写一行应用内日志":
 * 1. `appLog` 的 replay 只有 500 条, 主线程 IO 一旦成片会把 `数据面快照` 挤掉;
 * 2. 构建机没有 adb, `penaltyLog` 只进 logcat = 无法验收 —— 必须进**导出的应用内日志**;
 * 3. `appLogSink` 在 `VpnController.init` 才注册, 冷启动早期的违规会丢 —— 所以计数器必须
 *    独立于 VpnController 存在, 等会话边界再 drain 成一行。
 *
 * 这里只做"计数 + 首个栈帧", 由 [cn.srv0.sshinjector.domain.usecase.VpnController] 在
 * connect/disconnect 边界 drain 一次。
 */
object StrictModeReporter {
    enum class Kind { DISK_READ, DISK_WRITE, NETWORK }

    /**
     * 计数与首个栈帧的**单一快照**。分开存 (多个 AtomicLong + AtomicReference) 时
     * `drain()` 的多次读取之间可能穿插新的 `record()`, 打出来的那一行会自相矛盾
     * (例如计数含某次违规、首个栈帧却是另一次)。CAS 更新 + 整体 getAndSet 保证自洽。
     */
    private data class Snapshot(
        val diskReads: Long = 0,
        val diskWrites: Long = 0,
        val network: Long = 0,
        val firstFrame: String? = null,
    ) {
        val total: Long get() = diskReads + diskWrites + network
    }

    private val snapshot = AtomicReference(Snapshot())

    fun install() {
        if (!BuildConfig.DEBUG) return
        val executor = Executor { it.run() }
        val listener = StrictMode.OnThreadViolationListener { violation -> record(violation) }
        val builder = StrictMode.ThreadPolicy.Builder()
        builder.detectDiskReads()
        builder.detectDiskWrites()
        builder.detectNetwork()
        builder.penaltyLog()
        builder.penaltyListener(executor, listener)
        StrictMode.setThreadPolicy(builder.build())
    }

    private fun record(violation: Violation) {
        val kind =
            when (violation) {
                is DiskReadViolation -> Kind.DISK_READ
                is DiskWriteViolation -> Kind.DISK_WRITE
                is NetworkViolation -> Kind.NETWORK
                else -> return
            }
        record(kind, violation.stackTrace)
    }

    /** 测试入口 / 内部记录。只累加, 不做 IO 与日志。 */
    internal fun record(
        kind: Kind,
        stack: Array<StackTraceElement>? = null,
    ) {
        // 栈格式化在 CAS 循环外做一次, 避免重试时重复拼接
        val frame = stack?.take(MAX_FRAME_DEPTH)?.joinToString(" <- ") { it.toString() }
        while (true) {
            val cur = snapshot.get()
            val next =
                when (kind) {
                    Kind.DISK_READ -> cur.copy(diskReads = cur.diskReads + 1, firstFrame = cur.firstFrame ?: frame)
                    Kind.DISK_WRITE -> cur.copy(diskWrites = cur.diskWrites + 1, firstFrame = cur.firstFrame ?: frame)
                    Kind.NETWORK -> cur.copy(network = cur.network + 1, firstFrame = cur.firstFrame ?: frame)
                }
            if (snapshot.compareAndSet(cur, next)) return
        }
    }

    /**
     * 取走当前累计并重置; 无违规返回 null (调用方据此不写日志)。
     * 固定文案前缀由调用方提供, 保证 `故障归因`/节流键稳定。
     */
    fun drain(): String? {
        val s = snapshot.getAndSet(Snapshot())
        if (s.total == 0L) return null
        val frame = s.firstFrame
        return "磁盘读 ${s.diskReads} / 磁盘写 ${s.diskWrites} / 网络 ${s.network}" +
            (frame?.let { " · 首个: $it" } ?: "")
    }

    /** 仅供单测。 */
    internal fun resetForTest() {
        snapshot.set(Snapshot())
    }

    /** 当前 SDK 是否支持 penaltyListener (API 28+); minSdk 33 恒 true, 留作显式断言。 */
    fun supported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    private const val MAX_FRAME_DEPTH = 4
}
