package cn.srv0.sshinjector.domain.vpn

import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * SSH 阻塞 IO 专用动态线程池。
 *
 * JSch 通道读写是阻塞且不可挂起, 每个活跃连接的回向读稳定占 1 线程, 因此池大小
 * 必须覆盖并发连接上限, 否则连接多时读协程排队导致无响应/降速。若直接跑在
 * Dispatchers.IO 上又会占满其 64 线程上限, 拖垮 DNS/业务协程。
 *
 * 用 ThreadPoolExecutor + SynchronousQueue 实现负载驱动动态伸缩:
 * - 懒创建: 空闲时 0 线程
 * - 连接多时增长到连接数(上限 max=176), 覆盖多页面并发
 * - allowCoreThreadTimeOut: 所有空闲线程 60s 后回收(含 core), 完全空闲回到 0
 *
 * **饱和准入 (2026-12-23)**: 主池满时不再无条件 CallerRuns。关键循环线程 (见
 * [isCriticalCallerThread]) 上的任务转交有界溢出执行器 ([overflow]); 溢出也满时
 * **计数 + 节流 WARNING + 抛 [RejectedExecutionException]** (old → new: 旧实现静默丢弃,
 * 提交方协程永远挂起)。派发失败让协程失败/取消并释放它持有的连接与通道, **调用点必须
 * 对取消安全**: 用 [launchSshTask] 启动任务, 或用 [sshScope] 建 scope, 拒绝时收尾恰好一次
 * (裸 `scope.launch` 会让拒绝异常先落到 uncaught handler 再从 launch 重抛)。
 * 非关键线程保持旧的 CallerRuns 语义。主池参数 (core 16 / max 176 / SynchronousQueue /
 * daemon 256KB 栈) 与 [isSaturated] 均不变。
 */
