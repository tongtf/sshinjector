package cn.srv0.sshinjector.ui.component

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 有界 LRU 缓存 + 按 key 的单飞 (single-flight) 加载器。
 *
 * 两个关注点各自独立:
 * - **LRU 核心**: `LinkedHashMap(accessOrder = true)` + 一把私有锁, 容量按**权重**而不是条数
 *   ([sizeOf] 默认每条 1)。读也必须持锁 (并发 get 会撕裂访问序链表), 写入与裁剪在同一临界区
 *   完成, 所以并发写入者也不可能把表撑过 [maxWeight]。
 * - **单飞**: 同一 key 的并发未命中只跑一次 [getOrLoad] 的 loader, 其余调用者等待并共享结果。
 *   在途表是 `ConcurrentHashMap<K, CompletableDeferred<V?>>`, 用 `putIfAbsent` 选出唯一队长,
 *   等待者只 `await` 队长的 deferred。
 *
 * 结果语义:
 * - loader 返回非 null → 落缓存, 所有等待者拿到同一个实例。
 * - loader 返回 null → 原样返回给所有等待者, **不缓存** (下次调用重新加载)。
 * - loader 抛异常 → 队长上抛, 等待者收到同一异常; 不缓存, 在途条目被移除, 后续调用可重试。
 * - 队长被取消 → 等待者得到 null (不继承取消), 队长自己继续抛取消; 不缓存。
 *
 * 约束: [sizeOf] 必须纯、廉价、返回**正值** (≥ 1: 0 权重条目不占预算、永远轮不到淘汰 =
 * 条目无界增长, [put] 会直接拒绝), 且不得回调本缓存; loader 不得对同一 key 再次调用
 * [getOrLoad] (队长会等自己的结果, 永不返回)。
 *
 * 所有公开成员都线程安全, 可从任意线程/协程调用。
 */
internal class SingleFlightLruCache<K : Any, V : Any>(
    private val maxWeight: Int,
    private val sizeOf: (key: K, value: V) -> Int = { _, _ -> 1 },
) {
    init {
        require(maxWeight > 0) { "maxWeight 必须为正数: $maxWeight" }
    }

    /** 条目 + 写入时算好的权重 (恒 ≥ 1): [sizeOf] 只在写入时调用一次, 淘汰路径不再回调调用方代码。 */
    private data class Entry<V>(
        val value: V,
        val weight: Int,
    )

    private val lock = Any()

    /** accessOrder = true: get/put 都把条目移到队尾, 队首恒为最久未访问。 */
    private val entries = LinkedHashMap<K, Entry<V>>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    private var currentWeight = 0

    /** 在途 loader: key → 队长持有的 deferred, 等待者共享它的结果。 */
    private val inFlight = ConcurrentHashMap<K, CompletableDeferred<V?>>()

    /** 当前条目数。 */
    val size: Int
        get() = synchronized(lock) { entries.size }

    /** 当前总权重 (所有条目 [sizeOf] 之和)。 */
    val weight: Int
        get() = synchronized(lock) { currentWeight }

    /** 读取并刷新 LRU 位置; 未命中返回 null。 */
    operator fun get(key: K): V? = synchronized(lock) { entries[key]?.value }

    /** 写入并维持 [maxWeight] 上界 (必要时从队首淘汰)。 */
    fun put(
        key: K,
        value: V,
    ) {
        val entryWeight = sizeOf(key, value)
        require(entryWeight >= 1) { "sizeOf 必须为正数: $entryWeight ($key)" }
        synchronized(lock) {
            val previous = entries.put(key, Entry(value, entryWeight))
            if (previous != null) currentWeight -= previous.weight
            currentWeight += entryWeight
            trimLocked()
        }
    }

    /** 按 key 删除, 返回被删的值 (未命中 null)。 */
    fun remove(key: K): V? =
        synchronized(lock) {
            val previous = entries.remove(key) ?: return@synchronized null
            currentWeight -= previous.weight
            previous.value
        }

    /**
     * 清空已完成条目并把权重归零。
     *
     * 在途 loader 不受影响: 它完成后仍会写入。图标缓存这类"进程内、失效即重启"的场景不需要
     * 更强保证。
     */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            currentWeight = 0
        }
    }

    /**
     * 命中直接返回; 未命中时同一 key 只跑一次 [loader], 其它调用者等待并共享结果。
     *
     * 失败/取消语义见类 KDoc; 返回 null 表示这次没拿到可缓存的值。
     */
    suspend fun getOrLoad(
        key: K,
        loader: suspend () -> V?,
    ): V? {
        while (true) {
            val cached = get(key)
            if (cached != null) return cached
            val running = inFlight[key]
            if (running != null) return running.await()
            val deferred = CompletableDeferred<V?>()
            if (inFlight.putIfAbsent(key, deferred) != null) continue
            // 成为队长后必须复查缓存: 上一个队长可能恰好在我们的 get 未命中与 putIfAbsent
            // 之间完成了 put + complete + remove, 不复查就会把已缓存的 key 再加载一遍。
            val raced = get(key)
            if (raced != null) {
                // 与 runLoad 同序 (先广播再摘除): 这个窗口里可能已有等待者挂到我们的
                // deferred 上, 先摘除会让它们永远等不到结果。
                deferred.complete(raced)
                inFlight.remove(key, deferred)
                return raced
            }
            return runLoad(key, deferred, loader)
        }
    }

    /** 队长路径: 跑 loader, 广播结果, 无论成败都摘掉在途条目。 */
    private suspend fun runLoad(
        key: K,
        deferred: CompletableDeferred<V?>,
        loader: suspend () -> V?,
    ): V? {
        try {
            val value = loader()
            if (value != null) put(key, value)
            deferred.complete(value)
            return value
        } catch (e: CancellationException) {
            // 队长被取消时不把取消传染给等待者: 以 null 收尾 (不缓存), 下次调用重试。
            deferred.complete(null)
            throw e
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, deferred)
        }
    }

    /** 调用方必须持 [lock]: 从队首逐条淘汰直到权重回到上界内。 */
    private fun trimLocked() {
        val iterator = entries.entries.iterator()
        while (currentWeight > maxWeight && iterator.hasNext()) {
            val eldest = iterator.next()
            currentWeight -= eldest.value.weight
            iterator.remove()
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}
