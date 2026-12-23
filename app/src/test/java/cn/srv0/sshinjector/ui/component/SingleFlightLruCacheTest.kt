package cn.srv0.sshinjector.ui.component

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [SingleFlightLruCache] 的语义锁:
 * - LRU: 命中/未命中、按权重淘汰、替换刷新位置、超大条目不留存。
 * - 单飞: 同 key 并发未命中只加载一次、等待者共享同一实例、不同 key 不被全局串行化。
 * - 失败: 异常上抛且不缓存 (可重试)、null 结果不缓存。
 * - 等待者: 队长取消以 null 收尾、失败广播给所有等待者、clear 不打断在途加载。
 * - clear/remove 的权重记账。
 *
 * 并发用例全部用 `CompletableDeferred` 闸门 + `withTimeout` 有界等待, 无 sleep。
 */
class SingleFlightLruCacheTest {
    @Test
    fun `get returns the stored value and null on miss`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 4)
        assertNull(cache.get("a"))
        cache.put("a", "A")
        assertEquals("A", cache.get("a"))
        assertEquals(1, cache.size)
        assertEquals(1, cache.weight)
    }

    @Test
    fun `put beyond capacity evicts the least recently used entry`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 2)
        cache.put("a", "A")
        cache.put("b", "B")
        // 命中 a 把它刷新成最近使用 → b 变成队首
        assertEquals("A", cache.get("a"))
        cache.put("c", "C")
        assertNull("最久未访问的 b 必须被淘汰", cache.get("b"))
        assertEquals("A", cache.get("a"))
        assertEquals("C", cache.get("c"))
        assertEquals(2, cache.size)
    }

    @Test
    fun `weight based eviction uses sizeOf and keeps the accounting exact`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 10) { _, value -> value.length }
        cache.put("a", "12345")
        cache.put("b", "12345")
        assertEquals(10, cache.weight)
        cache.put("c", "12345")
        assertNull("超重时从队首淘汰 a", cache.get("a"))
        assertEquals(10, cache.weight)

        cache.put("b", "12")
        assertEquals("替换必须扣掉旧权重", 7, cache.weight)
    }

    @Test
    fun `replacement without eviction books the old weight out and the new weight in`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 100) { _, value -> value.length }
        cache.put("a", "aaaaa") // 5
        cache.put("b", "bbb") // 3
        assertEquals(8, cache.weight)
        cache.put("a", "aa") // 5 → 2
        assertEquals("替换必须扣旧加新, 无淘汰时无权重掩盖", 5, cache.weight)
        assertEquals(2, cache.size)
        assertEquals("aa", cache.get("a"))
        assertEquals("bbb", cache.get("b"))
        // 逐条权重: 每条的存储权重由摘除时的总权重差单独验证, 不看总和。
        assertEquals("bbb", cache.remove("b"))
        assertEquals(2, cache.weight)
        assertEquals("aa", cache.remove("a"))
        assertEquals(0, cache.weight)
    }

    @Test
    fun `replacement that fits must not evict another entry`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 10) { _, value -> value.length }
        cache.put("a", "12345") // 5
        cache.put("b", "12345") // 5
        cache.put("c", "12345") // 5 → 淘汰 a
        assertEquals(10, cache.weight)
        cache.put("b", "12") // 5 → 2: 总权重必须回到 7, 不得因旧权重残留而把 c 挤掉
        assertEquals(7, cache.weight)
        assertEquals(2, cache.size)
        assertEquals("12", cache.get("b"))
        assertEquals("12345", cache.get("c"))
        assertNull(cache.get("a"))
        assertEquals("12", cache.remove("b"))
        assertEquals(5, cache.weight)
        assertEquals("12345", cache.remove("c"))
        assertEquals(0, cache.weight)
    }

    @Test
    fun `replacement that grows evicts the LRU head and keeps the replaced entry`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 10) { _, value -> value.length }
        cache.put("a", "11") // 2
        cache.put("b", "333") // 3
        cache.put("c", "44") // 2
        assertEquals(7, cache.weight)
        cache.put("b", "33333") // 3 → 5: 恰好 9, 不淘汰任何条目
        assertEquals(9, cache.weight)
        assertEquals(3, cache.size)
        cache.put("a", "1111") // 2 → 4: 11 → 淘汰队首 c, 回到 9
        assertEquals(9, cache.weight)
        assertEquals(2, cache.size)
        assertNull("被淘汰的必须是最久未访问的 c", cache.get("c"))
        assertEquals("1111", cache.get("a"))
        assertEquals("33333", cache.get("b"))
    }

    @Test
    fun `a value heavier than the whole budget is not retained`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 3) { _, value -> value.length }
        cache.put("big", "12345")
        assertNull(cache.get("big"))
        assertEquals(0, cache.weight)
        assertEquals(0, cache.size)
    }

    @Test
    fun `remove returns the value and keeps the weight exact`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 10) { _, value -> value.length }
        cache.put("a", "123")
        cache.put("b", "45")
        assertEquals(5, cache.weight)
        assertEquals("123", cache.remove("a"))
        assertNull(cache.remove("a"))
        assertEquals(2, cache.weight)
        assertEquals(1, cache.size)
    }

    @Test
    fun `clear drops all entries and resets the weight`() {
        val cache = SingleFlightLruCache<String, String>(maxWeight = 10) { _, value -> value.length }
        cache.put("a", "12")
        cache.put("b", "345")
        assertEquals(5, cache.weight)
        cache.clear()
        assertEquals(0, cache.size)
        assertEquals(0, cache.weight)
        assertNull(cache.get("a"))
    }

    @Test
    fun `non positive maxWeight is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            SingleFlightLruCache<String, String>(maxWeight = 0)
        }
    }

    @Test
    fun `non positive entry weight is rejected`() {
        val zero = SingleFlightLruCache<String, String>(maxWeight = 4) { _, _ -> 0 }
        assertThrows(IllegalArgumentException::class.java) { zero.put("a", "A") }
        val negative = SingleFlightLruCache<String, String>(maxWeight = 4) { _, _ -> -1 }
        assertThrows(IllegalArgumentException::class.java) { negative.put("a", "A") }
        assertEquals("被拒绝的写入不得留下条目", 0, zero.size)
        assertEquals(0, zero.weight)
    }

    @Test
    fun `cache hit never invokes the loader`() =
        runBlocking {
            val cache = SingleFlightLruCache<String, String>(maxWeight = 4)
            cache.put("k", "cached")
            val loads = AtomicInteger()
            assertEquals(
                "cached",
                cache.getOrLoad("k") {
                    loads.incrementAndGet()
                    "loaded"
                },
            )
            assertEquals(0, loads.get())
        }

    @Test
    fun `concurrent misses for one key load once and share the same instance`() =
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                val cache = SingleFlightLruCache<String, String>(maxWeight = 8)
                val loads = AtomicInteger()
                val gate = CompletableDeferred<Unit>()
                val entered = CompletableDeferred<Unit>()
                // 运行时拼接: 保证是非 interned 的独立实例, assertSame 才有判定力。
                val shared = "v" + System.nanoTime()
                val leader =
                    async(Dispatchers.Default) {
                        cache.getOrLoad("k") {
                            loads.incrementAndGet()
                            entered.complete(Unit)
                            gate.await()
                            shared
                        }
                    }
                entered.await()
                val waiters =
                    (1..7).map {
                        async(Dispatchers.Default) {
                            cache.getOrLoad("k") {
                                loads.incrementAndGet()
                                "unexpected second load"
                            }
                        }
                    }
                gate.complete(Unit)
                val values = (listOf(leader) + waiters).awaitAll()
                assertEquals("同一 key 只允许一次加载", 1, loads.get())
                values.forEach { assertSame(shared, it) }
                assertSame(shared, cache.get("k"))
            }
        }

    /**
     * 上一个队长恰好在我们的 `get` 未命中与 `putIfAbsent` 之间跑完 (put + complete + remove) 时,
     * 新队长必须复查缓存而不是把同一 key 再加载一遍。用 [GatedHashKey] 把这个窗口停在确定的
     * 位置, 不靠 sleep 赌时序。
     */
    @Test
    fun `leader that wins the in-flight slot after a completed load reuses the cached value`() =
        runBlocking {
            val cache = SingleFlightLruCache<GatedHashKey, String>(maxWeight = 4)
            val key = GatedHashKey("k")
            val loads = AtomicInteger()
            val shared = "v" + System.nanoTime()
            val victimResult = CompletableDeferred<String?>()
            val victim =
                Thread {
                    key.victim = Thread.currentThread()
                    runBlocking {
                        victimResult.complete(
                            cache.getOrLoad(key) {
                                loads.incrementAndGet()
                                "unexpected second load"
                            },
                        )
                    }
                }
            victim.start()
            try {
                assertTrue(
                    "A 必须已走过 get 未命中并卡在 inFlight 查找",
                    key.gateEntered.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS),
                )
                // B = 上一任队长, 在这个窗口里完整跑完: loader → put → complete → remove。
                assertEquals(
                    shared,
                    cache.getOrLoad(key) {
                        loads.incrementAndGet()
                        shared
                    },
                )
                key.gateRelease.countDown()
                assertEquals(
                    "成为队长后必须复查缓存并复用",
                    shared,
                    withTimeout(TEST_TIMEOUT_MS) { victimResult.await() },
                )
                assertEquals("同一 key 只允许一次加载", 1, loads.get())
            } finally {
                key.gateRelease.countDown()
                victim.join(TEST_TIMEOUT_MS)
            }
            assertTrue("闸门放行后线程必须结束", !victim.isAlive)
        }

    @Test
    fun `loads for different keys are not serialized`() =
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                val cache = SingleFlightLruCache<String, String>(maxWeight = 8)
                val gate = CompletableDeferred<Unit>()
                val enteredA = CompletableDeferred<Unit>()
                val enteredB = CompletableDeferred<Unit>()
                val a =
                    async(Dispatchers.Default) {
                        cache.getOrLoad("a") {
                            enteredA.complete(Unit)
                            gate.await()
                            "A"
                        }
                    }
                val b =
                    async(Dispatchers.Default) {
                        cache.getOrLoad("b") {
                            enteredB.complete(Unit)
                            gate.await()
                            "B"
                        }
                    }
                // 两个 loader 必须同时在跑: 任一处被全局锁串行化, 这里的 await 就会超时失败。
                enteredA.await()
                enteredB.await()
                gate.complete(Unit)
                assertEquals("A", a.await())
                assertEquals("B", b.await())
            }
        }

    @Test
    fun `failed load is not cached and a later call retries`() =
        runBlocking {
            val cache = SingleFlightLruCache<String, String>(maxWeight = 4)
            val attempts = AtomicInteger()
            var failure: IllegalStateException? = null
            try {
                cache.getOrLoad("k") {
                    attempts.incrementAndGet()
                    error("boom")
                }
            } catch (e: IllegalStateException) {
                failure = e
            }
            assertEquals("loader 异常必须上抛", "boom", failure?.message)
            assertEquals(1, attempts.get())
            assertNull("失败结果不得进缓存", cache.get("k"))

            assertEquals(
                "ok",
                cache.getOrLoad("k") {
                    attempts.incrementAndGet()
                    "ok"
                },
            )
            assertEquals("重试必须真的再跑一次 loader", 2, attempts.get())
            assertEquals("ok", cache.get("k"))
        }

    @Test
    fun `null load result is returned but not cached`() =
        runBlocking {
            val cache = SingleFlightLruCache<String, String>(maxWeight = 4)
            val attempts = AtomicInteger()
            assertNull(
                cache.getOrLoad("k") {
                    attempts.incrementAndGet()
                    null
                },
            )
            assertNull(cache.get("k"))
            assertEquals(
                "v",
                cache.getOrLoad("k") {
                    attempts.incrementAndGet()
                    "v"
                },
            )
            assertEquals(2, attempts.get())
        }

    @Test
    fun `waiters join the in-flight load and share one result instance`() =
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                val cache = SingleFlightLruCache<String, String>(maxWeight = 8)
                val gate = CompletableDeferred<Unit>()
                val entered = CompletableDeferred<Unit>()
                val loads = AtomicInteger()
                // 运行时拼接: 非 interned 的独立实例。
                val shared = "v" + System.nanoTime()
                val leader =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        cache.getOrLoad("k") {
                            loads.incrementAndGet()
                            entered.complete(Unit)
                            gate.await()
                            shared
                        }
                    }
                assertTrue("队长必须已进入 loader", entered.isCompleted)
                // UNDISPATCHED: 每个等待者在下一个启动之前同步挂到在途 deferred 上,
                // 所以它们必然走"共享队长结果"的分支, 而不是碰巧撞上缓存命中。
                val waiters =
                    (1..5).map {
                        async(start = CoroutineStart.UNDISPATCHED) {
                            cache.getOrLoad("k") {
                                loads.incrementAndGet()
                                "unexpected second load"
                            }
                        }
                    }
                gate.complete(Unit)
                val values = (listOf(leader) + waiters).awaitAll()
                assertEquals("同一 key 只允许一次加载", 1, loads.get())
                values.forEach { assertSame(shared, it) }
                assertSame(shared, cache.get("k"))
            }
        }

    @Test
    fun `cancelled leader completes waiters with null and removes the in-flight entry`() =
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                val cache = SingleFlightLruCache<String, String>(maxWeight = 4)
                val gate = CompletableDeferred<Unit>()
                val entered = CompletableDeferred<Unit>()
                val loads = AtomicInteger()
                val leader =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        cache.getOrLoad("k") {
                            loads.incrementAndGet()
                            entered.complete(Unit)
                            gate.await()
                            "leader"
                        }
                    }
                assertTrue("队长必须已进入 loader", entered.isCompleted)
                val waiter =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        cache.getOrLoad("k") {
                            loads.incrementAndGet()
                            "unexpected second load"
                        }
                    }
                leader.cancel()
                gate.complete(Unit)
                leader.join()
                assertNull("等待者不得继承队长的取消, 必须拿到 null", waiter.await())
                assertNull("被取消的加载不得缓存", cache.get("k"))
                assertEquals("等待者不得自己跑 loader", 1, loads.get())
                assertEquals(
                    "retry",
                    cache.getOrLoad("k") {
                        loads.incrementAndGet()
                        "retry"
                    },
                )
                assertEquals("在途条目必须已摘除, 后续调用要真的重试", 2, loads.get())
                assertEquals("retry", cache.get("k"))
            }
        }

    @Test
    fun `loader failure reaches the leader and every waiter and a retry succeeds`() =
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                // supervisorScope: 队长的失败不得取消测试作用域, 否则后续断言全变成取消异常。
                supervisorScope {
                    val cache = SingleFlightLruCache<String, String>(maxWeight = 4)
                    val gate = CompletableDeferred<Unit>()
                    val entered = CompletableDeferred<Unit>()
                    val loads = AtomicInteger()
                    val leader =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            cache.getOrLoad("k") {
                                loads.incrementAndGet()
                                entered.complete(Unit)
                                gate.await()
                                error("boom")
                            }
                        }
                    assertTrue("队长必须已进入 loader", entered.isCompleted)
                    val waiters =
                        (1..4).map {
                            async(start = CoroutineStart.UNDISPATCHED) {
                                cache.getOrLoad("k") {
                                    loads.incrementAndGet()
                                    "unexpected second load"
                                }
                            }
                        }
                    gate.complete(Unit)
                    val leaderFailure = awaitFailure(leader)
                    val waiterFailures = waiters.map { awaitFailure(it) }
                    assertEquals("boom", leaderFailure?.message)
                    waiterFailures.forEach {
                        assertEquals("等待者必须收到同一个失败", "boom", it?.message)
                    }
                    assertEquals("1 + 4 个调用者只允许一次加载", 1, loads.get())
                    assertNull("失败结果不得进缓存", cache.get("k"))
                    assertEquals(
                        "ok",
                        cache.getOrLoad("k") {
                            loads.incrementAndGet()
                            "ok"
                        },
                    )
                    assertEquals("失败后必须能重试", 2, loads.get())
                    assertEquals("ok", cache.get("k"))
                }
            }
        }

    @Test
    fun `clear does not cancel an in-flight load and the loaded value is cached afterwards`() =
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                val cache = SingleFlightLruCache<String, String>(maxWeight = 4)
                val gate = CompletableDeferred<Unit>()
                val entered = CompletableDeferred<Unit>()
                val leader =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        cache.getOrLoad("k") {
                            entered.complete(Unit)
                            gate.await()
                            "loaded"
                        }
                    }
                assertTrue("队长必须已进入 loader", entered.isCompleted)
                val waiter =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        cache.getOrLoad("k") {
                            "unexpected second load"
                        }
                    }
                cache.put("stale", "x")
                cache.clear()
                assertEquals(0, cache.size)
                gate.complete(Unit)
                assertEquals("clear 不得取消在途加载", "loaded", leader.await())
                assertEquals("clear 不得打断等待者: 它仍共享队长的结果", "loaded", waiter.await())
                assertEquals("在途加载完成后照常落缓存 (KDoc 明确的行为)", "loaded", cache.get("k"))
                assertEquals(1, cache.size)
            }
        }

    /**
     * 取 deferred 的失败, 只接受 loader 抛出的 [IllegalStateException]。
     *
     * 取消 ([kotlinx.coroutines.CancellationException]) 与其它异常照常上抛: 它们意味着用例本身
     * 坏了 (超时/等待者被取消), 不能被当成"观察到了失败"。
     */
    private suspend fun awaitFailure(deferred: Deferred<String?>): IllegalStateException? =
        try {
            deferred.await()
            null
        } catch (e: IllegalStateException) {
            e
        }

    private companion object {
        const val TEST_TIMEOUT_MS = 10_000L
    }
}

/**
 * 只在 [victim] 线程的第 2 次 [hashCode] 调用上阻塞的 key。
 *
 * `getOrLoad` 先 `get(key)` (第 1 次 hash), 再 `inFlight[key]` (第 2 次): 卡在这里就把
 * "缓存未命中已发生、putIfAbsent 尚未执行" 这个窗口确定性地交到测试手里。
 */
private class GatedHashKey(
    private val name: String,
) {
    @Volatile
    var victim: Thread? = null

    private val victimHashes = AtomicInteger()
    val gateEntered = CountDownLatch(1)
    val gateRelease = CountDownLatch(1)

    override fun hashCode(): Int {
        if (Thread.currentThread() === victim && victimHashes.incrementAndGet() == 2) {
            gateEntered.countDown()
            check(gateRelease.await(GATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "闸门等待超时" }
        }
        return name.hashCode()
    }

    override fun equals(other: Any?): Boolean = other is GatedHashKey && other.name == name
}

private const val GATE_TIMEOUT_MS = 10_000L