@Singleton
open class SshIoDispatcher
    @Inject
    constructor() {
        /** 饱和回执次数 (见 [diagnostics]); 声明在最前, 避免初始化顺序上的任何疑义。 */
        private val callerRunsCount = AtomicLong(0)

        /** 主池饱和时被转交溢出执行器的任务数。 */
        private val overflowRuns = AtomicLong(0)

        /**
         * 溢出执行器也满时被拒绝的任务数。
         *
         * 2026-12-23 起拒绝不再是静默丢弃: 派发方会收到 [RejectedExecutionException] 并以该异常
         * 失败, 从而释放连接/通道等资源 (旧实现丢一次 = 一个协程永久挂起)。
         */
        private val overflowDropped = AtomicLong(0)

        /**
         * 溢出执行器: 只接关键线程在主池饱和时提交的阻塞任务。
         *
         * 有界是硬约束: [OVERFLOW_THREADS] 条线程 + [OVERFLOW_QUEUE_CAPACITY] 个排队任务, 再多就
         * 拒绝并计数 ([overflowDropped], 派发方收到 [RejectedExecutionException])。绝不能做成
         * 无界队列或无上限的线程增长。
         *
         * core == max (2026-12-23, old → new): 旧 core=0 时 ArrayBlockingQueue 会先吸满任务,
         * 第二条线程永远等不到创建, 长阻塞中继期间溢出实际单线程; 现在第二次派发即建第二条线程,
         * `allowCoreThreadTimeOut` 仍负责空闲回收。
         *
         * 声明在 [executor] 之前: 主池的拒绝处理器会用到它。
         */
        private val overflow: ThreadPoolExecutor = createOverflowExecutor()

        private val executor: ThreadPoolExecutor = createExecutor()

        /**
         * 对外派发入口 (与 `executor.asCoroutineDispatcher()` 等价)。
         *
         * 自定义实现只为让关闭动作同时覆盖 [overflow]: 测试夹具经
         * `(dispatcher as ExecutorCoroutineDispatcher).close()` 收尾, 溢出线程不能留在那里。
         */
        val dispatcher: CoroutineDispatcher = PoolDispatcher()

        /**
         * 线程池是否已饱和 (活跃线程数达到上限)。
         * 调用方 (如 SOCKS5 eventLoop) 在派发阻塞任务前检查, 避免阻塞 SSH 操作回执到
         * eventLoop 线程冻结整个代理。
         *
         * `open`: 唯一的测试替身入口 —— 池满需要真起 176 条线程, 单测里不现实;
         * `DomainIpResolverTest` 用它把"池饱和 → 让位回退本地"这条分支变成确定性断言。
         */
        open fun isSaturated(): Boolean = executor.activeCount >= MAX_THREADS

        /**
         * SSH IO 线程池资源快照 (周期日志用)。
         *
         * - `饱和回执`: 主池满时在**非关键**调用线程上内联执行的任务数 (旧的 CallerRuns 语义);
         * - `溢出执行` / `溢出丢弃`: 关键线程的任务被溢出执行器接手 / 连溢出都满而被拒绝
         *   (派发以 [RejectedExecutionException] 失败) 的次数;
         * - `溢出队列`: 当前排队的溢出任务数 / 硬上限。
         *
         * `溢出丢弃` 持续增长 = 主池 176 与溢出都已打满, 建连/回程协程开始以拒绝异常失败, 必须
         * 当作池上限瓶颈处理 (旧实现里这些任务会全部压到 eventLoop 上)。
         */
        fun diagnostics(): String =
            "SSH IO 线程 ${executor.activeCount}/${executor.poolSize} (上限 $MAX_THREADS) · " +
                "饱和回执 ${callerRunsCount.get()} 次 · " +
                "溢出执行 ${overflowRuns.get()} · 溢出丢弃 ${overflowDropped.get()} · " +
                "溢出队列 ${overflow.queue.size}/$OVERFLOW_QUEUE_CAPACITY"

        /** 判读/测试用: 内联回执累计。 */
        internal fun callerRunsTotal(): Long = callerRunsCount.get()

        /** 判读/测试用: 溢出执行累计。 */
        internal fun overflowRunsTotal(): Long = overflowRuns.get()

        /** 判读/测试用: 溢出丢弃累计。 */
        internal fun overflowDroppedTotal(): Long = overflowDropped.get()

        /**
         * 在 SSH IO 池上启动一个阻塞任务, 并把**派发拒绝**收束在任务内部。
         *
         * 与裸 `scope.launch(dispatcher)` 的差别 (2026-12-23, old → new):
         * - 旧: 溢出执行器也满时, kotlinx 先把拒绝异常交给线程的 uncaught handler
         *   (eventLoop 线程被杀 / Android 上直接崩溃), 再把同一个异常从 `launch` 重抛;
         *   协程体一次都没跑, 它的 `finally` 收尾 (关闭连接/通道/结算) 永远不执行 →
         *   连接一直挂到 300s 陈旧清理。
         * - 新: 只认本池的拒绝 ([SshIoDispatchRejectedException]), 由本函数的 handler 消费,
         *   [onDispatchRejected] **恰好执行一次** (关闭连接 / 标记失败), 不再落到 uncaught
         *   handler, 也不再从本函数抛出。其它异常 (含任务体自己抛的 REE) 语义完全不变。
         *
         * [onDispatchRejected] 在本函数返回前**同步**执行 (就在调用线程上), 必须幂等、快速,
         * 且不要获取会与本调用线程冲突的锁。返回的 [Job] 在拒绝时是已完成 (异常完成) 的任务,
         * 可以安全 `join`。
         */
        fun launchSshTask(
            scope: CoroutineScope,
            onDispatchRejected: () -> Unit,
            block: suspend CoroutineScope.() -> Unit,
        ): Job {
            val cleanup = cleanupOnce(onDispatchRejected)
            val handler = rejectionAwareHandler(scope.coroutineContext[CoroutineExceptionHandler], cleanup)
            // LAZY + start(): launch 自身不会抛; 拒绝发生在 start() 里, 调用方仍拿得到真实 Job。
            val job = scope.launch(dispatcher + handler, start = CoroutineStart.LAZY, block = block)
            try {
                job.start()
            } catch (t: Throwable) {
                // kotlinx 1.10.1 的 runSafely → dispatcherFailure: 交给 handler 之后仍会重抛。
                if (!t.isSshIoDispatchRejection()) throw t
                // handler 通常已跑过; 幂等守卫保证即使两条路径都到达也只收尾一次。
                cleanup()
            }
            return job
        }

        /**
         * 建一个绑定 SSH IO 池的 [CoroutineScope] (SupervisorJob), 其子协程的派发拒绝统一
         * 收束到 [onDispatchRejected] (语义见 [launchSshTask])。
         *
         * 拒绝时不会再落到线程的 uncaught handler (eventLoop 不被杀 / 不崩溃), 但 kotlinx 1.10.1
         * 的 `launch` 仍会把同一异常**同步重抛**给调用点: 调用点必须像处理任何派发失败一样在
         * try/catch 里收尾。生产调用点 (Socks5ProxyServer.handleAccept / connectToTarget) 都已覆盖。
         */
        fun sshScope(onDispatchRejected: () -> Unit): CoroutineScope =
            CoroutineScope(
                dispatcher + SupervisorJob() + rejectionAwareHandler(null, cleanupOnce(onDispatchRejected)),
            )

        /**
         * 把收尾包成恰好一次: handler 与 [launchSshTask] 的重抛兜底两条路径都可能到达。
         * 收尾自身的异常绝不外抛 (那会变成新的 uncaught 异常), 只记一条节流 WARNING。
         */
        private fun cleanupOnce(cleanup: () -> Unit): () -> Unit {
            val ran = AtomicBoolean(false)
            return {
                if (ran.compareAndSet(false, true)) {
                    try {
                        cleanup()
                    } catch (t: Throwable) {
                        VpnController.appLogThrottled(
                            "SSH IO 拒绝后收尾失败 · ${t::class.simpleName}: ${t.message}",
                            level = LogLevel.WARNING,
                            throttleKey = "SSH IO 拒绝后收尾失败",
                        )
                    }
                }
            }
        }

        /**
         * 只消费本池的派发拒绝 ([SshIoDispatchRejectedException]); 其它异常保持旧语义:
         * 有外层 handler 就交给它, 否则原样重抛 —— `handleCoroutineException` 会把 handler
         * 抛出的同一个异常实例转交平台默认处理 (线程 uncaught handler), 与没有本 handler 时一致。
         */
        private fun rejectionAwareHandler(
            outer: CoroutineExceptionHandler?,
            cleanup: () -> Unit,
        ): CoroutineExceptionHandler =
            CoroutineExceptionHandler { context, exception ->
                when {
                    exception.isSshIoDispatchRejection() -> cleanup()
                    outer != null -> outer.handleException(context, exception)
                    else -> throw exception
                }
            }

        /**
         * 主池拒绝策略。
         *
         * 关键线程 ([isCriticalCallerThread]) 上**绝不**内联跑阻塞 SSH: 转交 [overflow];
         * 溢出也满则计数 ([overflowDropped]) + 节流告警, 然后**抛出
         * [RejectedExecutionException]**。
         *
         * 语义变化 (2026-12-23, old → new): 旧实现在 catch 里直接返回, 提交方协程永远停在挂起态,
         * 连同它持有的连接/通道/缓冲区一起泄漏; 现在异常沿 `execute` 传回派发方 (kotlinx 把它当
         * 派发失败处理, 协程以该异常失败/取消), 资源得以释放。**调用点必须对取消安全**
         * (在 finally / NonCancellable 里收尾), 不要假设派发一定成功。
         *
         * 非关键线程保持旧行为 (CallerRuns + 计数)。
         *
         * `pool.isShutdown` 时静默丢弃 (与旧实现逐字一致): 关闭后的任务不是"饱和回执"
         * (不在调用线程上执行), 计进去会虚增 `diagnostics()` 的饱和次数; 关闭路径不抛异常。
         */
        private fun onRejected(
            r: Runnable,
            pool: ThreadPoolExecutor,
        ) {
            if (pool.isShutdown) return
            if (isCriticalCallerThread(Thread.currentThread().name)) {
                try {
                    overflow.execute(r)
                    overflowRuns.incrementAndGet()
                } catch (rejected: RejectedExecutionException) {
                    // 溢出也满: 任务绝不内联执行。关闭路径保持静默 no-op (close() 先关主池,
                    // 上面的 isShutdown 通常已拦截; 这里兜住"检查之后才开始关闭"的竞态)。
                    if (pool.isShutdown || overflow.isShutdown) return
                    // 逐次写日志会刷穿 replay 缓存, 所以静态 key 节流, 文案里带累计数。
                    val dropped = overflowDropped.incrementAndGet()
                    VpnController.appLogThrottled(
                        "SSH IO 溢出丢弃 · 主池与溢出均已打满 — 阻塞 SSH 任务被拒绝 " +
                            "(累计 $dropped 个), 建连/回程协程将失败, 按池上限瓶颈处理",
                        level = LogLevel.WARNING,
                        throttleKey = "SSH IO 溢出丢弃",
                    )
                    // 不能静默返回: 提交方协程会永远挂起并泄漏连接。
                    // 抛回派发方, 让它以拒绝异常失败并释放资源。
                    throw SshIoDispatchRejectedException(
                        "SSH IO 主池与溢出均已打满, 阻塞 SSH 任务被拒绝 (累计 $dropped 个)",
                        rejected,
                    )
                }
            } else {
                callerRunsCount.incrementAndGet()
                r.run()
            }
        }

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
                    RejectedExecutionHandler { r, pool -> onRejected(r, pool) },
                )
            // core 线程空闲同样回收, 完全空闲时回到 0 线程
            e.allowCoreThreadTimeOut(true)
            return e
        }

        private fun createOverflowExecutor(): ThreadPoolExecutor {
            val e =
                ThreadPoolExecutor(
                    // core == max (2026-12-23): core=0 时 ThreadPoolExecutor 只在队列满后才越过 core
                    // 加线程, ArrayBlockingQueue 会先吸满 64 个任务 —— 而溢出接的正是长时间阻塞的
                    // 中继/建连任务, 实际长期只有 1 条线程在跑, 第二线程形同不存在。core=OVERFLOW_THREADS
                    // 让第二次派发直接创建第二条线程; allowCoreThreadTimeOut 仍会回收空闲线程。
                    OVERFLOW_THREADS,
                    OVERFLOW_THREADS,
                    KEEP_ALIVE_SECONDS,
                    TimeUnit.SECONDS,
                    ArrayBlockingQueue(OVERFLOW_QUEUE_CAPACITY),
                    { r ->
                        Thread(null as ThreadGroup?, r, OVERFLOW_THREAD_NAME, SSH_THREAD_STACK_BYTES)
                            .apply { isDaemon = true }
                    },
                    // 满即抛: [onRejected] 计数 + 节流告警后把它转成派发失败, 绝不回执到调用线程
                    ThreadPoolExecutor.AbortPolicy(),
                )
            e.allowCoreThreadTimeOut(true)
            return e
        }

        /** 派发入口: 与 `executor.asCoroutineDispatcher()` 等价, 额外负责关闭溢出执行器。 */
        private inner class PoolDispatcher : ExecutorCoroutineDispatcher() {
            override val executor: Executor
                get() = this@SshIoDispatcher.executor

            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                executor.execute(block)
            }

            override fun close() {
                this@SshIoDispatcher.executor.shutdown()
                overflow.shutdown()
            }
        }

        companion object {
            private const val CORE_THREADS = 16

            // Bulk 档连接上限 144 + 24 条建连/回程余量; 线程懒创建 + 空闲 60s 回收
            const val MAX_THREADS = 176

            private const val SSH_THREAD_STACK_BYTES = 256L * 1024L
            private const val KEEP_ALIVE_SECONDS = 60L

            /** 溢出执行器的线程上限: 只服务关键线程的饱和任务, 不能变成第二口大池。 */
            internal const val OVERFLOW_THREADS = 2

            /**
             * 溢出执行器的排队上限。
             *
             * 满了不是静默丢弃: 计「溢出丢弃」+ 节流 WARNING + 向提交方抛 [RejectedExecutionException]
             * (提交协程以该异常失败, 见 [onRejected] / [launchSshTask]), 保证内存有界。
             */
            internal const val OVERFLOW_QUEUE_CAPACITY = 64

            private const val OVERFLOW_THREAD_NAME = "ssh-io-overflow"
        }
    }

