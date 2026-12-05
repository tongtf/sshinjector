package cn.srv0.sshinjector.domain.vpn

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * SSH 阻塞 IO 专用动态线程池。
 *
 * JSch 通道读写是阻塞且不可挂起, 每个活跃连接的回向读稳定占 1 线程, 因此池大小
 * 必须覆盖并发连接上限, 否则连接多时读协程排队导致无响应/降速。若直接跑在
 * Dispatchers.IO 上又会占满其 64 线程上限, 拖垮 DNS/业务协程。
 *
 * 用 ThreadPoolExecutor + SynchronousQueue 实现负载驱动动态伸缩:
 * - 懒创建: 空闲时 0 线程
 * - 连接多时增长到连接数(上限 max=128), 覆盖多页面并发
 * - allowCoreThreadTimeOut: 所有空闲线程 60s 后回收(含 core), 完全空闲回到 0
 */
@Singleton
open class SshIoDispatcher
    @Inject
    constructor() {
        /** 饱和回执次数 (见 [diagnostics]); 声明在 [executor] 之前, 避免初始化顺序上的任何疑义。 */
        private val callerRunsCount = AtomicLong(0)
        private val executor: ThreadPoolExecutor = createExecutor()

        val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()

        /**
         * 线程池是否已饱和 (活跃线程数达到上限)。
         * 调用方 (如 SOCKS5 eventLoop) 在派发阻塞任务前检查, 避免 CallerRunsPolicy
         * 把阻塞 SSH 操作回执到 eventLoop 线程冻结整个代理。
         *
         * `open`: 唯一的测试替身入口 —— 池满需要真起 128 条线程, 单测里不现实;
         * `DomainIpResolverTest` 用它把"池饱和 → 让位回退本地"这条分支变成确定性断言。
         */
        open fun isSaturated(): Boolean = executor.activeCount >= MAX_THREADS

        /**
         * SSH IO 线程池资源快照 (周期日志用)。
         *
         * [callerRunsCount] 是**饱和回执次数**: 池满时 `CallerRunsPolicy` 会把阻塞 SSH 操作直接
         * 跑在调用线程上 (eventLoop / packetLoop) —— 这正是"一条连接卡住所有人"的成因, 而它在
         * 老实现里是**静默**的 (无计数无日志)。持续增长 = 池上限 128 已成瓶颈。
         */
        fun diagnostics(): String =
            "SSH IO 线程 ${executor.activeCount}/${executor.poolSize} (上限 $MAX_THREADS) · " +
                "饱和回执 ${callerRunsCount.get()} 次"

        private fun createExecutor(): ThreadPoolExecutor {
            val e =
                ThreadPoolExecutor(
                    CORE_THREADS,
                    MAX_THREADS,
                    KEEP_ALIVE_SECONDS,
                    TimeUnit.SECONDS,
                    SynchronousQueue(),
                    { r ->
                        // 256KB 栈: JSch 调用栈很浅, 默认 1MB × 176 条是纯虚拟内存浪费 (P0)
                        Thread(null as ThreadGroup?, r, "ssh-io", SSH_THREAD_STACK_BYTES).apply { isDaemon = true }
                    },
                    // 语义与 CallerRunsPolicy 完全一致, 只多一次计数: 池满时把任务跑在调用线程上
                    // (不丢弃任务 —— SSH 读协程被丢 = 该连接永久无回程)。
                    // 计数必须放在 isShutdown 检查之后: 关闭后被丢弃的任务不是"饱和回执"
                    // (不在调用线程上执行), 计进去会虚增 `diagnostics()` 的饱和次数。
                    RejectedExecutionHandler { r, pool ->
                        if (!pool.isShutdown) {
                            callerRunsCount.incrementAndGet()
                            r.run()
                        }
                    },
                )
            // core 线程空闲同样回收, 完全空闲时回到 0 线程
            e.allowCoreThreadTimeOut(true)
            return e
        }

        companion object {
            private const val CORE_THREADS = 16

            // Bulk 档连接上限 144 + 24 条建连/回程余量; 线程懒创建 + 空闲 60s 回收
            const val MAX_THREADS = 176

            private const val SSH_THREAD_STACK_BYTES = 256L * 1024L
            private const val KEEP_ALIVE_SECONDS = 60L
        }
    }