/**
 * 关键循环线程判定 (纯函数, 单测可覆盖)。
 *
 * 这些线程上一旦内联执行阻塞 SSH 任务, 冻结的是一条全局通路:
 * - `main` — Android UI 线程 (ANR);
 * - `tun-writer` — TUN 唯一写线程 ([TunWriter] 的 `THREAD_NAME`), 堵住它 = 回程/DNS 应答全部停摆;
 * - `DefaultDispatcher-worker*` — packetLoop 与 SOCKS eventLoop 都是跑在 `Dispatchers.IO` 上的
 *   协程, 而 IO 与 Default 共用 kotlinx 的 `DefaultScheduler` 工作线程 (线程名
 *   `DefaultDispatcher-worker-N`)。两个循环没有自己的线程名, 无法与普通 IO 协程区分,
 *   所以**保守地**把整个前缀都当成关键线程: 代价只是池满时这类任务改走溢出队列。
 *
 * 明确**不**关键: `ssh-io` / `ssh-io-overflow` 池自己的工作线程 (内联是池内行为, 不冻结循环)、
 * 测试线程、DNS/统计等后台线程 —— 它们保持旧的 CallerRuns 行为。
 */
internal fun isCriticalCallerThread(threadName: String): Boolean =
    threadName == "main" ||
        threadName == "tun-writer" ||
        threadName.startsWith("DefaultDispatcher-worker")

/**
 * 本池派发被拒绝的标记异常 (由 [SshIoDispatcher.onRejected] 抛出)。
 *
 * 继承 [RejectedExecutionException] 保持既有对外语义 (调用方/测试按 REE 判断), 独立子类让
 * 收束逻辑能区分"本池的派发拒绝"与任务体内部顺手抛出的 REE (后者必须按普通失败上报, 不能
 * 被当成派发拒绝吞掉)。
 */
internal class SshIoDispatchRejectedException(
    message: String,
    cause: Throwable?,
) : RejectedExecutionException(message, cause)

/**
 * 沿 cause 链识别本池的派发拒绝。
 *
 * kotlinx 会把派发异常包进 `DispatchException` (cause 保留原异常), 某些路径又会先解包再交给
 * handler, 所以不能只判断最外层类型。
 */
private fun Throwable.isSshIoDispatchRejection(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        if (current is SshIoDispatchRejectedException) return true
        val cause = current.cause
        if (cause === current) return false
        current = cause
    }
    return false
}
